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
data class PublishPlan(val repo: Repo, val base: String, val folder: String, val files: List<PlannedFile>, val message: String, val branch: String = "") {
    val workflow: Boolean get() = files.any { it.path.startsWith(WorkflowFile.FOLDER + "/", true) }
}

/** A pull request whose checks passed, ready for the user to merge. */
data class Uploaded(val message: String, val url: String, val repo: Repo, val number: Int, val head: String)

/** Everything a draft release will contain, fixed before the user agrees to it. */
data class ReleasePlan(val repo: Repo, val base: String, val tag: String, val name: String, val notes: String, val files: List<Picked>, val hashes: List<String>)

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
        if (at.size > 1) throw Stop("$name is in ${at.size} folders here. Pick the folder under Change folder or branch.")
        return at.singleOrNull()?.substringBeforeLast('/') ?: usual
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
        val rootTree = treeOf(repo, base)
        val planned = paths.mapIndexed { i, path -> PlannedFile(path, files[i], existing(repo, rootTree, path), hashes[i]) }
        return PublishPlan(repo, base, dir, planned, Paths.commitMessage(paths, planned.count { it.old != null }))
    }

    /** Open a PR against the reviewed base. Never modify the target branch through the refs API. */
    fun upload(plan: PublishPlan, progress: (Step, String) -> Unit): Uploaded {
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
            throw Stop("A branch named $wanted already exists. Pick another name.", "https://github.com/${repo.fullName}/tree/${GitHub.path(wanted)}")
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
        } catch (e: Stop) { throw e }
        catch (e: Exception) { throw Stop("Could not recheck the pull request. Open it on GitHub.", url) }
        return Uploaded("Checks passed. ${changed(repo, plan.base, head)}", url, repo, number, head)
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
                    throw Stop("The workflow did not pass. No pull request was opened.", actions)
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

    /** Merges the pull request, only if it still points at the commit whose checks passed. */
    fun merge(u: Uploaded): String {
        val repo = u.repo
        val path = "/repos/${repo.fullName}/pulls/${u.number}"
        gh.verifyRepo(repo)
        val pr = gh.get(path)
        val base = pr.getJSONObject("base")
        if (pr.optString("state") != "open" || pr.getJSONObject("head").getString("sha") != u.head ||
            base.getString("ref") != repo.defaultBranch || base.getJSONObject("repo").getLong("id") != repo.id)
            throw Stop("The pull request changed since its checks passed. Look at it on GitHub.", u.url)
        val done = try { gh.obj("PUT", "$path/merge", JSONObject().put("sha", u.head)) }
            catch (e: Stop) { throw e }
            catch (e: Exception) {
                val merged = try { gh.get(path).optBoolean("merged") } catch (_: Exception) { false }
                if (!merged) throw Stop("GitHub did not merge it. Open the pull request to see why.", u.url)
                return "Merged into ${repo.defaultBranch}."
            }
        if (!done.optBoolean("merged")) throw Stop("GitHub did not merge it. Open the pull request to see why.", u.url)
        return "Merged into ${repo.defaultBranch}."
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
            catch (e: Exception) { throw Stop("Could not read which checks this branch requires. The pull request is still open.", url) }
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
                val passed = checks.filter { it.optString("conclusion") == "success" }.map { it.optString("name") }.toSet() +
                    statuses.filter { it.optString("state") == "success" }.map { it.optString("context") }
                // A required check that has not reported yet is still pending, however many others passed.
                if (!passed.containsAll(required)) pending = true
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

    private fun tagCommit(repo: Repo, tag: String): String? =
        gh.find("/repos/${repo.fullName}/git/ref/tags/${GitHub.path(tag)}")?.let { JSONObject(it).getJSONObject("object").getString("sha") }

    private fun releasesUrl(repo: Repo) = "https://github.com/${repo.fullName}/releases"

    /** Refuses a tag that already has a release, a draft or a git tag. */
    private fun requireFreeTag(repo: Repo, t: String) {
        val r = "/repos/${repo.fullName}"
        val listUrl = releasesUrl(repo)
        if (gh.find("$r/releases/tags/${GitHub.path(t)}") != null) throw ReleaseExists(t)
        for (page in 1..20) {
            val a = gh.getArray("$r/releases?per_page=100&page=$page")
            if ((0 until a.length()).any { a.getJSONObject(it).getString("tag_name") == t })
                throw Stop("A release draft for that tag already exists. Check it on GitHub before continuing.", listUrl)
            if (a.length() < 100) break
            if (page == 20) throw Stop("Could not confirm that the release tag is free.", listUrl)
        }
        if (tagCommit(repo, t) != null) throw Stop("The tag $t already exists. Use a new tag, or make this release on GitHub.", listUrl)
    }

    /** Checks a release and fixes the commit it will point at. Sends nothing that writes. */
    fun prepareRelease(repo: Repo, tag: String, title: String, notes: String, files: List<Picked>): ReleasePlan {
        val t = tag.trim()
        if (t.isEmpty() || t.any { it <= ' ' || it in "~^:?*[\\" } || t.startsWith("-") || t.startsWith("/") || t.endsWith("/") || t.endsWith(".") || ".." in t)
            throw Stop("Enter a tag such as v1.0, without spaces.")
        val name = title.trim().ifEmpty { t }
        check(listOf("Tag" to t, "Release title" to name, "Release notes" to notes), files)
        rejectDuplicateNames(files)
        if (files.any { f -> f.name.any { it.isWhitespace() } }) throw Stop("Release file names can't have spaces, because GitHub renames them. Rename the file and choose it again.")
        val hashes = files.map { sha256(it.file) }
        gh.verifyRepo(repo)
        requireFreeTag(repo, t)
        return ReleasePlan(repo, headOf(repo), t, name, notes, files, hashes)
    }

    /** Creates the reviewed draft release with its files and returns its page. The user publishes it on GitHub. */
    fun release(plan: ReleasePlan, progress: (String) -> Unit): String {
        val repo = plan.repo
        val r = "/repos/${repo.fullName}"
        val listUrl = releasesUrl(repo)
        if (plan.files.map { sha256(it.file) } != plan.hashes) throw Stop("A staged file changed. Choose it again.")
        check(listOf("Tag" to plan.tag, "Release title" to plan.name, "Release notes" to plan.notes), plan.files)
        gh.verifyRepo(repo)
        requireFreeTag(repo, plan.tag)
        if (headOf(repo) != plan.base) throw Stop("${repo.defaultBranch} changed after your review. Review the release again.")
        progress("Creating the release")
        val draft = try { gh.obj("POST", "$r/releases", JSONObject().put("tag_name", plan.tag).put("name", plan.name)
            .put("body", plan.notes).put("draft", true).put("target_commitish", plan.base)).also { it.getLong("id") } }
        catch (e: Stop) { throw e }
        catch (e: Exception) { throw Stop("Could not confirm whether GitHub created the draft. Check Releases before trying again.", listUrl) }
        val id = draft.getLong("id")
        // The draft's own page, only if GitHub gave one inside this repository.
        val url = draft.optString("html_url").takeIf { it.startsWith("https://github.com/${repo.fullName}/releases/") } ?: listUrl
        // From here the draft exists, so every failure keeps its link and says it may be partly filled.
        try {
            addAssets(repo, id, plan.files, url, progress)
            return verifyDraft(plan, id, url)
        } catch (e: Stop) {
            if (e.url != null) throw e
            throw Stop("${e.message} $PARTLY", url)
        } catch (e: Exception) {
            throw Stop("Something failed while filling the release. $PARTLY", url)
        }
    }

    /**
     * Stops filling a release that is no longer a draft. GitHub can't lock a draft, so a publish that lands
     * during an upload can't be prevented. The user is told that before agreeing.
     */
    private fun requireStillDraft(repo: Repo, id: Long, url: String) {
        val draft = try { gh.get("/repos/${repo.fullName}/releases/$id").getBoolean("draft") }
        catch (e: Stop) { throw Stop("${e.message} $PARTLY", url) }
        catch (e: Exception) { throw Stop("Could not confirm the release is still a draft, so nothing more was sent. $PARTLY", url) }
        if (!draft) throw Stop(PUBLISHED_EARLY, url)
    }

    /** Reads the draft back from GitHub and returns its page. Anything missing, changed or unclear means it is not ready. */
    private fun verifyDraft(plan: ReleasePlan, id: Long, url: String): String {
        val stopped = "GitHub's draft doesn't match what you reviewed, so don't publish it yet. Check it on GitHub."
        val r = "/repos/${plan.repo.fullName}"
        val listed = try {
            val assets = gh.getArray("$r/releases/$id/assets?per_page=100")
            (0 until assets.length()).map { assets.getJSONObject(it) }.map {
                listOf(it.getString("name"), it.optString("state"), it.optLong("size", -1).toString(), it.optString("digest"))
            }.sortedBy { it[0] }
        } catch (e: Stop) { throw e }
        catch (e: Exception) { null }
        // Read after the files, so a publish that happened meanwhile is seen even if the file list could not be read.
        val d = try { gh.get("$r/releases/$id") }
            catch (e: Stop) { throw e }
            catch (e: Exception) { throw Stop(stopped, url) }
        val page = d.optString("html_url").takeIf { it.startsWith("https://github.com/${plan.repo.fullName}/releases/") } ?: url
        if (!d.optBoolean("draft", true)) throw Stop(PUBLISHED_EARLY, page)
        val wanted = plan.files.mapIndexed { i, f -> listOf(f.name, "uploaded", f.size.toString(), "sha256:" + plan.hashes[i]) }.sortedBy { it[0] }
        fun text(s: String) = s.replace("\r\n", "\n").trimEnd()
        val same = try {
            d.getBoolean("draft") && d.getString("tag_name") == plan.tag && d.getString("target_commitish") == plan.base &&
                d.getString("name") == plan.name && text(if (d.isNull("body")) "" else d.getString("body")) == text(plan.notes) &&
                listed == wanted && tagCommit(plan.repo, plan.tag).let { it == null || it == plan.base }
        } catch (e: Stop) { throw e }
        catch (e: Exception) { false }
        if (!same) throw Stop(stopped, page)
        return page
    }

    private fun rejectDuplicateNames(files: List<Picked>) {
        if (files.map { it.name }.toSet().size != files.size) throw Stop("Two of the files have the same name.")
    }

    /** Fills a draft. Each file is sent once; [verifyDraft] decides what really arrived. */
    private fun addAssets(repo: Repo, id: Long, files: List<Picked>, url: String, progress: (String) -> Unit) {
        for (file in files) {
            gh.verifyRepo(repo)
            requireStillDraft(repo, id, url)
            progress("Uploading ${file.name}")
            // Stop at the first failure. Nothing is retried, since the file may have arrived even so.
            try { gh.uploadAsset(repo.fullName, id, file.name, file.file) }
            catch (e: Exception) {
                val why = if (e is Stop || e is ApiError) " ${e.message}" else " The connection failed."
                throw Stop("Uploading ${file.name} did not finish.$why $PARTLY", url)
            }
        }
    }

    companion object {
        const val NO_WORKFLOW_PERMISSION = "GitHub refused the workflow file. Approve the Workflows permission for RepoUploader on GitHub, or use a token that has it."
        const val PARTLY = "The release may be only partly filled. Check it on GitHub before publishing."
        const val PUBLISHED_EARLY = "This release was published while it was being filled. Check it on GitHub now."
        const val POLL = 5_000L
        const val MIN_WAIT = 20_000L
        const val NO_CHECKS_AFTER = 60_000L
        const val CHECK_LIMIT = 30 * 60_000L
    }
}

class ReleaseExists(val tag: String) : Exception("A release for $tag already exists.")
