package org.hermesmobile.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import org.hermesmobile.app.ui.*
import org.junit.Rule
import org.junit.Test

class SharedDecisionOutcomeTest {
    @get:Rule val compose = createComposeRule()

    @Test fun recoveredChoicesOnlyCoverTheirOwnGenerationAndCannotAnswerAgain() {
        val owner = CanonicalFeedOwner(
            ManagementTarget("a".repeat(64), "https://fixture.invalid/", "default", "test"),
            "b".repeat(64), "/fixture/default", "runtime", "same-chat", 1
        )
        val id = "c".repeat(32)
        val second = "d".repeat(32)
        val activity = SharedChatActivityView(
            SharedAdmissionReference("e".repeat(32), 3), false, SharedAdmissionActivityVersion.V2,
            status = SharedPromptStatus.Terminal,
            events = listOf(SharedAdmissionEvent(384, SharedAdmissionEventKind.Terminal, 100,
                SharedAdmissionExecution(1, 4))),
            confirmedApprovals = listOf(ConfirmedApproval(id, ConfirmedChoice.Once),
                ConfirmedApproval(second, ConfirmedChoice.Deny))
        )
        fun unknown(generation: Long) = SharedDecisionReceipt(owner, id, generation, Words.SharedApprovalUnknown)
        val recovered = SharedChatState(available = true, activity = activity,
            decision = unknown(4), status = Words.SharedApprovalUnknown)
        val current = mutableStateOf(recovered)
        compose.setContent {
            HermesAppTheme(AppPreferences(chinese = false, pinyin = false, reducedMotion = true)) {
                val scope = rememberCoroutineScope()
                val controller = androidx.compose.runtime.remember { SharedChatController(scope, { _, _ -> }) }
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SharedChatStatus(current.value, controller, showApprovalActions = false)
                }
            }
        }
        val once = Words.AllowOnce.en + " · " + id
        val deny = Words.Deny.en + " · " + second
        compose.onNodeWithText(once).assertHasNoClickAction()
        compose.onNodeWithText(deny).assertHasNoClickAction()
        compose.onNodeWithText(DecisionWords.Execution.en).assertExists()
        compose.onNodeWithText(Words.SharedApprovalUnknown.en).assertDoesNotExist()
        compose.onNodeWithTag("shared-decision-receipt").assertDoesNotExist()
        compose.runOnIdle { current.value = recovered.copy(decision = unknown(5)) }
        compose.onNodeWithTag("shared-decision-receipt").assertExists()
        compose.onNodeWithText(Words.SharedApprovalUnknown.en).assertExists()
        compose.runOnIdle { current.value = recovered.copy(approvals = listOf(
            SharedApproval(id, 4, "fixture", "fixture", setOf("once", "deny")))) }
        compose.onNodeWithTag("shared-chat-approval-" + id).assertDoesNotExist()
        compose.onNodeWithText(once).assertDoesNotExist()
        compose.onNodeWithText(deny).assertHasNoClickAction()
        compose.onNodeWithTag("shared-decision-receipt").assertExists()
        compose.runOnIdle { current.value = recovered.copy(available = false) }
        compose.onNodeWithTag("shared-confirmed-decisions").assertDoesNotExist()
        compose.onNodeWithTag("shared-decision-receipt").assertDoesNotExist()
    }
}
