package app.repouploader

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

class App : Application() {
    lateinit var model: Model
    override fun onCreate() {
        super.onCreate()
        model = Model(this, Store(this, KeystoreSealer()), OkTransport())
        model.onTask = { before, now -> UploadService.update(this, before, now) }
        model.onFollowed = { UploadService.followed(this, it) }
    }
}

enum class Screen { SETUP, TOKEN, CODE, MAIN, ACCOUNT, SETTINGS, CHANGES }
enum class Pop { NONE, REPO, FOLDER, PASTE }

data class FilePreview(val path: String, val replaces: Boolean, val summary: String, val diff: List<DiffLine>?, val same: Boolean = false, val previous: String? = null)

sealed interface Task {
    object Idle : Task
    data class Running(val step: Step?, val message: String) : Task
    data class Done(val message: String, val url: String, val link: String = "View on GitHub") : Task
    data class Failed(val message: String, val url: String?) : Task
}

/** All app state. One instance per process, so a publish keeps going when the screen is recreated. */
class Model(
    private val context: Context,
    val store: Store,
    private val transport: Transport,
    private val io: kotlin.coroutines.CoroutineContext = Dispatchers.IO,
    main: kotlin.coroutines.CoroutineContext = Dispatchers.Main,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val flow = DeviceFlow(transport)
    private val accountLock = Any()
    private val renewalLock = Any()
    @Volatile private var generation = 0L
    private fun api(epoch: Long) = GitHub(transport) { freshToken(epoch) }
    @Volatile private var rulesRevision = 0L
    /** The token is asked for before every request, so work started under older blocked words cannot send anything more. */
    private fun guarded(epoch: Long): GitHub {
        val revision = rulesRevision
        fun same() { if (revision != rulesRevision) throw Stop("Blocked words changed. Try again.") }
        return GitHub(transport) {
            same()
            // A token refresh can take a while, so the words are checked again just before the request goes.
            freshToken(epoch).also { same() }
        }
    }
    /** Folder paths GitHub itself has listed. Only these are ever sent back in a lookup. */
    private val listed = mutableSetOf<String>()
    private fun publisher(epoch: Long, account: Session, settings: BlockedSettings): Publisher {
        return Publisher(guarded(epoch), { account }, { settings.rules() }, pause, now, PublishJournal(context))
    }

    var session by mutableStateOf(store.session)
        private set
    var blocked by mutableStateOf(store.blocked)
        private set
    val stack = mutableStateListOf(if (session == null) Screen.SETUP else Screen.MAIN)
    val screen: Screen get() = stack.last()
    var pop by mutableStateOf(Pop.NONE)

    var repos by mutableStateOf(store.repos)
        private set
    var repo by mutableStateOf(repos.firstOrNull { it.fullName == store.lastRepo })
        private set
    var pins by mutableStateOf(store.pins)
        private set
    fun togglePin(r: Repo) {
        pins = if (r.fullName in pins) pins - r.fullName else pins + r.fullName
        store.pins = pins
    }
    var recent by mutableStateOf(store.recent)
        private set
    /** Where the last upload landed, shown once it has merged. */
    var receipt by mutableStateOf("")
        private set
    var reposBusy by mutableStateOf(false)
        private set
    var folder by mutableStateOf("")
        private set
    var folders by mutableStateOf<List<String>?>(null)
        private set
    private val picked = mutableStateListOf<Picked>()
    val files: List<Picked> get() = picked
    private var stagingDir: File? = null
    var staging by mutableStateOf(false)
        private set
    var approved by mutableStateOf<PublishPlan?>(null)
        private set
    private var runId = 0L
    /** True when the current files arrived through Share. */
    var shared by mutableStateOf(false)
        private set

    var preview by mutableStateOf<List<FilePreview>?>(null)
        private set
    var previewError by mutableStateOf<String?>(null)
        private set
    var hits by mutableStateOf<List<Hit>>(emptyList())
        private set
    var checked by mutableStateOf(false)
        private set
    private var current by mutableStateOf<Task>(Task.Idle)
    /** Told about every change, so work can be kept running and reported outside the app. */
    var onTask: ((Task, Task) -> Unit)? = null
    var task: Task
        get() = current
        private set(value) { val before = current; current = value; onTask?.invoke(before, value) }
    /** New branch name. Blank means the app makes one. */
    var branch by mutableStateOf("")
        private set
    /** The user wrote [branch], so nothing read from a file replaces it. */
    var branchTyped by mutableStateOf(false)
        private set
    private var suggested by mutableStateOf<String?>(null)
    private var workflowText: String? = null
    /** The branch name is already taken on GitHub. */
    var branchInUse by mutableStateOf(false)
        private set
    fun typeBranch(name: String) {
        if (busy) return
        branch = name
        branchTyped = name.isNotBlank()
        branchInUse = false
    }
    /** Set when this file would not run from the branch chosen, but would from the one named here. */
    val otherBranch: String? get() {
        val to = suggested ?: return null
        val text = workflowText ?: return null
        val file = files.singleOrNull() ?: return null
        val now = branch.trim().ifEmpty { "repouploader/new" }
        return to.takeIf { now != to && !WorkflowFile.runsOnPush(text, now, listOf(Paths.join(folder, file.name))) }
    }
    val branchSource: String get() = when {
        branchTyped -> "Branch name, typed by you"
        branch.isBlank() -> "Branch name blank: RepoUpload will make one"
        else -> "Branch name, from the workflow"
    }
    fun useOtherBranch() {
        val to = suggested ?: return
        if (busy) return
        branch = to; branchTyped = false
        refreshPreview()
    }
    /** What ran on the default branch after the last merge. Null when nothing is being shown. */
    var after by mutableStateOf<After?>(null)
        private set
    var following by mutableStateOf(false)
        private set
    /** Told once when following ends, so a notification can say how it went. */
    var onFollowed: ((After?) -> Unit)? = null
    /** The merged upload whose branch can still be deleted. */
    var leftover by mutableStateOf<Uploaded?>(null)
        private set
    var leftoverNote by mutableStateOf<String?>(null)
        private set
    private var followId = 0
    private var followJob: Job? = null
    private fun stopFollowing() {
        followId++
        followJob?.cancel()
        val was = following
        following = false; after = null; leftover = null; leftoverNote = null
        if (was) onFollowed?.invoke(null)
    }
    var workflowFile by mutableStateOf(false)
        private set
    /** The last upload stopped only because its branch name is in use. */
    var branchTaken by mutableStateOf(false)
        private set
    private var folderPicked = false
    var mergeable by mutableStateOf<Uploaded?>(null)
        private set
    var merged by mutableStateOf(false)
        private set
    var note by mutableStateOf<String?>(null)

    var code by mutableStateOf<DeviceCode?>(null)
        private set
    var signInError by mutableStateOf<String?>(null)
        private set
    var signingIn by mutableStateOf(false)
        private set

    private var signInJob: Job? = null
    private var previewJob: Job? = null
    private var copyJob: Job? = null
    private var reposJob: Job? = null
    private var browseJob: Job? = null

    val busy: Boolean get() = task is Task.Running
    /** When the running upload started, and how long the last one to this repository took (0 if none). */
    var startedAt = 0L
        private set
    var expected = 0L
        private set
    fun elapsed(): Long = now() - startedAt

    init {
        Feel.vibrate = store.vibrate
        File(context.noBackupFilesDir, "staged").deleteRecursively()
        if (store.accent != 0) C.picked = Color(store.accent)
    }

    // --- navigation

    fun open(s: Screen) { note = null; if (screen != s) stack.add(s) }
    fun back() {
        if (screen == Screen.CODE) { signInJob?.cancel(); code = null; signingIn = false }
        note = null
        if (stack.size > 1) stack.removeAt(stack.lastIndex)
    }
    private fun reset(s: Screen) { stack.clear(); stack.add(s); pop = Pop.NONE }

    // --- settings

    fun setAccent(c: Color) { C.picked = c; store.accent = c.toArgb() }
    fun setVibrate(v: Boolean) { Feel.vibrate = v; store.vibrate = v }
    fun saveBlocked(b: BlockedSettings) {
        if (busy) return
        if (b != blocked) { rulesRevision++; browseJob?.cancel(); folders = null }
        blocked = b; store.blocked = b; refreshPreview()
    }

    /** Reads an imported or pasted list. Returns a message for the user. */
    fun importList(text: String, name: String): String {
        if (busy) return "Wait for the current publish to finish."
        if (text.length > 512 * 1024) return "That list is too large."
        val p = Blocked.parse(text)
        if (p.unreadable != 0) return "Some rules could not be read. The list was not imported."
        if (p.rules.none { !it.allow } && p.words.isEmpty()) return "No rules or words were found in that list."
        saveBlocked(blocked.copy(on = true, ruleText = text, fileName = name))
        return "Imported."
    }

    fun importFile(uri: Uri) {
        scope.launch {
            try {
                val (name, text) = withContext(io) {
                    val name = displayName(uri)
                    val bytes = context.contentResolver.openInputStream(uri)!!.use { it.readLimited(512 * 1024) }
                    name to Charsets.UTF_8.newDecoder()
                        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                        .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
                }
                note = importList(text, name)
            } catch (e: Exception) { note = "That file could not be read." }
        }
    }

    // --- sign in

    fun startSignIn() {
        signInJob?.cancel()
        signInError = null
        signingIn = true
        code = null
        open(Screen.CODE)
        signInJob = scope.launch {
            try {
                val c = withContext(io) { flow.start() }
                code = c
                var wait = c.interval
                var left = c.expiresIn
                while (isActive && left > 0) {
                    delay(wait * 1000L)
                    left -= wait
                    val r = try { withContext(io) { flow.poll(c) } } catch (e: IOException) { Poll.Pending }
                    when (r) {
                        is Poll.Ok -> { finishSignIn(r.tokens, viaApp = true); return@launch }
                        Poll.Pending -> {}
                        Poll.SlowDown -> wait += 5
                        is Poll.Failed -> { signInError = r.message; code = null; return@launch }
                    }
                }
                signInError = "The code expired. Get a new one."
                code = null
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { signInError = message(e) } finally { if (isActive) signingIn = false }
        }
    }

    fun useToken(token: String) {
        val t = token.trim()
        if (t.isEmpty()) return
        signInJob?.cancel()
        signInError = null
        signingIn = true
        signInJob = scope.launch {
            try { finishSignIn(Tokens(t, null, 0), viaApp = false) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { signInError = if (e is ApiError && e.code == 401) "GitHub did not accept that token." else message(e) }
            finally { signingIn = false }
        }
    }

    private suspend fun finishSignIn(t: Tokens, viaApp: Boolean) {
        // The code is already used up here, so one dropped connection must not throw the sign-in away.
        var tries = 0
        var u: org.json.JSONObject? = null
        while (u == null) u = try { withContext(io) { GitHub(transport) { t.access }.user() } }
            catch (e: IOException) { if (++tries >= 5) throw e; delay(tries * 1000L); null }
        val s = Session(t.access, t.refresh, t.expiresAt, u.getString("login"), u.getLong("id"), viaApp)
        val previous = session
        if (previous != null && previous.userId != s.userId) {
            clearDraft()
            repos = emptyList(); repo = null; folder = ""; pins = emptySet(); recent = emptyList()
            store.forgetAccount()
        }
        synchronized(accountLock) { generation++; store.session = s }
        session = s
        code = null
        signingIn = false
        reset(Screen.MAIN)
        loadRepos()
    }

    /** Fence both the token handed to the API and the store update after a slow refresh. */
    private fun freshToken(epoch: Long): String = synchronized(renewalLock) {
        val s = synchronized(accountLock) {
            if (epoch != generation) throw Stop("The GitHub account changed.")
            store.session ?: throw Stop("Sign in first.")
        }
        if (s.refresh == null || s.expiresAt == 0L || System.currentTimeMillis() < s.expiresAt - 120_000) return@synchronized s.access
        val t = flow.refresh(s.refresh) ?: throw Stop("Your GitHub sign-in ran out. Sign out in Settings, then sign in again.")
        val next = s.copy(access = t.access, refresh = t.refresh ?: s.refresh, expiresAt = t.expiresAt)
        synchronized(accountLock) {
            if (epoch != generation) throw Stop("The GitHub account changed.")
            store.session = next
        }
        scope.launch { if (epoch == generation) session = next }
        next.access
    }

    private fun clearDraft() {
        previewJob?.cancel(); copyJob?.cancel(); reposJob?.cancel(); browseJob?.cancel()
        listed.clear()
        stagingDir?.deleteRecursively(); stagingDir = null; picked.clear(); shared = false; staging = false
        approved = null; preview = null; previewError = null; hits = emptyList(); checked = false
        folders = null; reposBusy = false; task = Task.Idle; note = null
    }

    fun signOut() {
        if (busy) return
        signInJob?.cancel()
        synchronized(accountLock) { generation++; store.forgetAccount() }
        session = null
        stopFollowing()
        clearDraft()
        repos = emptyList(); repo = null; folder = ""; pins = emptySet(); recent = emptyList()
        reset(Screen.SETUP)
    }

    // --- repositories and folders

    fun loadRepos() {
        val s = session ?: return
        if (reposBusy) return
        val epoch = generation
        reposBusy = true
        reposJob = scope.launch {
            try {
                val list = withContext(io) { api(epoch).repositories(s.viaApp) }
                if (epoch != generation || session?.userId != s.userId) return@launch
                repos = list; store.repos = list
                val keep = repo?.let { old -> list.firstOrNull { it.id == old.id && it.fullName == old.fullName && it.isPrivate == old.isPrivate } }
                if (keep == null && repo != null) store.lastRepo = ""
                // A new push time alone is not a change: the reviewed folder, preview and pull request stay.
                if (keep?.copy(pushedAt = "") != repo?.copy(pushedAt = "")) {
                    repo = keep; folder = ""
                    aimWorkflow()
                    refreshPreview()
                }
                if (list.isEmpty()) note = "No repositories yet. Tap Choose repositories in Settings."
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { if (epoch == generation) note = message(e) } finally { if (epoch == generation) reposBusy = false }
        }
    }

    fun selectRepo(r: Repo) {
        pop = Pop.NONE
        if (busy || r.copy(pushedAt = "") == repo?.copy(pushedAt = "")) return
        repo = r
        store.lastRepo = r.fullName
        folder = ""
        folderPicked = false
        stopFollowing()
        task = Task.Idle
        mergeable = null; merged = false
        aimWorkflow()
        refreshPreview()
    }

    fun setTargetFolder(f: String) {
        if (busy) return
        if (repo == null) return
        try { folder = Paths.folder(f) } catch (e: Stop) { note = e.message; return }
        folderPicked = true
        pop = Pop.NONE
        task = Task.Idle
        refreshPreview()
    }

    fun browse(at: String) {
        val r = repo ?: return
        browseJob?.cancel()
        // A typed or remembered name that GitHub has not listed stays on the phone until the preview checks it.
        if (at.isNotEmpty() && "${r.id}:$at" !in listed) { folders = emptyList(); return }
        folders = null
        val gh = guarded(generation)
        val check = publisher(generation, session ?: return, blocked)
        browseJob?.cancel()
        browseJob = scope.launch {
            folders = try {
                withContext(io) {
                    check.check(listOf("Folder" to at), emptyList())
                    val raw = gh.find("/repos/${r.fullName}/contents/${GitHub.path(at)}?ref=${GitHub.seg(r.defaultBranch)}")
                    if (raw == null || !raw.startsWith("[")) emptyList() else {
                        val a = org.json.JSONArray(raw)
                        val names = (0 until a.length()).map { a.getJSONObject(it) }.filter { it.getString("type") == "dir" }.map { it.getString("name") }
                        names.forEach { listed.add("${r.id}:${Paths.join(at, it)}") }
                        names
                    }
                }
            } catch (e: CancellationException) { throw e
            } catch (e: BlockedFound) { note = "That folder name has a blocked word."; emptyList() }
            catch (e: Exception) { note = message(e); emptyList() }
        }
    }

    // --- files

    private fun displayName(uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst() && !it.isNull(0)) return it.getString(0)
        }
        return uri.lastPathSegment ?: "file"
    }

    /** Copies shared or chosen files into the app, replacing the current choice. */
    fun take(uris: List<Uri>, fromShare: Boolean = false) {
        if (uris.isEmpty()) return
        if (busy) { note = "Wait for the current publish to finish, then share again."; return }
        previewJob?.cancel(); copyJob?.cancel()
        stagingDir?.deleteRecursively(); stagingDir = null
        picked.clear(); shared = false; task = Task.Idle
        mergeable = null; merged = false; branch = ""; branchTyped = false; folderPicked = false
        stopFollowing(); suggested = null; workflowText = null
        folder = ""
        workflowFile = false
        approved = null; preview = null; previewError = null; hits = emptyList(); checked = false
        note = null
        if (uris.size > 20) { staging = false; note = "Choose at most 20 files at once."; return }
        val root = File(context.noBackupFilesDir, "staged")
        val dir = File(root, java.util.UUID.randomUUID().toString())
        staging = true
        val epoch = generation
        copyJob = scope.launch {
            var promoted = false
            try {
                val got = withContext(io) {
                    if (!dir.mkdirs()) throw IOException("Could not stage selection")
                    var total = 0L
                    uris.mapIndexed { i, uri ->
                        if (uri.scheme != "content" || uri.authority == "${context.packageName}.files") throw Stop("That file cannot be opened.")
                        val name = Paths.fileName(displayName(uri))
                        val out = File(dir, "$i")
                        val source = context.contentResolver.openInputStream(uri) ?: throw IOException("No file")
                        var len = 0L
                        source.use { input -> out.outputStream().use { output ->
                            val buf = ByteArray(65536)
                            while (true) {
                                kotlinx.coroutines.currentCoroutineContext().let { if (!it.isActive) throw CancellationException() }
                                val n = input.read(buf)
                                if (n < 0) break
                                len += n; total += n
                                if (len > MAX_COMMIT_FILE || total > 360L * 1024 * 1024) throw Stop("Too big to upload. The limit is 40 MB a file.")
                                output.write(buf, 0, n)
                            }
                        } }
                        if (!out.setReadOnly()) throw IOException("Could not lock snapshot")
                        Picked(name, out)
                    }
                }
                if (epoch != generation) return@launch
                stagingDir = dir; picked.addAll(got)
                shared = fromShare; staging = false; promoted = true
                aimWorkflow()
                refreshPreview()
                if (fromShare && session != null) { pop = Pop.REPO; if (repos.isEmpty()) loadRepos() }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (epoch == generation) { staging = false; note = if (e is Stop) e.message else "That file could not be read." } }
            finally { if (!promoted) dir.deleteRecursively() }
        }
    }

    /** A single workflow file goes to the workflows folder, with the branch it names filled in. Nothing is remembered. */
    private fun aimWorkflow() {
        val f = files.singleOrNull()
        val text = f?.takeIf { it.size <= 1024 * 1024 }?.file?.readText()
        workflowFile = f != null && text != null && WorkflowFile.looksLike(f.name, text)
        workflowText = null; suggested = null
        if (!workflowFile) return
        folder = WorkflowFile.FOLDER
        workflowText = text
        suggested = WorkflowFile.branch(text!!, repo?.defaultBranch ?: "main", listOf(Paths.join(folder, f!!.name)))
        if (!branchTyped) branch = suggested.orEmpty()
    }

    // --- preview

    fun refreshPreview() {
        previewJob?.cancel()
        // A fresh plan is always shown before it can be uploaded. A pull request still waiting to be merged stays.
        if (task is Task.Failed && mergeable == null) task = Task.Idle
        branchTaken = false
        branchInUse = false
        approved = null; preview = null; previewError = null; hits = emptyList(); checked = false
        val r = repo ?: return
        val account = session ?: return
        if (staging || files.isEmpty()) return
        val chosen = files.toList()
        val dir = folder
        val auto = !workflowFile && !folderPicked
        val settings = blocked
        val epoch = generation
        val pub = publisher(epoch, account, settings)
        val wanted = branch.trim()
        previewJob = scope.launch {
            try {
                val (plan, shown) = withContext(io) {
                    val found = if (auto) pub.findFolder(r, chosen, dir) else dir
                    val prepared = pub.prepare(r, found, chosen)
                    prepared to prepared.files.map { f -> describe(f.path, f.old, f.picked, f.prior) }
                }
                if (epoch != generation) return@launch
                folder = plan.folder
                approved = plan
                preview = shown
                checked = settings.on
                // Only a hint: the upload checks again before it writes anything.
                branchInUse = wanted.isNotEmpty() && try { withContext(io) { Paths.branch(wanted, r.defaultBranch); pub.branchExists(r, wanted) } }
                    catch (e: CancellationException) { throw e } catch (e: Exception) { false }
            } catch (e: CancellationException) { throw e }
            catch (e: BlockedFound) { hits = e.hits; checked = true }
            catch (e: Exception) { previewError = message(e) }
        }
    }

    private fun describe(path: String, old: Existing?, f: Picked, prior: Prior?): FilePreview {
        val text = if (f.size <= 1024 * 1024) f.file.readBytes().let { if (Blocked.isBinary(it)) null else String(it) } else null
        if (old != null && old.sha == blobSha(f.file)) return FilePreview(path, true, "Already identical in the repository", null, same = true)
        fun changes(d: List<DiffLine>) = count(d.count { it.tag == '+' }, "line") + " added, " + d.count { it.tag == '-' } + " removed" +
            if (d.any { it.tag == '@' && it.text.endsWith(", changed") }) ", packed data changed" else ""
        if (old == null && prior != null && text != null) {
            val since = Diff.diff(prior.text, text)?.let(Diff::readable)
            if (since != null) return FilePreview(path, false, "Compared with ${prior.name}: " + changes(since), since, previous = prior.name)
        }
        val diff = when {
            text == null -> null
            old == null -> Diff.diff("", text)
            old.text != null -> Diff.diff(old.text, text)
            else -> null
        }?.let(Diff::readable)
        val summary = when {
            diff != null && old != null -> changes(diff)
            diff != null -> "New file, " + count(text!!.let(Diff::lines).size, "line")
            old != null -> "${size(old.size)} now, ${size(f.size)} new"
            else -> "New file, ${size(f.size)}"
        }
        return FilePreview(path, old != null, summary, diff)
    }

    // --- publish

    private fun failed(e: Exception): Task.Failed = when (e) {
        is BlockedFound -> { hits = e.hits; checked = true; Task.Failed("Blocked words found. Nothing was sent.", null) }
        is PreviewChanged -> {
            approved = null; preview = null; previewError = "This preview is out of date."
            Task.Failed(e.message!!, e.url)
        }
        is Stop -> { branchTaken = e is BranchTaken; Task.Failed(e.message!!, e.url) }
        else -> Task.Failed(message(e), null)
    }

    private fun run(block: (progress: (Step?, String) -> Unit) -> Pair<String, String>, link: String = "View on GitHub", after: () -> Unit = {}, failedAfter: () -> Unit = {}) {
        if (busy || staging) return
        val id = ++runId
        val epoch = generation
        note = null
        branchTaken = false
        stopFollowing()
        startedAt = now()
        expected = repo?.let { store.duration(it.fullName) } ?: 0L
        task = Task.Running(null, "Starting")
        scope.launch {
            val result = try {
                val done = withContext(io) { block { s, m -> scope.launch { if (id == runId && task is Task.Running) task = Task.Running(s, m) } } }
                if (epoch == generation) after()
                Task.Done(done.first, done.second, link)
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { if (epoch == generation) failedAfter(); failed(e) }
            if (epoch == generation) task = result
        }
    }

    private fun current(plan: PublishPlan) = plan.repo == repo && plan.folder == folder && plan.files.map { it.picked } == files.toList()

    /** The one tap: branch, pull request, wait for the checks, merge. A merge only follows a passing check. */
    fun publish() {
        val plan = approved ?: return
        val account = session ?: return
        if (busy || staging || !current(plan)) return
        note = null
        val named = try { Paths.branch(branch, plan.repo.defaultBranch) } catch (e: Stop) { note = e.message; return }
        pop = Pop.NONE
        // The account is fixed at the tap: every request checks it is still the same one.
        val epoch = generation
        val pub = publisher(epoch, account, blocked)
        mergeable = null; merged = false
        var waiting: Uploaded? = null
        var done = false
        val began = now()
        var written: String? = null
        var failure: Exception? = null
        val names = names()
        val rulesAtTap = rulesRevision
        var lost = false
        run({ progress ->
            val u = try { pub.upload(plan.copy(branch = named), { written = it }) { s, m -> progress(s, m) } }
                catch (e: Exception) { failure = e; throw e }
            waiting = u
            progress(Step.MERGE, "Merging")
            val message = try { pub.merge(u).also { done = true } + " " + u.message.removePrefix("Checks passed. ") }
                catch (e: Stop) { lost = e.lost; if (e.lost) "Checks passed. ${e.message}" else "Checks passed, but it was not merged. ${e.message}" }
            message to u.url
        }, "View pull request", {
            merged = done; mergeable = if (done) null else waiting
            if (done) {
                val took = now() - began
                store.setDuration(plan.repo.fullName, took)
                landed(plan.repo, waiting!!.url, ", in ${(took + 999) / 1000} sec")
                merged(waiting!!, pub, epoch)
            } else record(names, plan.repo, waiting!!.url, if (lost) End.UNKNOWN else End.OPEN)
        }, {
            // Only uploads that left something on GitHub are listed, and never the words that stopped one.
            val url = written
            if (url != null && rulesAtTap == rulesRevision) record(names, plan.repo, url,
                // A lost connection leaves the result unknown, even when a pull request exists.
                if (failure is ChecksFailed) End.FAILED else if ("/pull/" in url && failure !is IOException && (failure as? Stop)?.lost != true) End.OPEN else End.UNKNOWN)
        })
    }

    fun merge() {
        val u = mergeable ?: return
        val account = session ?: return
        if (u.repo != repo) return
        val pub = publisher(generation, account, blocked)
        val epoch = generation
        var lost = false
        run({ progress ->
            progress(Step.MERGE, "Merging")
            try { pub.merge(u) to u.url } catch (e: Stop) { lost = e.lost; throw e }
        }, "View pull request", { mergeable = null; merged = true; landed(u.repo, u.url, ""); merged(u, pub, epoch) }, {
            if (lost) { recent = recent.map { if (it.url == u.url) it.copy(end = End.UNKNOWN) else it }; store.recent = recent }
        })
    }

    /** After a merge: offer to delete the branch, and watch what the merge started without blocking the next upload. */
    private fun merged(u: Uploaded, pub: Publisher, epoch: Long) {
        leftover = u.takeIf { it.branch.isNotEmpty() }
        val sha = pub.mergeSha
        if (sha == null) { after = After(RunState.UNREAD); return }
        val id = ++followId
        following = true
        after = After(RunState.RUNNING)
        followJob = scope.launch {
            val end = try {
                withContext(io) { pub.follow(u.repo, sha, { id == followId && epoch == generation }) { a -> scope.launch { if (id == followId && following) after = a } } }
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { After(RunState.UNREAD) }
            if (id != followId || epoch != generation) return@launch
            after = end
            following = false
            onFollowed?.invoke(end)
        }
    }

    fun deleteBranch() {
        val u = leftover ?: return
        val account = session ?: return
        if (busy) return
        val pub = publisher(generation, account, blocked)
        val id = followId
        leftover = null
        leftoverNote = "Deleting the branch\u2026"
        scope.launch {
            val said = try { withContext(io) { pub.deleteBranch(u) }; "Branch ${u.branch} is deleted." }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { if (id == followId) leftover = u; message(e) }   // offered again, to retry
            if (id == followId) leftoverNote = said
        }
    }

    private fun names() = files.firstOrNull()?.name.orEmpty() + if (files.size > 1) " and ${files.size - 1} more" else ""

    private fun record(name: String, r: Repo, url: String, end: End) {
        if (name.isEmpty()) return
        recent = (listOf(Recent(name, r.name, url, now(), end)) + recent.filter { it.url != url }).take(3)
        store.recent = recent
    }

    /** Records a merged upload: the line under "Uploaded" and the recent list. */
    private fun landed(r: Repo, url: String, time: String) {
        val first = files.firstOrNull()?.name ?: return
        record(names(), r, url, End.MERGED)
        val where = if (files.size > 1) "${files.size} files" else approved?.files?.singleOrNull()?.path ?: first
        receipt = "$where on ${r.defaultBranch}$time"
    }

    companion object {
        fun message(e: Exception): String = when (e) {
            is Stop, is ApiError -> e.message!!
            is IOException -> "No connection to GitHub. Check the internet and try again."
            else -> "Something went wrong. Try again."
        }
        fun count(n: Int, word: String) = "$n $word${if (n == 1) "" else "s"}"
        fun size(bytes: Long): String = when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> "%.1f KB".format(java.util.Locale.US, bytes / 1024.0)
            else -> "%.1f MB".format(java.util.Locale.US, bytes / (1024.0 * 1024.0))
        }
    }
}

fun java.io.InputStream.readLimited(max: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (true) {
        val n = read(buf)
        if (n < 0) return out.toByteArray()
        if (out.size() + n > max) throw IOException("too large")
        out.write(buf, 0, n)
    }
}
