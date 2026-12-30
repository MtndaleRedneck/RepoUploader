package app.repouploader

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder

/** A GitHub refusal, with its own message. */
class ApiError(val code: Int, val detail: String) : Exception(if (detail.isBlank()) "GitHub answered with error $code." else "GitHub: $detail")

data class Repo(val fullName: String, val defaultBranch: String, val isPrivate: Boolean, val pushedAt: String) {
    val name: String get() = fullName.substringAfter('/')
}

/** Thin REST client. All calls block; run them off the main thread. */
class GitHub(private val transport: Transport, private val token: () -> String) {
    companion object {
        const val API = "https://api.github.com"
        const val UPLOADS = "https://uploads.github.com"

        /** Encodes a repository path, keeping the slashes. */
        fun path(p: String): String = p.split('/').joinToString("/") { seg(it) }
        fun seg(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    }

    private fun headers() = mapOf(
        "Accept" to "application/vnd.github+json",
        "X-GitHub-Api-Version" to "2022-11-28",
        "Authorization" to "Bearer ${token()}",
    )

    fun call(method: String, path: String, json: JSONObject? = null): String {
        val r = transport.send(Req(method, API + path, headers(), json?.toString()))
        if (r.code !in 200..299) throw error(r)
        return r.body
    }

    private fun error(r: Res): ApiError {
        val detail = try {
            val o = JSONObject(r.body)
            val extra = o.optJSONArray("errors")?.let { a ->
                (0 until a.length()).joinToString("; ") { i -> a.optJSONObject(i)?.let { it.optString("message", it.optString("code")) } ?: a.optString(i) }
            }.orEmpty()
            listOf(o.optString("message"), extra).filter { it.isNotBlank() }.joinToString(": ")
        } catch (e: Exception) { "" }
        return ApiError(r.code, detail.take(300))
    }

    fun obj(method: String, path: String, json: JSONObject? = null) = JSONObject(call(method, path, json))
    fun get(path: String) = obj("GET", path)
    fun getArray(path: String) = JSONArray(call("GET", path))

    /** Null when GitHub says 404. */
    fun find(path: String): String? = try { call("GET", path) } catch (e: ApiError) { if (e.code == 404) null else throw e }

    fun user(): JSONObject = get("/user")

    /** Stores a file's contents. The request is built on disk so a large file never has to fit in memory. */
    fun blob(repo: String, file: File): String {
        val body = File.createTempFile("blob", ".json", file.parentFile)
        try {
            body.outputStream().use { out ->
                out.write("{\"encoding\":\"base64\",\"content\":\"".toByteArray())
                val encoder = java.util.Base64.getEncoder().wrap(object : java.io.FilterOutputStream(out) {
                    override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
                    override fun close() = flush()
                })
                file.inputStream().use { it.copyTo(encoder) }
                encoder.close()
                out.write("\"}".toByteArray())
            }
            val r = transport.send(Req("POST", "$API/repos/$repo/git/blobs", headers(), file = body))
            if (r.code !in 200..299) throw error(r)
            return JSONObject(r.body).getString("sha")
        } finally {
            body.delete()
        }
    }

    fun uploadAsset(repo: String, releaseId: Long, name: String, file: File) {
        val r = transport.send(
            Req("POST", "$UPLOADS/repos/$repo/releases/$releaseId/assets?name=${seg(name)}", headers(), file = file, contentType = "application/octet-stream")
        )
        if (r.code !in 200..299) throw error(r)
    }

    /** Every repository the sign-in can write to, most recently pushed first. */
    fun repositories(appToken: Boolean): List<Repo> {
        val found = LinkedHashMap<String, Repo>()
        fun add(a: JSONArray) {
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                if (o.optBoolean("archived") || o.optBoolean("disabled")) continue
                val p = o.optJSONObject("permissions")
                if (p != null && !p.optBoolean("push", true)) continue
                found[o.getString("full_name")] = Repo(o.getString("full_name"), o.optString("default_branch", "main"), o.optBoolean("private"), o.optString("pushed_at"))
            }
        }
        fun pages(load: (Int) -> JSONArray) {
            for (page in 1..20) {
                val a = load(page)
                add(a)
                if (a.length() < 100) break
            }
        }
        if (appToken) {
            val inst = get("/user/installations?per_page=100").getJSONArray("installations")
            for (i in 0 until inst.length()) {
                val id = inst.getJSONObject(i).getLong("id")
                pages { get("/user/installations/$id/repositories?per_page=100&page=$it").getJSONArray("repositories") }
            }
        } else {
            pages { getArray("/user/repos?per_page=100&affiliation=owner&page=$it") }
        }
        return found.values.sortedByDescending { it.pushedAt }
    }
}
