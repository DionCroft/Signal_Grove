package org.hermesmobile.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.hermesmobile.app.data.ServerConfig
import org.hermesmobile.app.ui.HermesViewModel
import org.hermesmobile.app.ui.MessengerWords
import org.hermesmobile.app.ui.Words
import org.hermesmobile.app.ui.localized
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Exercise the full app's navigation. Only the synthetic loopback server is configured. */
class MainMessengerFlowTest {
    @get:Rule(order = 0) val credentials = CredentialFixtureRule()
    @get:Rule(order = 1) val updates = UpdateFixtureRule()
    @get:Rule(order = 2) val compose = createAndroidComposeRule<MainActivity>()
    private val vm get() = ViewModelProvider(compose.activity)[HermesViewModel::class.java]

    private fun ready(tag: String): SemanticsNodeInteraction {
        val target = hasTestTag(tag) and isEnabled()
        compose.waitUntil(15_000) { compose.onAllNodes(target).fetchSemanticsNodes().size == 1 }
        return compose.onNode(target)
    }

    private fun enterFromHome() {
        compose.waitUntil(15_000) { !vm.connecting.value }
        ready("home-messenger").performScrollTo().assertIsDisplayed().performClick()
    }

    @Test fun unconfiguredMessengerReturnsFromSetupWithoutReplacingDemoChat() {
        enterFromHome()
        ready("messenger-settings").assertIsDisplayed()
        ready("messenger-settings-back").performClick()
        ready("messenger-exit").assertIsDisplayed().performClick()
        ready("nav-home").assertIsSelected()
        assertTrue(vm.preferences.value.demo)
    }

    @Test fun connectedConversationRemainsSelectedAndUnsentChatDraftBlocksMessenger() {
        val token = credentials.uniqueToken("messenger-main")
        val writes = AtomicInteger()
        val reads = AtomicInteger()
        val row = """{"id":"saved_api","title":"Fixture history","source":"api_server","last_active":100}"""
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method != "GET") {
                        writes.incrementAndGet()
                        return MockResponse().setResponseCode(405)
                    }
                    if (request.getHeader("Authorization") != "Bearer $token") return MockResponse().setResponseCode(401)
                    val json = when (request.requestUrl?.encodedPath) {
                        "/fixture/v1/capabilities" -> """{"features":{"session_resources":true,"session_chat":true}}"""
                        "/fixture/api/jobs" -> """{"jobs":[]}"""
                        "/fixture/api/sessions" -> """{"data":[$row],"has_more":false}"""
                        "/fixture/api/sessions/saved_api" -> """{"session":$row}"""
                        "/fixture/api/sessions/saved_api/messages" -> {
                            reads.incrementAndGet()
                            """{"session_id":"saved_api","data":[{"id":"u","role":"user","content":"Prior question","timestamp":1},{"id":"a","role":"assistant","content":"Earlier answer","timestamp":2}]}"""
                        }
                        else -> return MockResponse().setResponseCode(404)
                    }
                    return MockResponse().setHeader("Content-Type", "application/json").setBody(json)
                }
            }
            val config = ServerConfig(server.url("fixture/").toString(), token, true)
            val key = config.scope + ":saved_api"
            val dao = (compose.activity.application as HermesApplication).database.dao()
            try {
                compose.waitUntil(15_000) { vm.preferences.value.demo && !vm.connecting.value }
                compose.runOnUiThread { vm.configure(config.url, config.token, true) }
                compose.waitUntil(15_000) {
                    vm.connectionStatus.value == "connected" && !vm.connecting.value &&
                        vm.conversations.value.any { it.key == key }
                }
                enterFromHome()
                ready("messenger-conversations").assertIsDisplayed()
                compose.onNodeWithTag("nav-chat").assertDoesNotExist()
                ready("messenger-row").assertIsDisplayed().performClick()
                ready("messenger-thread").assertIsDisplayed()
                compose.waitUntil(15_000) {
                    vm.selected.value == key && !vm.historyLoading.value &&
                        compose.onAllNodesWithText("Earlier answer").fetchSemanticsNodes().isNotEmpty()
                }
                assertTrue(reads.get() > 0)
                ready("messenger-back").performClick()
                ready("messenger-exit").performClick()
                ready("nav-home").assertIsSelected()
                compose.openChatRouteOnce()
                ready("chat-messenger").assertIsDisplayed()
                assertEquals(key, vm.selected.value)

                val draft = "Keep this unsent"
                compose.runOnUiThread { vm.changeDraft(draft) }
                compose.onNode(hasSetTextAction() and hasText(draft)).assertExists()
                ready("chat-messenger").performClick()
                compose.onNodeWithText(MessengerWords.FinishDraft.en, substring = true).assertIsDisplayed()
                compose.onNodeWithTag("messenger-conversations").assertDoesNotExist()
                compose.onNodeWithText(Words.Close.localized(vm.preferences.value)).performClick()
                assertEquals(draft, vm.draft.value)
                assertEquals(key, vm.selected.value)
                compose.runOnUiThread { vm.changeDraft("") }
                ready("chat-messenger").performClick()
                ready("messenger-conversations").assertIsDisplayed()
                compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
                ready("chat-messenger").assertIsDisplayed()
                ready("nav-chat").assertIsSelected()
                assertEquals(key, vm.selected.value)
                assertEquals(0, writes.get())
            } finally {
                compose.runOnUiThread { vm.forgetServer() }
                compose.waitUntil(15_000) { vm.preferences.value.demo && !vm.connecting.value }
                runBlocking { dao.deleteConversation(key) }
            }
        }
    }
}
