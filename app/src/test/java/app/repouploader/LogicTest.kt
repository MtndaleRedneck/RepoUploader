package app.repouploader

import org.junit.Assert.*
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class LogicTest {
    @get:org.junit.Rule val tmp = TemporaryFolder()

    private val repo = Repo("me/demo", "main", false, "", 23)
    private val me = Session("t", null, 0, "me", 7, true)

    private fun file(name: String, text: String) = Picked(name, tmp.newFile().apply { writeText(text) })

    private fun publisher(f: FakeGitHub, rules: List<Rule> = emptyList()): Publisher {
        var clock = 0L
        return Publisher(GitHub(f) { "t" }, { me }, { rules }, pause = { clock += it }, now = { clock })
    }

    @Test fun uploadOpensPrOnReviewedBaseAndVerifiesChecksWithoutDirectMerge() {
        val f = FakeGitHub()
        val pub = publisher(f)
        val steps = mutableListOf<Step>()
        val plan = pub.prepare(repo, "docs", listOf(file("a.md", "hello\n")))
        val result = pub.upload(plan) { step, _ -> steps += step }
        assertEquals("https://github.com/me/demo/pull/4", result.url)
        assertTrue(steps.containsAll(listOf(Step.PULL_REQUEST, Step.CHECKS)))
        assertTrue(f.log.indexOf("POST /repos/me/demo/git/refs") < f.log.indexOf("POST /repos/me/demo/pulls"))
        assertTrue(f.log.none { it.startsWith("DELETE") || it.startsWith("PATCH") })
        val commit = f.bodies.getValue("POST /repos/me/demo/git/commits")
        assertTrue(commit.contains("7+me@users.noreply.github.com"))
        assertTrue(commit.contains("Add a.md"))
    }

    @Test fun fileContentsAreSentAsValidBase64() {
        val text = "line\n".repeat(20_000)
        var sent = ""
        val gh = GitHub(Transport { req -> sent = req.file!!.readText(); Res(201, """{"sha":"abc"}""") }) { "t" }
        assertEquals("abc", gh.blob("me/demo", tmp.newFile().apply { writeText(text) }))
        val json = org.json.JSONObject(sent)
        assertEquals("base64", json.getString("encoding"))
        assertEquals(text, String(java.util.Base64.getDecoder().decode(json.getString("content"))))
    }

    @Test fun failedCheckLeavesPrOpen() {
        val f = FakeGitHub().apply { checkConclusion = "failure" }
        val pub = publisher(f)
        val plan = pub.prepare(repo, "", listOf(file("a.md", "x")))
        val e = assertThrows(Stop::class.java) { pub.upload(plan) { _, _ -> } }
        assertEquals("https://github.com/me/demo/pull/4", e.url)
        assertFalse(f.log.any { it.startsWith("PATCH") || it.startsWith("DELETE") })
    }

    @Test fun movedMainRequiresANewPreview() {
        val f = FakeGitHub()
        val pub = publisher(f)
        val plan = pub.prepare(repo, "", listOf(file("a.md", "x")))
        f.base = "new-base"
        assertThrows(PreviewChanged::class.java) { pub.upload(plan) { _, _ -> } }
        assertTrue(f.log.none { it.startsWith("POST") })
    }

    @Test fun missingOrInaccessibleChecksFailClosed() {
        for (f in listOf(FakeGitHub().apply { runs = 0 }, FakeGitHub().apply { canReadChecks = false })) {
            val pub = publisher(f)
            val plan = pub.prepare(repo, "", listOf(file("a.md", "x")))
            val e = assertThrows(Stop::class.java) { pub.upload(plan) { _, _ -> } }
            assertEquals("https://github.com/me/demo/pull/4", e.url)
            assertTrue(f.log.none { it.startsWith("PATCH") || it.startsWith("DELETE") })
        }
    }

    @Test fun aRequiredCheckThatNeverReportsBlocksSuccess() {
        val f = FakeGitHub().apply { requiredCheck = "slow" }
        val pub = publisher(f)
        val plan = pub.prepare(repo, "", listOf(file("a.md", "x")))
        assertThrows(Stop::class.java) { pub.upload(plan) { _, _ -> } }
    }

    @Test fun aLinkIsNeverReplaced() {
        val f = FakeGitHub().apply { existing = "target"; existingName = "a.md"; existingMode = "120000" }
        assertThrows(Stop::class.java) { publisher(f).prepare(repo, "", listOf(file("a.md", "x"))) }
        assertTrue(f.log.none { it.startsWith("POST") })
    }

    @Test fun anExistingTagIsNeverReused() {
        val f = FakeGitHub().apply { tagSha = "older" }
        assertThrows(Stop::class.java) { publisher(f).prepareRelease(repo, "v1", "", "n", listOf(file("a.apk", "x"))) }
        assertTrue(f.log.none { it.startsWith("POST") })
    }

    @Test fun blockedWordStopsBeforeAnythingIsSent() {
        val f = FakeGitHub()
        val rules = Blocked.wordRules(listOf("Main St"))
        val e = assertThrows(BlockedFound::class.java) { publisher(f, rules).prepare(repo, "", listOf(file("a.md", "ok\nmeet at main st\n"))) }
        assertEquals(Hit("a.md", 2, "Main St"), e.hits.single())
        assertTrue(f.log.isEmpty())
        assertThrows(BlockedFound::class.java) { publisher(f, rules).prepareRelease(repo, "v1", "", "see Main St", emptyList()) }
    }

    @Test fun releaseStaysDraftUntilFilesAreIn() {
        val f = FakeGitHub()
        val pub = publisher(f)
        val plan = pub.prepareRelease(repo, "v1", "", "notes", listOf(file("a.apk", "x")))
        assertEquals("base0", plan.base)
        assertTrue(f.log.none { it.startsWith("POST") })
        val url = pub.release(plan) {}
        val i = f.log.indexOf("POST /repos/me/demo/releases/9/assets")
        assertTrue(i > f.log.indexOf("POST /repos/me/demo/releases"))
        assertTrue(f.log.none { it.startsWith("PATCH") })
        assertEquals("https://github.com/me/demo/releases/tag/untagged-1", url)
        assertTrue(f.bodies.getValue("POST /repos/me/demo/releases").contains("\"draft\":true"))
    }

    @Test fun aBranchThatMovedAfterReviewStopsTheRelease() {
        val f = FakeGitHub()
        val pub = publisher(f)
        val plan = pub.prepareRelease(repo, "v1", "", "n", listOf(file("a.apk", "x")))
        f.base = "new-base"
        assertThrows(Stop::class.java) { pub.release(plan) {} }
        assertTrue(f.log.none { it.startsWith("POST") })
    }

    @Test fun aRenamedAssetOrMovedTagMeansNotReady() {
        for (f in listOf(FakeGitHub().apply { renameAssets = true }, FakeGitHub())) {
            val pub = publisher(f)
            val plan = pub.prepareRelease(repo, "v1", "", "n", listOf(file("a.apk", "x")))
            if (!f.renameAssets) {
                // Someone else makes the tag while the draft is being filled.
                val moving = Publisher(GitHub(Transport { req -> f.send(req).also { if (req.url.contains("/assets?name=")) f.tagSha = "other" } }) { "t" }, { me }, { emptyList() })
                assertThrows(Stop::class.java) { moving.release(plan) {} }
            } else assertThrows(Stop::class.java) { pub.release(plan) {} }
        }
    }

    @Test fun publishingWhileItFillsStopsTheRemainingUploads() {
        val f = FakeGitHub().apply { publishedAfter = 1 }
        val pub = publisher(f)
        val plan = pub.prepareRelease(repo, "v1", "", "n", listOf(file("a.apk", "x"), file("b.apk", "y")))
        val e = assertThrows(Stop::class.java) { pub.release(plan) {} }
        assertEquals(Publisher.PUBLISHED_EARLY, e.message)
        assertEquals(1, f.log.count { it == "POST /repos/me/demo/releases/9/assets" })
    }

    @Test fun anEarlyPublishIsReportedEvenIfTheFileListCannotBeRead() {
        val f = FakeGitHub().apply { publishedAfter = 1; failAssetList = true }
        val pub = publisher(f)
        val plan = pub.prepareRelease(repo, "v1", "", "n", listOf(file("a.apk", "x")))
        val e = assertThrows(Stop::class.java) { pub.release(plan) {} }
        assertEquals(Publisher.PUBLISHED_EARLY, e.message)
    }

    @Test fun aFailureWhileFillingKeepsTheDraftLink() {
        val f = FakeGitHub()
        val plan = publisher(f).prepareRelease(repo, "v1", "", "n", listOf(file("a.apk", "x")))
        val changing = Publisher(GitHub(Transport { req -> f.send(req).also { if (req.method == "POST" && req.url.endsWith("/releases")) f.repoPrivate = true } }) { "t" }, { me }, { emptyList() })
        val e = assertThrows(Stop::class.java) { changing.release(plan) {} }
        assertEquals("https://github.com/me/demo/releases/tag/untagged-1", e.url)
        assertTrue(e.message!!.contains("partly filled"))
    }

    @Test fun aFailedFileUploadStopsAtOnceAndSaysSo() {
        val f = FakeGitHub().apply { failUpload = true }
        val pub = publisher(f)
        val plan = pub.prepareRelease(repo, "v1", "", "n", listOf(file("a.apk", "x"), file("b.apk", "y")))
        val e = assertThrows(Stop::class.java) { pub.release(plan) {} }
        assertTrue(e.message!!, e.message!!.startsWith("Uploading a.apk did not finish.") && e.message!!.endsWith(Publisher.PARTLY))
        assertEquals("https://github.com/me/demo/releases/tag/untagged-1", e.url)
        assertEquals(1, f.log.count { it == "POST /repos/me/demo/releases/9/assets" })
    }

    @Test fun aPrivateRepositoryWithoutRulesetsStillUploads() {
        val f = FakeGitHub().apply { repoPrivate = true; rulesDenied = "Upgrade to GitHub Pro or make this repository public to enable this feature." }
        val pub = publisher(f)
        val plan = pub.prepare(repo.copy(isPrivate = true), "", listOf(file("a.md", "x")))
        assertEquals("https://github.com/me/demo/pull/4", pub.upload(plan) { _, _ -> }.url)
    }

    @Test fun anyOtherRefusalToListRulesStops() {
        val f = FakeGitHub().apply { repoPrivate = true; rulesDenied = "Resource not accessible by integration" }
        val pub = publisher(f)
        val plan = pub.prepare(repo.copy(isPrivate = true), "", listOf(file("a.md", "x")))
        assertThrows(Stop::class.java) { pub.upload(plan) { _, _ -> } }
    }

    @Test fun releaseNamesWithSpacesAreRefusedBeforeSending() {
        val f = FakeGitHub()
        assertThrows(Stop::class.java) { publisher(f).prepareRelease(repo, "v1", "", "n", listOf(file("my app.apk", "x"))) }
        assertTrue(f.log.isEmpty())
    }

    @Test fun aRepositoryThatChangedAfterThePreviewGetsNothing() {
        for (change in listOf<(FakeGitHub) -> Unit>({ it.repoPrivate = true }, { it.defaultBranch = "trunk" })) {
            val f = FakeGitHub()
            val pub = publisher(f)
            val plan = pub.prepare(repo, "", listOf(file("a.md", "x")))
            change(f)
            assertThrows(Stop::class.java) { pub.upload(plan) { _, _ -> } }
            assertTrue(f.log.none { it.startsWith("POST") })
        }
    }

    @Test fun aPullRequestThatFailsAfterTheBranchPointsAtTheBranch() {
        val f = FakeGitHub().apply { failPr = true }
        val pub = publisher(f)
        val plan = pub.prepare(repo, "", listOf(file("a.md", "x")))
        val e = assertThrows(Stop::class.java) { pub.upload(plan) { _, _ -> } }
        assertTrue(e.url!!.startsWith("https://github.com/me/demo/tree/repouploader/"))
    }

    private val yml = "name: P\non:\n  push:\n    branches: [upload-x]\njobs:\n  a:\n    runs-on: ubuntu-latest\n"

    @Test fun workflowFileRunsBeforeThePullRequestAndMergesOnlyWhenAsked() {
        val f = FakeGitHub()
        val pub = publisher(f)
        val plan = pub.prepare(repo, ".github/workflows", listOf(file("p.yml", yml))).copy(branch = "upload-x")
        assertTrue(plan.workflow)
        val done = pub.upload(plan) { _, _ -> }
        assertTrue(f.bodies.getValue("POST /repos/me/demo/git/refs").contains("upload-x"))
        assertTrue(f.log.indexOf("GET /repos/me/demo/actions/runs") < f.log.indexOf("POST /repos/me/demo/pulls"))
        assertTrue(f.log.none { it.startsWith("PUT") })
        assertEquals("Merged into main.", pub.merge(done))
    }

    @Test fun failedWorkflowOpensNoPullRequest() {
        val f = FakeGitHub().apply { checkConclusion = "failure" }
        val pub = publisher(f)
        val plan = pub.prepare(repo, ".github/workflows", listOf(file("p.yml", yml))).copy(branch = "upload-x")
        assertThrows(Stop::class.java) { pub.upload(plan) { _, _ -> } }
        assertTrue(f.log.none { it == "POST /repos/me/demo/pulls" })
    }

    @Test fun workflowFileNamesItsBranch() {
        assertTrue(WorkflowFile.looksLike("p.yml", yml))
        assertEquals("upload-x", WorkflowFile.branch(yml, "main"))
        assertEquals("upload-x", WorkflowFile.branch("on:\n  push:\n    branches:\n      - 'upload-x' # c\njobs:\n", "main"))
        assertEquals(null, WorkflowFile.branch("on:\n  push:\n    branches: [main]\n", "main"))
        assertThrows(Stop::class.java) { Paths.branch("a b", "main") }
        assertThrows(Stop::class.java) { Paths.branch("main", "main") }
    }

    @Test fun anotherWorkflowPassingDoesNotStandInForTheUploadedOne() {
        val f = FakeGitHub().apply { otherRun = true; ownRunAfter = 1000 }
        val pub = publisher(f)
        val plan = pub.prepare(repo, ".github/workflows", listOf(file("p.yml", yml))).copy(branch = "upload-x")
        assertThrows(Stop::class.java) { pub.upload(plan) { _, _ -> } }
        assertTrue(f.log.none { it == "POST /repos/me/demo/pulls" })
    }

    @Test fun aLateRunOfTheUploadedWorkflowIsWaitedFor() {
        val f = FakeGitHub().apply { otherRun = true; ownRunAfter = 4 }
        val pub = publisher(f)
        val plan = pub.prepare(repo, ".github/workflows", listOf(file("p.yml", yml))).copy(branch = "upload-x")
        pub.upload(plan) { _, _ -> }
        assertTrue(f.log.count { it == "GET /repos/me/demo/actions/runs" } > 4)
        assertTrue(f.log.any { it == "POST /repos/me/demo/pulls" })
    }

    @Test fun aListThatRunsOverLinesIsReadWhole() {
        val on = "on:\n  push:\n    branches: [main,\n      upload-x]\n    paths: [\"src/**\",\n      \".github/**\"]\njobs:\n  a:\n"
        assertTrue(WorkflowFile.runsOnPush(on, "upload-x", listOf(".github/workflows/p.yml")))
        assertTrue(WorkflowFile.runsOnPush("on: [push\njobs:", "upload-x", emptyList()))
    }

    @Test fun aPushIsExpectedUnlessTheFileRulesItOut() {
        val own = listOf(".github/workflows/p.yml")
        fun runs(on: String) = WorkflowFile.runsOnPush("$on\njobs:\n  a:\n", "upload-x", own)
        assertTrue(runs("on: push"))
        assertTrue(runs("on: [workflow_dispatch, push]"))
        assertTrue(runs("on:\n- push"))
        assertTrue(runs("on:\n  push:\n  workflow_dispatch:"))
        assertTrue(runs("on:\n  push:\n    paths:\n      - '.github/**'"))
        assertTrue(runs("on:\n  push:\n    paths-ignore: ['docs/**']"))
        assertTrue(runs("on:\n  push:\n    branches: ['upload-*']"))
        assertTrue(runs("on:\n  push:\n    branches: *names"))
        assertTrue(!runs("on: {push: {branches: [other]}}"))
        assertTrue(!runs("on:\n  push:\n    paths:\n      - \"src/**\""))
        assertTrue(!runs("on:\n  push:\n    paths-ignore: ['.github/**']"))
        assertTrue(runs("on:\n  push:\n    paths-ignore: ['**', '!.github/**']"))
        assertTrue(runs("on:\n  push:\n    branches-ignore: ['**', '!upload-x']"))
        assertTrue(!runs("on:\n  push:\n    branches: [main]"))
        assertTrue(!runs("on:\n  push:\n    tags: ['v*']"))
        assertTrue(!runs("on:\n  pull_request:\n    branches: [upload-x]"))
        assertTrue(!runs("on: workflow_dispatch"))
    }

    @Test fun patternListImportsWithAllowLines() {
        val p = Blocked.parse("# c\nBLOCK\tx\tPhone\t\\b\\d{3}-\\d{4}\\b\nALLOW\tx\tDemo\t555-\\d{4}\nREVIEW\tx\tNamed\t(?P<n>zed)\nBLOCK\tx\tBroken\t(\nplain words\n")
        assertEquals(3, p.rules.size)
        assertEquals(listOf("plain words"), p.words)
        assertEquals(1, p.unreadable)
        assertEquals(listOf("Phone"), Blocked.scanLine("call 867-5309", p.rules))
        assertTrue(Blocked.scanLine("call 555-0100", p.rules).isEmpty())
        assertEquals(listOf("Named"), Blocked.scanLine("ZED was here", p.rules))
    }

    @Test fun unsupportedEncodingsAndBinaryFilesAreBlocked() {
        val rules = Blocked.wordRules(listOf("secretword"))
        for (bytes in listOf(byteArrayOf(0, 1), byteArrayOf(0xFF.toByte()))) {
            assertThrows(Stop::class.java) { Blocked.scanStream("f.bin", bytes.inputStream(), rules, mutableListOf()) }
        }
    }

    @Test fun diffCountsLines() {
        val d = Diff.diff("a\nb\nc\n", "a\nB\nc\nd\n")!!
        assertEquals(2, d.count { it.tag == '+' })
        assertEquals(1, d.count { it.tag == '-' })
    }

    @Test fun pathsAndGitIds() {
        assertEquals("a/b", Paths.folder("/a//b/ "))
        assertThrows(Stop::class.java) { Paths.folder("a/../b") }
        assertThrows(Stop::class.java) { Paths.folder(".git/hooks") }
        assertEquals("x.txt", Paths.fileName("../../x.txt"))
        assertEquals("ce013625030ba8dba906f756967f9e9ca394464a", blobSha(tmp.newFile().apply { writeText("hello\n") }))
    }

    @Test fun workflowsOpenOnGitHub() {
        assertEquals("https://github.com/me/demo/actions/workflows/release.yml", Workflows.page(repo, Workflow(3, "Release", ".github/workflows/release.yml")))
    }

    @Test fun deviceSignInStates() {
        var reply = """{"error":"authorization_pending"}"""
        val flow = DeviceFlow(Transport { Res(200, reply) }, now = { 1000 })
        val code = DeviceCode("d", "u", "", 5, 900)
        assertEquals(Poll.Pending, flow.poll(code))
        reply = """{"access_token":"a","refresh_token":"r","expires_in":10}"""
        assertEquals(Poll.Ok(Tokens("a", "r", 11000)), flow.poll(code))
        reply = """{"error":"bad_refresh_token"}"""
        assertNull(flow.refresh("r"))
    }

    @Test fun updateOnlyOffersNewerSignedAssetFromThisRepository() {
        fun json(tag: String, url: String) = """{"tag_name":"$tag","body":"- fix","assets":[{"name":"RepoUploader-Android-1.1.apk","size":5,"digest":"sha256:${"a".repeat(64)}","browser_download_url":"$url"}]}"""
        val good = "https://github.com/MtndaleRedneck/RepoUploader/releases/download/v1.1/RepoUploader-Android-1.1.apk"
        assertEquals("1.1", Updater.parseRelease(json("v1.1", good), "1.0")?.versionName)
        assertNull(Updater.parseRelease(json("v1.0", good), "1.0"))
        assertNull(Updater.parseRelease(json("v1.1", "https://example.com/x.apk"), "1.0"))
    }

    @Test fun repositoriesComeFromTheInstallation() {
        assertEquals(listOf("me/demo"), GitHub(FakeGitHub()) { "t" }.repositories(true).map { it.fullName })
    }
}
