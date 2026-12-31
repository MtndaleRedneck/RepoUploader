package app.repouploader

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

fun Context.browse(url: String) {
    if (!url.startsWith("https://")) return
    try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    catch (e: Exception) { android.widget.Toast.makeText(this, "No browser found.", android.widget.Toast.LENGTH_SHORT).show() }
}

@Composable
fun Root(m: Model) {
    val saved = rememberSaveableStateHolder()
    Box(Modifier.fillMaxSize()) {
        saved.SaveableStateProvider(m.screen.name) {
            when (m.screen) {
                Screen.SETUP -> SetupScreen(m)
                Screen.TOKEN -> TokenScreen(m)
                Screen.CODE -> CodeScreen(m)
                Screen.MAIN -> MainScreen(m)
                Screen.ACCOUNT -> AccountScreen(m)
                Screen.SETTINGS -> SettingsScreen(m)
                Screen.FEEDBACK -> FeedbackScreen(m)
                Screen.CHANGES -> ChangesScreen(m)
            }
        }
        when (m.pop) {
            Pop.REPO -> RepoSheet(m)
            Pop.FOLDER -> FolderSheet(m)
            Pop.WORKFLOW -> WorkflowSheet(m)
            Pop.PASTE -> PasteSheet(m)
            Pop.CONFIRM_UPLOAD -> ConfirmUploadSheet(m)
            Pop.CONFIRM_RELEASE -> ConfirmReleaseSheet(m)
            Pop.NONE -> {}
        }
    }
}

@Composable
fun BlockedCard(m: Model, draft: BlockedSettings, change: (BlockedSettings) -> Unit) {
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) m.importFile(it) }
    var word by rememberSaveable { mutableStateOf("") }
    Card {
        Press(Modifier.fillMaxWidth(), shape = Flat, onClick = { change(draft.copy(on = !draft.on)) }, label = "Blocked words, " + if (draft.on) "on" else "off") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Blocked words", style = T.Heading)
                    Text("Optional. A match stops publishing.", style = T.Caption)
                }
                Spacer(Modifier.width(12.dp))
                Switch(draft.on)
            }
        }
        if (draft.on) {
            if (draft.ruleText.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Glyph.FILE, size = 22.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(draft.fileName, style = T.Strong, maxLines = 1)
                        val n = remember(draft.ruleText) { draft.importedCount }
                        Text(Model.count(n, "rule") + " imported", style = T.Caption)
                    }
                    Press(Modifier.heightIn(min = 44.dp), onClick = { change(draft.copy(ruleText = "", fileName = "")) }) {
                        Text("Remove", style = T.Button.copy(color = C.Danger), modifier = Modifier.padding(start = 12.dp))
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SmallButton("Import file", Modifier.weight(1f)) { pick.launch(arrayOf("*/*")) }
                SmallButton("Paste list", Modifier.weight(1f)) { m.pop = Pop.PASTE }
            }
            if (draft.words.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    draft.words.forEach { w ->
                        Press(Modifier.heightIn(min = 32.dp), shape = RoundedCornerShape(16.dp), label = "Remove $w", onClick = { change(draft.copy(words = draft.words - w)) }, fill = Modifier.background(C.RaisedBrush)) {
                            Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(w, style = T.Body.copy(fontSize = 13.sp))
                                Spacer(Modifier.width(8.dp))
                                Icon(Glyph.CLOSE, size = 12.dp)
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Field(word, { word = it }, "Add a word or phrase", Modifier.weight(1f))
                SmallButton("Add", Modifier.width(72.dp), enabled = word.isNotBlank()) {
                    change(draft.copy(words = (draft.words + word.trim()).distinct())); word = ""
                }
            }
        }
        m.note?.let { Spacer(Modifier.height(8.dp)); Text(it, style = T.Caption) }
    }
}

@Composable
fun SetupScreen(m: Model) {
    Page("Set up", null, pinned = { BigButton("Sign in with GitHub") { m.startSignIn() } }) {
        Card("GitHub account") { Text("Sign in once and approve RepoUploader. Then choose your repositories from a list.", style = T.Body) }
        BlockedCard(m, m.blocked) { m.saveBlocked(it) }
        Press(Modifier.fillMaxWidth().height(40.dp), onClick = { m.open(Screen.TOKEN) }) { Text("Use a token instead", style = T.Button.copy(color = C.AccentText)) }
    }
}

