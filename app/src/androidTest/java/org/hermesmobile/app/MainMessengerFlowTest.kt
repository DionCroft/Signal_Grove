package org.hermesmobile.app

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.hermesmobile.app.background.ScheduledInboxAlert
import org.hermesmobile.app.background.ScheduledInboxAlertKey
import org.hermesmobile.app.data.ServerConfig
import org.hermesmobile.app.ui.MESSENGER_SHARE_ALIAS
import org.hermesmobile.app.ui.OutgoingWords
import org.hermesmobile.app.ui.ScheduledInboxAlertWords
import org.hermesmobile.app.ui.HermesViewModel
import org.hermesmobile.app.ui.MessengerWords
import org.hermesmobile.app.ui.ThreadWords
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
        compose.waitUntil(15_000) { compose.onAllNodes(target).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1 }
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
        connectedHistory { key ->
            openFixtureHistory(key)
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
        }
    }

    @Test fun archivedPinSurvivesRecreationAndOpensTheSameConversation() {
        connectedHistory { key ->
            val pin = hasContentDescription(ThreadWords.Pinned.localized(vm.preferences.value))
            fun waitForPin(expected: Boolean) {
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithTag("messenger-row").fetchSemanticsNodes().size == 1 &&
                        compose.onAllNodes(pin).fetchSemanticsNodes().size == (if (expected) 1 else 0)
                }
            }
            fun mark(tag: String) {
                // The fixture has one conversation on its own unique account.
                compose.onNodeWithText("Fixture history").assertExists()
                ready("messenger-organize").performClick()
                ready(tag).performClick()
            }
            waitForPin(false)
            var archived = false
            mark("messenger-pin")
            try {
                waitForPin(true)
                mark("messenger-archive")
                archived = true
                ready("messenger-archived").assertIsDisplayed()
                compose.onNodeWithTag("messenger-row").assertDoesNotExist()
                compose.activityRule.scenario.recreate()
                ready("messenger-archived").performClick()
                waitForPin(true)
                openFixtureHistory(key)
            } finally {
                // Touch only this isolated row, never clear the user's label store.
                if (compose.onAllNodesWithTag("messenger-back").fetchSemanticsNodes().isNotEmpty())
                    ready("messenger-back").performClick()
                ready("messenger-conversations")
                if (archived) ready("messenger-archived").performClick()
                waitForPin(true)
                mark("messenger-pin")
                waitForPin(false)
                if (archived) {
                    mark("messenger-archive")
                    compose.waitUntil(10_000) {
                        compose.onAllNodesWithTag("messenger-row").fetchSemanticsNodes().isEmpty()
                    }
                }
            }
        }
    }

    @Test fun searchQuoteAndCancelRegenerationLeaveOnlyTheReviewedUnsentDraft() {
        connectedHistory { key ->
            openFixtureHistory(key)
            compose.waitUntil(15_000) { vm.messengerHistoryKey.value == key && !vm.connecting.value }
            ready("messenger-toggle-find").performClick()
            ready("messenger-find").performTextReplacement("PRIOR")
            ready("messenger-find").performImeAction()
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasTestTag("messenger-find") and isNotFocused()).fetchSemanticsNodes().size == 1
            }
            ready("messenger-find").assertIsNotFocused()
            compose.onNodeWithText("Earlier answer").assertDoesNotExist()
            ready("messenger-regenerate").performScrollTo().assertIsDisplayed().performClick()
            ready("messenger-regenerate-confirm").assertIsDisplayed()
            compose.onNodeWithText("> Prior question", substring = true).assertExists()
            ready("messenger-regenerate-cancel").performClick()
            compose.onNodeWithTag("messenger-regenerate-confirm").assertDoesNotExist()
            ready("messenger-find").performTextReplacement("ANSWER")
            ready("messenger-find").performImeAction()
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasTestTag("messenger-find") and isNotFocused()).fetchSemanticsNodes().size == 1
            }
            ready("messenger-find").assertIsNotFocused()
            compose.onNodeWithText("Prior question").assertDoesNotExist()
            val stamp = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
                .format(java.util.Date(1_700_000_120_000L))
            compose.onNode(hasText(stamp) and hasAnyAncestor(hasTestTag("messenger-reply"))).assertExists()
            ready("messenger-message-actions").performScrollTo().assertIsDisplayed().performClick()
            ready("messenger-quote").performClick()
            fun assertQuote() = ready("messenger-compose").assert(SemanticsMatcher("Exact unsent quote") {
                it.config[SemanticsProperties.EditableText].text == "> Earlier answer\n\n"
            })
            try {
                assertQuote()
                ready("messenger-toggle-find").performClick()
                compose.onNodeWithTag("messenger-regenerate").assertDoesNotExist()
                compose.activityRule.scenario.recreate()
                assertQuote()
                assertEquals(key, vm.selected.value)
            } finally {
                ready("messenger-compose").performTextClearance()
            }
        }
    }

    private fun openFixtureHistory(key: String) {
        ready("messenger-row").assertIsDisplayed().performClick()
        ready("messenger-thread").assertIsDisplayed()
        compose.waitUntil(15_000) {
            vm.selected.value == key && !vm.historyLoading.value &&
                compose.onAllNodesWithText("Earlier answer").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun connectedHistory(checkHistory: (String) -> Unit) {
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
                            """{"session_id":"saved_api","data":[{"id":"u","role":"user","content":"Prior question","timestamp":1700000000},{"id":"a","role":"assistant","content":"Earlier answer","timestamp":1700000120}]}"""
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
                checkHistory(key)
                assertTrue(reads.get() > 0)
                assertEquals(0, writes.get())
            } finally {
                compose.runOnUiThread { vm.forgetServer() }
                compose.waitUntil(15_000) { vm.preferences.value.demo && !vm.connecting.value }
                runBlocking { dao.deleteConversation(key) }
            }
        }
    }

    @Test fun lostAdmissionShowsReadOnlyHistoryAndNeverReposts() = existingTurn(dropAdmission = true)

    @Test fun knownAdmissionSurvivesStreamLossAndReopen() = existingTurn(dropAdmission = false)

    @Test fun notificationDuringLinkShareKeepsTheOriginalDraftUntilExplicitSend() =
        existingTurn(dropAdmission = false, shareLink = true)

    private fun appendReviewedLink(key: String, question: String, verifyNoWrites: () -> Unit) {
        val original = vm
        val prefs = original.preferences.value
        val draft = question.substringBefore('\n')
        val link = question.substringAfter('\n')
        val gate = "main-messenger-share-confirm"
        val dialog = hasAnyAncestor(isDialog())
        fun deliver(intent: Intent) {
            compose.runOnUiThread { compose.activity.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
        fun unsent(expected: String) {
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag("messenger-compose") and hasText(expected)).fetchSemanticsNodes().size == 1
            }
            assertSame(original, vm)
            assertEquals(key, vm.selected.value)
            assertEquals(expected, ready("messenger-compose").fetchSemanticsNode()
                .config[SemanticsProperties.EditableText].text)
            verifyNoWrites()
        }

        compose.waitUntil(15_000) { vm.selected.value == key && vm.messengerHistoryKey.value == key }
        ready("messenger-compose").performTextReplacement(draft)
        ready("messenger-send").assertIsEnabled()
        deliver(Intent(Intent.ACTION_SEND)
            .setComponent(ComponentName(compose.activity.packageName, MESSENGER_SHARE_ALIAS))
            .setType("text/plain").putExtra(Intent.EXTRA_TEXT, link)
            .putExtra("destination", "Tasks"))
        ready("main-messenger-share-cancel")
        unsent(draft)

        // A notification interrupts the offer. An API token alone cannot open a private alert.
        val hint = checkNotNull(ScheduledInboxAlertKey.parse("f".repeat(64)))
        deliver(Intent(compose.activity, MainActivity::class.java).setAction(ScheduledInboxAlert.Action)
            .setData(Uri.parse(ScheduledInboxAlert.uri(hint)))
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        ready("scheduled-inbox-alert-unavailable").assertTextEquals(ScheduledInboxAlertWords.SignIn.localized(prefs))
        compose.onNodeWithTag("scheduled-inbox-alert-continue").assertDoesNotExist()
        compose.onNodeWithTag(gate).assertDoesNotExist()
        unsent(draft)
        compose.onNode(dialog and hasText(Words.Close.localized(prefs))).performClick()

        // A different alert cannot abandon the draft, claim a writer or consume the pending share.
        ready(gate)
        deliver(Intent(compose.activity, MainActivity::class.java)
            .setAction("org.hermesmobile.app.action.REVIEW_APPROVAL")
            .setData(Uri.parse("signal-grove-approval://review/" + "e".repeat(64) + ".1"))
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        val signedOut = Words.TodayApprovalSignIn.localized(prefs)
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasTestTag("approval-alert-status") and hasText(signedOut)).fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithTag("approval-alert-action").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithTag("messenger-approval-once").assertDoesNotExist()
        compose.onNodeWithTag(gate).assertDoesNotExist()
        unsent(draft)
        compose.onNode(dialog and hasText(Words.Close.localized(prefs))).performClick()

        // Resume the very same offer and inspect the actual selected title and server before insertion.
        ready(gate).assertTextContains(OutgoingWords.Select.localized(prefs)).performClick()
        ready("messenger-share-review").assertIsDisplayed()
        compose.onNodeWithTag("messenger-send", useUnmergedTree = true).assertIsNotEnabled()
        unsent(draft)
        ready("messenger-share-review").performClick()
        ready("messenger-share-add")
        compose.onNode(dialog and hasText(prefs.url)).performScrollTo().assertIsDisplayed()
        compose.onNode(dialog and hasText("Earlier conversation")).performScrollTo().assertIsDisplayed()
        compose.onNode(dialog and hasText(link)).performScrollTo().assertIsDisplayed()
        verifyNoWrites()
        ready("messenger-share-add").performClick()
        unsent(question)
        compose.onNodeWithTag("messenger-share-review").assertDoesNotExist()
    }

    private fun existingTurn(dropAdmission: Boolean, shareLink: Boolean = false) {
        val token = credentials.uniqueToken("messenger-admission")
        val sent = java.util.concurrent.CopyOnWriteArrayList<Pair<String?, String>>()
        val unexpected = AtomicInteger()
        val checked = AtomicInteger()
        val historyReads = AtomicInteger()
        val row = """{"id":"kept","title":"Earlier conversation","source":"api_server","last_active":101}"""
        val question = if (shareLink) "Keep this first line\nhttps://example.invalid/open" else "A single message"
        val answer = "Saved server answer"
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath
                    fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
                    if (request.getHeader("Authorization") != "Bearer $token") {
                        unexpected.incrementAndGet()
                        return MockResponse().setResponseCode(401)
                    }
                    if (request.method == "POST" && path == "/test/v1/runs") {
                        sent.add(request.getHeader("Idempotency-Key") to request.body.readUtf8())
                        if (dropAdmission) return MockResponse()
                            .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST)
                        return json("""{"run_id":"one_run","status":"started"}""").setResponseCode(202)
                    }
                    if (request.method != "GET") {
                        unexpected.incrementAndGet()
                        return MockResponse().setResponseCode(405)
                    }
                    return when (path) {
                        "/test/v1/capabilities" -> json("""{"features":{"session_resources":true,"session_chat":true,"run_events_sse":true,"run_status":true},"endpoints":{"runs":{"path":"/v1/runs"}}}""")
                        "/test/api/jobs" -> json("""{"jobs":[]}""")
                        "/test/api/sessions" -> json("""{"data":[$row],"has_more":false}""")
                        "/test/api/sessions/kept" -> json("""{"session":$row}""")
                        "/test/api/sessions/kept/messages" -> {
                            historyReads.incrementAndGet()
                            val newRows = if (sent.isEmpty()) "" else
                                """,{"id":"u","role":"user","content":${JsonPrimitive(question)},"timestamp":3},{"id":"a","role":"assistant","content":"$answer","timestamp":4}"""
                            json("""{"session_id":"kept","data":[{"id":"old","role":"assistant","content":"Before sending","timestamp":2}$newRows]}""")
                        }
                        "/test/v1/runs/one_run/events" -> MockResponse().setHeader("Content-Type","text/event-stream")
                            .setBody("id: 0\ndata: {\"event\":\"run.started\",\"run_id\":\"one_run\",\"seq\":0}\n\n")
                        "/test/v1/runs/one_run" -> {
                            checked.incrementAndGet()
                            json("""{"run_id":"one_run","session_id":"kept","status":"completed","output":"$answer","pending_controls":[]}""")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            val config = ServerConfig(server.url("test/").toString(), token, true)
            val key = config.scope + ":kept"
            val dao = (compose.activity.application as HermesApplication).database.dao()
            try {
                compose.waitUntil(15_000) { vm.preferences.value.demo && !vm.connecting.value }
                compose.runOnUiThread { vm.configure(config.url, config.token, true) }
                compose.waitUntil(15_000) {
                    !vm.connecting.value && vm.connectionStatus.value == "connected" &&
                        vm.conversations.value.any { it.key == key }
                }
                enterFromHome()
                ready("messenger-row").performClick()
                if (shareLink) appendReviewedLink(key, question) {
                    assertTrue(sent.isEmpty())
                    assertEquals(0, unexpected.get())
                } else ready("messenger-compose").performTextReplacement(question)
                ready("messenger-send").performClick()
                compose.waitUntil(20_000) { sent.isNotEmpty() && !vm.busy.value && vm.selected.value == key }
                compose.runOnUiThread { vm.dismissError() }
                if (dropAdmission) {
                    val preview = hasTestTag("messenger-saved-text")
                    fun count(target: SemanticsMatcher) = compose.onAllNodes(target).fetchSemanticsNodes().size
                    fun awaitPreview(stage: String, condition: () -> Boolean) {
                        try {
                            compose.waitUntil(15_000) { condition() }
                        } catch (timeout: ComposeTimeoutException) {
                            // Only bounded state and counters. Never log transcript text or request identities.
                            throw AssertionError(
                                "Saved preview $stage posts=${sent.size} reads=${historyReads.get()} " +
                                    "checks=${checked.get()} unexpected=${unexpected.get()} " +
                                    "selected=${vm.selected.value == key} busy=${vm.busy.value} " +
                                    "loading=${vm.historyLoading.value} banner=${count(hasTestTag("error-banner"))} " +
                                    "dialogs=${count(preview)} answers=${count(hasText(answer))}",
                                timeout
                            )
                        }
                    }
                    // The Room observation and banner removal can trail the send coroutine.
                    awaitPreview("receipt") {
                        vm.conversations.value.any { it.key == key && it.status == "unknown" && it.runId.isBlank() } &&
                            count(hasTestTag("error-banner")) == 0
                    }
                    val before = historyReads.get()
                    ready("messenger-check-saved").assertIsDisplayed().performClick()
                    awaitPreview("history GET") { historyReads.get() > before && count(preview) == 1 }
                    val close = ready("messenger-saved-close")
                    awaitPreview("close before scrolling") { close.isDisplayed() }
                    // The first lazy item is the explanation. The newest row can be off screen.
                    compose.onNode(preview).performScrollToIndex(1)
                    awaitPreview("answer") {
                        compose.onAllNodesWithText(answer).fetchSemanticsNodes().size == 1
                    }
                    compose.onNode(hasText(answer) and hasAnyAncestor(preview)).assertIsDisplayed()
                    awaitPreview("close button visible") { close.isDisplayed() }
                    close.assertIsDisplayed().performClick()
                    awaitPreview("closed") { count(preview) == 0 && count(hasText(answer)) == 0 }
                    compose.onNodeWithText(answer).assertDoesNotExist()
                }
                ready("messenger-back").performClick()
                ready("messenger-row").performClick()
                if (dropAdmission) {
                    ready("messenger-check-saved").assertIsDisplayed()
                    compose.onNodeWithTag("messenger-send", useUnmergedTree = true).assertIsNotEnabled()
                } else {
                    compose.waitUntil(20_000) { checked.get() > 0 && !vm.historyLoading.value &&
                        compose.onAllNodesWithText(answer).fetchSemanticsNodes().size == 1 }
                }
                val receipt = runBlocking { checkNotNull(dao.conversation(key)) }
                val history = runBlocking { dao.history(key) }
                val (requestKey, body) = sent.single()
                assertEquals("kept", receipt.remoteId)
                assertTrue(receipt.pendingKey.isNotBlank())
                assertEquals(receipt.pendingKey, requestKey)
                val submitted = Json.parseToJsonElement(body).jsonObject
                assertEquals("kept", submitted["session_id"]?.jsonPrimitive?.content)
                assertEquals(question, submitted["input"]?.jsonPrimitive?.content)
                assertEquals(if (dropAdmission) "unknown" else "completed", receipt.status)
                assertEquals(if (dropAdmission) "" else "one_run", receipt.runId)
                assertEquals(1, history.count { it.role == "user" && it.content == question })
                assertEquals(if (dropAdmission) 0 else 1, history.count { it.role == "assistant" && it.content == answer })
                if (dropAdmission) assertEquals(0, checked.get())
                assertEquals(0, unexpected.get())
            } finally {
                compose.runOnUiThread { vm.forgetServer() }
                compose.waitUntil(15_000) { vm.preferences.value.demo && !vm.connecting.value }
                runBlocking { dao.deleteConversation(key) }
            }
        }
    }
}
