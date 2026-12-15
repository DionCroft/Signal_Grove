package org.hermesmobile.app

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.ui.*
import org.junit.Rule
import org.junit.Test

class MessengerUnsavedReplyPanelTest {
    @get:Rule val compose = createComposeRule()

    @Test fun sameChatReconnectShowsOnlyTheTemporaryPublicTextAndLosesItOnAccountChange() {
        val owner = CanonicalFeedOwner(ManagementTarget("a".repeat(64), "https://fixture.invalid/", "default", "fixture"),
            "b".repeat(64), "/fixture/home", "fixture-runtime", "fixture-chat", 7)
        val cursor = CanonicalReplayCursor("fixture-ring", 0)
        val snapshot = CanonicalSessionSnapshot(owner, owner.sessionId, owner.sessionId, "fixture-subscription",
            cursor, 1, 4, false, 0, true)
        val event = CanonicalFeedEvent.parse(buildJsonObject {
            put("type", "message.complete")
            put("session_id", owner.sessionId)
            put("replay_epoch", cursor.epoch)
            put("seq", 1)
            put("admission_id", "fixture-run")
            put("payload", buildJsonObject {
                put("text", "Temporary answer")
                put("reasoning", "Sensitive reasoning")
                put("warning", "Private diagnostic")
                put("unsaved", "disk")
            })
        }, owner, cursor, 262_144)
        // Reconnect has no active timer or new submission, only the retained, same-owner warning.
        val live = SharedChatState(available = true, reply = "Private receipt",
            unsavedReply = checkNotNull(UnsavedReply.read(owner, event)))
        var selection by mutableStateOf(CanonicalViewerSelection(owner.target, owner.homeId, 1, owner.sessionId))
        val viewer = CanonicalViewerState(phase = CanonicalViewerPhase.Following, sessionId = owner.sessionId,
            workspaceSnapshot = snapshot, transcript = CanonicalTranscriptRead(CanonicalTranscriptPage(emptyList(), null, false)))
        compose.setContent {
            val scope = rememberCoroutineScope()
            val controller = remember { SharedChatController(scope, { _, _ -> error("Unexpected action") }) }
            HermesAppTheme(AppPreferences(chinese = false, pinyin = false, reducedMotion = true)) {
                MessengerActivityPanel(live, controller, selection, viewer, online = true) { true }
            }
        }
        compose.onNodeWithTag("messenger-activity").assertIsDisplayed()
            .assertTextContains(ReplyStorageWords.Unsaved.en, substring = true).performClick()
        compose.onNodeWithTag("shared-reply-storage-warning").performScrollTo().assertIsDisplayed()
            .assertTextContains(ReplyStorageWords.Caution.en, substring = true)
        compose.onNodeWithTag("shared-temporary-reply").performScrollTo().assertIsDisplayed().assertTextEquals("Temporary answer")
        for (secret in listOf("Private receipt", "Private diagnostic", "Sensitive reasoning")) {
            compose.onNodeWithText(secret, substring = true).assertDoesNotExist()
        }
        compose.runOnIdle { selection = selection.copy(home = "c".repeat(64)) }
        compose.onNodeWithTag("shared-temporary-reply").assertDoesNotExist()
        compose.onNodeWithTag("messenger-activity").assertDoesNotExist()
    }
}
