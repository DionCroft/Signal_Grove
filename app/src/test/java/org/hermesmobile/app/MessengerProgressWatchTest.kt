package org.hermesmobile.app

import org.hermesmobile.app.data.SharedChatPending
import org.hermesmobile.app.network.*
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Test

class MessengerProgressWatchTest {
    private val admission = SharedAdmissionReference("fixture", 7)
    private val step = SharedAdmissionEvent(256, SharedAdmissionEventKind.Claimed, 5_000)
    private val activity = SharedChatActivityView(
        admission, false, SharedAdmissionActivityVersion.V2, status = SharedPromptStatus.Started,
        recordedTiming = SharedChatTiming(1_000), events = listOf(step)
    )
    private val observed = SharedChatState(available = true, activity = activity)
    private fun point(state: SharedChatState, wall: Long = 7_000, elapsed: Long = 100) =
        state.progressPoint(state.messengerSignal(wall, elapsed))

    @Test fun pollingOrChangingWallTimeCannotPostponeAQuietStep() {
        val first = checkNotNull(point(observed)).observe(null, 1_000)
        val polled = observed.copy(activity = activity.copy(checkedAt = 77_000, reading = true))
        val same = checkNotNull(point(polled, Long.MAX_VALUE)).observe(first, 57_000)
        assertSame(first, same)
        val missing = polled.copy(activity = activity.copy(checkedAt = 79_000, unavailable = true))
        assertSame(first, checkNotNull(point(missing, 0)).observe(same, 60_999))
        assertEquals(MessengerActivitySignal.Active, first.signal(60_999))
        assertEquals(MessengerActivitySignal.ProgressQuiet, first.signal(61_000))
        assertEquals(MessengerActivitySignal.ProgressQuiet, first.signal(1_021_000))
        assertEquals(256L, first.point.cursor)
    }

    @Test fun aVerifiedReplyPhaseAtTheSameCursorCanEndAStallOnlyOnce() {
        val start = checkNotNull(point(observed)).observe(null, 0)
        val phase = SharedReplyPhase("id", SharedReplyPhaseKind.TextStarted, step.sequence, 7_100,
            SharedAdmissionExecution(1, 1))
        val writing = observed.copy(activity = activity.copy(replyPhases = listOf(phase)))
        val resumed = checkNotNull(point(writing)).observe(start, 71_000)
        assertEquals(MessengerActivitySignal.ProgressResumed, resumed.signal(71_000))
        assertSame(resumed, checkNotNull(point(writing)).observe(resumed, 125_000))
        assertEquals(MessengerActivitySignal.ProgressQuiet, resumed.signal(131_000))
        assertEquals(start.point.cursor, resumed.point.cursor)
        assertFalse(start.point.observe(resumed, 131_000).resumed)
    }

    @Test fun onlyANewerStepOnTheSameRunReportsRecovery() {
        val start = checkNotNull(point(observed)).observe(null, 0)
        val reading = step.copy(sequence = 257, kind = SharedAdmissionEventKind.ToolStarted, recordedAtMs = 90_000)
        val advanced = observed.copy(activity = activity.copy(events = listOf(step, reading)))
        val resumed = checkNotNull(point(advanced)).observe(start, 85_000)
        assertEquals(MessengerActivitySignal.ProgressResumed, resumed.signal(85_000))
        assertEquals(MessengerActivitySignal.Active, resumed.signal(95_000))
        assertEquals(MessengerActivitySignal.ProgressQuiet, resumed.signal(145_000))
        for (other in listOf(admission.copy(id = "other"), admission.copy(sequence = 8))) {
            val next = resumed.point.copy(admission = other, cursor = 258).observe(resumed, 155_000)
            assertEquals(MessengerActivitySignal.Active, next.signal(155_000))
        }
        val reset = start.point.observe(resumed, 155_000)
        assertEquals(MessengerActivitySignal.Active, reset.signal(155_000))
        assertFalse(resumed.toString().contains(admission.id))
    }

    @Test fun aStartedReceiptCanBeTimedBeforeTheFirstActivityPage() {
        val local = SharedChatState(available = true, status = Words.SharedPromptStarted,
            pending = SharedChatPending("local", admission.id, admission.sequence), timing = SharedChatTiming(500))
        val watch = checkNotNull(point(local)).observe(null, 500)
        assertEquals(0L, watch.point.cursor)
        assertEquals(MessengerActivitySignal.ProgressQuiet, watch.signal(60_500))
        assertNull(point(local.copy(pending = null)))
        assertNull(point(local.copy(pending = SharedChatPending("local", null, null))))
        assertNull(point(local.copy(activity = activity.copy(admission = admission.copy(id = "different")))))
        assertNull(point(local.copy(status = Words.SharedPromptQueued)))
        assertNull(point(local.copy(status = SharedSendWords.AwaitingConfirmation)))
        assertNull(point(local.copy(status = Words.SharedPromptUnknown)))
        assertNull(point(local.copy(status = Words.SharedPromptCompleted)))
    }

    @Test fun realHeartbeatsAndExplicitWaitStatesTakePriorityOverTheFallback() {
        val sample = SharedAdmissionHealth(SharedAdmissionHealthSource.WorkerControl, 1, 500, 0, null)
        val health = SharedChatHealthView(SharedAdmissionExecution(1, 3), sample, 100)
        val worker = observed.copy(activity = activity.copy(healthEvidence = health))
        assertNull(point(worker))
        assertEquals(MessengerActivitySignal.WorkerQuiet, worker.messengerSignal(0, 60_100))
        assertNull(point(worker, elapsed = 60_100))
        val missing = observed.copy(activity = activity.copy(healthEvidence = health.copy(reported = false)))
        val hold = checkNotNull(point(missing)).observe(null, 60_100)
        assertEquals(MessengerActivitySignal.ProgressQuiet, hold.signal(120_100))
        assertNull(point(observed.copy(available = false)))
        assertNull(point(observed.copy(approvals = listOf(SharedApproval("a", 3, "", "", setOf("deny"))))))
        for (phase in listOf(SharedPromptStatus.Queued, SharedPromptStatus.Unknown, SharedPromptStatus.Terminal)) {
            assertNull(point(observed.copy(activity = activity.copy(status = phase))))
        }
    }
}
