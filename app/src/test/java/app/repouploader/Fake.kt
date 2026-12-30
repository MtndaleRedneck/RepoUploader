package app.repouploader

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/** A tiny in-memory GitHub for the publish tests. */
class FakeGitHub : Transport {
    val log = mutableListOf<String>()
    val bodies = mutableMapOf<String, String>()
    var checkConclusion = "success"
    var runs = 1
    var moveOnce = false
    var existing: String? = null
    private var commits = 0

    override fun send(req: Req): Res {
        val path = req.url.substringAfter(".com").substringBefore('?')
        val key = "${req.method} $path"
        log += key
        req.body?.let { bodies[key] = it }
        fun ok(o: Any) = Res(200, o.toString())
        fun obj(vararg p: Pair<String, Any>) = JSONObject().apply { p.forEach { put(it.first, it.second) } }
        val r = "/repos/me/demo"
        return when {
            path == "/login/device/code" -> ok(obj("device_code" to "d", "user_code" to "WDJB-MJHT", "interval" to 5, "expires_in" to 900))
            path == "/login/oauth/access_token" -> ok(obj("error" to "authorization_pending"))
            path == "$r/actions/workflows" -> ok(obj("workflows" to JSONArray().put(obj("id" to 3, "name" to "Release", "path" to ".github/workflows/release.yml", "state" to "active"))))
            path == "$r/contents/.github/workflows/release.yml" -> ok(obj("content" to Base64.getEncoder().encodeToString("on:\n  workflow_dispatch:\n    inputs:\n      publish:\n        description: Publish the release\n        type: boolean\n".toByteArray())))
            key == "POST $r/actions/workflows/3/dispatches" -> Res(204, "")
            path == "/user" -> ok(obj("login" to "me", "id" to 7))
            path == "/user/installations" -> ok(obj("installations" to JSONArray().put(obj("id" to 1))))
            path == "/user/installations/1/repositories" -> ok(obj("repositories" to JSONArray().put(obj("full_name" to "me/demo", "default_branch" to "main", "pushed_at" to "2"))))
            path.startsWith("$r/contents/") -> existing?.let { ok(obj("type" to "file", "sha" to "old", "size" to it.length, "encoding" to "base64", "content" to Base64.getEncoder().encodeToString(it.toByteArray()))) } ?: Res(404, "{}")
            path == "$r/git/ref/heads/main" -> ok(obj("object" to obj("sha" to "base$commits")))
            path == "$r/git/blobs" -> ok(obj("sha" to "blob"))
            path.startsWith("$r/git/commits/") -> ok(obj("tree" to obj("sha" to "tree0")))
            path.startsWith("$r/git/trees/") -> ok(obj("tree" to JSONArray()))
            path == "$r/git/trees" -> ok(obj("sha" to "tree1"))
            path == "$r/git/commits" -> ok(obj("sha" to "head${++commits}"))
            key == "POST $r/git/refs" -> ok(obj("ref" to "x"))
            key == "POST $r/pulls" -> ok(obj("number" to 4, "html_url" to "https://github.com/me/demo/pull/4"))
            path == "$r/actions/runs" -> {
                val a = JSONArray()
                repeat(runs) { a.put(obj("name" to "build", "status" to "completed", "conclusion" to checkConclusion)) }
                ok(obj("workflow_runs" to a))
            }
            path.endsWith("/check-runs") -> Res(403, "{}")
            path.endsWith("/status") -> ok(obj("total_count" to 0, "state" to "pending"))
            key == "PATCH $r/git/refs/heads/main" ->
                if (moveOnce) { moveOnce = false; Res(422, obj("message" to "Update is not a fast forward").toString()) } else ok(obj())
            req.method == "PATCH" && path.startsWith("$r/git/refs/heads/") -> ok(obj())
            req.method == "DELETE" -> Res(204, "")
            path == "$r/releases/tags/v1" -> Res(404, "{}")
            key == "POST $r/releases" -> ok(obj("id" to 9))
            path == "$r/releases/9/assets" -> Res(201, "{}")
            key == "PATCH $r/releases/9" -> ok(obj("html_url" to "https://github.com/me/demo/releases/tag/v1"))
            else -> Res(404, obj("message" to "Not Found: $key").toString())
        }
    }
}
