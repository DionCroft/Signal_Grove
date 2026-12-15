package org.hermesmobile.app

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.hermesmobile.app.data.*
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The phone reaches Hermes, but its authenticated serving observer reports no ready model. */
class MessengerInferenceUnavailableTest {
    @get:Rule(order = 0) val credentials = CredentialFixtureRule()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun existingApiChatKeepsEncryptedDraftAndNeverSendsOnRecovery() {
        val activity = compose.activity
        val vm = compose.runOnUiThread { ViewModelProvider(activity)[HermesViewModel::class.java] }
        val management = compose.runOnUiThread { ViewModelProvider(activity)[ManagementViewModel::class.java] }
        val dao = (activity.application as HermesApplication).database.dao()
        val token = credentials.uniqueToken("inference-fixture")
        val row = """{"id":"existing","title":"Earlier conversation","source":"api_server","last_active":100}"""
        val draft = "Keep this phone draft"
        val recovered = AtomicBoolean()
        val reads = AtomicInteger()
        val catalog = AtomicInteger()
        val writes = AtomicInteger()
        val unexpected = AtomicInteger()
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method != "GET") {
                        writes.incrementAndGet()
                        return MockResponse().setResponseCode(405)
                    }
                    if (request.getHeader("Authorization") != "Bearer $token") {
                        unexpected.incrementAndGet()
                        return MockResponse().setResponseCode(401)
                    }
                    val body = when (request.requestUrl?.encodedPath) {
                        "/work/v1/capabilities" -> """{"features":{"model_runtime_status_v1":true,"model_options":true,
                            "session_resources":true,"session_chat":true,"run_events_sse":true},"endpoints":{
                            "runs":{"method":"POST","path":"/v1/runs"},
                            "model_runtime_status":{"method":"GET","path":"/api/model/runtime-status"},
                            "model_options":{"method":"GET","path":"/api/model/options"}}}"""
                        "/work/api/jobs" -> """{"jobs":[]}"""
                        "/work/api/sessions" -> """{"data":[$row],"has_more":false}"""
                        "/work/api/sessions/existing" -> """{"session":$row}"""
                        "/work/api/sessions/existing/messages" -> """{"session_id":"existing","data":[
                            {"id":"a","role":"assistant","content":"Earlier answer","timestamp":2}]}"""
                        "/work/api/model/runtime-status" -> {
                            reads.incrementAndGet()
                            val available = recovered.get()
                            val status = if (available) "ready" else "unavailable"
                            val state = if (available) "ready" else "offline"
                            val time = System.currentTimeMillis()
                            """{"object":"signalgrove.model_runtime","schema_version":1,"observed_at":$time,
                                "status":"$status","models":[{"provider":"spark-fixture","model":"synthetic",
                                "state":"$state","verified":$available}]}"""
                        }
                        "/work/api/model/options" -> {
                            catalog.incrementAndGet()
                            return MockResponse().setResponseCode(503)
                        }
                        else -> {
                            unexpected.incrementAndGet()
                            return MockResponse().setResponseCode(404)
                        }
                    }
                    return MockResponse().setHeader("Content-Type", "application/json").setBody(body)
                }
            }
            val config = ServerConfig(server.url("work/").toString(), token, true)
            val key = config.scope + ":existing"
            val visible = mutableStateOf(true)
            try {
                compose.waitUntil(15_000) { vm.connectionStatus.value == "demo" && !vm.connecting.value }
                compose.runOnUiThread { vm.configure(config.url, token, true) }
                compose.waitUntil(15_000) {
                    !vm.connecting.value && !vm.preferences.value.demo && vm.connectionStatus.value == "connected" &&
                        vm.conversations.value.any { it.key == key }
                }
                compose.runOnUiThread { vm.select(key) }
                compose.waitUntil(15_000) { vm.messengerHistoryKey.value == key && !vm.historyLoading.value }
                val chat = vm.conversations.value.single { it.key == key }
                assertTrue(vm.requestedRuntime.value.followServing)
                compose.setContent {
                    HermesAppTheme(vm.preferences.collectAsStateWithLifecycle().value) {
                        if (visible.value) MessengerThread(vm, management, chat, config.scope, key,
                            MessengerNetwork(true, 0), Words.Connected, back = {}, settings = {})
                    }
                }
                fun composer(): SemanticsNodeInteraction {
                    val enabled = hasTestTag("messenger-compose") and isEnabled()
                    compose.waitUntil(15_000) { compose.onAllNodes(enabled).fetchSemanticsNodes().size == 1 }
                    return compose.onNode(enabled)
                }

                composer().performTextReplacement(draft)
                compose.onNodeWithTag("messenger-send", useUnmergedTree = true).assertIsEnabled().performClick()
                compose.waitUntil(15_000) { reads.get() > 0 && !vm.busy.value }
                val reason = org.hermesmobile.app.ui.SharedSendWords.FollowServingNoneReady.localized(vm.preferences.value)
                val banner = compose.onNodeWithTag("error-banner-summary")
                compose.waitUntil(8_000) { banner.isDisplayed() }
                banner.assertTextEquals(reason).assertIsDisplayed()
                assertEquals("", vm.activity.value)
                composer().assertTextContains(draft)
                assertEquals(1, reads.get())
                assertEquals(0, catalog.get())
                assertEquals(0, writes.get())

                // Discard the composer and restore it by the same profile and session key after recovery.
                compose.runOnIdle { visible.value = false }
                compose.waitForIdle()
                recovered.set(true)
                compose.runOnUiThread { vm.refreshDiscovery(DiscoveryResource.RuntimeModels, force = true) }
                compose.waitUntil(15_000) {
                    vm.discovery.value.results[DiscoveryResource.RuntimeModels]?.let { ModelRuntimeStatus.parse(it).status } == "ready"
                }
                compose.runOnIdle { visible.value = true }
                composer().assertTextContains(draft)
                compose.onNodeWithTag("messenger-send", useUnmergedTree = true).assertIsEnabled()
                assertEquals(key, vm.selected.value)
                assertTrue(runBlocking { checkNotNull(dao.conversation(key)).pendingKey.isBlank() })
                assertEquals(listOf("Earlier answer"), runBlocking { dao.history(key).map { it.content } })
                assertEquals(2, reads.get())
                assertEquals(0, catalog.get())
                assertEquals(0, writes.get())
                assertEquals(0, unexpected.get())
                composer().performTextClearance()
            } finally {
                compose.runOnIdle { visible.value = false }
                compose.waitForIdle()
                compose.runOnUiThread { vm.forgetServer() }
                compose.waitUntil(15_000) { vm.preferences.value.demo && !vm.connecting.value }
                runBlocking { dao.deleteConversation(key) }
            }
        }
    }
}
