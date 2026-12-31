package app.repouploader

import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(m: Model) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    val version = remember { Updater.currentVersion(context) }
    LaunchedEffect(result) { if (result == UP_TO_DATE) { delay(5000); result = null } }

    Page("Settings", { m.back() }) {
        Card("GitHub") {
            Press(Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = Flat, onClick = { m.open(Screen.ACCOUNT) }) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Account and blocked words", style = T.Strong)
                        Text("Signed in as ${m.session?.login.orEmpty()}", style = T.Caption)
                    }
                    Icon(Glyph.CHEVRON, C.Text)
                }
            }
        }
        Card("Accent color") {
            AccentSwatches.chunked(4).forEach { row ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    row.forEach { (name, col) ->
                        val on = C.picked == col
                        Press(Modifier.size(48.dp), shape = RoundedCornerShape(24.dp), label = "Accent color, $name" + if (on) ", selected" else "", onClick = { m.setAccent(col) }) {
                            Box(Modifier.size(46.dp).then(if (on) Modifier.border(2.dp, C.Text, CircleShape) else Modifier), contentAlignment = Alignment.Center) {
                                Box(Modifier.size(36.dp).clip(CircleShape).background(col))
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Press(Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = Flat, label = "Vibrate on press, " + if (Feel.vibrate) "on" else "off", onClick = { m.setVibrate(!Feel.vibrate) }) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Vibrate on press", style = T.Body.copy(fontSize = 15.sp), modifier = Modifier.weight(1f))
                    Switch(Feel.vibrate)
                }
            }
        }
        Card("Feedback & bugs") {
            Press(Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = Flat, onClick = { m.open(Screen.FEEDBACK) }) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Send feedback, report a bug, or suggest a feature", style = T.Body.copy(fontWeight = FontWeight.SemiBold), modifier = Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    Icon(Glyph.CHEVRON, C.Text)
                }
            }
        }
        // The Updates card is always last, with the version inside it.
        Card {
            SmallButton(if (checking) "Checking..." else "Check for updates", Modifier.fillMaxWidth(), enabled = !checking, accent = true) {
                checking = true; result = null
                scope.launch {
                    val outcome = withContext(Dispatchers.IO) { Updater.checkDetailed(version) }
                    checking = false
                    when (outcome) {
                        is Updater.CheckOutcome.Newer -> { result = "Version ${outcome.info.versionName} is available."; ManualUpdate.offer = outcome.info }
                        Updater.CheckOutcome.UpToDate -> result = UP_TO_DATE
                        Updater.CheckOutcome.Unavailable -> result = "Couldn't check right now. Try again later."
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth()) {
                Text("Version $version", style = T.Caption, modifier = Modifier.weight(1f))
                result?.let { Text(it, style = T.Caption, textAlign = TextAlign.End) }
            }
        }
    }
}

private const val UP_TO_DATE = "You're up to date."

@Composable
fun FeedbackScreen(m: Model) {
    val context = LocalContext.current
    val c = remember { Feedback.context(context) }
    var text by rememberSaveable { mutableStateOf("") }
    Page("Feedback", { m.back() }) {
        Card {
            Text("Tell us what is on your mind: a bug, an idea, or general feedback. Reports may become public issues on GitHub, so leave out personal details.", style = T.Caption)
            Spacer(Modifier.height(10.dp))
            Field(text, { text = it.take(3000) }, "Your message", lines = 4)
        }
        Card("What will be sent") { Text(Feedback.preview(text, c), style = T.Caption) }
        Card("GitHub issue") {
            Text("Public and easiest to follow up.", style = T.Caption)
            Spacer(Modifier.height(10.dp))
            SmallButton("Open GitHub issue", Modifier.fillMaxWidth(), accent = true) { context.browse(Feedback.githubUrl(text, c)) }
        }
        Card("Private form") {
            Text("No name needed. A reply email is optional.", style = T.Caption)
            Spacer(Modifier.height(10.dp))
            SmallButton("Open private form", Modifier.fillMaxWidth(), accent = true) { context.browse(Feedback.formUrl(text, c)) }
        }
    }
}
