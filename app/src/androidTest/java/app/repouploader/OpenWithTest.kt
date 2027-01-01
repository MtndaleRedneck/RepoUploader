package app.repouploader

import android.content.Intent
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

/** What Android's "Open with" list offers this app for. */
class OpenWithTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun offered(type: String): Boolean {
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://someone.files/1"), type)
            .addCategory(Intent.CATEGORY_DEFAULT).setPackage(context.packageName)
        return context.packageManager.queryIntentActivities(intent, 0).isNotEmpty()
    }

    @Test fun neverForInstallFiles() {
        for (type in listOf("application/vnd.android.package-archive", "application/octet-stream", "application/zip", "image/png"))
            assertFalse(type, offered(type))
    }

    @Test fun stillForTextWorkflowAndPatchFiles() {
        for (type in listOf("text/plain", "text/markdown", "text/x-diff", "text/yaml", "application/yaml", "application/x-yaml", "application/json"))
            assertTrue(type, offered(type))
    }
}
