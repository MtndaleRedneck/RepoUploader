package app.repouploader

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay
import android.text.format.DateUtils
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.runtime.SideEffect

@Composable
fun MainScreen(m: Model) {
    val context = LocalContext.current
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { m.take(it) }
    val repo = m.repo
    val ready = repo != null && !m.busy && !m.staging
    // The plan is on screen whenever Upload can be tapped.
    val showPlan = m.task is Task.Idle || (m.task is Task.Failed && m.mergeable == null)
    Page(
        "RepoUpload", null,
        trailing = { HeaderTile(Glyph.GEAR, "Settings") { m.open(Screen.SETTINGS) } },
        action = {
            if (m.task is Task.Done && m.merged) BigButton("Choose another file") { pick.launch(arrayOf("*/*")) }
            else BigButton(
                if (m.busy) "Uploading\u2026" else "Upload",
                enabled = ready && m.files.isNotEmpty() && m.preview?.all { it.same } == false && m.hits.isEmpty() && showPlan,
            ) { m.publish() }
        },
    ) {
        Card {
            Press(Modifier.fillMaxWidth(), enabled = !m.busy, shape = Flat, onClick = { pick.launch(arrayOf("*/*")) }) {
                Row(Modifier.fillMaxWidth().heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Glyph.FILE, size = 28.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        val first = m.files.firstOrNull()
                        val more = m.files.size - 1
                        Text(
                            when { first == null -> "No file yet"; more > 0 -> "${first.name} and $more more"; else -> first.name },
                            style = T.Heading, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        Text(if (first == null) "Share one to RepoUpload, or choose it" else Model.size(m.files.sumOf { it.size }) + if (m.shared) " \u00b7 shared to RepoUpload" else "", style = T.Caption)
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(if (m.files.isEmpty()) "Choose" else "Change", style = T.Button.copy(color = C.AccentText))
                }
            }
        }
        Card {
            PickRow(if (repo == null) Glyph.REPO else if (repo.isPrivate) Glyph.LOCK else Glyph.GLOBE, "Repository", repo?.name ?: "Choose a repository", enabled = !m.busy) { m.pop = Pop.REPO }
            if (repo != null) {
                Spacer(Modifier.height(10.dp))
                if (repo.isPrivate) Text("Private repository. The public can't see it.", style = T.Strong)
                else Text("Public repository. Anyone can see this file.", style = T.Strong)
            }
            val list = m.preview
            if (repo != null && m.files.isNotEmpty() && showPlan && m.previewError == null && m.hits.isEmpty()) {
                Spacer(Modifier.height(8.dp))
                if (list == null) Text("Looking at the repository\u2026", style = T.Caption, modifier = Modifier.destination(m))
                // Tapping the destination changes the folder or branch; nothing extra is on screen for it.
                else if (list.all { it.same }) Text("Already in ${repo.name}, exactly the same. Nothing to upload.", style = T.Body, modifier = Modifier.destination(m))
                else {
                    val replaces = list.any { it.replaces }
                    val what = list.singleOrNull()?.path ?: "${list.size} files"
                    Text("Tap Upload to " + (if (replaces) "replace" else "add") + " $what on ${repo.fullName} (${repo.defaultBranch}).", style = T.Body, modifier = Modifier.destination(m))
                    if (m.branch.isNotBlank() && !m.workflowFile) Text("It goes through a new branch named ${m.branch.trim()}.", style = T.Caption, modifier = Modifier.destination(m))
                    Text("It opens a pull request, waits for the checks, then merges. You can leave the app while it works.", style = T.Caption)
                }
            }
            if (repo != null && m.workflowFile && showPlan && m.hits.isEmpty()) BranchBox(m)
        }
        val toWorkflows = m.approved?.workflow == true ||
            (m.files.isNotEmpty() && "${m.folder}/".startsWith("${WorkflowFile.FOLDER}/", true))
        if (m.workflowFile || toWorkflows) Card {
            Text(if (m.workflowFile) "This is a workflow file" else "This goes in the workflows folder", style = T.Heading.copy(color = C.Danger))
            Text(WORKFLOW_WARNING, style = T.Body)
        }
        val shown = m.preview
        if (showPlan && !shown.isNullOrEmpty() && m.hits.isEmpty()) Peek(m, shown)
        m.note?.let { Card { Text(it, style = T.Body) } }
        m.previewError?.let {
            Card {
                Text(it, style = T.Body.copy(color = C.Danger))
                DestinationLink(m)
                LinkRow("Try again") { m.refreshPreview() }
            }
        }
        if (m.hits.isNotEmpty()) BlockedHits(m)
        when (val t = m.task) {
            Task.Idle -> {}
            is Task.Running -> Progress(m, t)
            is Task.Done -> if (!m.merged) Outcome(m) else Card {
                Text("Uploaded to ${repo?.name.orEmpty()}", style = T.Heading.copy(color = C.AccentText))
                Text(m.receipt, style = T.Body)
                m.after?.let { AfterRuns(it) }
                LinkRow("View pull request") { context.browse(t.url) }
                val run = m.after?.runs?.let { runs -> runs.firstOrNull { it.state != RunState.PASSED } ?: runs.firstOrNull() }
                LinkRow(if (run != null) "View run" else "View Actions") { context.browse(run?.url ?: "https://github.com/${repo?.fullName}/actions") }
                m.leftover?.let { LinkRow("Delete branch ${it.branch}", color = C.Danger) { m.deleteBranch() } }
                m.leftoverNote?.let { Text(it, style = T.Caption) }
            }
            is Task.Failed -> Outcome(m)
        }
        if (!m.busy && m.recent.isNotEmpty()) RecentUploads(m)
    }
}

private fun Modifier.destination(m: Model) = clickable(enabled = !m.busy, onClickLabel = "Change folder or branch") { m.pop = Pop.FOLDER }

/** When the plan cannot be shown, the folder and branch still have to be editable. */
@Composable
private fun DestinationLink(m: Model) {
    if (m.repo != null && m.files.isNotEmpty() && !m.busy && !m.staging) LinkRow("Change folder or branch") { m.pop = Pop.FOLDER }
}

/** A short look at what is about to be sent, to catch a wrong file before it goes. */
@Composable
private fun Peek(m: Model, list: List<FilePreview>) {
    val one = list.singleOrNull()
    Card(if (one == null) "${list.size} files" else if (one.previous != null) "What's new since ${one.previous}" else if (one.replaces) "What changes" else "What's in it") {
        if (one == null) list.forEach {
            Text(it.path, style = T.Body)
            Text(it.summary, style = T.Caption)
        } else {
            Text(if (one.previous != null) one.summary.substringAfter(": ") else one.summary, style = T.Caption)
            val marked = one.replaces || one.previous != null
            val lines = one.diff.orEmpty().filter { it.tag == '+' || it.tag == '-' }.take(if (one.previous != null) 8 else 4)
            if (lines.isNotEmpty()) Column(Modifier.padding(top = 8.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.Bg).padding(12.dp)) {
                lines.forEach {
                    val mono = T.Caption.copy(fontFamily = FontFamily.Monospace, color = if (it.tag == '-') C.Danger else C.Text)
                    Text(if (marked) "${it.tag} ${it.text.take(200)}" else it.text.take(200), style = mono)
                }
            }
        }
        if (list.any { it.diff != null }) LinkRow(if (list.any { it.replaces || it.previous != null }) "View changes" else "View the whole file") { m.open(Screen.CHANGES) }
    }
}

/** The branch a workflow file goes through, where the name came from, and a warning if it would not run there. */
@Composable
private fun BranchBox(m: Model) {
    Spacer(Modifier.height(10.dp))
    Field(m.branch, { m.typeBranch(it) }, "Branch name (blank: made for you)")
    Spacer(Modifier.height(6.dp))
    Text(m.branchSource, style = T.Caption)
    if (m.branchInUse) Text("A branch named ${m.branch.trim()} already exists.", style = T.Body.copy(color = C.Danger))
    m.otherBranch?.let {
        Spacer(Modifier.height(8.dp))
        Text("This workflow won't run from this branch push.", style = T.Strong.copy(color = C.Danger))
        Spacer(Modifier.height(8.dp))
        SmallButton("Use $it", Modifier.fillMaxWidth()) { m.useOtherBranch() }
    }
}

/** What the merge started on the default branch. The merge itself already worked. */
@Composable
private fun AfterRuns(a: After) {
    Spacer(Modifier.height(8.dp))
    a.runs.take(5).forEach {
        val how = when (it.state) { RunState.PASSED -> "passed"; RunState.FAILED -> "failed"; RunState.CANCELLED -> "was cancelled"; else -> "is still running" }
        Text("${it.name} $how.", style = T.Strong.copy(color = if (it.state == RunState.FAILED) C.Danger else C.Text))
    }
    if (a.runs.isEmpty()) Text(
        when (a.state) {
            RunState.RUNNING -> "Checking what runs after the merge\u2026"
            RunState.UNREAD -> "Couldn't read what ran after the merge."
            else -> "No run seen after the merge so far."
        }, style = T.Caption,
    ) else if (a.state == RunState.UNREAD) Text("Couldn't read the latest on these runs.", style = T.Caption)
    a.release?.let { Text("Release $it points at this commit.", style = T.Body) }
}

@Composable
private fun RecentUploads(m: Model) {
    val context = LocalContext.current
    Card("Recent uploads") {
        m.recent.forEach { r ->
            Press(Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = Flat, onClick = { context.browse(r.url) }) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val dot = when (r.end) { End.MERGED -> C.Accent; End.FAILED -> C.Danger; else -> C.Muted }
                    Box(Modifier.size(10.dp).clip(CircleShape).background(dot))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(r.file, style = T.Strong, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val time = DateUtils.formatDateTime(context, r.at, DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
                        Text("${r.end.label} \u00b7 ${r.repo} \u00b7 $time", style = T.Caption)
                    }
                    Icon(Glyph.CHEVRON, size = 18.dp)
                }
            }
        }
    }
}

