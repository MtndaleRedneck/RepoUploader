package app.repouploader

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder

/** Never display untrusted response bodies, which can contain submitted text. */
class ApiError(val code: Int, val planLimit: Boolean = false) : Exception("GitHub answered with error $code.")

data class Repo(val fullName: String, val defaultBranch: String, val isPrivate: Boolean, val pushedAt: String, val id: Long) {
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

    private fun error(r: Res) = ApiError(r.code, r.code == 403 && "Upgrade to GitHub Pro" in r.body)

    fun verifyRepo(repo: Repo) {
        val o = get("/repos/${repo.fullName}")
        if (repo.id <= 0 || o.getLong("id") != repo.id || o.getString("full_name") != repo.fullName ||
            o.getString("default_branch") != repo.defaultBranch || o.getBoolean("private") != repo.isPrivate ||
            o.optBoolean("archived") || o.optBoolean("disabled"))
            throw Stop("The repository changed. Refresh the list and choose it again.")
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
                found[o.getString("full_name")] = Repo(o.getString("full_name"), o.optString("default_branch", "main"), o.optBoolean("private"), o.optString("pushed_at"), o.getLong("id"))
            }
        }
        fun pages(load: (Int) -> JSONArray) {
            for (page in 1..20) {
                val a = load(page)
                add(a)
                if (a.length() < 100) return
            }
            throw Stop("The repository list is too large to load safely.")
        }
        if (appToken) {
            for (page in 1..20) {
                val inst = get("/user/installations?per_page=100&page=$page").getJSONArray("installations")
                for (i in 0 until inst.length()) {
                    val id = inst.getJSONObject(i).getLong("id")
                    pages { get("/user/installations/$id/repositories?per_page=100&page=$it").getJSONArray("repositories") }
                }
                if (inst.length() < 100) break
                if (page == 20) throw Stop("The installation list is too large to load safely.")
            }
        } else {
            pages { getArray("/user/repos?per_page=100&affiliation=owner&page=$it") }
        }
        return found.values.sortedByDescending { it.pushedAt }
    }
}
