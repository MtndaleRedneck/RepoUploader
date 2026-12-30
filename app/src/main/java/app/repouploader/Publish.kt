package app.repouploader

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID

/** A file the user picked, already copied into the app's own storage. */
data class Picked(val name: String, val file: File) {
    val size: Long get() = file.length()
}

/** Something that stops a publish, in words for the user. */
open class Stop(message: String, val url: String? = null) : Exception(message)

class PreviewChanged(url: String? = null) : Stop("The repository changed after the preview. Check a fresh preview before publishing again.", url)

data class PlannedFile(val path: String, val picked: Picked, val old: Existing?, val blob: String)
data class PublishPlan(val repo: Repo, val base: String, val folder: String, val files: List<PlannedFile>, val message: String)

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

fun sha256(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { s ->
        val buf = ByteArray(65536)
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
    private val journal: PublishJournal? = null,
) {
    private fun existing(repo: Repo, path: String, base: String): Existing? {
        val raw = gh.find("/repos/${repo.fullName}/contents/${GitHub.path(path)}?ref=${GitHub.seg(base)}") ?: return null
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

    /** Candidate names and bytes are checked on-device before any filename is sent. */
    fun prepare(repo: Repo, folder: String, files: List<Picked>): PublishPlan {
        if (files.isEmpty()) throw Stop("Choose a file first.")
        files.firstOrNull { it.size > MAX_COMMIT_FILE }?.let { throw Stop("A file is over 40 MB. Attach it to a release instead.") }
        val dir = Paths.folder(folder)
        val paths = files.map { Paths.join(dir, it.name) }
        if (paths.toSet().size != paths.size) throw Stop("Two of the files have the same name.")
        val messages = (0..files.size).map { Paths.commitMessage(paths, it) }.distinct()
        check(listOf("Folder" to dir) + paths.map { "Path" to it } + messages.map { "Commit message" to it }, files)
        val hashes = files.map { blobSha(it.file) }
        gh.verifyRepo(repo)
        val base = headOf(repo)
        val planned = paths.mapIndexed { i, path -> PlannedFile(path, files[i], existing(repo, path, base), hashes[i]) }
        return PublishPlan(repo, base, dir, planned, Paths.commitMessage(paths, planned.count { it.old != null }))
    }

    /** Open a PR against the reviewed base. Never modify the target branch through the refs API. */
    fun upload(plan: PublishPlan, progress: (Step, String) -> Unit): Pair<String, String> {
        val repo = plan.repo
        val r = "/repos/${repo.fullName}"
        if (plan.files.any { blobSha(it.picked.file) != it.blob }) throw Stop("A staged file changed. Choose it again.")
        check(listOf("Folder" to plan.folder, "Commit message" to plan.message) + plan.files.map { "Path" to it.path }, plan.files.map { it.picked })
        fun verifyBase(url: String? = null) {
            gh.verifyRepo(repo)
            if (headOf(repo) != plan.base) throw PreviewChanged(url)
        }
        verifyBase()
        val key = java.security.MessageDigest.getInstance("SHA-256").digest(JSONArray().apply {
            put(session().userId); put(repo.id); put(repo.defaultBranch); put(plan.base)
            plan.files.forEach { put(JSONArray().put(it.path).put(it.blob)) }
        }.toString().toByteArray()).joinToString("") { "%02x".format(it) }
        journal?.get(key)?.let { previous ->
            val url = "https://github.com/${repo.fullName}/" + previous.route
            // No second PR for the same reviewed content while the first request may have landed.
            throw Stop("This exact upload already started. Check the earlier attempt on GitHub before making any changes.", url)
        }
        val branch = "repouploader/${UUID.randomUUID()}"
        progress(Step.PULL_REQUEST, "Uploading")
        val blobs = plan.files.map { f ->
            val sha = gh.blob(repo.fullName, f.picked.file)
            if (sha != f.blob) throw Stop("GitHub did not store the expected file. No pull request was opened.")
            f.path to sha
        }
        val head = commit(repo, plan.base, plan.message, blobs)
        verifyBase()
        val ref = "$r/git/ref/heads/${GitHub.path(branch)}"
        val branchUrl = "https://github.com/${repo.fullName}/tree/${GitHub.path(branch)}"
        journal?.save(key, "tree/${GitHub.path(branch)}")
        try { gh.call("POST", "$r/git/refs", JSONObject().put("ref", "refs/heads/$branch").put("sha", head)) }
        catch (e: Exception) {
            val actual = try { gh.find(ref)?.let { JSONObject(it).getJSONObject("object").getString("sha") } } catch (_: Exception) { null }
            if (actual != head) throw Stop("Could not confirm that GitHub created the upload branch. Check GitHub before trying again.", branchUrl)
        }
        verifyBase(branchUrl)
        fun findPr(): JSONObject? = gh.getArray("$r/pulls?state=all&head=${GitHub.seg(repo.fullName.substringBefore('/') + ":" + branch)}&base=${GitHub.seg(repo.defaultBranch)}")
            .let { if (it.length() == 1) it.getJSONObject(0) else null }
        progress(Step.PULL_REQUEST, "Opening the pull request")
        val pr = try { gh.obj("POST", "$r/pulls", JSONObject().put("title", plan.message).put("head", branch).put("base", repo.defaultBranch)) }
        catch (e: Exception) {
            (try { findPr() } catch (_: Exception) { null })
                ?: throw Stop("The branch exists, but the pull request could not be confirmed. Check GitHub before trying again.", branchUrl)
        }
        val number = pr.getInt("number")
        if (number <= 0) throw Stop("Could not confirm the pull request. Check GitHub.", branchUrl)
        journal?.save(key, "pull/$number")
        val url = "https://github.com/${repo.fullName}/pull/$number"
        fun verifyPr(p: JSONObject) {
            val b = p.getJSONObject("base")
            val h = p.getJSONObject("head")
            if (b.getJSONObject("repo").getLong("id") != repo.id || h.getJSONObject("repo").getLong("id") != repo.id ||
                b.getString("ref") != repo.defaultBranch || h.getString("ref") != branch ||
                b.getString("sha") != plan.base || h.getString("sha") != head) throw PreviewChanged(url)
        }
        verifyPr(pr)
        waitForChecks(repo, head, url, progress)
        verifyBase(url)
        verifyPr(gh.get("$r/pulls/$number"))
        return "Checks passed. Merge it on GitHub to publish." to url
    }

    /** Read all pages, refusing incomplete, capped, unscoped or inconsistent results. */
    private fun checkPages(path: String, key: String): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        val seen = HashSet<Long>()
        var total = -1
        for (page in 1..10) {
            val response = gh.get("$path&per_page=100&page=$page")
            val count = response.getInt("total_count")
            if (page == 1) total = count
            if (count != total || count !in 0..1000) throw CheckEvidence()
            val a = response.getJSONArray(key)
            for (i in 0 until a.length()) {
                val item = a.getJSONObject(i)
                if (!seen.add(item.getLong("id"))) throw CheckEvidence()
                out.add(item)
            }
            if (out.size == total) return out
            if (out.size > total || a.length() < 100) throw CheckEvidence()
        }
        throw CheckEvidence()
    }

    private class CheckEvidence : Exception()

    fun waitForChecks(repo: Repo, sha: String, url: String, progress: (Step, String) -> Unit) {
        val r = "/repos/${repo.fullName}"
        val started = now()
        var settled = 0
        while (now() - started < CHECK_LIMIT) {
            try {
                val checks = checkPages("$r/commits/$sha/check-runs?filter=all", "check_runs")
                val runs = checkPages("$r/actions/runs?head_sha=$sha", "workflow_runs")
                val statuses = checkPages("$r/commits/$sha/status?x=1", "statuses")
                var pending = false
                var positive = 0
                for (c in checks + runs) {
                    if (c.getString("head_sha") != sha) throw CheckEvidence()
                    if (c.getString("status") != "completed") pending = true
                    else when (c.getString("conclusion")) {
                        "success" -> positive++
                        "neutral", "skipped" -> Unit
                        else -> throw Stop("A check did not pass. The pull request is still open.", url)
                    }
                }
                for (c in statuses) when (c.getString("state")) {
                    "success" -> positive++
                    "pending" -> pending = true
                    "error", "failure" -> throw Stop("A commit status did not pass. The pull request is still open.", url)
                    else -> throw CheckEvidence()
                }
                val elapsed = now() - started
                if (!pending && positive > 0) {
                    if (++settled >= 2 && elapsed >= MIN_WAIT) return
                } else settled = 0
                if (positive == 0 && !pending && elapsed >= NO_CHECKS_AFTER) throw Stop("No passing checks were found. The pull request is still open.", url)
                progress(Step.CHECKS, if (positive == 0) "Waiting for checks to start" else "Waiting for checks")
            } catch (e: Stop) { throw e }
            catch (e: Exception) { throw Stop("Could not verify all the checks. The pull request is still open.", url) }
            pause(POLL)
        }
        throw Stop("The checks are still running. The pull request is still open.", url)
    }

    /** Publishes a release with its files. It stays a draft until every file is verified. */
    fun release(repo: Repo, tag: String, title: String, notes: String, files: List<Picked>, progress: (String) -> Unit): String {
        val t = tag.trim()
        if (t.isEmpty() || t.any { it <= ' ' || it in "~^:?*[\\" } || t.startsWith("-") || t.startsWith("/") || t.endsWith("/") || t.endsWith(".") || ".." in t)
            throw Stop("Enter a tag such as v1.0, without spaces.")
        val name = title.trim().ifEmpty { t }
        check(listOf("Tag" to t, "Release title" to name, "Release notes" to notes), files)
        rejectDuplicateNames(files)
        gh.verifyRepo(repo)
        val r = "/repos/${repo.fullName}"
        val listUrl = "https://github.com/${repo.fullName}/releases"
        if (gh.find("$r/releases/tags/${GitHub.path(t)}") != null) throw ReleaseExists(t)
        for (page in 1..20) {
            val a = gh.getArray("$r/releases?per_page=100&page=$page")
            if ((0 until a.length()).any { a.getJSONObject(it).getString("tag_name") == t })
                throw Stop("A release draft for that tag already exists. Check it on GitHub before continuing.", listUrl)
            if (a.length() < 100) break
            if (page == 20) throw Stop("Could not confirm that the release tag is free.", listUrl)
        }
        val base = headOf(repo)
        progress("Creating the release")
        val id = try { gh.obj("POST", "$r/releases", JSONObject().put("tag_name", t).put("name", name)
            .put("body", notes).put("draft", true).put("target_commitish", base)).getLong("id") }
        catch (e: Exception) { throw Stop("Could not confirm whether GitHub created the draft. Check Releases before trying again.", listUrl) }
        val url = listUrl
        addAssets(repo, id, files, url, progress)
        progress("Publishing")
        gh.verifyRepo(repo)
        try { gh.obj("PATCH", "$r/releases/$id", JSONObject().put("draft", false)) }
        catch (_: Exception) { /* Reconcile below; never delete a possibly published release. */ }
        val rel = try { gh.get("$r/releases/$id") } catch (_: Exception) { null }
        if (rel?.optString("tag_name") == t && rel.has("draft") && !rel.getBoolean("draft"))
            return "https://github.com/${repo.fullName}/releases/tag/${GitHub.path(t)}"
        throw Stop("The files were uploaded, but publishing could not be confirmed. Check the release on GitHub before trying again.", listUrl)
    }

    fun attach(repo: Repo, tag: String, files: List<Picked>, progress: (String) -> Unit): String {
        if (files.isEmpty()) throw Stop("Choose a file first.")
        val t = tag.trim()
        check(listOf("Tag" to t), files)
        rejectDuplicateNames(files)
        gh.verifyRepo(repo)
        val rel = gh.get("/repos/${repo.fullName}/releases/tags/${GitHub.path(t)}")
        if (rel.getString("tag_name") != t || rel.getBoolean("draft")) throw Stop("This release is no longer published under that tag.")
        val url = "https://github.com/${repo.fullName}/releases/tag/${GitHub.path(t)}"
        addAssets(repo, rel.getLong("id"), files, url, progress)
        return url
    }

    private fun rejectDuplicateNames(files: List<Picked>) {
        if (files.map { it.name }.toSet().size != files.size) throw Stop("Two of the files have the same name.")
    }

    private fun addAssets(repo: Repo, id: Long, files: List<Picked>, url: String, progress: (String) -> Unit) {
        val path = "/repos/${repo.fullName}/releases/$id/assets"
        fun list(): Map<String, JSONObject> {
            val found = mutableMapOf<String, JSONObject>()
            for (page in 1..20) {
                val a = gh.getArray("$path?per_page=100&page=$page")
                for (i in 0 until a.length()) { val o = a.getJSONObject(i); found[o.getString("name")] = o }
                if (a.length() < 100) return found
            }
            throw Stop("Could not confirm all attached files.", url)
        }
        fun matches(asset: JSONObject, file: Picked, digest: String) = asset.optString("state") == "uploaded" &&
            asset.optLong("size", -1) == file.size && asset.optString("digest") == digest
        val digests = files.associateWith { "sha256:" + sha256(it.file) }
        var confirmed = 0
        try {
            val existing = list()
            for (f in files) {
                val previous = existing[f.name] ?: continue
                if (!matches(previous, f, digests.getValue(f))) throw Stop("An asset with the same name already exists and could not be matched. No files were replaced.", url)
            }
            for (file in files) {
                if (existing[file.name] != null) { confirmed++; continue }
                gh.verifyRepo(repo)
                progress("Uploading ${file.name}")
                try { gh.uploadAsset(repo.fullName, id, file.name, file.file) } catch (_: Exception) { /* Reconcile, never blindly retry. */ }
                val actual = list()[file.name]
                if (actual == null || !matches(actual, file, digests.getValue(file))) break
                confirmed++
            }
        } catch (e: Stop) { if (confirmed == 0) throw e }
        catch (_: Exception) { /* Report confirmed subset and preserve whatever is on GitHub. */ }
        if (confirmed != files.size) throw Stop("GitHub confirmed $confirmed of ${files.size} files. Check the release before trying again. Nothing was removed.", url)
    }

    companion object {
        const val POLL = 5_000L
        const val MIN_WAIT = 20_000L
        const val NO_CHECKS_AFTER = 60_000L
        const val CHECK_LIMIT = 30 * 60_000L
    }
}

class ReleaseExists(val tag: String) : Exception("A release for $tag already exists.")
