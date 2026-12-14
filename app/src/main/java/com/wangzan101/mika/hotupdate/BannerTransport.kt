package com.wangzan101.mika.hotupdate

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.TimeUnit

/** One public GET on About entry only. No OTA config, app credentials, cookies or custom origin. */
internal object BannerTransport {
    private val client by lazy {
        OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(8, TimeUnit.SECONDS).build()
    }

    internal val request = Request.Builder()
        .url("https://mika-relay.tail049c43.ts.net/api/v1/resources/status-banner/v2")
        .header("Accept", "application/json").header("Accept-Encoding", "identity").get().build()

    fun fetch() = client.newCall(request).execute().use(::read)

    internal fun read(response: Response): ByteArray {
        require(response.code == 200 && response.request.url == request.url && response.priorResponse == null)
        require(response.headers.values("Content-Type") == listOf("application/json"))
        require(response.header("Content-Range") == null && response.header("Content-Encoding") == null)
        val body = requireNotNull(response.body)
        val cap = StatusBannerV2.MAX_ENVELOPE.toLong()
        val length = body.contentLength()
        require(length == -1L || length in 1..cap)
        val source = body.source()
        require(!source.request(cap + 1))
        val bytes = source.readByteArray()
        require(bytes.size in 1..StatusBannerV2.MAX_ENVELOPE && (length == -1L || length == bytes.size.toLong()))
        return bytes
    }
}
