package org.hermesmobile.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.hermesmobile.app.data.ImageCodec
import org.hermesmobile.app.data.ServerConfig
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Synthetic local data only. A menu choice must not open the picker or create a server write. */
class MainMessengerAttachmentTest {
    @get:Rule(order = 0) val credentials = CredentialFixtureRule()
    @get:Rule(order = 1) val updates = UpdateFixtureRule()
    @get:Rule(order = 2) val compose = createAndroidComposeRule<MainActivity>()
    private val vm get() = ViewModelProvider(compose.activity)[HermesViewModel::class.java]

    private fun ready(tag: String): SemanticsNodeInteraction {
        val target = hasTestTag(tag) and isEnabled()
        val nested = tag == "messenger-attach"
        compose.waitUntil(15_000) {
            compose.onAllNodes(target, useUnmergedTree = nested).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
        return compose.onNode(target, useUnmergedTree = nested)
    }

    private fun checkMenu() {
        ready("messenger-attach").performClick()
        val native = compose.onNodeWithTag("messenger-new-files")
        if (vm.selected.value.isEmpty()) native.assertIsNotEnabled()
        else native.assertDoesNotExist()
        compose.onNodeWithTag("messenger-create-files").assertDoesNotExist()
        val option = ready("messenger-attachment-compact")
        option.assertIsOff()
        compose.onNodeWithTag("messenger-attachment-limits").assertTextContains("1.5 MB", substring = true)
        compose.onNodeWithTag("messenger-attachment-support")
            .assertTextContains(AttachmentWords.Vision.localized(vm.preferences.value), substring = true)
        compose.onNodeWithTag("messenger-files").assertDoesNotExist()
        option.performScrollTo().performClick().assertIsOn()
        compose.onNodeWithTag("messenger-attachment-limits").assertTextContains("500 kB", substring = true)
        compose.onNodeWithTag("messenger-attachment-support")
            .assertTextContains(AttachmentWords.Vision.localized(vm.preferences.value), substring = true)
        compose.onNodeWithTag("messenger-file-prepared").assertDoesNotExist()
        ready("messenger-photos").performScrollTo().assertIsDisplayed()
        ready("messenger-camera").performScrollTo().assertIsDisplayed()
        ready("messenger-document").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(Words.Close.localized(vm.preferences.value)).performClick()
        compose.onNodeWithTag("messenger-attachment-compact").assertDoesNotExist()
        assertNull(vm.imageDraft.value)
    }

    @Test fun newAndExistingApiChatShowScopedOptionsWithoutUploads() {
        val token = credentials.uniqueToken("attachment-menu")
        val writes = AtomicInteger()
        val row = """{"id":"options","title":"Attachment fixture","source":"api_server","last_active":109}"""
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
                        "/fixture/api/sessions" -> """{"data":[$row],"has_more":false}"""
                        "/fixture/api/sessions/options" -> """{"session":$row}"""
                        "/fixture/api/sessions/options/messages" ->
                            """{"session_id":"options","data":[{"id":"u","role":"user","content":"Earlier question","timestamp":1}]}"""
                        else -> return MockResponse().setResponseCode(404)
                    }
                    return MockResponse().setHeader("Content-Type", "application/json").setBody(body)
                }
            }
            val config = ServerConfig(server.url("fixture/").toString(), token, true)
            val key = config.scope + ":options"
            val dao = (compose.activity.application as HermesApplication).database.dao()
            try {
                compose.waitUntil(15_000) { vm.preferences.value.demo && !vm.connecting.value }
                compose.runOnUiThread { vm.configure(config.url, config.token, true) }
                compose.waitUntil(15_000) {
                    vm.connectionStatus.value == "connected" && !vm.connecting.value &&
                        vm.conversations.value.any { it.key == key }
                }
                ready("home-messenger").performScrollTo().performClick()
                ready("messenger-row").performClick()
                compose.waitUntil(15_000) { vm.selected.value == key && !vm.historyLoading.value }
                checkMenu()
                checkMenu()
                ready("messenger-back").performClick()
                ready("messenger-new").performClick()
                checkMenu()
                assertEquals("", vm.selected.value)
                assertEquals(0, writes.get())
            } finally {
                compose.runOnUiThread { vm.forgetServer() }
                compose.waitUntil(15_000) { vm.preferences.value.demo && !vm.connecting.value }
                runBlocking { dao.deleteConversation(key) }
            }
        }
    }

    @Test fun compactPicturesAreReviewedAsBoundedJpegsAndOriginalDataIsUnchanged() {
        val photo = Bitmap.createBitmap(1536, 512, Bitmap.Config.ARGB_8888)
        val png = try {
            photo.eraseColor(Color.BLUE)
            ByteArrayOutputStream().use {
                assertTrue(photo.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally { photo.recycle() }
        val standard = ImageCodec.normalize(png)
        val compact = ImageCodec.normalize(png, compact = true)
        assertEquals(1536, standard.width)
        assertTrue(compact.width in 1..ImageCodec.COMPACT_SIDE)
        assertTrue(compact.height in 1..ImageCodec.COMPACT_SIDE)
        assertTrue(compact.bytes.size in 1..ImageCodec.COMPACT_IMAGE_BYTES)
        MessengerFilePolicy.read("example.png", "image/png", png.size.toLong(), 0) { png.inputStream() }.use { source ->
            compactMessengerPhoto(source).use { jpeg ->
                assertEquals("example.jpg", jpeg.name)
                assertEquals("image/jpeg", jpeg.mime)
                assertArrayEquals(compact.bytes, jpeg.bytes)
                assertArrayEquals(png, source.bytes)
                assertFalse(MessengerFilePolicy.distinctNames(listOf(jpeg,
                    MessengerReviewedFile("EXAMPLE.jpg", jpeg.mime, byteArrayOf(1)))))
                val preview = requireNotNull(BitmapFactory.decodeByteArray(jpeg.bytes, 0, jpeg.size))
                try {
                    assertEquals(compact.width, preview.width)
                    assertEquals(compact.height, preview.height)
                } finally { preview.recycle() }
            }
        }
        MessengerReviewedFile("wrong.jpg", "image/jpeg", png.copyOf()).use { wrong ->
            assertTrue(runCatching { compactMessengerPhoto(wrong) }.isFailure)
        }
    }
}
