package org.hermesmobile.app

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MessengerActivityPolicyTest {
    @get:Rule val files = TemporaryFolder()

    private val owner = CanonicalFeedOwner(
        ManagementTarget("a".repeat(64), "https://hermes.invalid/", "default", "test actor"),
        "b".repeat(64), "/fixture/home", "fixture", "one", 2
    )
    private val selection = CanonicalViewerSelection(owner.target, owner.homeId, 3, owner.sessionId)
    private val approval = SharedApproval("approval-42", 7, "fixture command", "private text", setOf("once", "deny"))
    private val live = SharedChatState(available = true, approvals = listOf(approval))

    @Test fun gatewayDelayAndQueueWaitAreDifferentAndNeitherMeansFailure() {
        val local = SharedChatState(status = SharedSendWords.AwaitingConfirmation, timing = SharedChatTiming(1_000))
        assertEquals(MessengerActivitySignal.WaitingForGateway, local.messengerSignal(60_999, 1_000_000))
        assertEquals(MessengerActivitySignal.GatewayDelayed, local.messengerSignal(61_000, 0))
        val queued = local.copy(status = Words.SharedPromptQueued)
        assertEquals(MessengerActivitySignal.WaitingForPickup, queued.messengerSignal(1_000, 10))
        assertEquals(MessengerActivitySignal.PickupDelayed, queued.messengerSignal(61_000, 10))
        assertEquals(MessengerActivitySignal.Active,
            queued.copy(status = Words.SharedPromptStarted).messengerSignal(300_000, 10))
        assertEquals(MessengerActivitySignal.Unconfirmed,
            queued.copy(status = Words.SharedPromptUnknown).messengerSignal(300_000, 10))
    }

    private fun activity(source: SharedAdmissionHealthSource, recovered: Boolean = false): SharedChatActivityView {
        val observed = SharedAdmissionHealth(source, 5, 3_000, 4_000, if (recovered) 3_000 else null)
        return SharedChatActivityView(SharedAdmissionReference("verified", 2), false, SharedAdmissionActivityVersion.V2,
            status = SharedPromptStatus.Started, recordedTiming = SharedChatTiming(1_000),
            healthEvidence = SharedChatHealthView(SharedAdmissionExecution(2, 7), observed, 100))
    }

    @Test fun observedRunRequiresItsOwnClockAndVerifiedHealthSignal() {
        val worker = SharedChatState(activity = activity(SharedAdmissionHealthSource.WorkerControl))
        assertEquals(MessengerActivitySignal.Active, worker.messengerSignal(Long.MAX_VALUE, 56_099))
        assertEquals(MessengerActivitySignal.WorkerQuiet, worker.messengerSignal(0, 56_100))
        val recorded = checkNotNull(worker.activity)
        assertEquals(MessengerActivitySignal.Active,
            worker.copy(activity = recorded.copy(healthEvidence = recorded.health?.copy(reported = false)))
                .messengerSignal(1_000_000, 1_000_000))
        assertEquals(MessengerActivitySignal.Ended,
            worker.copy(activity = recorded.copy(status = SharedPromptStatus.Terminal)).messengerSignal(0, 56_100))
        assertEquals(MessengerActivitySignal.PickupDelayed,
            worker.copy(activity = recorded.copy(status = SharedPromptStatus.Queued)).messengerSignal(62_000, 0))
        val restored = SharedChatState(activity = activity(SharedAdmissionHealthSource.ExternalWorkerControl, true))
        assertEquals(MessengerActivitySignal.WorkerRecovered, restored.messengerSignal(0, 100))
        val model = SharedChatState(activity = activity(SharedAdmissionHealthSource.ExternalProviderOutput, true))
        assertEquals(MessengerActivitySignal.ProviderRecovered, model.messengerSignal(0, 100))
        assertEquals(MessengerActivitySignal.ProviderQuiet, model.messengerSignal(0, 56_100))
        // Unknown completion wins over a stale health record when checking our own prompt.
        val missing = worker.copy(status = Words.SharedReceiptUnavailable, activity = recorded.copy(originatedHere = true))
        assertEquals(MessengerActivitySignal.Unconfirmed, missing.messengerSignal(0, 56_100))
    }

    @Test fun approvalsRequireTheSameLiveObjectChoiceAndOwner() {
        for (answer in listOf("once", "deny")) assertTrue(messengerApprovalCurrent(live, approval, answer, selection, owner))
        for (answer in listOf("always", "session", "", "ONCE")) {
            assertFalse(messengerApprovalCurrent(live, approval, answer, selection, owner))
        }
        for (state in listOf(
            live.copy(available = false), live.copy(busy = true), live.copy(status = Words.SharedApprovalUnknown),
            live.copy(approvals = emptyList()), live.copy(approvals = listOf(approval.copy())),
            live.copy(approvals = listOf(approval.copy(generation = 8))),
            live.copy(approvals = listOf(approval, approval.copy(command = "different")))
        )) assertFalse(messengerApprovalCurrent(state, approval, "once", selection, owner))
        val denied = approval.copy(choices = setOf("deny"))
        assertFalse(messengerApprovalCurrent(live.copy(approvals = listOf(denied)), denied, "once", selection, owner))
        for (changed in listOf(selection.copy(target = owner.target.copy(profile = "other")),
            selection.copy(target = owner.target.copy(apiScope = "e".repeat(64))),
            selection.copy(target = owner.target.copy(actor = "other")), selection.copy(home = "c".repeat(64)),
            selection.copy(sessionId = "another"))) {
            assertFalse(messengerApprovalCurrent(live, approval, "deny", changed, owner))
        }
    }

    @Test fun simultaneousDecisionReviewAndRestartCanNeverSpendTheRequestTwice() {
        val directory = files.newFolder("decisions")
        val barrier = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val attempts = List(4) { pool.submit<Boolean> {
                barrier.await(3, TimeUnit.SECONDS)
                MessengerDecisionGuard(directory).reserve(owner, approval)
            } }
            barrier.countDown()
            assertEquals(1, attempts.count { it.get(5, TimeUnit.SECONDS) })
        } finally {
            pool.shutdownNow()
        }
        val guard = MessengerDecisionGuard(directory)
        assertTrue(guard.blocked(owner, approval))
        assertFalse(guard.reserve(owner, approval.copy(description = "replayed text")))
        val marker = checkNotNull(directory.listFiles()).single()
        assertTrue(marker.name.matches(Regex("[a-f0-9]{64}")))
        assertArrayEquals(byteArrayOf(1), marker.readBytes())
        assertFalse(guard.blocked(owner.copy(sessionId = "two"), approval))
        assertFalse(guard.blocked(owner.copy(homeId = "d".repeat(64)), approval))
        assertTrue(guard.reserve(owner, approval.copy(generation = 8)))
        assertTrue(guard.reserve(owner, approval.copy(id = "new-id")))
        assertFalse(MessengerDecisionGuard(File(marker, "invalid")).reserve(owner, approval))
    }
}
