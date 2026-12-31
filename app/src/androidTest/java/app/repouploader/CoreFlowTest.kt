package app.repouploader

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.provider.MediaStore
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.*
import org.junit.Test

/** The core flow on a real Android system: stored sign-in, a shared file, preview, Publish. GitHub is in memory. */
class CoreFlowTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)

    private fun shot(name: String) {
        device.waitForIdle()
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.png")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/repouploader-check")
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
        context.contentResolver.openOutputStream(uri)!!.use { instrumentation.uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** A cold emulator can take well over 20 seconds to show its first screen. */
    private fun see(text: String) {
        var found = device.wait(Until.findObject(By.textContains(text)), 5_000)
        var tries = 0
        while (found == null && tries++ < 11) {
            // A slow emulator can put its own "isn't responding" box over the app.
            device.findObject(By.text("Wait"))?.click()
            found = device.wait(Until.findObject(By.textContains(text)), 5_000)
        }
        if (found == null) shot("failed")
        assertNotNull("Not on screen: $text", found)
    }

    private fun launchShared(fileName: String): Pair<FakeGitHub, Intent> {
        val fake = FakeGitHub().apply { existing = "one\ntwo\n" }
        val store = Store(context, KeystoreSealer())
        store.session = Session("test-token", null, 0, "me", 7, true)
        store.lastRepo = "me/demo"
        store.repos = listOf(Repo("me/demo", "main", false, "", 23))
        assertEquals("me", Store(context, KeystoreSealer()).session?.login)
        var clock = System.currentTimeMillis()
        instrumentation.runOnMainSync {
            (context.applicationContext as App).model = Model(context.applicationContext, store, fake, pause = { clock += it }, now = { clock })
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/markdown")
        }
        val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)!!
        context.contentResolver.openOutputStream(uri)!!.use { it.write("one\nTWO\nthree\n".toByteArray()) }

        val intent = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/markdown")
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return fake to intent
    }

    /** A shared file opens the repository list, the one thing to choose. */
    private fun pickRepo() {
        see("Search your repositories")
        var row = device.wait(Until.findObject(By.text("demo")), 5_000)
        var tries = 0
        while (row == null && tries++ < 5) {
            // A slow emulator can put its own "isn't responding" box over the list.
            device.findObject(By.text("Wait"))?.click()
            row = device.wait(Until.findObject(By.text("demo")), 5_000)
        }
        if (row == null) shot("failed-no-row")
        assertNotNull("No repository row", row)
        row.click()
        device.wait(Until.gone(By.textContains("Search your repositories")), 10_000)
    }

    private fun swipeToEndOfList() {
        var tries = 0
        while (tries++ < 8 && device.wait(Until.hasObject(By.textContains("Scroll to the end")), 2_000)) {
            val x = device.displayWidth / 2
            device.swipe(x, device.displayHeight * 2 / 3, x, device.displayHeight / 3, 60)
            device.waitForIdle()
        }
        device.waitForIdle()
    }

    @Test fun aLongReleaseMustBeReadToTheEnd() {
        val (fake, intent) = launchShared("change-log.md")
        ActivityScenario.launch<MainActivity>(intent).use {
            pickRepo()
            see("change-log.md")
            instrumentation.runOnMainSync {
                val m = (context.applicationContext as App).model
                m.setTab(Mode.RELEASE); m.tag = "v1"; m.notes = (1..60).joinToString("\n") { n -> "Change $n" }
            }
            see("Review release")
            device.findObject(By.text("Review release")).click()
            see("Check the draft release")
            see("Scroll to the end")
            device.findObject(By.text("Create draft release")).click()
            device.waitForIdle()
            assertTrue(fake.log.none { line -> line.startsWith("POST") })
            shot("4-long-list")
            swipeToEndOfList()
            // Reading it all is not enough: the early-publish warning has to be accepted too.
            device.findObject(By.text("Create draft release")).click()
            device.waitForIdle()
            assertTrue(fake.log.none { line -> line.startsWith("POST") })
            device.findObject(By.text("I understand it could be published early")).click()
            device.waitForIdle()
            shot("4-agreed")
            device.findObject(By.text("Create draft release")).click()
            see("Draft release ready")
            shot("5-draft")
        }
    }

    @Test fun signingOutAsksFirst() {
        val (_, intent) = launchShared("notes.md")
        ActivityScenario.launch<MainActivity>(intent).use {
            pickRepo()
            instrumentation.runOnMainSync { (context.applicationContext as App).model.open(Screen.SETTINGS) }
            see("Accent color"); shot("6-settings")
            instrumentation.runOnMainSync { val m = (context.applicationContext as App).model; m.open(Screen.ACCOUNT) }
            see("Sign out")
            device.findObject(By.text("Sign out")).click()
            see("Sign out?"); shot("8-sign-out")
            device.findObject(By.text("Cancel")).click()
            see("Sign out")
        }
    }

    @Test fun shareAFileAndPublishIt() {
        val (fake, intent) = launchShared("release-notes.md")
        ActivityScenario.launch<MainActivity>(intent).use {
            pickRepo()
            see("release-notes.md")
            see("lines added")
            shot("1-preview")
            device.findObject(By.text("Upload and merge")).click()
            see("Merged into main")
            shot("3-published")
        }
        assertFalse(fake.log.any { it.startsWith("PATCH") })
    }
}
