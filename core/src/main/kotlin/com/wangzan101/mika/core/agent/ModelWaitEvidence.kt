package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.model.ModelError
import java.io.EOFException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal const val MODEL_WAIT_IDLE_MS = 60_000L

internal enum class ModelWaitLimit { INACTIVITY, DEADLINE }

/** One model wait only. Keep a closed category, never a host, message, stack, or Throwable. */
internal class ModelWaitEvidence : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ModelWaitEvidence>

    @Volatile var lastRetry: String? = null
        private set

    /** 模型已经回了一次一时的故障(如限流)时通知等待方:这是「有响应」,不算无输出。 */
    @Volatile var onRetry: (() -> Unit)? = null

    fun note(error: ModelError) {
        lastRetry = when (error) {
            is ModelError.Network -> networkCategory(error.cause)
            is ModelError.Proxy -> "PROXY_" + when (error.failure) {
                com.wangzan101.mika.core.net.ProxyFailure.Unreachable -> "UNREACHABLE"
                com.wangzan101.mika.core.net.ProxyFailure.AuthFailed -> "AUTH"
            }
            is ModelError.Server -> if (error.status in 100..599) "HTTP_${error.status}" else return
            is ModelError.RateLimited -> "HTTP_429"
            is ModelError.StreamCut -> "STREAM_CUT"
            else -> return
        }
        onRetry?.invoke()
    }

    private fun networkCategory(cause: Throwable?): String {
        var current = cause
        // Check a bounded cause chain: generic IO wrappers often enclose a typed socket error.
        repeat(8) {
            val e = current ?: return "NET_IO"
            when (e) {
                is UnknownHostException -> return "NET_DNS"
                is SSLException -> return "NET_TLS"
                is SocketTimeoutException -> return "NET_SOCKET_TIMEOUT"
                is NoRouteToHostException -> return "NET_NO_ROUTE"
                is ConnectException -> return "NET_CONNECT"
                is EOFException -> return "NET_EOF"
                is ProtocolException -> return "NET_PROTOCOL"
                is InterruptedIOException -> return if (e.message == "timeout") "NET_IO_TIMEOUT" else "NET_INTERRUPTED_IO"
                is SocketException -> return "NET_SOCKET"
            }
            current = e.cause
        }
        return "NET_IO"
    }
}

/** Only this bounded value crosses the cloud feedback boundary; it describes a past retry, not causality. */
class ModelWaitFailure internal constructor(limit: ModelWaitLimit, evidence: ModelWaitEvidence) {
    val boundary = limit.name.lowercase()
    val lastRetry = evidence.lastRetry
    val feedbackCode = "MODEL_WAIT_${limit.name}" + (lastRetry?.let { "_LAST_$it" } ?: "")

    internal fun taskState() = TaskState.Failed(
        "模型等待超时，未执行下一步。" +
            (lastRetry?.let { "本轮最近一次已记录的故障：$it。" } ?: "") +
            "此前操作可能已完成；继续前请先核对当前界面与发送记录。",
        FailKind.Model, modelWait = this,
    )
}
