package org.hermesmobile.app

import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The companion grants actual URI permissions. No image bytes or real account are involved. */
class MainMessengerGrantRestartTest {
    @get:Rule(order = 0) val credentials = CredentialFixtureRule()
    @get:Rule(order = 1) val updates = UpdateFixtureRule()
    // Queue effect continuations on the Compose test scheduler. The legacy rule can
    // resume the MIME check on its IO worker during initial dialog composition.
    @get:Rule(order = 2) val compose = createAndroidComposeRule<MainActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val vm get() = ViewModelProvider(compose.activity)[HermesViewModel::class.java]
    private val intake get() = ViewModelProvider(compose.activity)[MainShareIntake::class.java]
    private val control = Uri.parse("content://org.hermesmobile.app.test.images")
    private val confirm = "main-messenger-share-confirm"
    private val cancel = "main-messenger-share-cancel"

    private fun call(method: String, uri: Uri? = null) =
        checkNotNull(context.contentResolver.call(control, method, uri?.lastPathSegment, null))

    private fun granted(uri: Uri) = context.checkUriPermission(uri, Process.myPid(), Process.myUid(),
        Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED

    private fun deliver(first: Uri, second: Uri? = null, mime: String = "image/png", caption: String? = null) {
        val intent = Intent(if (second == null) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE)
            .setComponent(ComponentName(context.packageName, MESSENGER_SHARE_ALIAS))
            .setType(mime)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val clip = ClipData.newRawUri("fixture", first)
        if (second == null) intent.putExtra(Intent.EXTRA_STREAM, first)
        else {
            clip.addItem(ClipData.Item(second))
            intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(first, second))
        }
        caption?.let { intent.putExtra(Intent.EXTRA_TEXT, it) }
        intent.clipData = clip
        compose.runOnUiThread { compose.activity.startActivity(intent) }
    }

