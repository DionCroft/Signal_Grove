package org.hermesmobile.app

import android.os.Build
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

    private fun ready(tag: String): SemanticsNodeInteraction {
        val enabled = hasTestTag(tag) and isEnabled()
        compose.waitUntil(15_000) { compose.onAllNodes(enabled).fetchSemanticsNodes().size == 1 }
        return compose.onNode(enabled)
    }

    private fun checkDraft(value: String) {
        ready("messenger-compose").assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(value)))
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
