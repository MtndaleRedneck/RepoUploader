package app.repouploader

import java.io.IOException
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
/** [lost] means the connection dropped, so how things ended on GitHub is not known. */
open class Stop(message: String, val url: String? = null, val lost: Boolean = false) : Exception(message)

class BranchTaken(name: String, url: String) : Stop("A branch named $name already exists. Pick another name.", url)
class PreviewChanged(url: String? = null) : Stop("The repository changed after the preview. Check a fresh preview before publishing again.", url)

data class PlannedFile(val path: String, val picked: Picked, val old: Existing?, val blob: String, val prior: Prior? = null)
/** An earlier numbered version of a new file, such as publish-dev3.yml for publish-dev4.yml. Only used to show what changed. */
data class Prior(val name: String, val text: String)
data class PublishPlan(val repo: Repo, val base: String, val folder: String, val files: List<PlannedFile>, val message: String, val branch: String = "") {
    val workflow: Boolean get() = files.any { it.path.startsWith(WorkflowFile.FOLDER + "/", true) }
}

/** A pull request whose checks passed, ready for the user to merge. */
data class Uploaded(val message: String, val url: String, val repo: Repo, val number: Int, val head: String, val branch: String = "")

/** A check or workflow ran and did not pass. */
class ChecksFailed(message: String, url: String) : Stop(message, url)