@Composable
fun TokenScreen(m: Model) {
    var token by remember { mutableStateOf("") }
    Page("Token and blocked words", { m.back() }, pinned = { BigButton(if (m.signingIn) "Checking..." else "Sign in", token.isNotBlank() && !m.signingIn) { m.useToken(token) } }) {
        Card("GitHub token") {
            Text("A token that can change the repositories you publish to: contents and pull requests, plus read access to Actions, checks and statuses. It is stored encrypted on this phone.", style = T.Body)
            Spacer(Modifier.height(10.dp))
            Field(token, { token = it }, "Paste the token", secret = true)
            m.signInError?.let { Spacer(Modifier.height(8.dp)); Text(it, style = T.Body.copy(color = C.Danger)) }
        }
        BlockedCard(m, m.blocked) { m.saveBlocked(it) }
    }
}

@Composable
fun CodeScreen(m: Model) {
    val context = LocalContext.current
    val code = m.code
    Page("Sign in", { m.back() }, pinned = {
        if (m.signInError != null) BigButton("Get a new code") { m.back(); m.startSignIn() }
        else BigButton("Waiting for approval\u2026", enabled = false) {}
    }) {
        Card("Your code") {
            Text(
                code?.userCode ?: "\u2026", textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 14.dp),
                style = T.Heading.copy(fontSize = 34.sp, lineHeight = 40.sp, letterSpacing = 4.sp, fontWeight = FontWeight.Bold),
            )
            Text(m.signInError ?: "Copy the code, open GitHub, paste it, and approve. Then come back here.", style = T.Body.copy(color = if (m.signInError != null) C.Danger else C.Text))
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SmallButton("Copy code", Modifier.weight(1f), enabled = code != null) {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("GitHub code", code!!.userCode))
                }
                SmallButton("Open GitHub", Modifier.weight(1f), enabled = code != null, accent = true) { context.browse(code!!.verificationUrl) }
            }
        }
    }
}

@Composable
fun AccountScreen(m: Model) {
    val context = LocalContext.current
    // Changes are kept as they are made, so importing a list never drops words added a moment before.
    Page("Account and blocked words", { m.back() }, pinned = { BigButton("Save") { m.back() } }) {
        Card("GitHub account") {
            Text("Signed in as ${m.session?.login.orEmpty()}", style = T.Caption)
            Spacer(Modifier.height(10.dp))
            SmallButton("Choose repositories", Modifier.fillMaxWidth()) {
                context.browse(if (m.session?.viaApp == true) DeviceFlow.INSTALL_URL else "https://github.com/settings/tokens")
            }
            Spacer(Modifier.height(8.dp))
            var leaving by remember { mutableStateOf(false) }
            if (!leaving) SmallButton("Sign out", Modifier.fillMaxWidth(), color = C.Danger, enabled = !m.busy) { leaving = true }
            else {
                Text("Sign out? You will have to sign in with GitHub again before you can upload.", style = T.Body.copy(color = C.Danger))
                Spacer(Modifier.height(8.dp))
                SmallButton("Yes, sign out", Modifier.fillMaxWidth(), color = C.Danger, enabled = !m.busy) { m.signOut() }
                Spacer(Modifier.height(8.dp))
                SmallButton("Stay signed in", Modifier.fillMaxWidth()) { leaving = false }
            }
        }
        BlockedCard(m, m.blocked) { m.saveBlocked(it) }
    }
}

@Composable
fun PasteSheet(m: Model) {
    var text by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    Sheet("Paste your list", { m.pop = Pop.NONE }) {
        Text("One word or phrase per line, or the lines of a pattern file.", style = T.Caption)
        Spacer(Modifier.height(10.dp))
        Field(text, { text = it }, "Paste here", lines = 6)
        error?.let { Spacer(Modifier.height(8.dp)); Text(it, style = T.Caption.copy(color = C.Danger)) }
        Spacer(Modifier.height(10.dp))
        SmallButton("Import", Modifier.fillMaxWidth(), enabled = text.isNotBlank(), accent = true) {
            val result = m.importList(text, "Pasted list")
            if (result.startsWith("Imported")) { m.note = result; m.pop = Pop.NONE } else error = result
        }
    }
}

