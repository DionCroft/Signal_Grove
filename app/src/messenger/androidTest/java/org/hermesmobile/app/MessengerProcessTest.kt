package org.hermesmobile.app

import android.os.Build
import android.os.Process
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.hermesmobile.app.data.ChatMessage
import org.hermesmobile.app.data.Conversation
import org.hermesmobile.app.data.ServerConfig
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Separate Messenger-only AVD invocations. Force-stop the target between prime and verify. */
class MessengerProcessTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun emulator(stage: String): HermesApplication {
        assumeTrue(InstrumentationRegistry.getArguments().getString("messengerProcess") == stage)
        check(BuildConfig.DEBUG && BuildConfig.MESSENGER && Build.HARDWARE in setOf("ranchu", "goldfish"))
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as HermesApplication
        check(app.packageName == "org.hermesmobile.app.messenger")
        return app
    }

    private val endpoint = "https://127.0.0.1:1"
    private val marker = "messenger-process-fixture"

    private class Fixture(val scope: String) {
        val first = Conversation("$scope:fern", scope, "fern", "Fern trail", updatedAt = 2)
        val second = Conversation("$scope:reed", scope, "reed", "Reed lake", updatedAt = 1)
        val threads = listOf(first, second)
        val replies = threads.map { ChatMessage("${it.key}:reply", it.key, "assistant", "Saved ${it.title}", timestamp = 3) }
        val draft = "Leave the fern trail question unsent."
        suspend fun checkUnchanged(app: HermesApplication) {
            val dao = app.database.dao()
            check(dao.conversations(scope).first() == threads)
            for (reply in replies) check(dao.messages(reply.sessionKey).first() == listOf(reply))
        }
    }

    private fun ready(tag: String): SemanticsNodeInteraction {
        val matcher = hasTestTag(tag) and isEnabled()
        compose.waitUntil(15_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1 }
        return compose.onNode(matcher)
    }

    private fun expectDraft(expected: String) {
        val editor = ready("messenger-compose")
        check(editor.fetchSemanticsNode().config[SemanticsProperties.EditableText].text == expected) {
            "Unexpected draft state for the selected conversation"
        }
        compose.onNodeWithTag("messenger-send").assertIsNotEnabled()
    }

    private fun open(thread: Conversation, expected: String) {
        ready("messenger-search").performTextReplacement(thread.title)
        ready("messenger-row").assert(hasText(thread.title)).performClick()
        ready("messenger-reply").assertIsDisplayed()
        compose.onNodeWithText("Saved ${thread.title}").assertIsDisplayed()
        expectDraft(expected)
    }

    @Test fun prime() {
        val app = emulator("prime")
        val state = app.getSharedPreferences(marker, 0)
        val prefs = runBlocking { app.preferences.flow.first() }
        check(state.all.isEmpty() && prefs.demo && prefs.url.isBlank() && app.credentials.readConfig() == null &&
            app.credentials.profiles().none { it.hasCredential }) { "Requires an unconfigured disposable Messenger emulator." }
        val config = ServerConfig(endpoint, "fixture-${UUID.randomUUID()}")
        val fixture = Fixture(config.scope)
        val dao = app.database.dao()
        check(runBlocking { dao.conversations(config.scope).first().isEmpty() })
        app.credentials.writeConfig(config)
        runBlocking {
            for (thread in fixture.threads) dao.save(thread)
            for (reply in fixture.replies) dao.save(reply)
            app.preferences.connection(urlValue = endpoint, demoValue = false, httpValue = false)
        }
        ActivityScenario.launch(MessengerActivity::class.java).use {
            open(fixture.first, "")
            ready("messenger-compose").performTextReplacement(fixture.draft)
            expectDraft(fixture.draft)
            ready("messenger-back").performClick()
            open(fixture.second, "")
            ready("messenger-back").performClick()
            // A fresh read serializes after the original write, so no sleep is required.
            open(fixture.first, fixture.draft)
        }
        runBlocking { fixture.checkUnchanged(app) }
        check(state.edit().putString("scope", fixture.scope)
            .putLong("processStart", Process.getStartElapsedRealtime()).commit())
    }

    @Test fun verify() {
        val app = emulator("verify")
        val state = app.getSharedPreferences(marker, 0)
        val priorStart = state.getLong("processStart", -1)
        check(priorStart > 0 && Process.getStartElapsedRealtime() > priorStart) { "Requires a new process after prime." }
        val fixture = Fixture(checkNotNull(state.getString("scope", null)))
        val config = checkNotNull(app.credentials.readConfig())
        val prefs = runBlocking { app.preferences.flow.first() }
        check(!prefs.demo && prefs.url == endpoint && !prefs.debugHttp && config.url == endpoint &&
            config.scope == fixture.scope && config.token.startsWith("fixture-") &&
            app.credentials.profiles().filter { it.hasCredential }.single().id == fixture.scope)
        runBlocking { fixture.checkUnchanged(app) }
        ActivityScenario.launch(MessengerActivity::class.java).use {
            open(fixture.second, "")
            ready("messenger-back").performClick()
            open(fixture.first, fixture.draft)
            ready("messenger-compose").performTextClearance()
            ready("messenger-back").performClick()
            open(fixture.first, "")
        }
        // Preserve failure state for diagnosis. Remove only records from this successful fixture.
        runBlocking {
            fixture.checkUnchanged(app)
            check(app.credentials.readConfig()?.scope == fixture.scope)
            val dao = app.database.dao()
            for (thread in fixture.threads) dao.deleteConversation(thread.key)
            app.preferences.connection(urlValue = "", demoValue = true, httpValue = false)
            app.credentials.forget(fixture.scope)
            check(dao.conversations(fixture.scope).first().isEmpty())
            check(app.credentials.readConfig() == null && app.credentials.profile(fixture.scope) == null)
        }
        check(state.edit().remove("scope").remove("processStart").commit())
    }
}