/** What the push to the default branch started, kept apart from whether the merge itself worked. */
enum class RunState { PASSED, FAILED, CANCELLED, RUNNING, NONE, UNREAD }
data class Run(val name: String, val state: RunState, val url: String)
data class After(val state: RunState, val runs: List<Run> = emptyList(), val release: String? = null)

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

    /** Blank means "make one up". Anything git or GitHub would refuse or rewrite is stopped here. */
    fun branch(s: String, defaultBranch: String): String {
        val b = s.trim()
        if (b.isEmpty()) return ""
        val bad = b.length > 200 || b.any { it <= ' ' || it in "~^:?*[\\" } || b.startsWith("-") || b.startsWith("refs/") ||
            ".." in b || "@{" in b || b == "@" || b.split('/').any { it.isEmpty() || it.startsWith(".") || it.endsWith(".") || it.endsWith(".lock") }
        if (bad) throw Stop("That branch name is not allowed. Use letters, numbers and dashes.")
        if (b == defaultBranch) throw Stop("Pick a new branch name. $b is the main branch.")
        return b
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
    private fun treeOf(repo: Repo, commit: String) =
        gh.get("/repos/${repo.fullName}/git/commits/$commit").getJSONObject("tree").getString("sha")

    /** The exact tree entry at [path], or null. Links, submodules and folders in the way are refused, never followed. */
    private fun entry(repo: Repo, rootTree: String, path: String): JSONObject? {
        var tree = rootTree
        val parts = path.split('/')
        for ((i, part) in parts.withIndex()) {
            val o = gh.get("/repos/${repo.fullName}/git/trees/$tree")
            val list = o.getJSONArray("tree")
            val found = (0 until list.length()).map { list.getJSONObject(it) }.firstOrNull { it.getString("path") == part }
            if (found == null) {
                if (o.optBoolean("truncated")) throw Stop("A folder is too large to check safely. Make this change on GitHub.")
                return null
            }
            val wanted = if (i == parts.lastIndex) found.getString("type") == "blob" && found.getString("mode") in setOf("100644", "100755")
                else found.getString("type") == "tree"
            if (!wanted) throw Stop("$path goes through a link, submodule or folder in this repository. Make this change on GitHub.")
            if (i == parts.lastIndex) return found
            tree = found.getString("sha")
        }
        return null
    }

    private fun existing(repo: Repo, rootTree: String, path: String): Existing? {
        val e = entry(repo, rootTree, path) ?: return null
        val sha = e.getString("sha")
        val size = e.getLong("size")
        var text: String? = null
        if (size <= MAX_TEXT_PREVIEW) {
            val o = gh.get("/repos/${repo.fullName}/git/blobs/$sha")
            val bytes = Base64.getMimeDecoder().decode(o.getString("content"))
            if (!Blocked.isBinary(bytes)) text = String(bytes)
        }
        return Existing(sha, size, text)
    }

    /** The highest earlier version in the same folder, or null. Failing to find one never stops an upload. */
    private fun previous(repo: Repo, rootTree: String, path: String): Prior? = try {
        val name = path.substringAfterLast('/')
        var tree: String? = rootTree
        for (part in path.substringBeforeLast('/', "").split('/').filter { it.isNotEmpty() }) {
            val list = gh.get("/repos/${repo.fullName}/git/trees/$tree").getJSONArray("tree")
            tree = (0 until list.length()).map { list.getJSONObject(it) }
                .firstOrNull { it.getString("path") == part && it.getString("type") == "tree" }?.getString("sha")
            if (tree == null) break
        }
        if (tree == null || Versions.of(name) == null) null else {
            val list = gh.get("/repos/${repo.fullName}/git/trees/$tree").getJSONArray("tree")
            val files = (0 until list.length()).map { list.getJSONObject(it) }
                .filter { it.getString("type") == "blob" && it.getString("mode") in setOf("100644", "100755") }
            val best = Versions.previous(name, files.map { it.getString("path") })
            files.firstOrNull { it.getString("path") == best && it.getLong("size") <= MAX_TEXT_PREVIEW }?.let {
                val o = gh.get("/repos/${repo.fullName}/git/blobs/${it.getString("sha")}")
                val bytes = Base64.getMimeDecoder().decode(o.getString("content"))
                if (Blocked.isBinary(bytes)) null else Prior(it.getString("path"), String(bytes))
            }
        }
    } catch (e: Exception) { null }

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

    private fun commit(repo: Repo, base: String, message: String, blobs: List<Pair<String, String>>): String {
        val r = "/repos/${repo.fullName}/git"
        val baseTree = treeOf(repo, base)
        val entries = JSONArray()
        blobs.forEach { (path, sha) ->
            entries.put(JSONObject().put("path", path).put("mode", entry(repo, baseTree, path)?.getString("mode") ?: "100644").put("type", "blob").put("sha", sha))
        }
        val tree = gh.obj("POST", "$r/trees", JSONObject().put("base_tree", baseTree).put("tree", entries)).getString("sha")
        if (tree == baseTree) throw Stop("Nothing to publish. The repository already has exactly this.")
        val w = who()
        return gh.obj(
            "POST", "$r/commits",
            JSONObject().put("message", message).put("tree", tree).put("parents", JSONArray().put(base)).put("author", w).put("committer", w),
        ).getString("sha")
    }

    /** Where a file of this name already lives, so it is replaced there. Falls back to [usual]. */
    fun findFolder(repo: Repo, files: List<Picked>, usual: String): String {
        val name = files.singleOrNull()?.name ?: return usual
        check(listOf("Path" to name), files)
        gh.verifyRepo(repo)
        val tree = gh.get("/repos/${repo.fullName}/git/trees/${treeOf(repo, headOf(repo))}?recursive=1").getJSONArray("tree")
        val at = (0 until tree.length()).map { tree.getJSONObject(it) }.filter { it.optString("type") == "blob" }
            .map { it.getString("path") }.filter { it.substringAfterLast('/') == name && !it.startsWith(".github/") }
        if (Paths.join(usual, name) in at) return usual
        if (name in at) return ""
        if (at.size > 1) throw Stop("$name is in ${at.size} folders here. Choose the folder.")
        return at.singleOrNull()?.substringBeforeLast('/') ?: usual
    }

    /** Candidate names and bytes are checked on-device before any filename is sent. */
    fun prepare(repo: Repo, folder: String, files: List<Picked>): PublishPlan {
        if (files.isEmpty()) throw Stop("Choose a file first.")
        files.firstOrNull { it.size > MAX_COMMIT_FILE }?.let { throw Stop("A file is over 40 MB, which is too big to upload.") }
        val dir = Paths.folder(folder)
        val paths = files.map { Paths.join(dir, it.name) }
        if (paths.toSet().size != paths.size) throw Stop("Two of the files have the same name.")
        val messages = (0..files.size).map { Paths.commitMessage(paths, it) }.distinct()
        check(listOf("Folder" to dir) + paths.map { "Path" to it } + messages.map { "Commit message" to it }, files)
        val hashes = files.map { blobSha(it.file) }
        gh.verifyRepo(repo)
        val base = headOf(repo)
        val rootTree = treeOf(repo, base)
        val planned = paths.mapIndexed { i, path -> val old = existing(repo, rootTree, path)
            PlannedFile(path, files[i], old, hashes[i], if (old == null) previous(repo, rootTree, path) else null) }
        return PublishPlan(repo, base, dir, planned, Paths.commitMessage(paths, planned.count { it.old != null }))
    }

    /** Open a PR against the reviewed base. Never modify the target branch through the refs API. */
    /** [wrote] is told each time something now exists on GitHub, with its link. */
    fun upload(plan: PublishPlan, wrote: (String) -> Unit = {}, progress: (Step, String) -> Unit): Uploaded {
        val repo = plan.repo
        val r = "/repos/${repo.fullName}"
        if (plan.files.any { blobSha(it.picked.file) != it.blob }) throw Stop("A staged file changed. Choose it again.")
        val paths = plan.files.map { it.path }
        val messages = (0..paths.size).map { Paths.commitMessage(paths, it) }.distinct()
        check(listOf("Folder" to plan.folder, "Branch name" to plan.branch) + paths.map { "Path" to it } + messages.map { "Commit message" to it }, plan.files.map { it.picked })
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
        val wanted = Paths.branch(plan.branch, repo.defaultBranch)
        val branch = wanted.ifEmpty { "repouploader/${UUID.randomUUID()}" }
        if (wanted.isNotEmpty() && gh.find("$r/git/ref/heads/${GitHub.path(wanted)}") != null)
            throw BranchTaken(wanted, "https://github.com/${repo.fullName}/tree/${GitHub.path(wanted)}")
        // Read before anything is written: each of these has to show its own passing run.
        val expected = plan.files.filter { WorkflowFile.isWorkflowPath(it.path) && WorkflowFile.runsOnPush(it.picked.file.readText(), branch, paths) }
            .map { it.path }.toSet()
        progress(Step.PULL_REQUEST, "Uploading")
        val blobs = plan.files.map { f ->
            val sha = gh.blob(repo.fullName, f.picked.file)
            if (sha != f.blob) throw Stop("GitHub did not store the expected file. No pull request was opened.")
            f.path to sha
        }
        val pushed = try { commit(repo, plan.base, plan.message, blobs) }
        catch (e: ApiError) { throw if (plan.workflow && e.code in listOf(403, 404)) Stop(NO_WORKFLOW_PERMISSION) else e }
        verifyBase()
        val ref = "$r/git/ref/heads/${GitHub.path(branch)}"
        val branchUrl = "https://github.com/${repo.fullName}/tree/${GitHub.path(branch)}"
        journal?.save(key, "tree/${GitHub.path(branch)}")
        try { gh.call("POST", "$r/git/refs", JSONObject().put("ref", "refs/heads/$branch").put("sha", pushed)) }
        catch (e: Exception) {
            var read = false // a failed read is not proof the branch is absent
            val actual = try { gh.find(ref)?.let { JSONObject(it).getJSONObject("object").getString("sha") }.also { read = true } } catch (_: Exception) { null }
            // GitHub refused outright and the branch is not there: nothing happened, so a retry is allowed.
            if (read && actual == null && e is ApiError && e.code in 400..499) {
                journal?.remove(key)
                throw if (plan.workflow && e.code in listOf(403, 404)) Stop(NO_WORKFLOW_PERMISSION) else e
            }
            if (actual != pushed) throw Stop("Could not confirm that GitHub created the upload branch. Check GitHub before trying again.", branchUrl)
        }
        wrote(branchUrl)
        verifyBase(branchUrl)
        // A workflow file may run as soon as it lands and add its own commit. Wait for it before the pull request.
        val head = if (plan.workflow) afterWorkflow(plan, branch, pushed, expected, progress) else pushed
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
        wrote(url)
        fun verifyPr(p: JSONObject) {
            val b = p.getJSONObject("base")
            val h = p.getJSONObject("head")
            if (b.getJSONObject("repo").getLong("id") != repo.id || h.getJSONObject("repo").getLong("id") != repo.id ||
                b.getString("ref") != repo.defaultBranch || h.getString("ref") != branch ||
                b.getString("sha") != plan.base || h.getString("sha") != head) throw PreviewChanged(url)
        }
        verifyPr(pr)
        waitForChecks(repo, head, url, progress)
        try {
            verifyBase(url)
            verifyPr(gh.get("$r/pulls/$number"))
        } catch (e: Stop) { throw if (e.url != null) e else Stop(e.message!!, url, e.lost) }
        catch (e: Exception) { throw Stop("Could not recheck the pull request. Open it on GitHub.", url, e is IOException) }
        return Uploaded("Checks passed. ${changed(repo, plan.base, head)}", url, repo, number, head, branch)
    }

    private fun changed(repo: Repo, base: String, head: String): String = try {
        val files = gh.get("/repos/${repo.fullName}/compare/$base...$head").getJSONArray("files")
        val names = (0 until files.length()).map { files.getJSONObject(it).getString("filename") }
        "It changed ${names.size} ${if (names.size == 1) "file" else "files"}: " +
            names.take(8).joinToString(", ") + if (names.size > 8) " and more." else "."
    } catch (e: Exception) { "Could not list the changed files, so look at the pull request before merging." }

    /** Waits for the runs the pushed commit started, then returns where the branch now points. */
    private fun afterWorkflow(plan: PublishPlan, branch: String, pushed: String, expected: Set<String>, progress: (Step, String) -> Unit): String {
        val repo = plan.repo
        val r = "/repos/${repo.fullName}"
        val actions = "https://github.com/${repo.fullName}/actions"
        val started = now()
        var settled = 0
        while (now() - started < CHECK_LIMIT) {
            val runs = try { checkPages("$r/actions/runs?head_sha=$pushed", "workflow_runs") }
                catch (e: Exception) { throw Stop("Could not follow the workflow run. The branch is uploaded and no pull request was opened.", actions) }
            var pending = false
            for (run in runs) {
                if (run.optString("status") != "completed") pending = true
                else if (run.optString("conclusion") !in setOf("success", "neutral", "skipped"))
                    throw ChecksFailed("The workflow did not pass. No pull request was opened.", actions)
            }
            val elapsed = now() - started
            // Another workflow passing says nothing about an uploaded one, so each is matched by its own file.
            val missing = expected - runs.filter {
                it.optString("event") == "push" && it.optString("head_branch") == branch && it.optString("head_sha") == pushed
            }.map { it.optString("path").substringBefore('@') }.toSet()
            if (runs.isNotEmpty() && !pending && missing.isEmpty()) { if (++settled >= 2 && elapsed >= MIN_WAIT) break } else settled = 0
            if (elapsed >= NO_CHECKS_AFTER) {
                if (missing.isNotEmpty()) throw Stop("The workflow did not start. The branch is uploaded and no pull request was opened.", actions)
                if (runs.isEmpty()) break
            }
            progress(Step.CHECKS, if (runs.isEmpty()) "Waiting for the workflow to start" else "Workflow running")
            pause(POLL)
        }
        if (now() - started >= CHECK_LIMIT) throw Stop("The workflow is still running. No pull request was opened yet.", actions)
        val url = "https://github.com/${repo.fullName}/tree/${GitHub.path(branch)}"
        val head = gh.get("$r/git/ref/heads/${GitHub.path(branch)}").getJSONObject("object").getString("sha")
        // Only commits on top of ours are accepted, never a replaced branch.
        if (head != pushed && gh.get("$r/compare/$pushed...$head").getString("status") != "ahead")
            throw Stop("The branch was changed in an unexpected way. Check it on GitHub.", url)
        return head
    }

    /** The commit the last [merge] put on the default branch, when GitHub said. */
    var mergeSha: String? = null
        private set

    /** Merges the pull request, only if it still points at the commit whose checks passed. */
    fun merge(u: Uploaded): String {
        val repo = u.repo
        val path = "/repos/${repo.fullName}/pulls/${u.number}"
        // Every refusal here keeps the link to the pull request, including an answer that cannot be read.
        try {
            gh.verifyRepo(repo)
            val pr = gh.get(path)
            val base = pr.getJSONObject("base")
            if (pr.optString("state") != "open" || pr.getJSONObject("head").getString("sha") != u.head ||
                base.getString("ref") != repo.defaultBranch || base.getJSONObject("repo").getLong("id") != repo.id)
                throw Stop("The pull request changed since its checks passed. Look at it on GitHub.", u.url)
        } catch (e: Stop) { throw Stop(e.message!!, u.url, e.lost) }
        catch (e: Exception) { throw Stop("Could not recheck the pull request. Open it on GitHub.", u.url, e is IOException) }
        val done = try { gh.obj("PUT", "$path/merge", JSONObject().put("sha", u.head)) }
            catch (e: Stop) { throw Stop(e.message!!, u.url, e.lost) }
            catch (e: Exception) {
                val now = try { gh.get(path) } catch (_: Exception) { null }
                if (now?.optBoolean("merged") != true) {
                    // With no answer to either question, the merge may still have landed.
                    if (now == null || e is IOException) throw Stop("The merge could not be confirmed. Open the pull request to check.", u.url, true)
                    throw Stop("GitHub did not merge it. Open the pull request to see why.", u.url)
                }
                mergeSha = now.optString("merge_commit_sha").ifEmpty { null }
                return "Merged into ${repo.defaultBranch}."
            }
        if (!done.optBoolean("merged")) throw Stop("GitHub did not merge it. Open the pull request to see why.", u.url)
        mergeSha = done.optString("sha").ifEmpty { null }
        return "Merged into ${repo.defaultBranch}."
    }

    /** Is [branch] already on GitHub? The name passes the blocked words before it is sent. */
    fun branchExists(repo: Repo, branch: String): Boolean {
        check(listOf("Branch name" to branch), emptyList())
        return gh.find("/repos/${repo.fullName}/git/ref/heads/${GitHub.path(branch)}") != null
    }

    /**
     * Follows the push runs of the merge commit [sha] on the default branch, for a bounded time. Only reads.
     * [report] gets each change; returns the last word.
     */
    fun follow(repo: Repo, sha: String, alive: () -> Boolean, report: (After) -> Unit): After {
        val r = "/repos/${repo.fullName}"
        val started = now()
        var settled = 0
        var errors = 0
        var last = After(RunState.NONE)
        while (alive()) {
            try {
                val runs = checkPages("$r/actions/runs?head_sha=$sha&event=push", "workflow_runs")
                    .filter { it.optString("head_sha") == sha && it.optString("head_branch") == repo.defaultBranch && it.optString("event") == "push" }
                    .map { run ->
                        val state = if (run.optString("status") != "completed") RunState.RUNNING else when (run.optString("conclusion")) {
                            "success", "neutral", "skipped" -> RunState.PASSED
                            "cancelled" -> RunState.CANCELLED
                            else -> RunState.FAILED
                        }
                        Run(run.optString("name").ifEmpty { "Workflow" }, state, run.optString("html_url").takeIf { it.startsWith("https://github.com/${repo.fullName}/") }
                            ?: "https://github.com/${repo.fullName}/actions")
                    }
                errors = 0
                val state = listOf(RunState.RUNNING, RunState.FAILED, RunState.CANCELLED, RunState.PASSED).firstOrNull { s -> runs.any { it.state == s } } ?: RunState.NONE
                last = After(state, runs)
                if (runs.isNotEmpty() && state != RunState.RUNNING) {
                    if (++settled >= 2 && now() - started >= MIN_WAIT) break
                } else settled = 0
                if (runs.isEmpty() && now() - started >= NO_CHECKS_AFTER) break
                if (runs.isNotEmpty()) report(last.copy(state = RunState.RUNNING))
            } catch (e: Exception) {
                if (++errors >= 3) return After(RunState.UNREAD, last.runs)
            }
            if (now() - started >= FOLLOW_LIMIT) break
            pause(POLL)
        }
        return if (alive() && last.runs.isNotEmpty()) last.copy(release = releaseAt(repo, sha)) else last
    }

    /** A published release whose tag resolves to [sha]. Says nothing about which run made it. */
    private fun releaseAt(repo: Repo, sha: String): String? = try {
        val r = "/repos/${repo.fullName}"
        val list = gh.getArray("$r/releases?per_page=5")
        (0 until list.length()).map { list.getJSONObject(it) }.filter { !it.optBoolean("draft", true) }.firstOrNull { release ->
            var target = gh.get("$r/git/ref/tags/${GitHub.path(release.getString("tag_name"))}").getJSONObject("object")
            if (target.optString("type") == "tag") target = gh.get("$r/git/tags/${target.getString("sha")}").getJSONObject("object")
            target.getString("sha") == sha
        }?.let { it.optString("name").ifEmpty { it.getString("tag_name") } }
    } catch (e: Exception) { null }

    /**
     * Deletes the branch this upload created, after its merge. Refused unless it still points at the merged commit
     * and no open pull request uses it. GitHub offers no way to do the check and the delete as one step.
     */
    fun deleteBranch(u: Uploaded) {
        val repo = u.repo
        val r = "/repos/${repo.fullName}"
        gh.verifyRepo(repo)
        if (u.branch.isEmpty() || u.branch == repo.defaultBranch) throw Stop("That branch is not deleted from here.", u.url)
        val pr = gh.get("$r/pulls/${u.number}")
        if (!pr.optBoolean("merged")) throw Stop("The pull request is not merged, so the branch was kept.", u.url)
        val ref = gh.find("$r/git/ref/heads/${GitHub.path(u.branch)}") ?: return
        if (JSONObject(ref).getJSONObject("object").getString("sha") != u.head) throw Stop("The branch has new commits, so it was kept.", u.url)
        val owner = repo.fullName.substringBefore('/')
        if (gh.getArray("$r/pulls?state=open&head=${GitHub.seg("$owner:${u.branch}")}").length() > 0 ||
            gh.getArray("$r/pulls?state=open&base=${GitHub.seg(u.branch)}").length() > 0)
            throw Stop("An open pull request uses this branch, so it was kept.", u.url)
        gh.call("DELETE", "$r/git/refs/heads/${GitHub.path(u.branch)}")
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

    /** Check names the branch requires, from classic protection and from rulesets. */
    private fun requiredChecks(repo: Repo): Set<String> {
        val r = "/repos/${repo.fullName}"
        val branch = GitHub.path(repo.defaultBranch)
        val out = mutableSetOf<String>()
        val classic = gh.get("$r/branches/$branch").optJSONObject("protection")?.optJSONObject("required_status_checks")?.optJSONArray("contexts")
        if (classic != null) for (i in 0 until classic.length()) out += classic.getString(i)
        // A private repository on the free plan has no rulesets: GitHub refuses the question, so there are none to meet.
        val rules = try { gh.getArray("$r/rules/branches/$branch?per_page=100") }
            catch (e: ApiError) { if (e.planLimit && repo.isPrivate) JSONArray() else throw e }
        for (i in 0 until rules.length()) {
            val rule = rules.getJSONObject(i)
            if (rule.getString("type") != "required_status_checks") continue
            val list = rule.getJSONObject("parameters").getJSONArray("required_status_checks")
            for (j in 0 until list.length()) out += list.getJSONObject(j).getString("context")
        }
        return out
    }

    fun waitForChecks(repo: Repo, sha: String, url: String, progress: (Step, String) -> Unit) {
        val r = "/repos/${repo.fullName}"
        val started = now()
        var settled = 0
        val required = try { requiredChecks(repo) }
            catch (e: Exception) { throw Stop("Could not read which checks this branch requires. The pull request is still open.", url, e is IOException) }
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
                        else -> throw ChecksFailed("A check did not pass. The pull request is still open.", url)
                    }
                }
                val passed = checks.filter { it.optString("conclusion") == "success" }.map { it.optString("name") }.toSet() +
                    statuses.filter { it.optString("state") == "success" }.map { it.optString("context") }
                // A required check that has not reported yet is still pending, however many others passed.
                if (!passed.containsAll(required)) pending = true
                for (c in statuses) when (c.getString("state")) {
                    "success" -> positive++
                    "pending" -> pending = true
                    "error", "failure" -> throw ChecksFailed("A commit status did not pass. The pull request is still open.", url)
                    else -> throw CheckEvidence()
                }
                val elapsed = now() - started
                if (!pending && positive > 0) {
                    if (++settled >= 2 && elapsed >= MIN_WAIT) return
                } else settled = 0
                if (positive == 0 && !pending && elapsed >= NO_CHECKS_AFTER) throw Stop("No passing checks were found. The pull request is still open.", url)
                progress(Step.CHECKS, if (positive == 0) "Waiting for checks to start" else "Waiting for checks")
            } catch (e: Stop) { throw e }
            catch (e: Exception) { throw Stop("Could not verify all the checks. The pull request is still open.", url, e is IOException) }
            pause(POLL)
        }
        throw Stop("The checks are still running. The pull request is still open.", url)
    }

    companion object {
        const val NO_WORKFLOW_PERMISSION = "GitHub refused the workflow file. Approve the Workflows permission for RepoUploader on GitHub, or use a token that has it."
        const val POLL = 5_000L
        const val MIN_WAIT = 20_000L
        const val NO_CHECKS_AFTER = 60_000L
        const val CHECK_LIMIT = 30 * 60_000L
        const val FOLLOW_LIMIT = 10 * 60_000L
    }
}