@Composable
fun RepoSheet(m: Model) {
    var query by remember { mutableStateOf("") }
    Sheet("Choose a repository", { m.pop = Pop.NONE }) {
        Field(query, { query = it }, "Search your repositories")
        Spacer(Modifier.height(8.dp))
        val shown = m.repos.filter { it.fullName.contains(query.trim(), true) }
        if (shown.isEmpty()) Text(if (m.reposBusy) "Loading\u2026" else "No repositories found.", style = T.Caption, modifier = Modifier.padding(vertical = 12.dp))
        LazyColumn(Modifier.weight(1f, fill = false)) {
            val owner = m.session?.login
            items(shown, key = { it.fullName }) { r ->
                SheetRow(if (r.fullName.substringBefore('/') == owner) r.name else r.fullName, r.fullName == m.repo?.fullName) { m.selectRepo(r) }
            }
        }
        LinkRow(if (m.reposBusy) "Refreshing\u2026" else "Refresh list") { m.loadRepos() }
    }
}

@Composable
fun FolderSheet(m: Model) {
    var at by remember { mutableStateOf(m.folder) }
    var typed by remember { mutableStateOf("") }
    androidx.compose.runtime.LaunchedEffect(at) { m.browse(at) }
    Sheet("Choose a folder", { m.pop = Pop.NONE }) {
        Text(if (at.isEmpty()) "Top of the repository" else "$at/", style = T.Caption)
        Spacer(Modifier.height(8.dp))
        LazyColumn(Modifier.weight(1f, fill = false)) {
            if (at.isNotEmpty()) item { SheetRow("Up one level", icon = Glyph.BACK) { at = at.substringBeforeLast('/', "") } }
            val list = m.folders
            if (list == null) item { Text("Loading\u2026", style = T.Caption, modifier = Modifier.padding(vertical = 12.dp)) }
            else items(list) { name -> SheetRow(name, icon = Glyph.FOLDER) { at = Paths.join(at, name) } }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Field(typed, { typed = it }, "New folder name", Modifier.weight(1f))
            SmallButton("Add", Modifier.width(72.dp), enabled = typed.isNotBlank()) { at = Paths.join(at, typed.trim().trim('/')); typed = "" }
        }
        Spacer(Modifier.height(8.dp))
        SmallButton("Use this folder", Modifier.fillMaxWidth(), accent = true) { m.setTargetFolder(at) }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
fun WorkflowSheet(m: Model) {
    Sheet("Choose a workflow", { m.pop = Pop.NONE }) {
        val list = m.workflows
        if (list.isNullOrEmpty()) Text(if (list == null) m.workflowError ?: "Loading\u2026" else "This repository has no workflows.", style = T.Caption, modifier = Modifier.padding(vertical = 12.dp))
        LazyColumn(Modifier.weight(1f, fill = false)) { items(list.orEmpty()) { w -> SheetRow(w.name, w.id == m.workflow?.id, Glyph.FILE) { m.selectWorkflow(w) } } }
    }
}

/** The whole list of what is about to be sent. The button works once all of it has been on screen. */
@Composable
private fun ColumnScope.Manifest(
    action: String,
    onConfirm: () -> Unit,
    agreed: Boolean = true,
    agreement: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val scroll = rememberScrollState()
    Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(scroll), content = content)
    Spacer(Modifier.height(10.dp))
    // maxValue is Int.MAX_VALUE until the list has been measured.
    val seen = scroll.maxValue != Int.MAX_VALUE && scroll.value >= scroll.maxValue
    var read by remember { mutableStateOf(false) }
    if (seen) read = true
    if (!read) {
        Text("Scroll to the end of the list to continue.", style = T.Caption)
        Spacer(Modifier.height(8.dp))
    }
    agreement()
    BigButton(action, read && agreed, onConfirm)
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun Detail(label: String, value: String) {
    Text(label, style = T.Caption)
    Text(value, style = T.Strong)
    Spacer(Modifier.height(8.dp))
}

@Composable
fun ConfirmUploadSheet(m: Model) {
    val plan = m.approved ?: return
    var trusted by remember(plan) { mutableStateOf(false) }
    Sheet("Check before sending", { m.pop = Pop.NONE }) {
        Text(
            if (plan.repo.isPrivate) "These files go to GitHub as soon as you tap."
            else "This repository is public. These files go to GitHub as soon as you tap, and anyone can see them, even before the pull request opens.",
            style = T.Body.copy(color = if (plan.repo.isPrivate) C.Text else C.Danger),
        )
        Spacer(Modifier.height(10.dp))
        Manifest("Upload", { m.publish() }, !plan.workflow || trusted, {
            if (plan.workflow) {
                Text(WORKFLOW_WARNING, style = T.Body.copy(color = C.Danger))
                Press(Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = Flat, onClick = { trusted = !trusted }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("I asked for this file", style = T.Body, modifier = Modifier.weight(1f))
                        Spacer(Modifier.width(12.dp))
                        Switch(trusted)
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }) {
            Detail("Repository", plan.repo.fullName)
            Detail("New branch", plan.branch.ifEmpty { "Named by the app" })
            Detail("Pull request into", plan.repo.defaultBranch)
            Detail("Commit message", plan.message)
            Text(Model.count(plan.files.size, "file"), style = T.Caption)
            plan.files.forEach {
                Text(it.path, style = T.Strong)
                Text((if (it.old != null) "Replaces a file, " else "New file, ") + Model.size(it.picked.size), style = T.Caption)
                Spacer(Modifier.height(4.dp))
            }
        }
    }
}

@Composable
fun ConfirmReleaseSheet(m: Model) {
    val plan = m.releasePlan ?: return
    var agreed by remember(plan) { mutableStateOf(false) }
    Sheet("Check the draft release", { m.pop = Pop.NONE }) {
        Text("The files go to GitHub as soon as you tap. The draft is private while it fills, but anyone with write access to this repository could publish it early." +
            if (plan.repo.isPrivate) "" else " This repository is public, so that would show the files to everyone.", style = T.Body)
        Spacer(Modifier.height(10.dp))
        Manifest("Create draft release", { m.publishRelease() }, agreed, {
            Press(Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = Flat, onClick = { agreed = !agreed }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("I understand it could be published early", style = T.Body, modifier = Modifier.weight(1f))
                    Spacer(Modifier.width(12.dp))
                    Switch(agreed)
                }
            }
            Spacer(Modifier.height(8.dp))
        }) {
            Detail("Repository", plan.repo.fullName)
            Detail("From ${plan.repo.defaultBranch} at commit", plan.base)
            Detail("Tag", plan.tag)
            Detail("Title", plan.name)
            Detail("Release notes", plan.notes.ifBlank { "None" })
            Text(if (plan.files.isEmpty()) "No files attached" else Model.count(plan.files.size, "file"), style = T.Caption)
            plan.files.forEach {
                Text(it.name, style = T.Strong)
                Text(Model.size(it.size), style = T.Caption)
                Spacer(Modifier.height(4.dp))
            }
        }
    }
}

@Composable
fun ChangesScreen(m: Model) {
    Page("Changes", { m.back() }) {
        m.preview.orEmpty().forEach { f ->
            Card(f.path) {
                Text(f.summary, style = T.Caption)
                val diff = f.diff
                if (diff == null) Text("No line by line view for this file.", style = T.Caption)
                else {
                    Spacer(Modifier.height(8.dp))
                    val shown = remember(diff) { Diff.hunks(diff) }
                    val mono = T.Caption.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, color = C.Text)
                    shown.take(600).forEach { l ->
                        val color = when (l.tag) { '+' -> C.AccentText; '-' -> C.Danger; '@' -> C.Muted; else -> C.Text }
                        Text(if (l.tag == '@') "\u22ef ${l.text}" else "${l.tag} ${l.text.take(400)}", style = mono.copy(color = color))
                    }
                    if (shown.size > 600) Text("Only the first 600 lines are shown.", style = T.Caption)
                }
            }
        }
    }
}
