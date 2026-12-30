package app.repouploader

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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

@Composable
fun MainScreen(m: Model) {
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { m.take(it) }
    val repo = m.repo
    val ready = repo != null && !m.busy && !m.staging
    Page(
        "RepoUploader", null,
        trailing = { HeaderTile(Glyph.GEAR, "Settings") { m.open(Screen.SETTINGS) } },
        pinned = {
            when (m.mode) {
                Mode.UPLOAD -> BigButton(
                    if (m.busy) "Working\u2026" else "Open pull request",
                    enabled = ready && m.files.isNotEmpty() && m.preview != null && m.hits.isEmpty() && m.task !is Task.Done,
                ) { m.publish() }
                Mode.RELEASE -> BigButton(if (m.busy) "Publishing\u2026" else "Publish release", ready && m.tag.isNotBlank()) { m.publishRelease() }
                Mode.WORKFLOW -> BigButton(if (m.busy) "Starting\u2026" else "Run workflow", ready && m.inputs != null && m.inputs!!.all { !it.required || !m.values[it.name].isNullOrBlank() }) { m.runWorkflow() }
            }
        },
    ) {
        if (m.mode != Mode.WORKFLOW) Card {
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
                        Text(if (first == null) "Share one to RepoUploader, or choose it" else Model.size(m.files.sumOf { it.size }) + if (m.shared) " \u00b7 shared to RepoUploader" else "", style = T.Caption)
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(if (m.files.isEmpty()) "Choose" else "Change", style = T.Button.copy(color = C.AccentText))
                }
            }
        }
        Card("Send to") {
            PickRow(Glyph.REPO, "Repository", repo?.fullName ?: "Choose a repository", enabled = !m.busy) { m.pop = Pop.REPO; if (m.repos.isEmpty()) m.loadRepos() }
            if (m.mode == Mode.UPLOAD) {
                Spacer(Modifier.height(8.dp))
                PickRow(Glyph.FOLDER, "Folder", if (m.folder.isEmpty()) "Top folder" else "${m.folder}/", Glyph.CHEVRON, ready) { m.pop = Pop.FOLDER }
            }
            m.repo?.let {
                Spacer(Modifier.height(8.dp))
                Text(
                    when {
                        it.isPrivate -> "Private repository."
                        m.mode == Mode.RELEASE -> "Public repository. Release files are visible to everyone once published."
                        m.mode == Mode.UPLOAD -> "Public repository. Your files are visible as soon as the pull request opens."
                        else -> "Public repository."
                    },
                    style = T.Caption,
                )
            }
        }
        Tabs(m)
        m.note?.let { Card { Text(it, style = T.Body) } }
        if (m.hits.isNotEmpty()) BlockedHits(m.hits)
        Outcome(m)
        when (m.mode) {
            Mode.UPLOAD -> UploadPreview(m)
            Mode.RELEASE -> ReleaseCard(m)
            Mode.WORKFLOW -> WorkflowCard(m)
        }
    }
}

@Composable
private fun Tabs(m: Model) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(C.HeaderBtn).border(1.dp, C.Outline, RoundedCornerShape(14.dp)).padding(4.dp)) {
        Mode.entries.forEach { mode ->
            val on = mode == m.mode
            Press(
                Modifier.weight(1f).height(40.dp), shape = RoundedCornerShape(10.dp), onClick = { m.setTab(mode) },
                fill = if (on) Modifier.background(C.RaisedBrush) else Modifier,
            ) {
                Text(mode.label, style = T.Strong.copy(fontSize = 13.sp, color = if (on) C.AccentText else C.Muted, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium))
            }
        }
    }
}

@Composable
private fun StepDot(n: Int, text: String, done: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(20.dp).clip(CircleShape).then(if (done) Modifier.background(C.Accent) else Modifier.border(1.5.dp, C.Accent, CircleShape)),
            contentAlignment = Alignment.Center,
        ) {
            if (done) Icon(Glyph.CHECK, C.OnAccent, 12.dp)
            else Text("$n", style = T.Caption.copy(color = C.Accent, fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Bold))
        }
        Spacer(Modifier.width(6.dp))
        Text(text, style = T.Body.copy(fontSize = 13.sp), maxLines = 1)
    }
}

@Composable
private fun RowScope.StepLine() = Box(Modifier.weight(1f).padding(horizontal = 6.dp).height(1.5.dp).background(C.Accent))

