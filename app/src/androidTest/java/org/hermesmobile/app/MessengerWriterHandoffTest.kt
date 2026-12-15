package org.hermesmobile.app

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.hermesmobile.app.data.*
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** A desktop lease is simulated only at the loopback gateway. The real Messenger route owns the draft and receipts. */
class MessengerWriterHandoffTest {
    @get:Rule(order = 0) val credentials = CredentialFixtureRule()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<ComponentActivity>()

    private companion object {
        const val Session = "desktop-handoff"
        const val Prior = "Existing desktop history"
        const val Draft = "One phone message after handoff"
        const val Reply = "One reply in the existing chat"
        const val Workspace = "/fixture/project"
        const val Admission = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    }

    private class WriterGateway(fixture: TodayLiveApprovalUiTest.GatewayFixture, val failedTurn: Boolean) : WebSocketListener() {
        val held = AtomicBoolean(true)
        val queueHeld = AtomicBoolean(false)
        val probes = AtomicInteger()
        var canRejoin = false
        val reconnects = AtomicInteger()
        val preflight = AtomicReference<Pair<WebSocket, JsonObject>?>()
        val resumes = AtomicInteger()
        val submits = AtomicInteger()
        val receiptReads = AtomicInteger()
        val submission = AtomicReference<String?>()
        val failed = AtomicBoolean()

