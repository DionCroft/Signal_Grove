package org.hermesmobile.app

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import java.util.UUID
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.ui.*
import org.junit.Rule
import org.junit.Test

class MessengerHeldDraftUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun draftSurvivesReopeningOnlyForItsOriginalOwnerAndNeverEnablesSend() {
        val target = ManagementTarget("a".repeat(64), "https://fixture.invalid/", "default", "fixture")
        val owner = CanonicalViewerSelection(target, "home", 1, UUID.randomUUID().toString())
        val selection = mutableStateOf(owner)
        val text = "Unsent from this device"
        compose.setContent {
            val current = selection.value
            key(current) {
                val draft = rememberMessengerDraft(messengerDraftKey(current.target.apiScope, current.sessionId, current))
                MaterialTheme { MessengerHeldDraft(draft) }
            }
        }
        fun ready() {
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag("messenger-compose") and isEnabled()).fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithTag("messenger-send", useUnmergedTree = true).assertIsNotEnabled()
        }

        ready()
        compose.onNodeWithTag("messenger-compose").performTextReplacement(text)
        compose.onNodeWithTag("messenger-compose").assertTextContains(text)
        compose.onNodeWithTag("messenger-send", useUnmergedTree = true).assertIsNotEnabled()
        compose.runOnIdle { selection.value = owner.copy(target = target.copy(profile = "second")) }
        ready()
        compose.onNodeWithText(text).assertDoesNotExist()
        compose.runOnIdle { selection.value = owner.copy(contextGeneration = 2) }
        ready()
        compose.onNodeWithTag("messenger-compose").assertTextContains(text).performTextClearance()
        compose.onNodeWithTag("messenger-send", useUnmergedTree = true).assertIsNotEnabled()
    }
}