@Composable
private fun UploadPreview(m: Model) {
    Card("Preview") {
        val list = m.preview
        when {
            m.repo == null -> Text("Choose a repository to see the preview.", style = T.Caption)
            m.files.isEmpty() -> Text("Choose a file to see the preview.", style = T.Caption)
            m.previewError != null -> { Text(m.previewError!!, style = T.Body.copy(color = C.Danger)); LinkRow("Try again") { m.refreshPreview() } }
            m.hits.isNotEmpty() && list == null -> Text("Nothing is looked up on GitHub until the match is gone.", style = T.Caption)
            list == null -> Text("Looking at the repository\u2026", style = T.Caption)
            else -> {
                list.forEach {
                    Text((if (it.replaces) "Replaces " else "Adds ") + it.path, style = T.Body)
                    Text(it.summary, style = T.Caption)
                }
                LinkRow("View changes") { m.open(Screen.CHANGES) }
                Box(Modifier.fillMaxWidth().height(1.dp).background(C.Outline))
                Spacer(Modifier.height(10.dp))
                val at = (m.task as? Task.Running)?.step?.ordinal ?: if (m.task is Task.Done) 2 else -1
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    StepDot(1, "Pull request", at > 0); StepLine(); StepDot(2, "Checks", at > 1); StepLine()
                    StepDot(3, "You merge", false)
                }
                Spacer(Modifier.height(8.dp))
                Text("Commit author: ${m.session?.login}, no-reply email", style = T.Caption)
                if (m.checked && m.hits.isEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Glyph.CHECK, C.Accent, 14.dp)
                    Spacer(Modifier.width(6.dp))
                    Text("None of your blocked words found", style = T.Caption.copy(color = C.AccentText))
                }
            }
        }
    }
}

@Composable
private fun BlockedHits(hits: List<Hit>) {
    Card {
        Text("Blocked words found", style = T.Heading.copy(color = C.Danger))
        Text("Nothing is sent until the match is gone.", style = T.Caption)
        Spacer(Modifier.height(8.dp))
        hits.take(8).forEach {
            Text(it.label, style = T.Strong)
            Text(it.where + if (it.line > 0) ", line ${it.line}" else "", style = T.Caption)
        }
        if (hits.size > 8) Text("and more", style = T.Caption)
    }
}

@Composable
private fun ReleaseCard(m: Model) {
    val context = LocalContext.current
    Card("Release") {
        Field(m.tag, { m.tag = it }, "Tag, such as v1.0")
        Spacer(Modifier.height(8.dp))
        Field(m.title, { m.title = it }, "Title (optional)")
        Spacer(Modifier.height(8.dp))
        Field(m.notes, { m.notes = it }, "Release notes", lines = 4)
        Spacer(Modifier.height(8.dp))
        Text(if (m.files.isEmpty()) "No files attached." else Model.count(m.files.size, "file") + " will be attached:", style = T.Caption)
        m.files.forEach { Text("${it.name} \u00b7 ${Model.size(it.size)}", style = T.Body) }
        m.repo?.let { Text("To ${it.fullName}, from the latest ${it.defaultBranch}.", style = T.Caption) }
        if (m.existingRelease != null) {
            Spacer(Modifier.height(8.dp))
            SmallButton("Open ${m.existingRelease} on GitHub", Modifier.fillMaxWidth()) {
                context.browse("https://github.com/${m.repo?.fullName}/releases/tag/${GitHub.path(m.existingRelease!!)}")
            }
        }
    }
}

@Composable
private fun WorkflowCard(m: Model) {
    Card("Workflow") {
        PickRow(Glyph.FILE, "Workflow", m.workflow?.name ?: "Choose a workflow", enabled = m.repo != null && !m.busy) {
            m.pop = Pop.WORKFLOW
            if (m.workflows == null) m.loadWorkflows()
        }
        m.workflowError?.let { Spacer(Modifier.height(8.dp)); Text(it, style = T.Body.copy(color = C.Danger)) }
        if (m.workflow != null && m.inputs == null && m.workflowError == null) { Spacer(Modifier.height(8.dp)); Text("Loading\u2026", style = T.Caption) }
        m.inputs?.forEach { input ->
            Spacer(Modifier.height(10.dp))
            val value = m.values[input.name].orEmpty()
            val label = input.description.ifEmpty { input.name } + if (input.required) " (required)" else ""
            when (input.type) {
                "boolean" -> Press(Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = Flat, onClick = { m.values[input.name] = (value != "true").toString() }) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(label, style = T.Body, modifier = Modifier.weight(1f))
                        Spacer(Modifier.width(12.dp))
                        Switch(value == "true")
                    }
                }
                "choice" -> {
                    Text(label, style = T.Caption)
                    input.options.forEach { o -> SheetRow(o, o == value, null) { m.values[input.name] = o } }
                }
                else -> {
                    Text(label, style = T.Caption)
                    Spacer(Modifier.height(4.dp))
                    Field(value, { m.values[input.name] = it }, input.name)
                }
            }
        }
        if (m.inputs != null) { Spacer(Modifier.height(8.dp)); Text("Runs on ${m.repo?.defaultBranch}. A change made the moment you tap would be included.", style = T.Caption) }
    }
}

@Composable
private fun Outcome(m: Model) {
    val context = LocalContext.current
    when (val t = m.task) {
        Task.Idle -> {}
        is Task.Running -> Card { Text(t.message + "\u2026", style = T.Strong); Text("Keep the app open until this finishes.", style = T.Caption) }
        is Task.Done -> Card {
            Text(t.message, style = T.Heading.copy(color = C.AccentText))
            LinkRow(t.link) { context.browse(t.url) }
        }
        is Task.Failed -> Card {
            Text(t.message, style = T.Body.copy(color = C.Danger))
            t.url?.let { url -> LinkRow("View on GitHub") { context.browse(url) } }
        }
    }
}
