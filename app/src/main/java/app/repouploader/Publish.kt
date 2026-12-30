package app.repouploader

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Base64

/** A file the user picked, already copied into the app's own storage. */
data class Picked(val name: String, val file: File) {
    val size: Long get() = file.length()
}

/** Something that stops a publish, in words for the user. */
class Stop(message: String, val url: String? = null) : Exception(message)

class BlockedFound(val hits: List<Hit>) : Exception("Blocked words found")

enum class Step { PULL_REQUEST, CHECKS, MERGE }

data class Existing(val sha: String, val size: Long, val text: String?)

object Paths {
    /** "a//b/ " becomes "a/b"; rejects dot segments and the .git folder. */
    fun folder(s: String): String {
        val parts = s.replace('\\', '/').split('/').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.any { it == "." || it == ".." || it.equals(".git", true) }) throw Stop("That folder name is not allowed.")
        return parts.joinToString("/")
    }

    fun fileName(s: String): String {
        val n = s.substringAfterLast('/').substringAfterLast('\\').filter { it >= ' ' }.trim()
        return if (n.isEmpty() || n == "." || n == ".." || n.equals(".git", true)) "file" else n.takeLast(200)
    }

    fun join(folder: String, name: String) = if (folder.isEmpty()) name else "$folder/$name"

    fun commitMessage(paths: List<String>, replaces: Int): String = when {
        paths.size == 1 -> (if (replaces == 1) "Update " else "Add ") + paths[0].substringAfterLast('/')
        replaces == 0 -> "Add ${paths.size} files"
        else -> "Update ${paths.size} files"
    }
}

