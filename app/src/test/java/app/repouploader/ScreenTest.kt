package app.repouploader

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration

/** Draws each screen at the owner's screen size and drives the core flow against the in-memory GitHub. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h772dp-xxhdpi", application = Application::class)
class ScreenTest {
    private object Plain : Sealer {
        override fun seal(plain: String) = plain
        override fun open(sealed: String) = sealed
    }

    private val fake = FakeGitHub()
    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun model(signedIn: Boolean, blocked: BlockedSettings = BlockedSettings()): Model {
        val store = Store(app, Plain)
        store.session = if (signedIn) Session("t", null, 0, "me", 7, true) else null
        store.blocked = blocked
        store.lastRepo = "me/demo"
        store.repos = listOf("demo", "website", "notes-app", "recipes").map { Repo("me/$it", "main", false, "", 23) }
        var clock = System.currentTimeMillis()
        return Model(app, store, fake, Dispatchers.Main, Dispatchers.Main, pause = { clock += it }, now = { clock })
    }

    private fun idle() = repeat(5) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500)) }

    private fun shoot(m: Model, name: String) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContentView(ComposeView(activity).apply { setContent { AppTheme { Root(m) } } })
        idle()
        val v = activity.window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(b))
        // Layout runs on draw here, so anything that reacts to measured sizes needs a second pass.
        idle()
        b.eraseColor(0)
        v.draw(Canvas(b))
        val dir = File(System.getProperty("renderDir") ?: "build/renders").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        controller.pause().stop().destroy()
    }

    private fun share(m: Model, name: String, text: String) {
        val f = File(app.cacheDir, "in").apply { writeText(text) }
        val uri = Uri.parse("content://other.app/$name")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { f.inputStream() }
        m.take(listOf(uri), fromShare = true)
        idle()
    }

    @Test fun launcherIcon() {
        val icon = app.getDrawable(R.mipmap.ic_launcher)!!
        val b = Bitmap.createBitmap(432, 432, Bitmap.Config.ARGB_8888)
        icon.setBounds(0, 0, 432, 432)
        icon.draw(Canvas(b))
        val dir = File(System.getProperty("renderDir") ?: "build/renders").apply { mkdirs() }
        File(dir, "launcher.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun setupCodeAccountSettings() {
        val out = model(false)
        assertEquals(Screen.SETUP, out.screen)
        shoot(out, "setup")
        out.open(Screen.TOKEN); shoot(out, "token")
        out.back(); out.startSignIn(); idle(); shoot(out, "code"); out.back()
        val m = model(true, BlockedSettings(true, listOf("Main St", "Anytown"), "BLOCK\ta\tb\tzzzz\n", "Privacy Guard Patterns.txt"))
        m.open(Screen.SETTINGS); shoot(m, "settings")
        m.open(Screen.ACCOUNT); shoot(m, "account")
    }

    @Test fun shareFileThenPublish() {
        fake.existing = "one\ntwo\n"
        val m = model(true, BlockedSettings(true, listOf("Anytown")))
        share(m, "release-notes.md", "one\nTWO\nthree\n")
        assertEquals("release-notes.md", m.files.single().name)
        assertEquals("2 lines added, 1 removed", m.preview?.single()?.summary)
        assertTrue(m.checked && m.hits.isEmpty())
        shoot(m, "main")
        m.pop = Pop.REPO; shoot(m, "picker"); m.pop = Pop.NONE
        m.open(Screen.CHANGES); shoot(m, "changes"); m.back()
        fake.checkConclusion = "success"
        assertTrue(fake.log.none { it.startsWith("POST") })
        m.publish()
        repeat(20) { idle() }
        shadowOf(Looper.getMainLooper()).idle()
        for (i in 0 until 100) { if (m.task is Task.Done || m.task is Task.Failed) break; Thread.sleep(200); idle() }
        assertTrue(m.task.toString(), m.task is Task.Done)
        shoot(m, "published")
    }

    @Test fun sharedWorkflowFileFillsInFolderAndBranch() {
        val m = model(true)
        share(m, "publish-x.yml", "name: Publish\non:\n  push:\n    branches: [upload-x]\njobs:\n  a:\n    runs-on: ubuntu-latest\n")
        assertEquals(Pop.REPO, m.pop)
        m.pop = Pop.NONE; idle()
        assertTrue(m.workflowFile)
        assertEquals(".github/workflows", m.folder)
        assertEquals("upload-x", m.branch)
        shoot(m, "workflow-file")
        share(m, "notes.txt", "hello")
        m.setTargetFolder(".github/workflows"); idle()
        assertTrue(!m.workflowFile && m.approved?.workflow == true)
        shoot(m, "workflow-folder")
        assertTrue(fake.log.none { it.startsWith("POST") })
    }

    @Test fun aDroppedConnectionDoesNotLoseTheSignIn() {
        fake.userDrops = 2
        val m = model(false)
        m.useToken("t")
        repeat(4) { idle() }
        assertEquals(m.signInError, Screen.MAIN, m.screen)
    }

    @Test fun aRepositoryRefreshKeepsTheWorkflowTarget() {
        val m = model(true)
        share(m, "publish-x.yml", "name: Publish\non:\n  push:\n    branches: [upload-x]\njobs:\n  a:\n    runs-on: ubuntu-latest\n")
        m.loadRepos(); idle()
        assertTrue(fake.log.any { it.endsWith("/repositories") })
        assertEquals(".github/workflows", m.folder)
        assertEquals("upload-x", m.branch)
        assertEquals(".github/workflows/publish-x.yml", m.preview?.single()?.path)

        // A real change to the repository resets the folder, so the workflow is aimed again.
        fake.defaultBranch = "trunk"
        m.loadRepos(); idle()
        assertEquals("trunk", m.repo?.defaultBranch)
        assertEquals(".github/workflows", m.folder)
    }

    @Test fun releaseIsReviewedBeforeAnythingIsWritten() {
        val m = model(true)
        share(m, "app-1.0.apk", "x")
        m.setTab(Mode.RELEASE); m.tag = "v1"; m.notes = "First version."; idle()
        m.reviewRelease(); idle()
        assertEquals(Pop.CONFIRM_RELEASE, m.pop)
        assertEquals("base0", m.releasePlan?.base)
        assertTrue(fake.log.none { it.startsWith("POST") })
        shoot(m, "confirm-release")
        m.publishRelease(); idle()
        assertTrue(m.task.toString(), m.task is Task.Done)
        shoot(m, "release-done")
    }

    @Test fun newBlockedWordsDuringATokenRefreshStopTheBrowse() {
        val store = Store(app, Plain)
        store.session = Session("old", "r", 1, "me", 7, true)
        store.lastRepo = "me/demo"
        store.repos = listOf(Repo("me/demo", "main", false, "", 23))
        val m = Model(app, store, fake, Dispatchers.Main, Dispatchers.Main)
        fake.onTokenRefresh = { m.saveBlocked(BlockedSettings(true, listOf("Anytown"))) }
        m.browse("")
        idle()
        assertTrue(fake.log.toString(), fake.log.none { it.contains("/contents/") })
    }

    @Test fun blockedWordsAndOtherTabs() {
        val m = model(true, BlockedSettings(true, listOf("Anytown")))
        share(m, "notes.txt", "Meet in Anytown\n")
        assertEquals(1, m.hits.size)
        shoot(m, "blocked")
        m.setTab(Mode.RELEASE); m.tag = "v1.0"; idle(); shoot(m, "release")
        m.setTab(Mode.WORKFLOW); idle(); m.selectWorkflow(m.workflows!!.single()); idle(); shoot(m, "workflow")
        assertEquals("Release", m.workflow?.name)
    }
}
