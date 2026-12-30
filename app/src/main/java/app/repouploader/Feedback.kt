package app.repouploader

import android.content.Context
import android.os.Build
import java.net.URLEncoder

const val REPO_ISSUES = "https://github.com/MtndaleRedneck/RepoUploader/issues"
private const val MAX_TEXT = 3000
private const val MAX_ENCODED = 4500

data class FeedbackContext(val appVersion: String, val androidVersion: String, val phoneModel: String)

/** A prefilled report the user reviews and sends in the browser. Nothing is sent by the app itself. */
object Feedback {
    fun clean(text: String): String {
        var t = text.trim().take(MAX_TEXT)
        while (t.isNotEmpty() && enc(t).length > MAX_ENCODED) t = t.dropLast(50).trimEnd()
        return t
    }

    private fun details(c: FeedbackContext) = "App version: ${c.appVersion}\nAndroid version: ${c.androidVersion}\nPhone model: ${c.phoneModel}"

    fun preview(text: String, c: FeedbackContext) = "Message:\n${clean(text).ifEmpty { "(nothing written yet)" }}\n\n${details(c)}"

    fun githubUrl(text: String, c: FeedbackContext): String {
        val t = clean(text)
        val title = "Feedback: " + t.lineSequence().firstOrNull().orEmpty().take(60)
        return "$REPO_ISSUES/new?title=${enc(title)}&body=${enc("$t\n\n---\n${details(c)}")}"
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    fun context(ctx: Context) = FeedbackContext(
        Updater.currentVersion(ctx),
        "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
        listOf(Build.MANUFACTURER, Build.MODEL).filter { it.isNotBlank() }.joinToString(" "),
    )
}