fun remaining(ms: Long): String {
    val sec = (ms + 999) / 1000
    return when {
        ms <= 0 -> "Taking a bit longer than last time."
        sec < 90 -> "About $sec sec left"
        else -> "About ${(sec + 30) / 60} min left"
    }
}

/** The three steps as one bar. The time left is estimated from the last upload to this repository. */
@Composable
private fun Progress(m: Model, t: Task.Running) {
    var spent by remember { mutableStateOf(m.elapsed()) }
    LaunchedEffect(Unit) { while (true) { spent = m.elapsed(); delay(500) } }
    var reached by remember { mutableStateOf(0) }
    val at = maxOf(reached, t.step?.ordinal ?: 0)
    SideEffect { reached = at }
    Card {
        Text("Uploading " + m.files.firstOrNull()?.name.orEmpty() + if (m.files.size > 1) " and ${m.files.size - 1} more" else "", style = T.Heading, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("Pull request", "Checks", "Merge").forEachIndexed { i, name ->
                Column(Modifier.weight(1f)) {
                    Box(Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(5.dp)).background(C.Track)) {
                        val part = if (i < at) 1f else if (i == at) 0.5f else 0f
                        Box(Modifier.fillMaxWidth(part).fillMaxHeight().background(C.AccentBrush))
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(name, style = T.Caption.copy(color = if (i == at) C.AccentText else C.Muted))
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(t.message, style = T.Body)
        // An estimate from the last upload to this repository. With none, only the step is shown.
        if (m.expected > 0) Text(remaining(m.expected - spent), style = T.Caption)
        Spacer(Modifier.height(8.dp))
        val context = LocalContext.current
        Text(if (UploadService.canNotify(context)) "You can leave. A notification says when it's done." else "Notifications are off. Open RepoUpload to see how it ended.", style = T.Body)
    }
}

const val WORKFLOW_WARNING = "It runs on GitHub with this repository's stored keys as soon as it is uploaded. Only upload a file you asked for."

@Composable
private fun BlockedHits(m: Model) {
    val hits = m.hits
    Card {
        Text("Blocked words found", style = T.Heading.copy(color = C.Danger))
        Text("Nothing is sent until the match is gone.", style = T.Caption)
        Spacer(Modifier.height(8.dp))
        hits.take(8).forEach {
            Text(it.label, style = T.Strong)
            Text(it.where + if (it.line > 0) ", line ${it.line}" else "", style = T.Caption)
        }
        if (hits.size > 8) Text("and more", style = T.Caption)
        DestinationLink(m)
    }
}

@Composable
private fun Outcome(m: Model) {
    val context = LocalContext.current
    when (val t = m.task) {
        Task.Idle -> {}
        is Task.Running -> {}
        is Task.Done -> Card {
            Text(t.message, style = T.Heading.copy(color = C.AccentText))
            LinkRow(t.link) { context.browse(t.url) }
            if (m.mergeable != null) {
                Spacer(Modifier.height(8.dp))
                BigButton("Merge", true) { m.merge() }
            }
        }
        is Task.Failed -> Card {
            Text(t.message, style = T.Body.copy(color = C.Danger))
            t.url?.let { url -> LinkRow("View on GitHub") { context.browse(url) } }
            if (m.branchTaken) LinkRow("Change branch name") { m.pop = Pop.FOLDER }
            if (m.mergeable != null) {
                Spacer(Modifier.height(8.dp))
                BigButton("Try merge again", true) { m.merge() }
            }
        }
    }
}
