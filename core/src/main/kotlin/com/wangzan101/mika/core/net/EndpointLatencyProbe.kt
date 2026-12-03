package com.wangzan101.mika.core.net

import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * 轻量端到端网络链路测速器：
 * 利用 OkHttp [EventListener] 对任意模型网关地址连续发两次轻量探测（冷建连 + 热长连接复用），
 * 精确拆解 DNS / TCP / TLS / 首包 TTFB 与连接复用状态，帮助用户在手机上区分「网络慢」与「模型推理慢」。
 *
 * 探测请求不携带 API Key（仅测试网络层与网关首包响应，HTTP 401/403/404 同样代表网关链路畅通）。
 */
object EndpointLatencyProbe {
    data class Sample(
        val dnsMs: Long,
        val tcpMs: Long,
        val tlsMs: Long,
        val ttfbMs: Long,
        val totalMs: Long,
        val httpCode: Int?,
        val reusedConnection: Boolean,
        val protocol: String,
        val error: String? = null,
    ) {
        val reachable: Boolean get() = error == null && httpCode != null
    }

    data class Report(
        val targetUrl: String,
        val cold: Sample,
        val warm: Sample?,
        val diagnosis: String,
    ) {
        fun summaryLine(): String {
            if (!cold.reachable) return "连接失败：${cold.error ?: "未知错误"}"
            val coldPart = "冷 ${cold.totalMs}ms(DNS ${cold.dnsMs}/TCP ${cold.tcpMs}/TLS ${cold.tlsMs}/TTFB ${cold.ttfbMs})"
            val warmPart = warm?.takeIf { it.reachable }?.let { w ->
                val reuse = if (w.reusedConnection) "复用" else "新建"
                " · 热 ${w.totalMs}ms($reuse/TTFB ${w.ttfbMs}ms)"
            }.orEmpty()
            return "$coldPart$warmPart"
        }
    }