        init {
            // Preserve the fixture's bearer checks and one-use ticket validation. Replace only
            // the approved socket script. Failed upgrades retain the original HTTP refusal.
            val auth = fixture.server.dispatcher
            fixture.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val response = auth.dispatch(request)
                    if (request.requestUrl?.encodedPath != "/dashboard/api/ws" ||
                        response.headers["Sec-WebSocket-Protocol"] != "hermes-gateway-v1") return response
                    return MockResponse().withWebSocketUpgrade(this@WriterGateway)
                        .setHeader("Sec-WebSocket-Protocol", "hermes-gateway-v1")
                }
            }
        }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{
                "skin":{},"change_events":true,"heartbeat":true,"replay_epoch":"fixture-ring","session_authority":true}}}""")
        }

        private fun receipt(terminal: Boolean): String {
            val state = if (terminal && failedTurn)
                """"status":"terminal","outcome":"failed","result":null"""
            else if (terminal)
                """"status":"terminal","outcome":"completed","result":{"final_response":"$Reply"}"""
            else """"status":"started","outcome":null"""
            return """{"ref":{"session_id":"$Session","profile_id":"/fixture/default"},
                "admission_id":"$Admission","authority_epoch":4,"sequence":7,"execution_generation":3,$state}"""
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            try {
                val call = Json.parseToJsonElement(text).jsonObject
                val id = call.getValue("id")
                val params = call.getValue("params").jsonObject
                val method = call.getValue("method").jsonPrimitive.content
                if (method !in setOf("runtime.describe", "session.list", "gateway.ping"))
                    check(params["session_id"] == JsonPrimitive(Session))
                val body = when (method) {
                    "runtime.describe" -> """{"instance_id":"writer-fixture","profile_id":"/fixture/default",
                        "authority_epoch":4,"capabilities":["durable-admission-v1","event-replay-v1","session-transcript-v1"${if (canRejoin) ",\"session-reconnect-exact-v1\"" else ""}],
                        "session_create":{"sources":["cli"],"parameters":["title"]}}"""
                    "gateway.ping" -> """{"ok":true}"""
                    "session.list" -> if (params["scope"] == JsonPrimitive("live")) {
                        check(params.keys == setOf("scope","limit") && params["limit"] == JsonPrimitive(1))
                        if (probes.incrementAndGet() == 1) """{"scope":"live","sessions":[]}"""
                        else {
                            check(webSocket.send("""{"jsonrpc":"2.0","id":$id,"error":{"code":4001,
                                "message":"permission_denied","data":{"reason":"permission_denied"}}}"""))
                            return
                        }
                    } else {
                        check(params["scope"] == JsonPrimitive("stored"))
                        """{"scope":"stored","sessions":[{"id":"$Session","session_id":"$Session",
                            "resolved_id":"$Session","title":"Desktop conversation","source":"cli",
                            "started_at":1.0,"message_count":1,"running":false,"model":null}]}"""
                    }
                    "session.reconnect_probe" -> {
                        check(canRejoin && !held.get() && preflight.compareAndSet(null, webSocket to params))
                        check(params == Json.parseToJsonElement("""{"session_id":"$Session","instance_id":"writer-fixture",
                            "authority_epoch":4,"replay_epoch":"fixture-ring","last_sequence":0}"""))
                        """{"events":[],"latest_seq":0,"last_sequence":0,"epoch":"fixture-ring","replay_epoch":"fixture-ring","truncated":false,"snapshot_required":false,"count":0}"""
                    }
                    "session.resume", "session.reconnect_exact" -> {
                        if (method == "session.reconnect_exact") {
                            val proof = checkNotNull(preflight.getAndSet(null))
                            check(canRejoin && !held.get() && proof.first === webSocket && proof.second == params)
                            check(reconnects.incrementAndGet() == 1)
                        } else {
                            check(params == Json.parseToJsonElement("""{"session_id":"$Session","omit_messages":true}"""))
                            resumes.incrementAndGet()
                        }
                        if (held.get()) {
                            val reason = "runtime_coordination_required"
                            check(webSocket.send("""{"jsonrpc":"2.0","id":$id,"error":{"code":4001,
                                "message":"$reason","data":{"reason":"$reason"}}}"""))
                            return
                        }
                        """{"session_id":"$Session","stored_session_id":"$Session","messages":[],"messages_omitted":true,
                            "message_count":1,"running":false,"authority_epoch":4,"replay_epoch":"fixture-ring",
                            "last_sequence":0,"subscription_id":"writer-subscription","revision":2,"execution_generation":3,
                            "queue_held":${queueHeld.get()},"pending":[],"prompts":[],"info":{"desktop_protocol":"hermes-gateway-v1",
                            "profile_id":"/fixture/default","cwd":"$Workspace"}}"""
                    }
                    "session.events.since" -> {
                        check(!held.get() && params["replay_epoch"] == JsonPrimitive("fixture-ring"))
                        """{"events":[],"latest_seq":0,"last_sequence":0,"epoch":"fixture-ring","replay_epoch":"fixture-ring",
                            "truncated":false,"snapshot_required":false,"count":0}"""
                    }
                    "session.transcript" -> {
                        check(!held.get())
                        val more = if (receiptReads.get() == 0) ""
                        else if (failedTurn) """,{"row_kind":"message","row_id":2,"role":"user","text":"$Draft"}"""
                        else """
                            ,{"row_kind":"message","row_id":2,"role":"user","text":"$Draft"}
                            ,{"row_kind":"message","row_id":3,"role":"assistant","text":"$Reply","timestamp":1700000120}"""
                        """{"session_id":"$Session","reset":true,"next_cursor":null,"rows":[
                            {"row_kind":"message","row_id":1,"role":"assistant","text":"$Prior"}$more]}"""
                    }
                    "prompt.submit" -> {
                        check(submits.incrementAndGet() == 1 && !held.get() && resumes.get() == 2)
                        check(params.keys == setOf("session_id", "submission_id", "text") && params["text"] == JsonPrimitive(Draft))
                        val key = params.getValue("submission_id").jsonPrimitive.content
                        check(UUID.fromString(key).toString() == key && submission.compareAndSet(null, key))
                        receipt(false)
                    }
                    "prompt.receipt" -> {
                        check(submission.get() != null && params["admission_id"] == JsonPrimitive(Admission))
                        check(params["include_result"] == JsonPrimitive(true))
                        receiptReads.incrementAndGet()
                        receipt(true)
                    }
                    else -> error("Unexpected gateway operation")
                }
                check(webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":$body}"""))
            } catch (_: Exception) {
                failed.set(true)
                webSocket.close(1011, "Invalid fixture call")
            }
        }
    }

    @Test fun emptyLiveListAllowsPreflightAndRevokedReadRefusesItWithoutCreating() = runBlocking<Unit> {
        TodayLiveApprovalUiTest.GatewayFixture().use { fixture ->
            val writer = WriterGateway(fixture, false)
            val target = ManagementTarget("a".repeat(64), fixture.dashboard, "default", "password · today-owner")
            val home = checkNotNull(PluginHome.project(JsonPrimitive("/fixture/default"))).identity()
            val client = org.hermesmobile.app.network.ManagementClient(fixture.dashboard, true, true)
            client.canonicalGateway(fixture.tokens, target, home).use { it.verifyFileChatReader() }
            val denied = client.canonicalGateway(fixture.tokens, target, home).use { channel ->
                runCatching { channel.verifyFileChatReader() }
            }
            assertTrue(denied.isFailure)
            assertEquals(2, writer.probes.get())
            assertEquals(0, writer.resumes.get())
            assertEquals(0, writer.submits.get())
            assertFalse(writer.failed.get())
            assertTrue(fixture.refused.isEmpty())
        }
    }

    @Test fun refusedWriterKeepsHistoryAndDraftUntilReviewedReopenThenSendsExactlyOnce() = handoff(false)

    @Test fun pausedQueueAfterHandoffKeepsDraftAndBlocksSend() = handoff(true)

    @Test fun acknowledgedThenFailedOffersTheOriginalTextForReviewWithoutRetry() = handoff(false, failedTurn = true)

    @Test fun preparingUnverifiedScheduledAlertsKeepsTheAttachedWriterAndApprovalGeneration() =
        handoff(paused = false, previewOnly = true)

    @Test fun exactRejoinRestoresTheDraftWithoutReopeningOrSendingIt() =
        handoff(false, rejoin = true)

    @Test fun stockConnectionShowsManualReviewAfterNetworkLossAndHoldsTheDraft() =
        handoff(false, rejoin = false)

    private fun handoff(
        paused: Boolean, failedTurn: Boolean = false, previewOnly: Boolean = false, rejoin: Boolean? = null
    ) {
        TodayLiveApprovalUiTest.GatewayFixture().use { fixture ->
            val writer = WriterGateway(fixture, failedTurn).apply { canRejoin = rejoin == true }
            val activity = compose.activity
            val app = activity.application as HermesApplication
            val management = compose.runOnUiThread { ViewModelProvider(activity)[ManagementViewModel::class.java] }
            val account = ServerConfig(fixture.address, credentials.uniqueToken("handoff"), true)
            app.credentials.writeConfig(account)
            val scope = account.scope
            val chat = Conversation("$scope/$Session", scope, Session, "Desktop conversation",
                detailsJson = SessionOrigin.retain("", "cli"))
            assertTrue(canContinueShared(chat))
            app.credentials.saveManagement(scope, buildJsonObject {
                put("url", fixture.dashboard)
                put("profile", "default")
                put("debugHttp", true)
                put("tokens", fixture.tokens.json())
            })
            compose.restoreFixtureManagement(management, scope)
            compose.waitUntil(15_000) { management.state.value.signedIn }
            compose.runOnUiThread { management.refresh() }
            compose.waitUntil(15_000) { management.state.value.identity != null && !management.state.value.busy }
            val selected = checkNotNull(management.sharedChatSelection(scope, Session))
            val viewer = compose.runOnUiThread { management.canonicalViewer }
            val network = mutableStateOf(MessengerNetwork(true, 1))
            val open = mutableStateOf(true)
            val query = mutableStateOf<String?>(null)
            compose.setContent {
                HermesAppTheme(AppPreferences(chinese = false, pinyin = false)) {
                    if (open.value) Column(Modifier.fillMaxSize()) {
                        query.value?.let { ThreadSearch(it, { text -> query.value = text }, { query.value = null }) }
                        CompositionLocalProvider(LocalMessageQuery provides query.value.orEmpty()) {
                            MessengerSharedThread(management, chat, listOf(MessengerBubble(false, Prior, null)),
                                network.value, manual = 0, settings = { error("Unexpected settings") })
                        }
                    }
                }
            }

            fun review(): CanonicalViewerReview {
                compose.waitUntil(20_000) { viewer.state.value.review != null }
                val current = checkNotNull(viewer.state.value.review)
                assertEquals(selected.target, current.approval.expected.binding.target)
                assertEquals(selected.home, current.approval.expected.binding.homeId)
                assertEquals(Session, current.approval.row.sessionId)
                compose.onNodeWithTag("messenger-open-live").assertIsEnabled()
                return current
            }
            fun accept() = compose.onNodeWithTag("messenger-open-live").performScrollTo().performClick()
            fun send() = compose.onNodeWithTag("messenger-send", useUnmergedTree = true)
            fun ready() = compose.waitUntil(15_000) {
                compose.onAllNodes(hasTestTag("messenger-compose") and isEnabled()).fetchSemanticsNodes().size == 1
            }

            val first = review()
            assertEquals(0, writer.resumes.get())
            if (rejoin != null) {
                val action = if (rejoin) MessengerWords.Resume else MessengerWords.OpenOnce
                compose.onNodeWithTag("messenger-open-live").assertTextEquals(action.en)
                if (!rejoin) compose.onNodeWithText(MessengerWords.ReopenReview.en).assertExists()
                writer.held.set(false)
                accept()
                ready()
                compose.onNodeWithTag("messenger-compose").performTextReplacement(Draft)
                compose.runOnIdle { network.value = MessengerNetwork(false, 2) }
                compose.waitUntil(10_000) { viewer.state.value.phase == CanonicalViewerPhase.Closed }
                compose.waitForIdle()
                compose.runOnIdle { network.value = MessengerNetwork(true, 3) }
                if (!rejoin) {
                    assertNotSame(first, review())
                    compose.onNodeWithTag("messenger-open-live").assertTextEquals(MessengerWords.OpenOnce.en)
                    assertEquals(1, writer.resumes.get())
                    assertEquals(0, writer.submits.get())
                    accept()
                }
                ready()
                compose.onNodeWithTag("messenger-compose").assertTextContains(Draft).performTextClearance()
                assertEquals(Session, viewer.state.value.workspaceSnapshot?.owner?.sessionId)
                assertEquals(if (rejoin) 1 else 2, writer.resumes.get())
                assertEquals(if (rejoin) 1 else 0, writer.reconnects.get())
                assertNull(writer.preflight.get())
                assertEquals(0, writer.submits.get())
                assertEquals(0, writer.receiptReads.get())
                assertFalse(writer.failed.get())
                assertTrue(fixture.refused.isEmpty())
                compose.runOnIdle { open.value = false }
                compose.waitForIdle()
                return
            }
            if (previewOnly) {
                // Start with an attached writer. No owner, session or receipt has been
                // verified for the incoming alert at the point the preview is prepared.
                writer.held.set(false)
                accept()
                compose.waitUntil(20_000) {
                    val state = viewer.state.value
                    state.phase == CanonicalViewerPhase.Following && state.transcript.page != null &&
                        !state.transcript.reading && viewer.sharedChat.state.value.available
                }
                ready()
                compose.onNodeWithTag("messenger-compose").performTextReplacement(Draft)
                val original = checkNotNull(viewer.state.value.workspaceSnapshot)
                val page = checkNotNull(viewer.state.value.transcript.page)
                assertEquals(Session, original.owner.sessionId)
                assertEquals(1, writer.resumes.get())
                compose.runOnIdle {
                    repeat(2) {
                        assertTrue(management.prepareScheduledInboxAlertPresentation())
                        assertEquals(selected.contextGeneration, management.reviewGeneration.value)
                        assertEquals(selected, management.sharedChatSelection(scope, Session))
                        assertSame(original, viewer.state.value.workspaceSnapshot)
                    }
                    // Prove the current attachment can still refresh the same conversation.
                    viewer.readTranscript()
                }
                compose.waitUntil(15_000) {
                    val read = viewer.state.value.transcript
                    read.page != null && read.page !== page && !read.reading
                }
                compose.runOnIdle {
                    assertEquals(selected.contextGeneration, management.reviewGeneration.value)
                    assertEquals(selected, management.sharedChatSelection(scope, Session))
                    assertSame(original, viewer.state.value.workspaceSnapshot)
                    assertEquals(CanonicalViewerPhase.Following, viewer.state.value.phase)
                    assertTrue(viewer.sharedChat.state.value.available)
                    assertEquals(listOf(Prior), viewer.state.value.transcript.page?.messages?.map { it.text })
                }
                compose.onNodeWithTag("messenger-open-live").assertDoesNotExist()
                compose.onNodeWithTag("messenger-compose").assertTextContains(Draft).performTextClearance()
                assertEquals(1, writer.resumes.get())
                assertEquals(0, writer.submits.get())
                assertEquals(0, writer.receiptReads.get())
                assertFalse(writer.failed.get())
                assertTrue(fixture.refused.isEmpty())
                compose.runOnIdle { open.value = false }
                compose.waitForIdle()
                return
            }
            accept()
            compose.waitUntil(20_000) { viewer.state.value.error === ChatInUse }
            ready()
            compose.onNodeWithText(Prior).assertIsDisplayed()
            compose.onNodeWithTag("messenger-status").assertTextContains("another device", substring = true)
            compose.onNodeWithTag("messenger-attach", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithTag("messenger-compose").performTextReplacement(Draft)
            compose.onNodeWithTag("messenger-compose").assertTextContains(Draft)
            send().assertIsNotEnabled()
            compose.runOnIdle { network.value = MessengerNetwork(true, 2) }
            compose.waitForIdle()
            assertTrue(canDraftDuringWriterHold(viewer.state.value, selected))
            assertEquals(1, writer.resumes.get())
            assertEquals(0, writer.submits.get())

            writer.held.set(false)
            writer.queueHeld.set(paused)
            compose.onNodeWithText(MessengerWords.Connect.en).performClick()
            val abandoned = review()
            assertNotSame(first, abandoned)
            assertEquals(1, writer.resumes.get())
            compose.onNodeWithTag("messenger-compose").assertDoesNotExist()

            // Leave during review. Re-entry must reload the encrypted draft and invalidate that consent.
            compose.runOnIdle { open.value = false }
            compose.waitForIdle()
            compose.runOnIdle { open.value = true }
            val fresh = review()
            assertNotSame(abandoned, fresh)
            compose.runOnIdle {
                viewer.approve(abandoned, fresh = true)
                assertTrue(viewer.reviewCurrent(fresh))
            }
            assertEquals(1, writer.resumes.get())
            accept()
            compose.waitUntil(20_000) {
                viewer.state.value.phase == CanonicalViewerPhase.Following && viewer.state.value.transcript.page != null
            }
            ready()
            val snapshot = checkNotNull(viewer.state.value.workspaceSnapshot)
            assertEquals(selected.target, snapshot.owner.target)
            assertEquals(selected.home, snapshot.owner.homeId)
            assertEquals(Session, snapshot.owner.sessionId)
            assertEquals(CanonicalWorkspaceDirectory.Reported(Workspace), snapshot.workspace)
            compose.onNodeWithTag("messenger-compose").assertTextContains(Draft)
            assertEquals(0, writer.submits.get())
            if (paused) {
                assertTrue(snapshot.queueHeld)
                compose.onNodeWithText(SharedSendWords.QueueHeld.en).assertIsDisplayed()
                send().assertIsNotEnabled()
                compose.runOnIdle { viewer.sharedChat.send() }
                compose.waitForIdle()
                assertEquals(0, writer.submits.get())
                assertEquals(0, writer.receiptReads.get())
                assertFalse(writer.failed.get())
                compose.runOnIdle { open.value = false }
                compose.waitForIdle()
                return
            }
            send().assertIsEnabled().performClick()
            if (failedTurn) {
                compose.waitUntil(20_000) {
                    compose.onAllNodesWithTag("messenger-failed-draft-review").fetchSemanticsNodes().size == 1 &&
                        viewer.state.value.transcript.page?.messages?.lastOrNull()?.text == Draft
                }
                send().assertIsNotEnabled()
                compose.onNodeWithTag("messenger-failed-draft-review").performClick()
                compose.onNodeWithTag("messenger-failed-draft-restore").assertIsEnabled().performClick()
                compose.waitUntil(10_000) {
                    compose.onAllNodes(hasTestTag("messenger-compose") and hasText(Draft)).fetchSemanticsNodes().size == 1
                }
                compose.onNodeWithTag("messenger-failed-draft-review").assertDoesNotExist()
                assertEquals(listOf(Prior, Draft), viewer.state.value.transcript.page?.messages?.map { it.text })
                assertEquals(1, writer.submits.get())
                assertEquals(1, writer.receiptReads.get())
                assertFalse(writer.failed.get())
                compose.runOnIdle { open.value = false }
                compose.waitForIdle()
                return
            }
            compose.waitUntil(20_000) {
                viewer.state.value.transcript.page?.messages?.lastOrNull()?.text == Reply &&
                    viewer.sharedChat.state.value.pending == null && !viewer.sharedChat.state.value.busy
            }
            compose.onNodeWithText(Reply).assertIsDisplayed()
            send().assertIsNotEnabled()
            assertEquals(listOf(Prior, Draft, Reply), viewer.state.value.transcript.page?.messages?.map { it.text })
            // The reviewed handoff has settled. Search and inspect the real gateway rows,
            // then cancel a regeneration and quote the reply without creating another receipt.
            compose.runOnIdle { query.value = "" }
            val search = compose.onNodeWithTag("messenger-find")
            search.performTextReplacement("PHONE")
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("messenger-regenerate").fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithText(Reply).assertDoesNotExist()
            compose.onNodeWithText(Prior).assertDoesNotExist()
            compose.onNodeWithTag("messenger-regenerate").performScrollTo().performClick()
            compose.onNodeWithText("> $Draft", substring = true).assertExists()
            compose.onNodeWithTag("messenger-regenerate-cancel").performClick()
            compose.onNodeWithTag("messenger-regenerate-confirm").assertDoesNotExist()
            search.performTextReplacement("REPLY")
            val stamp = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
                .format(java.util.Date(1_700_000_120_000L))
            compose.onNode(hasText(stamp) and hasAnyAncestor(hasTestTag("messenger-reply"))).assertExists()
            compose.onNodeWithTag("messenger-message-actions").performScrollTo().performClick()
            compose.onNodeWithTag("messenger-quote").performClick()
            try {
                compose.onNodeWithTag("messenger-compose").assertTextContains("> $Reply\n\n")
                compose.runOnIdle { query.value = null }
                compose.onNodeWithTag("messenger-regenerate").assertDoesNotExist()
                send().assertIsEnabled()
            } finally {
                compose.onNodeWithTag("messenger-compose").performTextClearance()
            }
            send().assertIsNotEnabled()
            val receipts = runBlocking {
                app.database.dao().managementResourceOperations(selected.target.resourceScope).first()
                    .filter { it.apiScope == scope }
            }
            assertEquals(3, receipts.size)
            assertTrue(receipts.all { it.target == Session && it.projectHome == selected.home })
            assertEquals(listOf("confirmed", "refused"),
                receipts.filter { it.action == CanonicalResumeAction.Id }.map { it.state }.sorted())
            val receipt = receipts.single { it.action == "SharedChatPrompt" }
            assertEquals("confirmed", receipt.state)
            assertEquals(writer.submission.get(), receipt.key)
            assertEquals(2, writer.resumes.get())
            assertEquals(1, writer.submits.get())
            assertEquals(1, writer.receiptReads.get())
            assertFalse(writer.failed.get())
            assertTrue(fixture.refused.isEmpty())
            compose.runOnIdle { open.value = false }
            compose.waitForIdle()
        }
    }
}
