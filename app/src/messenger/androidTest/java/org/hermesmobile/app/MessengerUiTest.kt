package org.hermesmobile.app

import android.os.Build
import androidx.lifecycle.ViewModelProvider
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*
import org.hermesmobile.app.data.HermesCapabilities
import org.hermesmobile.app.data.RemoteMessage
import org.hermesmobile.app.data.RemoteSession
import org.hermesmobile.app.network.FakeHermesApiClient
import org.hermesmobile.app.network.StreamUpdate
import org.hermesmobile.app.ui.HermesViewModel
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.KeyStore
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.hermesmobile.app.data.ChatMessage
import org.hermesmobile.app.data.Conversation
import org.hermesmobile.app.data.ServerConfig
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Private variant on an empty, disposable AVD only. No real API, browser login or prompt submission. */
class MessengerUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var app: HermesApplication

    @Before fun requireIsolatedMessenger() {
        check(BuildConfig.MESSENGER && BuildConfig.DEBUG)
        check(Build.HARDWARE in setOf("ranchu", "goldfish")) { "Use the disposable emulator." }
        app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as HermesApplication
        check(app.packageName == "org.hermesmobile.app.messenger")
        val prefs = runBlocking { app.preferences.flow.first() }
        check(prefs.demo && prefs.url.isBlank() && app.credentials.readConfig() == null &&
            app.credentials.profiles().none { it.hasCredential }) { "Use an unconfigured Messenger install." }
    }

    @Test fun privateRouteShortcutOnlyOpensTheLauncher() {
        val launcher = android.content.ComponentName("com.tailscale.ipn", "com.tailscale.ipn.MainActivity")
        assertNull(org.hermesmobile.app.ui.messengerRouteIntent(null))
        assertNull(org.hermesmobile.app.ui.messengerRouteIntent(
            android.content.ComponentName("wrong.app", "com.tailscale.ipn.MainActivity")))
        val intent = checkNotNull(org.hermesmobile.app.ui.messengerRouteIntent(launcher))
        assertEquals(android.content.Intent.ACTION_MAIN, intent.action)
        assertEquals(launcher, intent.component)
        assertEquals(setOf(android.content.Intent.CATEGORY_LAUNCHER), intent.categories)
        assertNull(intent.data)
        assertNull(intent.extras)
        assertNull(intent.clipData)
        assertEquals(android.content.Intent.FLAG_ACTIVITY_NEW_TASK, intent.flags)
    }

    private fun ready(tag: String): SemanticsNodeInteraction {
        val enabled = hasTestTag(tag) and isEnabled()
        compose.waitUntil(15_000) { compose.onAllNodes(enabled).fetchSemanticsNodes().size == 1 }
        return compose.onNode(enabled)
    }

    private fun checkDraft(value: String) {
        // Android 8 can add IME spans. Compare the exact draft text independently of styling.
        ready("messenger-compose").assert(SemanticsMatcher("Exact unsent message text") {
            it.config[SemanticsProperties.EditableText].text == value
        })
        compose.onNodeWithTag("messenger-send").assertIsNotEnabled()
    }

    @Test fun freshSetupRejectsHttpAndDoesNotRetainATypedTokenAcrossHosts() {
        ActivityScenario.launch(MessengerActivity::class.java).use {
            ready("messenger-settings").assertIsDisplayed()
            val url = ready("messenger-api-url")
            val token = ready("messenger-api-token")
            val save = compose.onNodeWithTag("messenger-api-save")
            save.assertIsNotEnabled()
            url.performScrollTo().performTextReplacement("http://127.0.0.1:1")
            token.performScrollTo().performTextReplacement("synthetic-only")
            save.assertIsNotEnabled()
            url.performScrollTo().performTextReplacement("https://127.0.0.1:1")
            save.assertIsNotEnabled()
            token.performScrollTo().performTextReplacement("synthetic-only")
            save.assertIsEnabled()
            url.performScrollTo().performTextReplacement("https://127.0.0.1:2")
            save.assertIsNotEnabled()
            ready("messenger-settings-back").performClick()
            ready("messenger-conversations").assertIsDisplayed()
            compose.onNodeWithTag("messenger-new").assertDoesNotExist()
            ready("messenger-open-settings").performClick()
            ready("messenger-api-token").assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
            assertNull(app.credentials.readConfig())
        }
    }

    /** An admitted second request loses the stream. Only a read of that run may settle it. */
    private class TwoTurns : FakeHermesApiClient() {
        val sessionsCreated = CopyOnWriteArrayList<String>()
        val submitted = CopyOnWriteArrayList<Pair<String, String>>()
        val reads = AtomicInteger()
        @Volatile var redirect = false
        override suspend fun history(id: String) = if (redirect) {
            org.hermesmobile.app.data.MessageHistory("different", listOf(RemoteMessage("assistant", "Wrong conversation", 4)))
        } else super.history(id)
        private val history = CopyOnWriteArrayList<RemoteMessage>()
        override suspend fun capabilities() = HermesCapabilities(features = buildJsonObject {
            put("session_resources", true)
            put("session_chat", true)
            put("run_events_sse", true)
            put("run_status", true)
        }, endpoints = buildJsonObject { putJsonObject("runs") { put("path", "/v1/runs") } })

        override suspend fun createSession(id: String, title: String): RemoteSession {
            sessionsCreated.add(id)
            return RemoteSession(id, "Conversation fixture")
        }

        override suspend fun submitRun(body: JsonObject, key: String, channelKey: String): String {
            val id = body.getValue("session_id").jsonPrimitive.content
            check(id == sessionsCreated.single())
            submitted.add(id to key)
            val index = submitted.size
            val message = body.getValue("input").jsonPrimitive.content
            check(message == "Question $index")
            history.add(RemoteMessage("user", message, System.currentTimeMillis(), "u$index"))
            history.add(RemoteMessage("assistant", "Answer $index", System.currentTimeMillis() + 1, "a$index"))
            return "fixture_$index"
        }

        override suspend fun messages(id: String): List<RemoteMessage> {
            check(id == sessionsCreated.single())
            return history.toList()
        }

        override fun stream(path: String, body: JsonObject?, key: String, lastEventId: Long?, channelKey: String) = flow {
            check(key == submitted.last().second)
            if (path == "v1/runs/fixture_2/events") throw IOException("Synthetic stream loss")
            check(path == "v1/runs/fixture_1/events")
            emit(StreamUpdate(finalText = "Answer 1", status = "completed", runId = "fixture_1", sequence = 0))
        }

        override suspend fun run(id: String) = buildJsonObject {
            check(id == "fixture_2" || id == "fixture_1")
            if (id == "fixture_2") reads.incrementAndGet()
            put("run_id", id)
            put("session_id", sessionsCreated.single())
            put("status", "completed")
            put("output", "Answer ${id.last()}")
            putJsonArray("pending_controls") {}
        }
    }

    @Test fun followUpSurvivesLostStreamAndReopeningWithoutAnotherSubmission() {
        val config = ServerConfig("https://127.0.0.1:1", "fixture-${UUID.randomUUID()}")
        val api = TwoTurns()
        val dao = app.database.dao()
        try {
            app.credentials.writeConfig(config)
            runBlocking { app.preferences.connection(urlValue = config.url, demoValue = false, httpValue = false) }
            ActivityScenario.launch(MessengerActivity::class.java).use { scenario ->
                ready("messenger-new")
                lateinit var vm: HermesViewModel
                scenario.onActivity { activity ->
                    vm = ViewModelProvider(activity)[HermesViewModel::class.java]
                    check(vm.profileScope.value == config.scope && !vm.connecting.value)
                    // Swap only the disposable loopback client. Exercise the real VM, DAO and UI
                    // without a cleartext exception, test credentials on a server or a production hook.
                    HermesViewModel::class.java.getDeclaredField("api").apply {
                        isAccessible = true
                        set(vm, api)
                    }
                    vm.refresh()
                }
                ready("messenger-new").performClick()
                for (index in 1..2) {
                    ready("messenger-compose").performTextReplacement("Question $index")
                    ready("messenger-send").performClick()
                    compose.waitUntil(15_000) {
                        compose.onAllNodesWithText("Answer $index").fetchSemanticsNodes().size == 1
                    }
                    checkDraft("")
                }
                assertTrue(api.reads.get() > 0)
                ready("messenger-back").performClick()
                ready("messenger-row").performClick()
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithText("Answer 2").fetchSemanticsNodes().size == 1
                }
                checkDraft("")
                assertEquals(1, api.sessionsCreated.size)
                assertEquals(2, api.submitted.size)
                assertEquals(2, api.submitted.map { it.second }.distinct().size)
                assertEquals(api.sessionsCreated.toList(), api.submitted.map { it.first }.distinct())
                val chat = runBlocking { dao.conversations(config.scope).first().single() }
                assertEquals("completed", chat.status)
                assertEquals("fixture_2", chat.runId)
                compose.waitUntil(10_000) { vm.messengerHistoryKey.value == chat.key && !vm.historyLoading.value }
                api.redirect = true
                ready("messenger-check-chat").performClick()
                compose.waitUntil(10_000) {
                    vm.messengerHistoryKey.value.isBlank() && !vm.historyLoading.value && vm.error.value != null
                }
                ready("messenger-compose").performTextReplacement("Keep this unsent")
                checkDraft("Keep this unsent")
                compose.onNodeWithText("Wrong conversation").assertDoesNotExist()
                api.redirect = false
                ready("messenger-check-chat").performClick()
                ready("messenger-send").assertIsEnabled()
                ready("messenger-compose").performTextClearance()
                assertEquals(2, api.submitted.size)
                assertEquals(listOf("Question 1", "Answer 1", "Question 2", "Answer 2"),
                    runBlocking { dao.messages(chat.key).first().map { it.content } })
            }
        } finally {
            runBlocking {
                for (row in dao.conversations(config.scope).first()) {
                    app.requests.deleteConversation(config.scope, row.key)
                    dao.deleteConversation(row.key)
                }
                if (app.credentials.readConfig()?.scope == config.scope) {
                    app.preferences.connection(urlValue = "", demoValue = true, httpValue = false)
                    app.credentials.forget(config.scope)
                }
            }
        }
    }

    @Test fun offlineSearchOpenAndRecreateUnsentDraftWithKeystore() {
        // Unreachable device loopback exercises a saved account with no server or external network.
        val nonce = UUID.randomUUID().toString()
        val config = ServerConfig("https://127.0.0.1:1", "fixture-$nonce")
        val garden = Conversation("${config.scope}:garden", config.scope, "garden", "Quiet garden", updatedAt = 2)
        val forest = Conversation("${config.scope}:forest", config.scope, "forest", "Evening forest", updatedAt = 1)
        val reply = ChatMessage("reply-$nonce", forest.key, "assistant", "A cool breeze in the trees.")
        val draft = "Unsent $nonce"
        val dao = app.database.dao()
        try {
            app.credentials.writeConfig(config)
            runBlocking {
                dao.save(garden)
                dao.save(forest)
                dao.save(reply)
                app.preferences.connection(urlValue = config.url, demoValue = false, httpValue = false)
            }
            ActivityScenario.launch(MessengerActivity::class.java).use { scenario ->
                ready("messenger-search").performTextReplacement("FOREST")
                compose.onNodeWithText(garden.title).assertDoesNotExist()
                compose.onNodeWithText(forest.title).assertIsDisplayed()
                ready("messenger-row").performClick()
                ready("messenger-reply").assertIsDisplayed()
                compose.onNodeWithText(reply.content).assertIsDisplayed()
                ready("messenger-toggle-find").performClick()
                ready("messenger-find").performTextReplacement("absentneedle")
                compose.onNodeWithText(reply.content).assertDoesNotExist()
                ready("messenger-find").performTextReplacement("BREEZE")
                ready("messenger-reply").assertIsDisplayed()
                ready("messenger-toggle-find").performClick()
                ready("messenger-message-actions").performClick()
                ready("messenger-quote").performClick()
                checkDraft("> " + reply.content + "\n\n")
                ready("messenger-compose").performTextClearance()
                checkDraft("")
                ready("messenger-back").performClick()
                ready("messenger-new").performClick()
                checkDraft("")
                ready("messenger-compose").performTextReplacement(draft)
                checkDraft(draft)
                ready("messenger-back").performClick()
                ready("messenger-search").performTextReplacement("garden")
                ready("messenger-row").performClick()
                checkDraft("")
                ready("messenger-back").performClick()
                ready("messenger-new").performClick()
                checkDraft(draft)
                scenario.recreate()
                checkDraft(draft)
                val encrypted = File(app.filesDir, "datastore/messenger_drafts_v1.preferences_pb")
                assertTrue(encrypted.length() > 0)
                assertFalse(encrypted.readBytes().decodeToString().contains(draft))
                val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                assertTrue(keys.containsAlias("signal_grove_messenger_drafts_v1"))
                ready("messenger-compose").performTextClearance()
                ready("messenger-back").performClick()
                ready("messenger-new").performClick()
                checkDraft("")
                runBlocking {
                    assertEquals(listOf(reply), dao.messages(forest.key).first())
                    assertEquals(2, dao.conversations(config.scope).first().size)
                }
            }
        } finally {
            runBlocking {
                dao.deleteConversation(forest.key)
                dao.deleteConversation(garden.key)
                if (app.credentials.readConfig()?.scope == config.scope) {
                    app.preferences.connection(urlValue = "", demoValue = true, httpValue = false)
                    app.credentials.forget(config.scope)
                }
            }
        }
    }
}
