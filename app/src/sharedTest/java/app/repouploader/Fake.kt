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
    var base = "base0"
    var canReadChecks = true
    var existingName = "release-notes.md"
    var existingMode = "100644"
    var tagSha: String? = null
    var requiredCheck: String? = null
    private var branch = ""
    private var draft: JSONObject? = null
    var renameAssets = false
    var publishedAfter = -1
    var failAssetList = false
    var rulesDenied = ""
    var failUpload = false
    var failPr = false
    var brokenPr = false
    var repoPrivate = false
    var defaultBranch = "main"
    var onTokenRefresh: () -> Unit = {}
    var userDrops = 0
    var drops: (String) -> Boolean = { false }
    var workflowPath = ".github/workflows/p.yml"
    /** How many times the run list is read before the uploaded workflow's own run shows. */
    var ownRunAfter = 0
    var otherRun = false
    private var runReads = 0
    private val assets = JSONArray()
    var existing: String? = null
    private var commits = 0

    override fun send(req: Req): Res {
        val path = req.url.substringAfter(".com").substringBefore('?')
        val key = "${req.method} $path"
        log += key
        if (drops(key)) throw java.io.IOException("dropped")
        req.body?.let { bodies[key] = it }
        if (path == "/user" && userDrops > 0) { userDrops--; throw java.io.IOException("dropped") }
        fun ok(o: Any) = Res(200, o.toString())
        fun obj(vararg p: Pair<String, Any>) = JSONObject().apply { p.forEach { put(it.first, it.second) } }
        val r = "/repos/me/demo"
        val repo = obj("id" to 23, "full_name" to "me/demo", "default_branch" to defaultBranch, "private" to repoPrivate, "pushed_at" to "2")
        fun pr(head: String) = obj("number" to 4, "state" to "open", "base" to obj("sha" to base, "ref" to "main", "repo" to repo),
            "head" to obj("sha" to head, "ref" to branch, "repo" to repo))
        return when {
            path == "/login/device/code" -> ok(obj("device_code" to "d", "user_code" to "WDJB-MJHT", "interval" to 5, "expires_in" to 900))
            path == "/login/oauth/access_token" && req.body.orEmpty().contains("refresh_token") -> {
                onTokenRefresh()
                ok(obj("access_token" to "t2", "refresh_token" to "r2", "expires_in" to 28800))
            }
            path == "/login/oauth/access_token" -> ok(obj("error" to "authorization_pending"))
            path == "$r/actions/workflows" -> ok(obj("workflows" to JSONArray().put(obj("id" to 3, "name" to "Release", "path" to ".github/workflows/release.yml", "state" to "active"))))
            path == "/user" -> ok(obj("login" to "me", "id" to 7))
            path == "/user/installations" -> ok(obj("installations" to JSONArray().put(obj("id" to 1))))
            path == "/user/installations/1/repositories" -> ok(obj("repositories" to JSONArray().put(repo)))
            path == r -> ok(repo)
            path == "$r/branches/main" -> ok(obj("protection" to obj("required_status_checks" to obj("contexts" to JSONArray().apply { requiredCheck?.let { put(it) } }))))
            path == "$r/rules/branches/main" -> if (rulesDenied.isEmpty()) ok(JSONArray()) else Res(403, obj("message" to rulesDenied).toString())
            key == "PUT $r/pulls/4/merge" -> ok(obj("merged" to true))
            path.startsWith("$r/compare/") -> ok(obj("status" to "ahead", "files" to JSONArray().put(obj("filename" to "p.yml"))))
            path == "$r/git/ref/heads/upload-x" -> if (branch.isEmpty()) Res(404, "{}") else ok(obj("object" to obj("sha" to "head$commits")))
            path == "$r/git/ref/heads/main" -> ok(obj("object" to obj("sha" to base)))
            path == "$r/git/blobs" -> {
                val content = Base64.getDecoder().decode(JSONObject(req.file!!.readText()).getString("content"))
                val file = java.io.File.createTempFile("blob", ".bin")
                try { file.writeBytes(content); ok(obj("sha" to blobSha(file))) } finally { file.delete() }
            }
            path.startsWith("$r/git/commits/") -> ok(obj("tree" to obj("sha" to "tree0")))
            path.startsWith("$r/git/trees/") -> ok(obj("tree" to JSONArray().apply {
                existing?.let { put(obj("path" to existingName, "type" to "blob", "mode" to existingMode, "sha" to "old", "size" to it.length)) }
            }))
            path == "$r/git/blobs/old" -> ok(obj("content" to Base64.getEncoder().encodeToString(existing!!.toByteArray())))
            path == "$r/git/ref/tags/v1" -> tagSha?.let { ok(obj("object" to obj("sha" to it))) } ?: Res(404, "{}")
            path == "$r/git/trees" -> ok(obj("sha" to "tree1"))
            path == "$r/git/commits" -> ok(obj("sha" to "head${++commits}"))
            key == "POST $r/git/refs" -> { branch = JSONObject(req.body!!).getString("ref").removePrefix("refs/heads/"); ok(obj("ref" to branch)) }
            key == "POST $r/pulls" && failPr -> Res(500, "{}")
            key == "GET $r/pulls" -> ok(JSONArray())
            brokenPr && key == "GET $r/pulls/4" -> ok(obj("number" to 4, "state" to "open"))
            key == "POST $r/pulls" || path == "$r/pulls/4" -> ok(pr("head$commits"))
            path == "$r/actions/runs" -> {
                val a = JSONArray()
                fun run(id: Int, file: String) = obj("id" to id, "head_sha" to "head$commits", "head_branch" to branch, "event" to "push",
                    "path" to file, "name" to "build", "status" to "completed", "conclusion" to checkConclusion)
                if (runReads++ >= ownRunAfter) repeat(runs) { a.put(run(it + 1, workflowPath)) }
                if (otherRun) a.put(run(99, ".github/workflows/other.yml"))
                ok(obj("workflow_runs" to a, "total_count" to a.length()))
            }
            path.endsWith("/check-runs") -> if (canReadChecks) ok(obj("total_count" to 0, "check_runs" to JSONArray())) else Res(403, "{}")
            path.endsWith("/status") -> ok(obj("total_count" to 0, "statuses" to JSONArray(), "state" to "pending"))
            path == "$r/releases/tags/v1" -> Res(404, "{}")
            key == "GET $r/releases" -> ok(JSONArray())
            key == "POST $r/releases" -> {
                draft = JSONObject(req.body!!)
                ok(obj("id" to 9, "html_url" to "https://github.com/me/demo/releases/tag/untagged-1"))
            }
            key == "GET $r/releases/9/assets" -> if (failAssetList) Res(500, "{}") else ok(assets)
            key == "POST $r/releases/9/assets" && failUpload -> Res(422, "{}")
            key == "POST $r/releases/9/assets" -> {
                assets.put(obj("name" to req.url.substringAfter("?name=") + if (renameAssets) ".renamed" else "", "state" to "uploaded", "size" to req.file!!.length(), "digest" to "sha256:" + sha256(req.file)))
                Res(201, "{}")
            }
            key == "GET $r/releases/9" -> ok(JSONObject(draft!!.toString()).put("draft", publishedAfter < 0 || assets.length() < publishedAfter))
            else -> Res(404, obj("message" to "Not Found: $key").toString())
        }
    }
}
