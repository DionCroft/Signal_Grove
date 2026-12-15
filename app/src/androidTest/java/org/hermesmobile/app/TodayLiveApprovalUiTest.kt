package org.hermesmobile.app

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.os.Build
import androidx.compose.ui.test.*
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.hermesmobile.app.background.ApprovalAlert
import org.hermesmobile.app.background.ApprovalAlertKey
import org.hermesmobile.app.background.ApprovalMonitorService
import org.hermesmobile.app.background.BackgroundChecks
import org.hermesmobile.app.background.alertPrefs
import org.hermesmobile.app.background.muteKey
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.data.PluginHome
import org.hermesmobile.app.network.SharedApproval
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.*
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.hermesmobile.app.network.ManagementTokens
import org.hermesmobile.app.ui.HermesViewModel
import org.hermesmobile.app.ui.ManagementViewModel
import org.hermesmobile.app.ui.ApprovalScanWords
import org.hermesmobile.app.ui.Words
import org.hermesmobile.app.ui.localized
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class TodayLiveApprovalUiTest {
    @get:Rule(order = 0) val credentials = CredentialFixtureRule()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application as HermesApplication
    private val vm get() = ViewModelProvider(compose.activity)[HermesViewModel::class.java]
    private val management get() = ViewModelProvider(compose.activity)[ManagementViewModel::class.java]

    internal class GatewayFixture : AutoCloseable {
        val server = MockWebServer()
        val online = AtomicBoolean(true)
        val requestId = AtomicReference("desktop-request")
        val approvalSupported = AtomicBoolean(true)
        val approvalWaiting = AtomicBoolean(true)
        val manyRequests = AtomicBoolean(false)
        val holdNextPending = AtomicBoolean(false)
        val pendingHeld = AtomicBoolean(false)
        val calls = CopyOnWriteArrayList<JsonObject>()
        val refused = CopyOnWriteArrayList<String>()
        val routes = CopyOnWriteArrayList<String>()
        val tokens = ManagementTokens("today-management-fixture", "unused-fixture", "password", "today-owner", 4102444800)
        private val tickets = ConcurrentHashMap.newKeySet<String>()
        val address get() = server.url("/").toString()
        val dashboard get() = server.url("/dashboard/").toString()
        private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

        init {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    routes += path
                    if (path.startsWith("/dashboard/api/")) {
                        val expected = if (path == "/dashboard/api/ws") null else "Bearer ${tokens.access}"
                        if (request.getHeader("Authorization") != expected || request.getHeader("Cookie") != null) {
                            refused += "auth:$path"
                            return json("{}").setResponseCode(401)
                        }
                    }
                    return when (path) {
                        "/v1/capabilities" -> if (online.get()) json(
                            """{"features":{"session_resources":true,"session_chat":true}}""")
                        else json("{}").setResponseCode(503)
                        "/api/jobs" -> json("""{"jobs":[]}""")
                        "/api/sessions" -> json("""{"data":[],"has_more":false}""")
                        "/dashboard/api/auth/me" -> json("""{"user_id":"today-owner","provider":"password","display_name":"Owner fixture"}""")
                        "/dashboard/api/profiles" -> json("""{"profiles":[{"name":"default","path":"/fixture/default"},{"name":"worker","path":"/fixture/worker"}]}""")
                        "/dashboard/api/mcp/servers" -> json("""{"servers":[]}""")
                        "/dashboard/api/auth/ws-ticket" -> {
                            val ticket = "today-ticket-" + UUID.randomUUID().toString().replace("-", "")
                            tickets += ticket
                            json("""{"ticket":"$ticket","ttl_seconds":30}""")
                        }
                        "/dashboard/api/webapp/socket-ticket" -> json("{}").setResponseCode(404)
                        "/dashboard/api/ws" -> {
                            val subprotocols = request.getHeader("Sec-WebSocket-Protocol").orEmpty().split(',').map(String::trim)
                            if (subprotocols.size != 2 || subprotocols[0] != "hermes-gateway-v1" ||
                                !tickets.remove(subprotocols[1].removePrefix("hermes-gateway-ticket."))) {
                                refused += "ticket"
                                json("{}").setResponseCode(403)
                            } else MockResponse().withWebSocketUpgrade(listener())
                                .setHeader("Sec-WebSocket-Protocol", "hermes-gateway-v1")
                        }
                        else -> {
                            refused += path
                            json("{}").setResponseCode(404)
                        }
                    }
                }
            }
        }

        private fun listener() = object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                ws.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"skin":{},"change_events":true,"replay_epoch":"fixture-epoch","session_authority":true}}}""")
            }

            override fun onMessage(ws: WebSocket, text: String) {
                val call = Json.parseToJsonElement(text).jsonObject
                calls += call
                val method = call.getValue("method").jsonPrimitive.content
                val id = call.getValue("id")
                val body = when (method) {
                    "runtime.describe" -> """"result":{"instance_id":"today-runtime-fixture","profile_id":"/fixture/default","authority_epoch":4,"capabilities":["durable-admission-v1","event-replay-v1"],"session_create":{"sources":["cli"],"parameters":["title"]}}"""
                    "session.list" -> """"result":{"scope":"live","sessions":[{"id":"desktop","session_id":"desktop","title":"Desktop fixture conversation","source":"cli","message_count":7,"running":false}]}"""
                    "approval.pending" -> when {
                        holdNextPending.compareAndSet(true, false) -> {
                            pendingHeld.set(true)
                            return
                        }
                        !approvalSupported.get() -> """"error":{"code":-32601,"message":"Method not found"}"""
                        !approvalWaiting.get() -> """"result":{"approvals":[]}"""
                        else -> {
                            val ids = if (manyRequests.get()) (0 until 128).map { "a-$it" } else emptyList()
                            val rows = (ids + requestId.get()).joinToString(",") { request ->
                                """{"request_id":"$request","command":"fixture read","description":"Read fixture","choices":["once","deny"],"allow_permanent":false}"""
                            }
                            """"result":{"approvals":[$rows]}"""
                        }
                    }
                    "session.events.since" -> {
                        val gap = "replay_epoch" !in call.getValue("params").jsonObject
                        val request = requestId.get()
                        val rows = if (gap) "[]" else """[{"session_id":"desktop","seq":1,"replay_epoch":"fixture-epoch","type":"approval.request","payload":{"kind":"approval","prompt_id":"$request","execution_generation":3,"command":"fixture read","description":"Read fixture","choices":["once","deny"]}}]"""
                        val count = if (gap) 0 else 1
                        """"result":{"events":$rows,"epoch":"fixture-epoch","replay_epoch":"fixture-epoch","last_sequence":1,"latest_seq":1,"snapshot_required":$gap,"truncated":$gap,"count":$count}"""
                    }
                    else -> {
                        refused += method
                        """"error":{"code":-32601,"message":"Method not found"}"""
                    }
                }
                val reply = """{"jsonrpc":"2.0","id":$id,$body}"""
                check(Json.parseToJsonElement(reply).jsonObject["id"] == call["id"])
                if (!ws.send(reply)) refused += "response:$method"
            }
        }

        override fun close() = server.close()
    }

    private fun connectFixture(address: String, token: String) {
        val viewModel = vm
        // configure ignores requests during startup recovery and other connection work.
        compose.waitUntil(15_000) {
            viewModel.preferences.value.demo && viewModel.connectionStatus.value == "demo" &&
                !viewModel.connecting.value && !viewModel.busy.value && !viewModel.jobBusy.value &&
                !viewModel.controlBusy.value
        }
        compose.runOnUiThread { viewModel.configure(address, token, true) }
        compose.waitUntil(15_000) { !viewModel.connecting.value && viewModel.connectionStatus.value == "connected" }
    }

    @After fun restoreDemo() {
        compose.waitUntil(15_000) { !vm.connecting.value && !vm.controlBusy.value }
        compose.runOnUiThread { vm.forgetServer() }
        compose.waitUntil(15_000) { vm.preferences.value.demo && !vm.connecting.value }
    }

    @Test fun notificationTapRechecksTheExactRequestAndCannotOpenAReplacement() {
        GatewayFixture().use { fixture ->
            val token = credentials.uniqueToken("today-alert")
            val address = fixture.address
            connectFixture(address, token)
            val scope = vm.profileScope.value
            app.credentials.saveManagement(scope, buildJsonObject {
                put("url", fixture.dashboard)
                put("profile", "default")
                put("debugHttp", true)
                put("tokens", fixture.tokens.json())
            })
            compose.restoreFixtureManagement(management, scope)
            compose.waitUntil(15_000) { management.state.value.signedIn }
            compose.onNodeWithTag("today-live-approval-verify").performScrollTo().performClick()
            compose.waitUntil(15_000) {
                compose.onAllNodesWithTag("today-live-approval-list").fetchSemanticsNodes().isNotEmpty()
            }

            if (Build.VERSION.SDK_INT >= 33) {
                InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
                    app.packageName, Manifest.permission.POST_NOTIFICATIONS
                )
            }
            val previous = vm.preferences.value
            val optedIn = previous.copy(notifications = true, monitorRuns = true)
            val home = "/fixture/default"
            val owner = CanonicalFeedOwner(ManagementTarget(scope, fixture.dashboard, "default", "password · today-owner"),
                checkNotNull(PluginHome.project(JsonPrimitive(home))).identity(), home,
                "today-runtime-fixture", "desktop", 4)
            val approval = SharedApproval("desktop-request", 3, "fixture read", "Read fixture", setOf("once", "deny"))
            val key = ApprovalAlertKey.from(owner, approval)
            val tag = "approval:${key.value}"
            val notifications = app.getSystemService(NotificationManager::class.java)
            try {
                runBlocking {
                    app.preferences.patchUserSettings(optedIn, previous)
                    val origin = checkNotNull(app.credentials.activeManagement(scope))
                    // A muted chat must keep its receipt vacant so that a later check can post once.
                    val prefs = app.alertPrefs()
                    val mute = muteKey(owner.target, owner.homeId, owner.sessionId)
                    val existing = if (prefs.contains(mute)) prefs.getBoolean(mute, false) else null
                    try {
                        prefs.edit().putBoolean(mute, true).apply()
                        ApprovalAlert.post(app, owner, approval, origin)
                        assertFalse(app.database.dao().notificationPosted("approval-posted-v2:" + key.value))
                    } finally {
                        if (existing == null) prefs.edit().remove(mute).apply()
                        else prefs.edit().putBoolean(mute, existing).apply()
                    }
                    // A queued post for a different selection of this exact API must not consume the receipt.
                    ApprovalAlert.post(app, owner, approval, origin.copy(connectionRevision = origin.connectionRevision + 1))
                    assertFalse(app.database.dao().notificationPosted("approval-posted-v2:" + key.value))
                    ApprovalAlert.post(app, owner, approval, origin)
                    ApprovalAlert.post(app, owner, approval, origin)
                }
                // Android publishes queued notifications asynchronously.
                compose.waitUntil(15_000) { notifications.activeNotifications.any { it.tag == tag } }
                val posted = notifications.activeNotifications.single { it.tag == tag }
                assertEquals(Words.ApprovalAlertText.localized(optedIn),
                    posted.notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT))
                assertEquals(0, posted.notification.flags and android.app.Notification.FLAG_AUTO_CANCEL)
                // A monitor can discover a request beyond the foreground reader's first 128 rows.
                fixture.manyRequests.set(true)
                posted.notification.contentIntent.send()
                compose.waitUntil(15_000) {
                    compose.onAllNodesWithText(ApprovalScanWords.NextBatch.localized(optedIn))
                        .fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("approval-alert-status").assertTextEquals(Words.TodayApprovalPartial.localized(optedIn))
                assertNull(management.canonicalViewer.state.value.review)
                assertTrue(notifications.activeNotifications.any { it.tag == tag })
                val firstBatchCalls = fixture.calls.count { it["method"] == JsonPrimitive("approval.pending") }
                compose.onNodeWithTag("approval-alert-action").assertTextEquals(ApprovalScanWords.NextBatch.localized(optedIn))
                    .assertIsEnabled().performClick()
                compose.waitUntil(15_000) {
                    compose.onAllNodesWithText(Words.ApprovalAlertText.localized(optedIn))
                        .fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(firstBatchCalls + 1, fixture.calls.count { it["method"] == JsonPrimitive("approval.pending") })
                assertNull(management.canonicalViewer.state.value.review)
                fixture.manyRequests.set(false)
                compose.onNodeWithTag("approval-alert-action").assertIsEnabled().performClick()
                compose.waitUntil(15_000) {
                    management.canonicalViewer.state.value.review?.approval?.row?.sessionId == "desktop"
                }

                // Retapping retires the open review and starts a distinct lookup. Hold that read
                // so the next tap has to cancel it and check the exact request again.
                val pendingBeforeHold = fixture.calls.count { it["method"] == JsonPrimitive("approval.pending") }
                fixture.holdNextPending.set(true)
                posted.notification.contentIntent.send()
                compose.waitUntil(15_000) {
                    fixture.pendingHeld.get() && management.canonicalViewer.state.value.review == null
                }
                val pendingBeforeRetap = fixture.calls.count { it["method"] == JsonPrimitive("approval.pending") }
                assertEquals(pendingBeforeHold + 1, pendingBeforeRetap)
                fixture.requestId.set("replacement-request")
                posted.notification.contentIntent.send()
                compose.waitUntil(15_000) {
                    compose.onAllNodesWithText(Words.ApprovalAlertUnavailable.localized(optedIn))
                        .fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("approval-alert-action").assertTextEquals(Words.Refresh.localized(optedIn))
                assertEquals(pendingBeforeRetap + 1,
                    fixture.calls.count { it["method"] == JsonPrimitive("approval.pending") })

                // A repeated delivery also refreshes while the previous alert dialog is still open.
                fixture.requestId.set("desktop-request")
                posted.notification.contentIntent.send()
                compose.waitUntil(15_000) {
                    compose.onAllNodesWithText(Words.ApprovalAlertText.localized(optedIn))
                        .fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(pendingBeforeRetap + 2,
                    fixture.calls.count { it["method"] == JsonPrimitive("approval.pending") })
                assertTrue(fixture.calls.none { call -> call["method"] == JsonPrimitive("approval.respond") })
                compose.onNodeWithText(Words.Close.localized(optedIn)).performClick()
            } finally {
                notifications.cancel(tag, 0)
                runBlocking { app.preferences.patchUserSettings(previous, optedIn) }
            }
        }
    }

    @Test fun monitorProfileErrorOpensExistingManagementSetup() {
        GatewayFixture().use { fixture ->
            val token = credentials.uniqueToken("approval-monitor-profile")
            val application = app
            val address = fixture.address
            connectFixture(address, token)
            application.credentials.saveManagement(vm.profileScope.value, buildJsonObject {
                put("url", fixture.dashboard)
                put("profile", "")
                put("debugHttp", true)
                put("tokens", fixture.tokens.json())
            })
            if (Build.VERSION.SDK_INT >= 33) {
                InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
                    application.packageName, Manifest.permission.POST_NOTIFICATIONS
                )
            }
            val previous = vm.preferences.value
            val enabled = previous.copy(notifications = true)
            try {
                runBlocking { application.preferences.patchUserSettings(enabled, previous) }
                compose.waitUntil(10_000) { vm.preferences.value.notifications }
                compose.onNodeWithContentDescription(Words.Settings.localized(vm.preferences.value), useUnmergedTree = true)
                    .performClick()
                // Stop is also enabled. Require a fresh inactive monitor and the exact Start action.
                assertTrue("Notifications must be permitted", BackgroundChecks.permitted(application))
                val toggle = compose.onNodeWithTag("approval-monitor-toggle").performScrollTo()
                    .assertIsDisplayed().assertIsEnabled().assertHasClickAction()
                val observed = linkedSetOf<Words>()
                fun observe(): Words = ApprovalMonitorService.status.value.also {
                    if (observed.size < 8) observed.add(it)
                }
                assertEquals(Words.ApprovalMonitorInactive, observe())
                toggle.assertTextEquals(Words.ApprovalMonitorStart.localized(vm.preferences.value))
                toggle.performClick()
                try {
                    // A blank profile can finish before the first sample. Never require a transient state.
                    compose.waitUntil(15_000) { observe() == Words.ApprovalMonitorSignIn }
                } catch (timeout: ComposeTimeoutException) {
                    val last = ApprovalMonitorService.status.value.name
                    val states = observed.joinToString { it.name }
                    throw AssertionError("Expected ApprovalMonitorSignIn. Observed [$states], final $last", timeout)
                }
                compose.onNodeWithTag("approval-monitor-management").performScrollTo().assertIsDisplayed().performClick()
                compose.onNodeWithTag("management-list").assertIsDisplayed()
                assertEquals(Words.ApprovalMonitorSignIn, ApprovalMonitorService.status.value)
                assertTrue(fixture.calls.none { it["method"] == JsonPrimitive("approval.respond") })
                compose.onNodeWithTag("management-close").performClick()
                compose.onNodeWithTag("approval-monitor-management").performScrollTo().assertIsDisplayed()
            } finally {
                ApprovalMonitorService.stop(application)
                runBlocking { application.preferences.patchUserSettings(previous, enabled) }
            }
        }
    }

    @Test fun monitorPostsAnExactGenericAlertAfterTheActivityStops() {
        GatewayFixture().use { fixture ->
            fixture.approvalWaiting.set(false)
            fixture.requestId.set("background-request")
            val token = credentials.uniqueToken("background-approval")
            val activity = compose.activity
            val scenario = compose.activityRule.scenario
            val application = app
            val address = fixture.address
            connectFixture(address, token)
            val scope = vm.profileScope.value
            application.credentials.saveManagement(scope, buildJsonObject {
                put("url", fixture.dashboard)
                put("profile", "default")
                put("debugHttp", true)
                put("tokens", fixture.tokens.json())
            })

            if (Build.VERSION.SDK_INT >= 33) {
                InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
                    application.packageName, Manifest.permission.POST_NOTIFICATIONS
                )
            }
            val previous = vm.preferences.value
            val optedIn = previous.copy(notifications = true, monitorRuns = false)
            val home = "/fixture/default"
            val owner = CanonicalFeedOwner(ManagementTarget(scope, fixture.dashboard, "default", "password · today-owner"),
                checkNotNull(PluginHome.project(JsonPrimitive(home))).identity(), home,
                "today-runtime-fixture", "desktop", 4)
            val approval = SharedApproval("background-request", 3, "fixture read", "Read fixture", setOf("once", "deny"))
            val key = ApprovalAlertKey.from(owner, approval)
            val tag = "approval:${key.value}"
            val notifications = application.getSystemService(NotificationManager::class.java)
            try {
                runBlocking { application.preferences.patchUserSettings(optedIn, previous) }
                compose.runOnUiThread { ApprovalMonitorService.start(activity, optedIn) }
                compose.waitUntil(15_000) { ApprovalMonitorService.status.value == Words.ApprovalMonitorActive }
                assertTrue(notifications.activeNotifications.none { it.tag == tag })

                fun stopAction() = notifications.activeNotifications.singleOrNull {
                    it.notification.channelId == "hermes_approval_monitor_v1"
                }?.notification?.let {
                    assertTrue((it.flags and Notification.FLAG_LOCAL_ONLY) != 0)
                    it.actions.single().actionIntent
                }
                compose.waitUntil(15_000) { stopAction() != null }
                val oldStop = checkNotNull(stopAction())
                compose.runOnUiThread {
                    ApprovalMonitorService.stop(application)
                    assertEquals(Words.ApprovalMonitorInactive, ApprovalMonitorService.status.value)
                    ApprovalMonitorService.start(activity, optedIn)
                }
                compose.waitUntil(15_000) {
                    ApprovalMonitorService.status.value == Words.ApprovalMonitorActive &&
                        stopAction()?.let { it != oldStop } == true
                }
                val currentStop = checkNotNull(stopAction())
                // Simulate a late tap from the previous notification. The replacement
                // must still observe the next request with the Activity stopped.
                oldStop.send()
                scenario.moveToState(Lifecycle.State.CREATED)
                fixture.approvalWaiting.set(true)
                compose.waitUntil(25_000) { notifications.activeNotifications.any { it.tag == tag } }
                assertEquals(Lifecycle.State.CREATED, scenario.state)
                val posted = notifications.activeNotifications.single { it.tag == tag }.notification
                assertEquals(Words.ApprovalAlertText.localized(optedIn), posted.extras.getCharSequence(Notification.EXTRA_TEXT))
                assertEquals(Words.ApprovalAlertText.localized(optedIn),
                    posted.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT))
                assertTrue(posted.actions.isNullOrEmpty())
                assertTrue((posted.flags and Notification.FLAG_LOCAL_ONLY) != 0)
                assertTrue((posted.publicVersion.flags and Notification.FLAG_LOCAL_ONLY) != 0)
                assertTrue(fixture.calls.any { it["method"] == JsonPrimitive("session.events.since") })
                assertTrue(fixture.calls.none { it["method"] in listOf(
                    JsonPrimitive("session.resume"), JsonPrimitive("approval.respond"), JsonPrimitive("approval.received")) })
                assertEquals(currentStop, stopAction())
                assertEquals(Words.ApprovalMonitorActive, ApprovalMonitorService.status.value)
                currentStop.send()
                compose.waitUntil(10_000) {
                    ApprovalMonitorService.status.value == Words.ApprovalMonitorInactive && stopAction() == null
                }
            } finally {
                ApprovalMonitorService.stop(application)
                notifications.cancel(tag, 0)
                runBlocking { application.preferences.patchUserSettings(previous, optedIn) }
                scenario.moveToState(Lifecycle.State.RESUMED)
            }
        }
    }

    @Test fun authenticatedInboxSeparatesCachedUnsupportedAndCurrentApprovals() {
        GatewayFixture().use { fixture ->
            val token = credentials.uniqueToken("today-live")
            val address = fixture.address
            connectFixture(address, token)
            val scope = vm.profileScope.value
            app.credentials.saveManagement(scope, buildJsonObject {
                put("url", fixture.dashboard)
                put("profile", "default")
                put("debugHttp", true)
                put("tokens", fixture.tokens.json())
            })
            compose.restoreFixtureManagement(management, scope)
            compose.waitUntil(15_000) { management.state.value.signedIn }

            val verify = compose.onNodeWithTag("today-live-approval-verify")
            val list = compose.onNodeWithTag("today-live-approval-list")
            val review = compose.onNodeWithText(Words.SharedApprovalReview.localized(vm.preferences.value))
            val reason = compose.onNodeWithTag("today-live-approval-state")
            fun waitForList() {
                try {
                    compose.waitUntil(15_000) {
                        compose.onAllNodesWithTag("today-live-approval-list").fetchSemanticsNodes().isNotEmpty()
                    }
                } catch (failure: ComposeTimeoutException) {
                    val state = management.state.value
                    val outcome = compose.onAllNodesWithTag("today-live-approval-state").fetchSemanticsNodes().map { it.config }
                    val methods = fixture.calls.map { it["method"] }
                    throw AssertionError("Inbox did not load. Profile: ${state.profile}, signed in: ${state.signedIn}, " +
                        "identity verified: ${state.identity != null}, busy: ${state.busy}, error: ${state.error}, " +
                        "UI: $outcome, routes: ${fixture.routes}, RPC: $methods, refused: ${fixture.refused}", failure)
                }
            }
            compose.waitUntil(15_000) {
                compose.onAllNodesWithTag("today-live-approval-verify").fetchSemanticsNodes().isNotEmpty()
            }
            verify.performScrollTo().performClick()
            waitForList()
            list.performScrollTo().performClick()
            compose.onNodeWithText("desktop-request").assertIsDisplayed()
            review.assertIsEnabled()

            compose.runOnUiThread { vm.controlBusy.value = true }
            try {
                review.assertIsNotEnabled()
                assertTrue(compose.onAllNodesWithText(Words.TodayApprovalCached.localized(vm.preferences.value))
                    .fetchSemanticsNodes().isNotEmpty())
            } finally {
                compose.runOnUiThread { vm.controlBusy.value = false }
            }
            fixture.online.set(false)
            compose.runOnUiThread { vm.refresh() }
            compose.waitUntil(15_000) { !vm.connecting.value && vm.connectionStatus.value == "offline" }
            compose.onNodeWithText("desktop-request").assertIsDisplayed()
            review.assertIsNotEnabled()

            fixture.requestId.set("reconnected-request")
            fixture.online.set(true)
            compose.runOnUiThread { vm.refresh() }
            compose.waitUntil(15_000) { !vm.connecting.value && vm.connectionStatus.value == "connected" }
            compose.waitUntil(15_000) { compose.onNodeWithText("reconnected-request").isDisplayed() }
            compose.onNodeWithText("desktop-request").assertDoesNotExist()
            review.assertIsEnabled()
            compose.onNodeWithText(Words.Close.localized(vm.preferences.value)).performClick()
            val originalPendingReads = fixture.calls.count { it["method"] == JsonPrimitive("approval.pending") }

            compose.runOnUiThread { management.chooseProfile("worker") }
            val unavailable = Words.ViewerProfileTransportUnavailable.localized(vm.preferences.value)
            compose.waitUntil(15_000) {
                !management.state.value.busy && management.state.value.profile == "worker" &&
                    compose.onAllNodesWithText(unavailable).fetchSemanticsNodes().isNotEmpty()
            }
            reason.assertTextContains(unavailable)
            list.assertDoesNotExist()
            assertEquals(originalPendingReads, fixture.calls.count { it["method"] == JsonPrimitive("approval.pending") })

            fixture.approvalSupported.set(false)
            compose.runOnUiThread { management.chooseProfile("default") }
            val unsupported = Words.ViewerUnsupported.localized(vm.preferences.value)
            compose.waitUntil(15_000) {
                !management.state.value.busy && management.state.value.profile == "default" &&
                    compose.onAllNodesWithText(unsupported).fetchSemanticsNodes().isNotEmpty()
            }
            reason.assertTextContains(unsupported)
            list.assertDoesNotExist()
            assertTrue(fixture.refused.toString(), fixture.refused.isEmpty())
            assertEquals(setOf("runtime.describe", "session.list", "approval.pending"),
                fixture.calls.map { it.getValue("method").jsonPrimitive.content }.toSet())
            assertTrue(fixture.calls.filter { it["method"] == JsonPrimitive("approval.pending") }.all {
                it["params"] == buildJsonObject { put("session_id", "desktop") }
            })
        }
    }
}
