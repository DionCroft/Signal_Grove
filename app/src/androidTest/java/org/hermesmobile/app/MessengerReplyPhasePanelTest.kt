package org.hermesmobile.app

import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Replayed V2 activity from another viewer. No live connection or local reply text is needed. */
class MessengerReplyPhasePanelTest {
    @get:Rule val compose = createComposeRule()

    private val owner = CanonicalFeedOwner(
        ManagementTarget("a".repeat(64), "https://fixture.invalid/", "default", "fixture"),
        "b".repeat(64), "/fixture/home", "fixture-runtime", "fixture-chat", 7
    )
    private var selected by mutableStateOf(CanonicalViewerSelection(owner.target, owner.homeId, 1, owner.sessionId))
    private val snapshot = CanonicalSessionSnapshot(owner, owner.sessionId, owner.sessionId, "fixture-subscription",
        CanonicalReplayCursor("fixture-ring", 0), 1, 4, true, 0, true)
    private val viewer = CanonicalViewerState(phase = CanonicalViewerPhase.Following, sessionId = owner.sessionId,
        workspaceSnapshot = snapshot)
    private val admission = SharedAdmissionReference("c".repeat(32), 1)
    private val execution = SharedAdmissionExecution(7, 4)
    private val start = 1_700_000_000_000L
    private val claimed = listOf(
        SharedAdmissionEvent(128, SharedAdmissionEventKind.Admitted, start, SharedAdmissionExecution(7, null)),
        SharedAdmissionEvent(256, SharedAdmissionEventKind.Claimed, start + 1_000, execution)
    )
    private val step = SharedAdmissionToolStep("d".repeat(32), "private-event-start", SharedAdmissionTool.ReadFile)
    private val reading = claimed + SharedAdmissionEvent(257, SharedAdmissionEventKind.ToolStarted,
        start + 2_000, execution, step)
    private val returned = reading + SharedAdmissionEvent(258, SharedAdmissionEventKind.ToolCompleted,
        start + 3_000, execution, step.copy(eventId = "private-event-end"))
    private val first = SharedReplyPhase(admission.id + ":2:text_started", SharedReplyPhaseKind.TextStarted,
        256, start + 9_000, execution)
    private val saving = SharedReplyPhase(admission.id + ":2:saving_reply", SharedReplyPhaseKind.SavingReply,
        258, start + 5_000, execution)
    private val initial = SharedChatActivityView(
        admission, originatedHere = false, version = SharedAdmissionActivityVersion.V2,
        status = SharedPromptStatus.Started, events = claimed, replyPhases = listOf(first)
    )
    private var activity by mutableStateOf(initial)
    private val panel get() = compose.onNodeWithTag("messenger-activity")
    private val details get() = compose.onNodeWithTag("messenger-activity-detail")
    private val firstTag = "messenger-phase-text_started"
    private val savingTag = "messenger-phase-saving_reply"

    private fun display(trilingual: Boolean = false) {
        val preferences = AppPreferences(chinese = trilingual, pinyin = trilingual, reducedMotion = true)
        compose.setContent {
            val scope = rememberCoroutineScope()
            val controller = remember { SharedChatController(scope, { _, _ -> error("Unexpected action") }) }
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                HermesAppTheme(preferences) {
                    Box(Modifier.widthIn(max = 340.dp)) {
                        MessengerActivityPanel(SharedChatState(available = true, activity = activity,
                            reply = "private response body"), controller, selected, viewer, online = true) { true }
                    }
                }
            }
        }
    }

    private fun date(phase: SharedReplyPhase) = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
        .format(Date(phase.recordedAtMs))

    @Test fun laterToolSupersedesFirstTextAndStalledSaveRemainsVisibleUntilTerminalReceipt() {
        display(trilingual = true)
        panel.assertIsDisplayed().assertTextContains("Reply text started\n已开始生成回复\nYǐ kāishǐ shēngchéng huífù", substring = true)
        compose.runOnIdle { activity = activity.copy(events = reading) }
        panel.assertTextContains("read_file", substring = true)
        compose.onNodeWithText("Reply text started", substring = true).assertDoesNotExist()
        compose.runOnIdle { activity = activity.copy(events = returned, replyPhases = listOf(first, saving)) }
        panel.assertTextContains("Saving reply\n正在保存回复\nZhèngzài bǎocún huífù", substring = true)
        compose.runOnIdle {
            val sample = SharedAdmissionHealth(SharedAdmissionHealthSource.WorkerControl, 1, start, 75_000, null)
            activity = activity.copy(healthEvidence = SharedChatHealthView(execution, sample, SystemClock.elapsedRealtime()))
        }
        panel.assertTextContains("Worker heartbeat delayed", substring = true)
        compose.onNodeWithTag("messenger-last-confirmed-step", useUnmergedTree = true)
            .assertIsDisplayed().assertTextContains("Saving reply", substring = true)
            .assertTextContains(date(saving), substring = true)
        compose.runOnIdle {
            val end = SharedAdmissionEvent(384, SharedAdmissionEventKind.Terminal, start + 6_000, execution)
            activity = activity.copy(events = returned + end, status = SharedPromptStatus.Terminal,
                completedReply = true, healthEvidence = null)
        }
        panel.assertTextContains(Words.SharedPromptCompleted.en, substring = true)
        compose.onNodeWithTag("messenger-last-confirmed-step", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Saving reply", substring = true).assertDoesNotExist()
    }

    @Test fun detailsKeepEqualAnchorEventsInReceiptOrderAfterClockRollbackAndHideOnChatChange() {
        val started = first.copy(afterSequence = 258)
        activity = initial.copy(events = returned, replyPhases = listOf(started, saving))
        display()
        panel.assertTextContains("Saving reply", substring = true).performClick()
        // One summary item, then the two markers. Align both below the long activity card.
        details.performScrollToIndex(1)
        compose.onNodeWithTag(firstTag).assertIsDisplayed().assertTextContains("Reply text started", substring = true)
            .assertTextContains(date(started), substring = true)
        compose.onNodeWithTag(savingTag).assertIsDisplayed().assertTextContains("Saving reply", substring = true)
            .assertTextContains(date(saving), substring = true)
        val textRow = compose.onNodeWithTag(firstTag).fetchSemanticsNode()
        val saveRow = compose.onNodeWithTag(savingTag).fetchSemanticsNode()
        assertTrue("Phase order must follow the receipt", textRow.positionInRoot.y < saveRow.positionInRoot.y)
        compose.onNodeWithText("private response body").assertDoesNotExist()
        compose.onNodeWithText("private-event-", substring = true).assertDoesNotExist()
        compose.onNodeWithText(started.id, substring = true).assertDoesNotExist()
        compose.runOnIdle { selected = selected.copy(sessionId = "other-chat") }
        panel.assertDoesNotExist()
        details.assertDoesNotExist()
        compose.onNodeWithTag(savingTag).assertDoesNotExist()
    }
}
