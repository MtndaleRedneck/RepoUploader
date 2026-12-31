package app.repouploader

import android.content.Context
import android.os.Build
import java.net.URLEncoder

private const val FORM = "https://docs.google.com/forms/d/e/1FAIpQLSesddD8Vw4WrW9YK3lObC0ZBNBb5Qy6AavVTS3NbTMh3z-R-g/viewform?usp=pp_url"
const val REPO_ISSUES = "https://github.com/MtndaleRedneck/RepoUploader/issues"
private const val MAX_TEXT = 3000
private const val MAX_ENCODED = 4500

data class FeedbackContext(val appVersion: String, val androidVersion: String, val phoneModel: String, val display: String = "")

/** A prefilled report the user reviews and sends in the browser. Nothing is sent by the app itself. */
object Feedback {
    fun clean(text: String): String {
        var t = text.trim().take(MAX_TEXT)
        while (t.isNotEmpty() && enc(t).length > MAX_ENCODED) t = t.dropLast(50).trimEnd()
        return t
    }

    private fun details(c: FeedbackContext) = "App version: ${c.appVersion}\nAndroid version: ${c.androidVersion}\nPhone model: ${c.phoneModel}" + if (c.display.isEmpty()) "" else "\nDisplay: ${c.display}"

    fun preview(text: String, c: FeedbackContext) = "Message:\n${clean(text).ifEmpty { "(nothing written yet)" }}\n\n${details(c)}"

    fun githubUrl(text: String, c: FeedbackContext): String {
        val t = clean(text)
        val title = "Feedback: " + t.lineSequence().firstOrNull().orEmpty().take(60)
        return "$REPO_ISSUES/new?title=${enc(title)}&body=${enc("$t\n\n---\n${details(c)}")}"
    }

    /** The private form, prefilled. Opening it sends these fields to Google; the form is filed only on Submit. */
    fun formUrl(text: String, c: FeedbackContext) = "$FORM&entry.1980878269=${enc(clean(text) + if (c.display.isEmpty()) "" else "\n\nDisplay: ${c.display}")}&entry.857472167=${enc(c.phoneModel)}" +
        "&entry.2017214675=${enc(c.androidVersion)}&entry.446486963=${enc(c.appVersion)}"

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun display(ctx: Context): String {
        val m = ctx.resources.displayMetrics
        val d = m.densityDpi.coerceAtLeast(1) / 160f
        return "font scale %.2f, %d dpi, screen %dx%d dp (%dx%d px)".format(
            java.util.Locale.US, ctx.resources.configuration.fontScale, m.densityDpi,
            Math.round(m.widthPixels / d), Math.round(m.heightPixels / d), m.widthPixels, m.heightPixels,
        )
    }

    fun context(ctx: Context) = FeedbackContext(
        Updater.currentVersion(ctx),
        "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
        listOf(Build.MANUFACTURER, Build.MODEL).filter { it.isNotBlank() }.joinToString(" "),
        display(ctx),
    )
}