/** The id git itself would give this file, to spot an identical one already in the repository. */
fun blobSha(file: File): String {
    val md = MessageDigest.getInstance("SHA-1")
    md.update("blob ${file.length()}\u0000".toByteArray())
    file.inputStream().use { s ->
        val buf = ByteArray(1 shl 16)
        while (true) { val n = s.read(buf); if (n < 0) break; md.update(buf, 0, n) }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

const val MAX_COMMIT_FILE = 40L * 1024 * 1024
private const val MAX_TEXT_PREVIEW = 1024L * 1024

/** The GitHub work behind the Publish button. All calls block. */
class Publisher(
    private val gh: GitHub,
    private val session: () -> Session,
    private val rules: () -> List<Rule>,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
    private val now: () -> Long = System::currentTimeMillis,
) {
    fun existing(repo: Repo, path: String): Existing? {
        val raw = gh.find("/repos/${repo.fullName}/contents/${GitHub.path(path)}?ref=${GitHub.seg(repo.defaultBranch)}") ?: return null
        if (raw.trimStart().startsWith("[")) throw Stop("$path is a folder in this repository.")
        val o = JSONObject(raw)
        if (o.optString("type") != "file") throw Stop("$path is not a regular file in this repository.")
        val size = o.optLong("size")
        var text: String? = null
        if (size <= MAX_TEXT_PREVIEW && o.optString("encoding") == "base64") {
            val bytes = Base64.getMimeDecoder().decode(o.optString("content"))
            if (!Blocked.isBinary(bytes)) text = String(bytes)
        }
        return Existing(o.getString("sha"), size, text)
    }

    /** Checks names, messages and contents. Throws [BlockedFound] when anything matches. */
    fun check(texts: List<Pair<String, String>>, files: List<Picked>) {
        val active = rules()
        if (active.isEmpty()) return
        val hits = mutableListOf<Hit>()
        texts.forEach { (where, text) -> Blocked.scanText(where, text, active, hits) }
        files.forEach { f ->
            Blocked.scanText("File name", f.name, active, hits)
            f.file.inputStream().use { Blocked.scanStream(f.name, it, active, hits) }
        }
        if (hits.isNotEmpty()) throw BlockedFound(hits)
    }

    private fun who(): JSONObject {
        val s = session()
        return JSONObject().put("name", s.login).put("email", s.noreplyEmail)
            .put("date", DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(now()).truncatedTo(ChronoUnit.SECONDS)))
    }

    private fun headOf(repo: Repo): String = try {
        gh.get("/repos/${repo.fullName}/git/ref/heads/${GitHub.path(repo.defaultBranch)}").getJSONObject("object").getString("sha")
    } catch (e: ApiError) {
        if (e.code == 409 || e.code == 404) throw Stop("This repository has no files yet. Add a README on GitHub first.") else throw e
    }

    /** Keeps the executable bit of a file that is being replaced. */
    private fun modeOf(repo: Repo, rootTree: String, path: String): String {
        var tree = rootTree
        val parts = path.split('/')
        for ((i, part) in parts.withIndex()) {
            val list = gh.get("/repos/${repo.fullName}/git/trees/$tree").getJSONArray("tree")
            val entry = (0 until list.length()).map { list.getJSONObject(it) }.firstOrNull { it.getString("path") == part } ?: break
            if (i == parts.lastIndex) return if (entry.optString("mode") == "100755") "100755" else "100644"
            tree = entry.getString("sha")
        }
        return "100644"
    }

    private fun commit(repo: Repo, base: String, message: String, blobs: List<Pair<String, String>>): String {
        val r = "/repos/${repo.fullName}/git"
        val baseTree = gh.get("$r/commits/$base").getJSONObject("tree").getString("sha")
        val entries = JSONArray()
        blobs.forEach { (path, sha) ->
            entries.put(JSONObject().put("path", path).put("mode", modeOf(repo, baseTree, path)).put("type", "blob").put("sha", sha))
        }
        val tree = gh.obj("POST", "$r/trees", JSONObject().put("base_tree", baseTree).put("tree", entries)).getString("sha")
        if (tree == baseTree) throw Stop("Nothing to publish. The repository already has exactly this.")
        val w = who()
        return gh.obj(
            "POST", "$r/commits",
            JSONObject().put("message", message).put("tree", tree).put("parents", JSONArray().put(base)).put("author", w).put("committer", w),
        ).getString("sha")
    }

    /**
     * Temporary branch, pull request, wait for the checks, merge. The merge moves the main branch to the very commit that
     * was checked, so no new commit (and no other email address) is ever created. Returns the commit's page.
     */
    fun upload(repo: Repo, folder: String, files: List<Picked>, progress: (Step, String) -> Unit): String {
        if (files.isEmpty()) throw Stop("Choose a file first.")
        files.firstOrNull { it.size > MAX_COMMIT_FILE }?.let { throw Stop("${it.name} is over 40 MB. Attach it to a release instead.") }
        val dir = Paths.folder(folder)
        val paths = files.map { Paths.join(dir, it.name) }
        if (paths.toSet().size != paths.size) throw Stop("Two of the files have the same name.")
        val replaces = paths.count { existing(repo, it) != null }
        val message = Paths.commitMessage(paths, replaces)
        val branch = "repouploader/" + DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(Instant.ofEpochMilli(now()).atOffset(ZoneOffset.UTC))
        check(listOf("Folder" to dir, "Commit message" to message), files)

        progress(Step.PULL_REQUEST, "Uploading")
        val r = "/repos/${repo.fullName}"
        var base = headOf(repo)
        val blobs = files.zip(paths).map { (f, path) ->
            path to gh.obj("POST", "$r/git/blobs", JSONObject().put("content", Base64.getEncoder().encodeToString(f.file.readBytes())).put("encoding", "base64")).getString("sha")
        }
        var head = commit(repo, base, message, blobs)
        gh.call("POST", "$r/git/refs", JSONObject().put("ref", "refs/heads/$branch").put("sha", head))
        var prUrl: String? = null
        var number = 0
        try {
            progress(Step.PULL_REQUEST, "Opening the pull request")
            val pr = gh.obj("POST", "$r/pulls", JSONObject().put("title", message).put("head", branch).put("base", repo.defaultBranch))
            prUrl = pr.getString("html_url")
            number = pr.getInt("number")
        } catch (e: Exception) {
            deleteBranch(repo, branch)
            throw e
        }
        var moved = false
        while (true) {
            waitForChecks(repo, head, prUrl, progress)
            progress(Step.MERGE, "Merging")
            try {
                gh.call("PATCH", "$r/git/refs/heads/${GitHub.path(repo.defaultBranch)}", JSONObject().put("sha", head).put("force", false))
                break
            } catch (e: ApiError) {
                if (e.code == 422 && e.detail.contains("fast forward", true) && !moved) {
                    // The main branch moved while the checks ran: put the file on top of it and check again.
                    moved = true
                    base = headOf(repo)
                    head = commit(repo, base, message, blobs)
                    gh.call("PATCH", "$r/git/refs/heads/${GitHub.path(branch)}", JSONObject().put("sha", head).put("force", true))
                } else throw Stop("GitHub did not allow the merge. ${e.detail} The pull request #$number is still open.", prUrl)
            }
        }
        deleteBranch(repo, branch)
        return "https://github.com/${repo.fullName}/commit/$head"
    }

    private fun deleteBranch(repo: Repo, branch: String) {
        try { gh.call("DELETE", "/repos/${repo.fullName}/git/refs/heads/${GitHub.path(branch)}") } catch (e: Exception) { /* left for the user */ }
    }

    private fun optional(path: String): JSONObject? = try { gh.get(path) } catch (e: ApiError) { if (e.code == 403 || e.code == 404) null else throw e }

    /**
     * Waits until every workflow run, check and status on the commit has finished well. A repository with no checks
     * passes after a short wait for late starters.
     */
    fun waitForChecks(repo: Repo, sha: String, url: String?, progress: (Step, String) -> Unit) {
        val r = "/repos/${repo.fullName}"
        val started = now()
        var settled = 0
        var errors = 0
        val bad = setOf("failure", "cancelled", "timed_out", "action_required", "startup_failure", "stale")
        while (now() - started < CHECK_LIMIT) {
            try {
                var total = 0
                var pending = false
                val failed = mutableListOf<String>()
                for ((body, key) in listOf(
                    optional("$r/actions/runs?head_sha=$sha&per_page=100") to "workflow_runs",
                    optional("$r/commits/$sha/check-runs?per_page=100") to "check_runs",
                )) {
                    val list = body?.optJSONArray(key) ?: continue
                    total += list.length()
                    for (i in 0 until list.length()) {
                        val c = list.getJSONObject(i)
                        if (c.optString("status") != "completed") pending = true
                        else if (c.optString("conclusion") in bad) failed += c.optString("name", "a check")
                    }
                }
                val status = optional("$r/commits/$sha/status")
                if (status != null && status.optInt("total_count") > 0) {
                    total += status.optInt("total_count")
                    when (status.optString("state")) {
                        "pending" -> pending = true
                        "failure", "error" -> failed += "a commit status"
                    }
                }
                errors = 0
                if (failed.isNotEmpty()) throw Stop("Check failed: ${failed.distinct().joinToString()}. Nothing was merged.", url)
                val waited = now() - started
                if (!pending && total > 0) { if (++settled >= 2 && waited >= MIN_WAIT) return } else settled = 0
                if (total == 0 && waited >= NO_CHECKS_AFTER) return
                progress(Step.CHECKS, if (total == 0) "Waiting for checks to start" else "Waiting for checks")
            } catch (e: java.io.IOException) {
                if (++errors >= 12) throw Stop("Lost the connection while waiting. The pull request is still open.", url)
            }
            pause(POLL)
        }
        throw Stop("The checks are still running. The pull request is still open.", url)
    }

    /** Publishes a release with its files. It stays a draft until every file is in. */
    fun release(repo: Repo, tag: String, title: String, notes: String, files: List<Picked>, progress: (String) -> Unit): String {
        val t = tag.trim()
        if (t.isEmpty() || t.any { it <= ' ' || it in "~^:?*[\\" } || t.startsWith("-") || t.startsWith("/") || t.endsWith("/") || t.endsWith(".") || ".." in t)
            throw Stop("Enter a tag such as v1.0, without spaces.")
        check(listOf("Tag" to t, "Release title" to title, "Release notes" to notes), files)
        val r = "/repos/${repo.fullName}"
        if (gh.find("$r/releases/tags/${GitHub.path(t)}") != null) throw ReleaseExists(t)
        progress("Creating the release")
        val rel = gh.obj(
            "POST", "$r/releases",
            JSONObject().put("tag_name", t).put("name", title.trim().ifEmpty { t }).put("body", notes).put("draft", true).put("target_commitish", repo.defaultBranch),
        )
        val id = rel.getLong("id")
        return try {
            files.forEach { progress("Uploading ${it.name}"); gh.uploadAsset(repo.fullName, id, it.name, it.file) }
            progress("Publishing")
            gh.obj("PATCH", "$r/releases/$id", JSONObject().put("draft", false)).getString("html_url")
        } catch (e: Exception) {
            try { gh.call("DELETE", "$r/releases/$id") } catch (ignored: Exception) { }
            throw e
        }
    }

    /** Adds files to a release that is already published. */
    fun attach(repo: Repo, tag: String, files: List<Picked>, progress: (String) -> Unit): String {
        if (files.isEmpty()) throw Stop("Choose a file first.")
        check(listOf("Tag" to tag), files)
        val rel = gh.get("/repos/${repo.fullName}/releases/tags/${GitHub.path(tag.trim())}")
        files.forEach { progress("Uploading ${it.name}"); gh.uploadAsset(repo.fullName, rel.getLong("id"), it.name, it.file) }
        return rel.getString("html_url")
    }

    companion object {
        const val POLL = 5_000L
        const val MIN_WAIT = 20_000L
        const val NO_CHECKS_AFTER = 60_000L
        const val CHECK_LIMIT = 30 * 60_000L
    }
}

class ReleaseExists(val tag: String) : Exception("A release for $tag already exists.")
