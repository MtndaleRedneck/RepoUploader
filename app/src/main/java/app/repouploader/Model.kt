package app.repouploader

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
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

enum class Screen { SETUP, TOKEN, CODE, MAIN, ACCOUNT, SETTINGS, FEEDBACK, CHANGES }
enum class Pop { NONE, REPO, FOLDER, WORKFLOW, PASTE }
enum class Mode(val label: String) { UPLOAD("Upload file"), RELEASE("New release"), WORKFLOW("Run workflow") }

data class FilePreview(val path: String, val replaces: Boolean, val summary: String, val diff: List<DiffLine>?)

sealed interface Task {
    object Idle : Task
    data class Running(val step: Step?, val message: String) : Task
    data class Done(val message: String, val url: String) : Task
    data class Failed(val message: String, val url: String?) : Task
}

/** All app state. One instance per process, so a publish keeps going when the screen is recreated. */
class Model(
    private val context: Context,
    val store: Store,
    private val transport: Transport,
    private val io: kotlin.coroutines.CoroutineContext = Dispatchers.IO,
    main: kotlin.coroutines.CoroutineContext = Dispatchers.Main,
    pause: (Long) -> Unit = { Thread.sleep(it) },
    now: () -> Long = System::currentTimeMillis,
) {
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val flow = DeviceFlow(transport)
    private val gh = GitHub(transport) { freshToken() }
    private val publisher = Publisher(gh, { session ?: throw Stop("Sign in first.") }, { blocked.rules() }, pause, now)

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
    val files = mutableStateListOf<Picked>()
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
    var inputs by mutableStateOf<List<Input>?>(null)
        private set
    var workflowError by mutableStateOf<String?>(null)
        private set
    val values = mutableStateMapOf<String, String>()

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

    val busy: Boolean get() = task is Task.Running

    init {
        Feel.vibrate = store.vibrate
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
    fun saveBlocked(b: BlockedSettings) { blocked = b; store.blocked = b; refreshPreview() }

    /** Reads an imported or pasted list. Returns a message for the user. */
    fun importList(text: String, name: String): String {
        val p = Blocked.parse(text)
        if (p.rules.none { !it.allow } && p.words.isEmpty()) return "No rules or words were found in that list."
        val skipped = if (p.unreadable > 0) " ${p.unreadable} lines could not be read and are not checked." else ""
        saveBlocked(blocked.copy(on = true, ruleText = text, fileName = name))
        return "Imported.$skipped"
    }

    fun importFile(uri: Uri) {
        scope.launch {
            try {
                val (name, text) = withContext(io) {
                    val name = displayName(uri)
                    val bytes = context.contentResolver.openInputStream(uri)!!.use { it.readLimited(512 * 1024) }
                    name to String(bytes, Charsets.UTF_8)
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
        val u = withContext(io) { GitHub(transport) { t.access }.user() }
        val s = Session(t.access, t.refresh, t.expiresAt, u.getString("login"), u.getLong("id"), viaApp)
        store.session = s
        session = s
        code = null
        signingIn = false
        reset(Screen.MAIN)
        loadRepos()
    }

    /** Called from background threads. The new refresh token is saved before it is used. */
    @Synchronized
    private fun freshToken(): String {
        val s = store.session ?: throw Stop("Sign in first.")
        if (s.refresh == null || s.expiresAt == 0L || System.currentTimeMillis() < s.expiresAt - 120_000) return s.access
        val t = flow.refresh(s.refresh) ?: throw Stop("Your GitHub sign-in ran out. Sign out in Settings, then sign in again.")
        val next = s.copy(access = t.access, refresh = t.refresh ?: s.refresh, expiresAt = t.expiresAt)
        store.session = next
        scope.launch { if (session != null) session = next }
        return next.access
    }

    fun signOut() {
        if (busy) return
        signInJob?.cancel(); previewJob?.cancel(); copyJob?.cancel(); workflowJob?.cancel()
        store.forgetAccount()
        session = null
        repos = emptyList(); repo = null; folder = ""; preview = null; task = Task.Idle
        workflows = null; workflow = null; inputs = null; values.clear()
        reset(Screen.SETUP)
    }

    // --- repositories and folders

    fun loadRepos() {
        val s = session ?: return
        if (reposBusy) return
        reposBusy = true
        scope.launch {
            try {
                val list = withContext(io) { gh.repositories(s.viaApp) }
                if (session == null) return@launch
                repos = list; store.repos = list
                val keep = list.firstOrNull { it.fullName == store.lastRepo }
                if (keep != repo) { repo = keep; folder = keep?.let { store.folder(it.fullName) }.orEmpty(); refreshPreview() }
                if (list.isEmpty()) note = "No repositories yet. Tap Choose repositories in Settings."
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { note = message(e) } finally { reposBusy = false }
        }
    }

    fun selectRepo(r: Repo) {
        pop = Pop.NONE
        if (busy || r == repo) return
        repo = r
        store.lastRepo = r.fullName
        folder = store.folder(r.fullName)
        task = Task.Idle
        existingRelease = null
        workflows = null; workflow = null; inputs = null; values.clear(); workflowError = null
        refreshPreview()
        if (mode == Mode.WORKFLOW) loadWorkflows()
    }

    fun setTargetFolder(f: String) {
        val r = repo ?: return
        try { folder = Paths.folder(f) } catch (e: Stop) { note = e.message; return }
        store.setFolder(r.fullName, folder)
        pop = Pop.NONE
        task = Task.Idle
        refreshPreview()
    }

    fun browse(at: String) {
        val r = repo ?: return
        folders = null
        scope.launch {
            folders = try {
                withContext(io) {
                    val raw = gh.find("/repos/${r.fullName}/contents/${GitHub.path(at)}?ref=${GitHub.seg(r.defaultBranch)}")
                    if (raw == null || !raw.startsWith("[")) emptyList() else {
                        val a = org.json.JSONArray(raw)
                        (0 until a.length()).map { a.getJSONObject(it) }.filter { it.getString("type") == "dir" }.map { it.getString("name") }
                    }
                }
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { note = message(e); emptyList() }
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
        previewJob?.cancel()
        copyJob?.cancel()
        preview = null
        // Its own job: picking a repository or folder meanwhile must not cancel the copy.
        copyJob = scope.launch {
            try {
                val got = withContext(io) {
                    val dir = File(context.cacheDir, "picked")
                    dir.deleteRecursively(); dir.mkdirs()
                    uris.take(20).mapIndexed { i, uri ->
                        // Only other apps' content can be shared in; never a path into this app's own files.
                        if (uri.scheme != "content" || uri.authority == "${context.packageName}.files") throw Stop("That file cannot be opened.")
                        val name = Paths.fileName(displayName(uri))
                        val out = File(File(dir, "$i").apply { mkdirs() }, "f")
                        context.contentResolver.openInputStream(uri)!!.use { s -> out.outputStream().use { o -> s.copyTo(o) } }
                        Picked(name, out)
                    }
                }
                files.clear(); files.addAll(got)
                shared = fromShare
                task = Task.Idle
                refreshPreview()
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { note = if (e is Stop) e.message else "That file could not be read." }
        }
    }

    // --- preview

    fun refreshPreview() {
        preview = null; previewError = null; hits = emptyList(); checked = false
        val r = repo ?: return
        if (session == null || files.isEmpty() || mode != Mode.UPLOAD) return
        previewJob?.cancel()
        val chosen = files.toList()
        val dir = folder
        previewJob = scope.launch {
            try {
                val result = withContext(io) {
                    chosen.map { f ->
                        val path = Paths.join(dir, f.name)
                        val old = publisher.existing(r, path)
                        describe(path, old, f)
                    } to try {
                        publisher.check(listOf("Folder" to dir), chosen); emptyList()
                    } catch (e: BlockedFound) { e.hits }
                }
                preview = result.first
                hits = result.second
                checked = blocked.on
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { previewError = message(e) }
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

    private fun run(block: (progress: (Step?, String) -> Unit) -> Pair<String, String>, after: () -> Unit = {}) {
        if (busy) return
        note = null
        existingRelease = null
        task = Task.Running(null, "Starting")
        scope.launch {
            task = try {
                val done = withContext(io) { block { s, m -> scope.launch { if (task is Task.Running) task = Task.Running(s, m) } } }
                after()
                Task.Done(done.first, done.second)
            } catch (e: BlockedFound) {
                hits = e.hits; checked = true
                Task.Failed("Blocked words found. Nothing was sent.", null)
            } catch (e: ReleaseExists) {
                existingRelease = e.tag
                Task.Failed(e.message!!, null)
            } catch (e: Stop) {
                Task.Failed(e.message!!, e.url)
            } catch (e: Exception) {
                Task.Failed(message(e), null)
            }
        }
    }

    fun publish() {
        val r = repo ?: return
        val chosen = files.toList()
        val dir = folder
        run({ progress -> "Published to ${r.defaultBranch}." to publisher.upload(r, dir, chosen) { s, m -> progress(s, m) } })
    }

    fun publishRelease() {
        val r = repo ?: return
        val chosen = files.toList()
        val (t, n, body) = Triple(tag, title, notes)
        run({ progress -> "Release published." to publisher.release(r, t, n, body, chosen) { progress(null, it) } }, { tag = ""; title = ""; notes = "" })
    }

    fun attachToRelease() {
        val r = repo ?: return
        val t = existingRelease ?: return
        val chosen = files.toList()
        run({ progress -> "Files added to $t." to publisher.attach(r, t, chosen) { progress(null, it) } })
    }

    fun loadWorkflows() {
        val r = repo ?: return
        workflowError = null
        workflowJob?.cancel()
        workflowJob = scope.launch {
            try { workflows = withContext(io) { Workflows.list(gh, r) } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { workflowError = message(e) }
        }
    }

    fun selectWorkflow(w: Workflow) {
        pop = Pop.NONE
        val r = repo ?: return
        workflow = w; inputs = null; values.clear(); workflowError = null; task = Task.Idle
        workflowJob?.cancel()
        workflowJob = scope.launch {
            try {
                val list = withContext(io) { Workflows.load(gh, r, w) }
                if (list == null) workflowError = "This workflow has no manual run, so it cannot be started here."
                else {
                    list.forEach { values[it.name] = it.default.ifEmpty { if (it.type == "boolean") "false" else if (it.type == "choice") it.options.firstOrNull().orEmpty() else "" } }
                    inputs = list
                }
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { workflowError = message(e) }
        }
    }

    fun runWorkflow() {
        val r = repo ?: return
        val w = workflow ?: return
        val v = values.toMap()
        run({ _ ->
            publisher.check(v.entries.map { "Input ${it.key}" to it.value }, emptyList())
            Workflows.run(gh, r, w, v)
            "${w.name} started." to "https://github.com/${r.fullName}/actions/workflows/${GitHub.seg(w.path.substringAfterLast('/'))}"
        })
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