    private fun ready(tag: String): SemanticsNodeInteraction {
        val match = hasTestTag(tag) and isEnabled()
        compose.waitUntil(15_000) {
            compose.onAllNodes(match).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
        return compose.onNode(match)
    }

    @Test fun losingOneGrantAfterRecreationRejectsTheWholeOfferAndAValidRetapStillNeedsReview() {
        connectedShare { first, second ->
            deliver(first, second)
            ready(cancel).assertIsDisplayed()
            val original = checkNotNull(intake.offer)
            assertEquals(listOf(first, second), original.share?.files)
            deliver(first)
            compose.waitUntil(10_000) { intake.conflict }
            ready(confirm).performClick()
            ready(cancel).assertIsDisplayed()
            assertSame(original, intake.offer)
            compose.activityRule.scenario.recreate()
            ready(cancel).assertIsDisplayed()
            assertSame(original, intake.offer)
            call("share-revoke", second)
            assertTrue(granted(first))
            assertFalse(granted(second))
            ready(confirm).performClick()
            compose.waitUntil(10_000) { intake.offer?.let { it.share == null && it.profile == null } == true }
            compose.onNodeWithTag(cancel).assertDoesNotExist()
            ready(confirm).performClick()
            assertNull(intake.offer)
            compose.activityRule.scenario.recreate()
            ready("nav-home").assertIsSelected()
            assertNull(intake.offer)
            compose.onNodeWithTag(confirm).assertDoesNotExist()
            compose.onNodeWithTag("messenger-conversations").assertDoesNotExist()

            deliver(first)
            ready(cancel).performClick()
            assertNull(intake.offer)
            deliver(first)
            ready(cancel).assertIsDisplayed()
            ready(confirm).performClick()
            ready("messenger-new").performClick()
            ready("messenger-share-review").assertIsDisplayed()
            ready("messenger-share-discard").performClick()
            compose.onNodeWithTag("messenger-share-review").assertDoesNotExist()
            assertNull(vm.imageDraft.value)
            assertTrue(vm.draft.value.isEmpty())
        }
    }

    @Test fun externalDocumentReviewShowsLimitsAndRejectsAnImageDisguisedAsText() {
        connectedShare { first, _ ->
            // The real companion grant resolves to image/png despite the share envelope.
            deliver(first, mime = "text/markdown")
            ready(cancel).assertIsDisplayed()
            assertEquals(first, intake.offer?.share?.document)
            ready(confirm).performClick()
            ready("messenger-new").performClick()
            // Wait for the new conversation to be visible before clicking its review.
            ready("messenger-compose").assertIsDisplayed()
            ready("messenger-share-review").assertIsDisplayed().performClick()
            val prefs = vm.preferences.value
            val dialog = hasAnyAncestor(isDialog())
            val address = dialog and hasText(prefs.url)
            val title = dialog and hasText(Words.NewChat.localized(prefs))
            val error = dialog and hasText(OutgoingWords.FileError.localized(prefs))
            // The dialog and the asynchronous file verdict arrive separately.
            compose.waitUntil(10_000) {
                compose.onAllNodes(address).fetchSemanticsNodes().size == 1 &&
                    compose.onAllNodes(title).fetchSemanticsNodes().size == 1
            }
            compose.onNode(address).assertExists()
            compose.onNode(title).assertExists()
            compose.waitUntil(10_000) { compose.onAllNodes(error).fetchSemanticsNodes().size == 1 }
            compose.onNode(dialog and hasText(OutgoingWords.Supported.localized(prefs))).performScrollTo().assertIsDisplayed()
            compose.onNode(error).performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("messenger-share-add").assertIsNotEnabled()
            compose.onNode(dialog and hasText(Words.Cancel.localized(prefs))).performClick()
            ready("messenger-share-discard").performClick()
            compose.onNodeWithTag("messenger-share-review").assertDoesNotExist()
            compose.onNodeWithTag("messenger-send").assertIsNotEnabled()
            assertNull(vm.imageDraft.value)
            assertTrue(vm.draft.value.isEmpty())
        }
    }

    @Test fun existingApiDraftReviewsPhotosAndRejectsPrivateOnlyFilesWithoutInsertingCaptions() {
        connectedShare { first, second ->
            ready("home-messenger").performScrollTo().performClick()
            ready("messenger-new").performClick()
            val draft = "Keep the original API draft"
            val caption = "Share this only with the file"
            ready("messenger-compose").performTextReplacement(draft)
            ready("messenger-send")
            val prefs = vm.preferences.value
            val dialog = hasAnyAncestor(isDialog())
            for (mime in listOf("image/png", "application/pdf", "audio/wav", "video/mp4", "*/*")) {
                val next = second.takeIf { mime == "*/*" }
                deliver(first, next, mime, caption)
                ready(cancel)
                val share = checkNotNull(intake.offer?.share)
                assertEquals(listOfNotNull(first, next), share.files)
                assertEquals(mime, share.type)
                assertEquals(caption, share.text)
                ready(confirm).performClick()
                ready("messenger-share-review").performClick()
                compose.onNode(dialog and hasText(prefs.url)).assertExists()
                compose.onNode(dialog and hasText(Words.NewChat.localized(prefs))).assertExists()
                if (mime == "image/png") {
                    compose.onNode(dialog and hasText(OutgoingWords.Photos.localized(prefs), substring = true))
                        .performScrollTo().assertIsDisplayed()
                    compose.onNode(dialog and hasText(caption)).performScrollTo().assertIsDisplayed()
                    ready("messenger-share-add").assertIsEnabled()
                } else {
                    compose.onNode(dialog and hasText(OutgoingFileWords.PrivateOnly.localized(prefs)))
                        .performScrollTo().assertIsDisplayed()
                    compose.onNodeWithTag("messenger-share-add").assertIsNotEnabled()
                    compose.onNodeWithText(caption).assertDoesNotExist()
                }
                compose.onNode(dialog and hasText(Words.Cancel.localized(prefs))).performClick()
                compose.onNodeWithTag("messenger-send", useUnmergedTree = true).assertIsNotEnabled()
                ready("messenger-share-discard").performClick()
                ready("messenger-compose").assertTextContains(draft)
                ready("messenger-send").assertIsEnabled()
                assertNull(vm.imageDraft.value)
            }
            ready("messenger-compose").performTextClearance()
        }
    }

    private fun connectedShare(checkShare: (Uri, Uri) -> Unit) {
        val token = credentials.uniqueToken("share-restart")
        val writes = AtomicInteger()
        val issued = mutableListOf<Uri>()
        fun grant() = Uri.parse(checkNotNull(call("share-grant").getString("uri"))).also { issued.add(it) }
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method != "GET") {
                        writes.incrementAndGet()
                        return MockResponse().setResponseCode(405)
                    }
                    if (request.getHeader("Authorization") != "Bearer $token") return MockResponse().setResponseCode(401)
                    val body = when (request.requestUrl?.encodedPath) {
                        "/fixture/v1/capabilities" -> """{"features":{"session_resources":true,"session_chat":true}}"""
                        "/fixture/api/jobs" -> """{"jobs":[]}"""
                        "/fixture/api/sessions" -> """{"data":[],"has_more":false}"""
                        else -> return MockResponse().setResponseCode(404)
                    }
                    return MockResponse().setHeader("Content-Type", "application/json").setBody(body)
                }
            }
            try {
                compose.waitUntil(15_000) { vm.preferences.value.demo && !vm.connecting.value }
                val address = server.url("fixture/").toString()
                compose.runOnUiThread { vm.configure(address, token, true) }
                // The connection result and persisted preferences use separate flows.
                compose.waitUntil(15_000) {
                    val prefs = vm.preferences.value
                    vm.connectionStatus.value == "connected" && !vm.connecting.value &&
                        !prefs.demo && prefs.url == address
                }
                val first = grant()
                val second = grant()
                val opens = call("share-check").getInt("opens")
                assertTrue(granted(first) && granted(second))
                checkShare(first, second)
                assertEquals(0, writes.get())
                assertEquals(opens, call("share-check").getInt("opens", -1))
            } finally {
                issued.forEach { call("share-revoke", it) }
                compose.runOnUiThread { vm.forgetServer() }
                compose.waitUntil(15_000) { vm.preferences.value.demo && !vm.connecting.value }
            }
        }
    }
}
