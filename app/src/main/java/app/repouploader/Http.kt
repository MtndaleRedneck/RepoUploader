package app.repouploader

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class Req(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    val file: File? = null,
    val contentType: String = "application/json",
)

class Res(val code: Int, val body: String)

fun interface Transport {
    @Throws(IOException::class)
    fun send(req: Req): Res
}

/** HTTPS only. A renamed destination or ambiguous write is never retried by the transport. */
class OkTransport : Transport {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).writeTimeout(120, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()

    override fun send(req: Req): Res {
        require(req.url.startsWith("https://")) { "HTTPS only" }
        val body: RequestBody? = when {
            req.file != null -> req.file.asRequestBody(req.contentType.toMediaType())
            req.body != null -> req.body.toRequestBody(req.contentType.toMediaType())
            req.method == "POST" || req.method == "PUT" || req.method == "PATCH" -> ByteArray(0).toRequestBody(null)
            else -> null
        }
        val b = Request.Builder().url(req.url).method(req.method, body)
        req.headers.forEach { (k, v) -> b.header(k, v) }
        b.header("User-Agent", "RepoUploader")
        client.newCall(b.build()).execute().use { r -> return Res(r.code, r.body.string()) }
    }
}