    /** 将配置中的 baseUrl 规整为轻量只读探测地址（不触发推理计费）。 */
    fun normalizeProbeUrl(baseUrl: String): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        return when {
            trimmed.endsWith("/chat/completions", ignoreCase = true) ->
                trimmed.removeSuffix("/chat/completions") + "/models"
            trimmed.endsWith("/v1", ignoreCase = true) ->
                "$trimmed/models"
            else -> trimmed
        }
    }

    /**
     * 在当前线程同步执行两次探测（调用方应放在 Dispatchers.IO）。
     * 共享 [baseClient] 的连接池以真实反映 Aura 运行时的长连接复用状态。
     */
    fun probe(baseClient: OkHttpClient, baseUrl: String, timeoutSec: Long = 10): Report {
        val url = normalizeProbeUrl(baseUrl)
        if (url.isBlank() || (!url.startsWith("http://") && !url.startsWith("https://"))) {
            val bad = Sample(0, 0, 0, 0, 0, null, false, "", "无效地址：$baseUrl")
            return Report(url, bad, null, "请先在模型设置中填写有效的 http(s) 接口地址")
        }
        val cold = singleProbe(baseClient, url, timeoutSec)
        val warm = if (cold.reachable) singleProbe(baseClient, url, timeoutSec) else null
        return Report(url, cold, warm, diagnose(cold, warm))
    }

    internal fun diagnose(cold: Sample, warm: Sample?): String {
        if (!cold.reachable) {
            return "无法连通网关（${cold.error ?: "超时"}），请检查网络、代理或 VPS 防火墙"
        }
        val warmMs = warm?.takeIf { it.reachable }?.ttfbMs ?: cold.ttfbMs
        val handshakeOverhead = (cold.totalMs - warmMs).coerceAtLeast(0)
        return when {
            warmMs <= 120L ->
                "网络极快（热首包 ${warmMs}ms），若任务仍慢说明瓶颈在模型推理或思考输出"
            warmMs <= 350L ->
                "链路良好（热首包 ${warmMs}ms，长连接已省去约 ${handshakeOverhead}ms 握手）"
            warmMs <= 800L ->
                "跨海中等延迟（热首包 ${warmMs}ms），国内高速模型建议直连官方端点免绕路"
            else ->
                "链路偏慢或存在丢包重传（热首包 ${warmMs}ms），建议切换更近节点或国内直连模型"
        }
    }

    private fun singleProbe(baseClient: OkHttpClient, url: String, timeoutSec: Long): Sample {
        val tracker = TimingListener()
        val client = baseClient.newBuilder()
            .connectTimeout(timeoutSec, TimeUnit.SECONDS)
            .readTimeout(timeoutSec, TimeUnit.SECONDS)
            .writeTimeout(timeoutSec, TimeUnit.SECONDS)
            .eventListener(tracker)
            .build()
        val req = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json")
            .build()
        val started = System.nanoTime()
        return try {
            client.newCall(req).execute().use { resp ->
                // 仅排空极小响应体以确保 OkHttp 将连接归还连接池，限制读取上限防止误打大文件
                runCatching {
                    val src = resp.body?.source()
                    if (src != null) {
                        val buf = okio.Buffer()
                        src.read(buf, 4096)
                    }
                }
                val totalMs = nanosToMs(System.nanoTime() - started)
                tracker.toSample(httpCode = resp.code, totalMs = totalMs, error = null)
            }
        } catch (e: IOException) {
            val totalMs = nanosToMs(System.nanoTime() - started)
            tracker.toSample(httpCode = null, totalMs = totalMs, error = e.message ?: e.javaClass.simpleName)
        } catch (e: IllegalArgumentException) {
            Sample(0, 0, 0, 0, 0, null, false, "", e.message ?: "URL 解析失败")
        }
    }

    private fun nanosToMs(nanos: Long): Long = (nanos.coerceAtLeast(0L)) / 1_000_000L

    private class TimingListener : EventListener() {
        private var callStartNs = 0L
        private var dnsStartNs = 0L
        private var dnsEndNs = 0L
        private var connectStartNs = 0L
        private var connectEndNs = 0L
        private var tlsStartNs = 0L
        private var tlsEndNs = 0L
        private var requestDoneNs = 0L
        private var responseHeaderStartNs = 0L
        private var connectedFresh = false
        private var protocolName = ""

        override fun callStart(call: Call) {
            callStartNs = System.nanoTime()
        }

        override fun dnsStart(call: Call, domainName: String) {
            dnsStartNs = System.nanoTime()
        }

        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
            dnsEndNs = System.nanoTime()
        }

        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
            connectedFresh = true
            connectStartNs = System.nanoTime()
        }

        override fun secureConnectStart(call: Call) {
            tlsStartNs = System.nanoTime()
        }

        override fun secureConnectEnd(call: Call, handshake: Handshake?) {
            tlsEndNs = System.nanoTime()
        }

        override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
            connectEndNs = System.nanoTime()
            protocolName = protocol?.toString().orEmpty()
        }

        override fun requestHeadersEnd(call: Call, request: Request) {
            requestDoneNs = System.nanoTime()
        }

        override fun responseHeadersStart(call: Call) {
            responseHeaderStartNs = System.nanoTime()
        }

        fun toSample(httpCode: Int?, totalMs: Long, error: String?): Sample {
            val dnsMs = if (dnsStartNs > 0 && dnsEndNs >= dnsStartNs) nanosToMs(dnsEndNs - dnsStartNs) else 0L
            val tlsMs = if (tlsStartNs > 0 && tlsEndNs >= tlsStartNs) nanosToMs(tlsEndNs - tlsStartNs) else 0L
            val rawConnectMs = if (connectStartNs > 0 && connectEndNs >= connectStartNs) nanosToMs(connectEndNs - connectStartNs) else 0L
            val tcpMs = (rawConnectMs - tlsMs).coerceAtLeast(0L)
            val ttfbBase = if (requestDoneNs > 0) requestDoneNs else callStartNs
            val ttfbMs = if (responseHeaderStartNs >= ttfbBase && ttfbBase > 0) {
                nanosToMs(responseHeaderStartNs - ttfbBase)
            } else totalMs
            return Sample(
                dnsMs = dnsMs,
                tcpMs = tcpMs,
                tlsMs = tlsMs,
                ttfbMs = ttfbMs,
                totalMs = totalMs,
                httpCode = httpCode,
                reusedConnection = !connectedFresh && httpCode != null,
                protocol = protocolName.ifEmpty { "http/1.1" },
                error = error,
            )
        }
    }
}
