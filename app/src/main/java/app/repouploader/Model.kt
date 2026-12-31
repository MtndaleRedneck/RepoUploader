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
    }
}

enum class Screen { SETUP, TOKEN, CODE, MAIN, ACCOUNT, SETTINGS, CHANGES }
enum class Pop { NONE, REPO, FOLDER, WORKFLOW, PASTE, CONFIRM_RELEASE }
enum class Mode(val label: String) { UPLOAD("Upload file"), RELEASE("New release"), WORKFLOW("Run workflow") }

data class FilePreview(val path: String, val replaces: Boolean, val summary: String, val diff: List<DiffLine>?)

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
    var reposBusy by mutableStateOf(false)
        private set
    var folder by mutableStateOf(repo?.let { store.folder(it.fullName) }.orEmpty())
        private set
    var folders by mutableStateOf<List<String>?>(null)
        private set
    var mode by mutableStateOf(Mode.UPLOAD)
        private set
    private val picked = mutableStateListOf<Picked>()
    val files: List<Picked> get() = picked
    private var stagingDir: File? = null
    var staging by mutableStateOf(false)
        private set
    var approved by mutableStateOf<PublishPlan?>(null)
        private set
    var releasePlan by mutableStateOf<ReleasePlan?>(null)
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
    var task by mutableStateOf<Task>(Task.Idle)
        private set
    /** New branch name. Blank means the app makes one. */
    var branch by mutableStateOf("")
    var workflowFile by mutableStateOf(false)
        private set
    private var folderPicked = false
    var mergeable by mutableStateOf<Uploaded?>(null)
        private set
    var merged by mutableStateOf(false)
        private set
    var note by mutableStateOf<String?>(null)

    var tag by mutableStateOf("")
    var title by mutableStateOf("")
    var notes by mutableStateOf("")
    var existingRelease by mutableStateOf<String?>(null)
        private set

    var workflows by mutableStateOf<List<Workflow>?>(null)
        private set
    var workflow by mutableStateOf<Workflow?>(null)
        private set
    var workflowError by mutableStateOf<String?>(null)
        private set

    var code by mutableStateOf<DeviceCode?>(null)
        private set
    var signInError by mutableStateOf<String?>(null)
        private set
    var signingIn by mutableStateOf(false)
        private set

    private var signInJob: Job? = null
    private var previewJob: Job? = null
    private var copyJob: Job? = null
    private var workflowJob: Job? = null
    private var reposJob: Job? = null
    private var browseJob: Job? = null

    val busy: Boolean get() = task is Task.Running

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
        if (b != blocked) { rulesRevision++; browseJob?.cancel(); folders = null; dropReview() }
        blocked = b; store.blocked = b; refreshPreview()
    }

    /** Forgets a release review and closes either review sheet. */
    private fun dropReview() {
        releasePlan = null
        if (pop == Pop.CONFIRM_RELEASE) pop = Pop.NONE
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
            repos = emptyList(); repo = null; folder = ""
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
        previewJob?.cancel(); copyJob?.cancel(); workflowJob?.cancel(); reposJob?.cancel(); browseJob?.cancel()
        listed.clear()
        stagingDir?.deleteRecursively(); stagingDir = null; picked.clear(); shared = false; staging = false
        approved = null; releasePlan = null; preview = null; previewError = null; hits = emptyList(); checked = false
        tag = ""; title = ""; notes = ""; existingRelease = null
        mode = Mode.UPLOAD; folders = null; reposBusy = false; task = Task.Idle
        workflows = null; workflow = null; workflowError = null; note = null
    }

    fun signOut() {
        if (busy) return
        signInJob?.cancel()
        synchronized(accountLock) { generation++; store.forgetAccount() }
        session = null
        clearDraft()
        repos = emptyList(); repo = null; folder = ""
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
                    repo = keep; folder = keep?.let { store.folder(it.fullName) }.orEmpty()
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
        folder = store.folder(r.fullName)
        folderPicked = false
        task = Task.Idle
        mergeable = null; merged = false
        existingRelease = null
        workflows = null; workflow = null; workflowError = null
        aimWorkflow()
        refreshPreview()
        if (mode == Mode.WORKFLOW) loadWorkflows()
    }

    fun setTargetFolder(f: String) {
        if (busy) return
        val r = repo ?: return
        try { folder = Paths.folder(f) } catch (e: Stop) { note = e.message; return }
        store.setFolder(r.fullName, folder)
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

    fun setTab(m: Mode) {
        if (busy) return
        mode = m
        task = Task.Idle
        refreshPreview()
        if (m == Mode.WORKFLOW && workflows == null) loadWorkflows()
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
        mergeable = null; merged = false; branch = ""; folderPicked = false
        folder = repo?.let { store.folder(it.fullName) }.orEmpty()
        workflowFile = false
        approved = null; preview = null; previewError = null; hits = emptyList(); checked = false
        note = null
        dropReview()
        if (uris.size > 20) { staging = false; note = "Choose at most 20 files at once."; return }
        val root = File(context.noBackupFilesDir, "staged")
        val dir = File(root, java.util.UUID.randomUUID().toString())
        val perFile = if (fromShare || mode == Mode.RELEASE) 180L * 1024 * 1024 else MAX_COMMIT_FILE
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
                                if (len > perFile || total > 360L * 1024 * 1024) throw Stop("This selection is too large. Choose smaller files or fewer at once.")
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
                if (fromShare && mode == Mode.UPLOAD && session != null) { pop = Pop.REPO; if (repos.isEmpty()) loadRepos() }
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
        if (!workflowFile) return
        folder = WorkflowFile.FOLDER
        branch = WorkflowFile.branch(text!!, repo?.defaultBranch ?: "main").orEmpty()
    }

    // --- preview

    fun refreshPreview() {
        previewJob?.cancel()
        approved = null; preview = null; previewError = null; hits = emptyList(); checked = false
        dropReview()
        val r = repo ?: return
        val account = session ?: return
        if (staging || files.isEmpty() || mode != Mode.UPLOAD) return
        val chosen = files.toList()
        val dir = folder
        val auto = !workflowFile && !folderPicked
        val settings = blocked
        val epoch = generation
        val pub = publisher(epoch, account, settings)
        previewJob = scope.launch {
            try {
                val (plan, shown) = withContext(io) {
                    val found = if (auto) pub.findFolder(r, chosen, dir) else dir
                    val prepared = pub.prepare(r, found, chosen)
                    prepared to prepared.files.map { f -> describe(f.path, f.old, f.picked) }
                }
                if (epoch != generation) return@launch
                folder = plan.folder
                approved = plan
                preview = shown
                checked = settings.on
            } catch (e: CancellationException) { throw e }
            catch (e: BlockedFound) { hits = e.hits; checked = true }
            catch (e: Exception) { previewError = message(e) }
        }
    }

    private fun describe(path: String, old: Existing?, f: Picked): FilePreview {
        val text = if (f.size <= 1024 * 1024) f.file.readBytes().let { if (Blocked.isBinary(it)) null else String(it) } else null
        if (old != null && old.sha == blobSha(f.file)) return FilePreview(path, true, "Already identical in the repository", null)
        val diff = when {
            text == null -> null
            old == null -> Diff.diff("", text)
            old.text != null -> Diff.diff(old.text, text)
            else -> null
        }
        val summary = when {
            diff != null && old != null -> count(diff.count { it.tag == '+' }, "line") + " added, " + diff.count { it.tag == '-' } + " removed"
            diff != null -> "New file, " + count(diff.size, "line")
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
        is ReleaseExists -> { existingRelease = e.tag; Task.Failed(e.message!!, null) }
        is Stop -> Task.Failed(e.message!!, e.url)
        else -> Task.Failed(message(e), null)
    }

    private fun run(block: (progress: (Step?, String) -> Unit) -> Pair<String, String>, link: String = "View on GitHub", after: () -> Unit = {}) {
        if (busy || staging) return
        val id = ++runId
        val epoch = generation
        note = null
        existingRelease = null
        task = Task.Running(null, "Starting")
        scope.launch {
            val result = try {
                val done = withContext(io) { block { s, m -> scope.launch { if (id == runId && task is Task.Running) task = Task.Running(s, m) } } }
                if (epoch == generation) after()
                Task.Done(done.first, done.second, link)
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { failed(e) }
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
        run({ progress ->
            val u = pub.upload(plan.copy(branch = named)) { s, m -> progress(s, m) }
            waiting = u
            progress(Step.MERGE, "Merging")
            val message = try { pub.merge(u).also { done = true } + " " + u.message.removePrefix("Checks passed. ") }
                catch (e: Stop) { "Checks passed, but it was not merged. ${e.message}" }
            message to u.url
        }, "Open pull request", { merged = done; mergeable = if (done) null else waiting })
    }

    fun merge() {
        val u = mergeable ?: return
        val account = session ?: return
        if (u.repo != repo) return
        val pub = publisher(generation, account, blocked)
        run({ progress -> progress(Step.MERGE, "Merging"); pub.merge(u) to u.url }, "Open pull request", { mergeable = null; merged = true })
    }

    /** Checks the release and fixes its commit, then shows it for approval. Nothing is written yet. */
    fun reviewRelease() {
        val r = repo ?: return
        val account = session ?: return
        if (busy || staging) return
        val epoch = generation
        val pub = publisher(epoch, account, blocked)
        val chosen = files.toList()
        val (t, n, body) = Triple(tag, title, notes)
        releasePlan = null
        note = null
        existingRelease = null
        task = Task.Running(null, "Checking the release")
        scope.launch {
            val result: Task = try {
                val plan = withContext(io) { pub.prepareRelease(r, t, n, body, chosen) }
                if (epoch == generation) { releasePlan = plan; pop = Pop.CONFIRM_RELEASE }
                Task.Idle
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { failed(e) }
            if (epoch == generation) task = result
        }
    }

    fun publishRelease() {
        val plan = releasePlan ?: return
        val account = session ?: return
        if (busy || staging || plan.repo != repo || plan.files != files.toList()) return
        pop = Pop.NONE
        releasePlan = null
        val epoch = generation
        val pub = publisher(epoch, account, blocked)
        val done = "Draft release ready for commit ${plan.base}. Check it on GitHub before you tap Publish there, and don't publish if the tag ${plan.tag} was made by something else."
        run({ progress -> done to pub.release(plan) { progress(null, it) } }, "Open draft release") { tag = ""; title = ""; notes = "" }
    }

    fun loadWorkflows() {
        val r = repo ?: return
        workflowError = null
        val gh = api(generation)
        workflowJob?.cancel()
        workflowJob = scope.launch {
            try { workflows = withContext(io) { Workflows.list(gh, r) } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { workflowError = message(e) }
        }
    }

    fun selectWorkflow(w: Workflow) {
        pop = Pop.NONE
        workflow = w; workflowError = null; task = Task.Idle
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
