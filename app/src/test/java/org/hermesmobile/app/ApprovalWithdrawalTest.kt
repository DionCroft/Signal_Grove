package org.hermesmobile.app

import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.hermesmobile.app.background.ApprovalAlertDelivery
import org.hermesmobile.app.background.ApprovalAlertKey
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class ApprovalWithdrawalTest {
    @get:Rule val folders = TemporaryFolder()
    private val fixture = CanonicalViewerFixtures
    private val owner = fixture.owner.copy(sessionId = "history")
    private val request = SharedApproval("first-request", 3, "fixture read", "Read fixture", setOf("once", "deny"))
    private val key = ApprovalAlertKey.from(owner, request)

    private fun payload(approval: SharedApproval, settled: Boolean) = buildJsonObject {
        put("prompt_id", approval.id)
        put("execution_generation", approval.generation)
        if (!settled) {
            put("kind", "approval")
            put("command", approval.command)
            put("description", approval.description)
            put("choices", JsonArray(approval.choices.map { JsonPrimitive(it) }))
        }
    }

    private fun event(
        seq: Long, approval: SharedApproval = request, settled: Boolean = true
    ) = CanonicalFeedEvent.parse(buildJsonObject {
        put("session_id", owner.sessionId)
        put("replay_epoch", fixture.cursor.epoch)
        put("seq", seq)
        put("type", if (settled) "approval.settled" else "approval.request")
        put("payload", payload(approval, settled))
    }, owner, fixture.cursor, 65_536)

    private inner class Viewer(val tests: TestScope) : CanonicalViewerLink, CanonicalViewerRepository {
        val closed = mutableListOf<Pair<CanonicalFeedOwner, ApprovalAlertKey>>()
        val live = Channel<CanonicalFeedDelivery>(Channel.UNLIMITED)
        var access: CanonicalViewerAccess? = CanonicalViewerAccess(fixture.target, fixture.home, 1,
            ManagementClient(fixture.target.url, false), fixture.tokens)
        var answer: suspend () -> Boolean = { true }
        var answers = 0
        private val decisions = SharedDecisionStore(folders.newFolder(), StandardTestDispatcher(tests.testScheduler))
        val viewer = CanonicalViewerController(tests, this, { access }, { _, _ -> },
            now = { tests.testScheduler.currentTime }, decisions = decisions,
            withdrawApproval = { bound, alert -> closed.add(bound to alert) })
        val chat get() = viewer.sharedChat

        override val attachment = CanonicalGatewayChannel.Attachment(
            CanonicalSessionSnapshot(owner, owner.sessionId, "reported", "subscription", fixture.cursor,
                2, request.generation, true, 0, true, approvalRows = JsonArray(listOf(payload(request, false)))),
            fixture.delivery())
        override val receipt = fixture.receipt()
        override val sharedChatAvailable = true
        override fun observations() = live.receiveAsFlow()
        override suspend fun heartbeat() = Unit
        override fun close() { live.close() }
        override suspend fun answerApproval(approval: SharedApproval, choice: String): Boolean {
            assertEquals(request, approval)
            assertEquals("once", choice)
            answers++
            return answer()
        }
        override suspend fun prepare(target: ManagementTarget, homeId: String, api: ManagementClient,
            tokens: ManagementTokens, scope: CanonicalSessionScope) = fixture.inventory(scope)
        override suspend fun adopt(review: CanonicalResumeReview, api: ManagementClient, tokens: ManagementTokens,
            previous: CanonicalReplayCheckpoint?, requireHeartbeat: Boolean): CanonicalViewerLink = this
        override suspend fun readContext(owner: CanonicalFeedOwner, api: ManagementClient,
            tokens: ManagementTokens): HermesContextStats = throw CanonicalNotSupported()
        override suspend fun lastApplied(target: ManagementTarget, homeId: String, requested: String): CanonicalReplayCheckpoint? = null
        override suspend fun recordApplied(key: String, owner: CanonicalFeedOwner, cursor: CanonicalReplayCursor) = Unit

        fun open(fromAlert: Boolean) {
            val notice = if (fromAlert) {
                val digest = SharedChatProtocol.approvalFingerprint(request.id, request.command, request.description, request.choices)
                CanonicalApprovalNotice(fixture.binding, fixture.inventory().rows.single(),
                    SharedApprovalNotice(request.id, true, digest)).forAlert(key.generation)
            } else null
            viewer.loadSelection(CanonicalViewerSelection(fixture.target, fixture.home, 1, owner.sessionId, notice), true)
            tests.runCurrent()
            viewer.approve(checkNotNull(viewer.state.value.review), false)
            tests.runCurrent()
            assertEquals(CanonicalViewerPhase.Following, viewer.state.value.phase)
            assertEquals(request, chat.state.value.approvals.single())
            assertTrue(closed.isEmpty())
        }

        fun decide() {
            chat.decide(chat.state.value.approvals.single(), "once")
            tests.runCurrent()
            assertEquals(1, answers)
        }

        fun receive(frame: CanonicalFeedEvent) {
            live.trySend(fixture.delivery(frame.sequence, listOf(frame))).getOrThrow()
            tests.runCurrent()
        }
    }

    private suspend fun TestScope.checkViewer(
        fromAlert: Boolean = true, check: suspend Viewer.() -> Unit
    ) {
        val h = Viewer(this)
        try {
            h.open(fromAlert)
            check(h)
        } finally {
            h.viewer.close()
            runCurrent()
        }
    }

    @Test fun recordedAndAlreadyResolvedCloseOnlyTheExactAlertOnce() = runTest {
        for (recorded in listOf(true, false)) checkViewer {
            answer = { recorded }
            decide()
            assertEquals(if (recorded) Words.SharedApprovalRecorded else Words.SharedApprovalAlreadyResolved,
                chat.state.value.decision?.status)
            assertEquals(listOf(owner to key), closed)
            receive(event(5))
            assertEquals(listOf(owner to key), closed)
            assertEquals(1, answers)
        }
    }

    @Test fun lostReplyWaitsForExactClosureEvenAfterTheDecisionControlsDisappear() = runTest {
        checkViewer(fromAlert = false) {
            answer = { throw IOException("synthetic lost reply") }
            decide()
            assertEquals(Words.SharedApprovalUnknown, chat.state.value.decision?.status)
            receive(event(5, request.copy(id = "other")))
            receive(event(6, request.copy(generation = 4)))
            chat.apply(listOf(event(5)))
            assertTrue(closed.isEmpty())
            receive(event(7))
            receive(event(8))
            assertEquals(listOf(owner to key), closed)
            assertEquals(DecisionWords.Closed, chat.state.value.decision?.status)
            assertEquals(1, answers)
        }
    }

    @Test fun settlementWhileAnAnswerIsPendingCannotWithdrawTwice() = runTest {
        checkViewer {
            val finished = CompletableDeferred<Boolean>()
            answer = { finished.await() }
            decide()
            assertTrue(closed.isEmpty())
            receive(event(5))
            assertEquals(listOf(owner to key), closed)
            finished.complete(true)
            tests.runCurrent()
            assertEquals(listOf(owner to key), closed)
            assertEquals(1, answers)
        }
    }

    @Test fun changedGrantWhileAwaitingResponseKeepsTheAlert() = runTest {
        checkViewer {
            val finished = CompletableDeferred<Boolean>()
            answer = { finished.await() }
            decide()
            access = null
            finished.complete(true)
            tests.runCurrent()
            chat.apply(listOf(event(5)))
            assertTrue(closed.isEmpty())
        }
    }

    @Test fun settlementFromAnotherViewerUsesTheOriginalFingerprintAndGeneration() = runTest {
        checkViewer(fromAlert = false) {
            val later = request.copy(generation = 4, description = "Later request")
            receive(event(5, later, settled = false))
            assertTrue(closed.isEmpty())
            receive(event(6))
            assertEquals(listOf(owner to key), closed)
            assertEquals(later, chat.state.value.approvals.single())
            receive(event(7, later))
            assertEquals(listOf(owner to key, owner to ApprovalAlertKey.from(owner, later)), closed)
            assertEquals(0, answers)
        }
    }

    @Test fun conflictingFingerprintsCannotBeDisambiguatedByAnIdOnlySettlement() = runTest {
        checkViewer {
            receive(event(5, request.copy(command = "replacement"), settled = false))
            receive(event(6))
            assertTrue(closed.isEmpty())
            assertEquals(0, answers)
        }
    }

    private class Shade {
        var delivery = ApprovalAlertDelivery()
        val receipts = mutableSetOf<String>()
        val visible = mutableSetOf<String>()
        val cancelled = mutableListOf<String>()
        var active = true
        var posted = 0
        suspend fun post(key: ApprovalAlertKey, remember: suspend () -> Unit = {}) = delivery.post(
            key = key, allowed = { active },
            alreadyPosted = { key.postedReceipt in receipts || key.closedReceipt in receipts },
            notify = { posted++; visible.add(key.notificationTag); true },
            recordPosted = { remember(); receipts.add(key.postedReceipt) },
            withdraw = { visible.remove(key.notificationTag) }
        )

        suspend fun settle(key: ApprovalAlertKey, remember: suspend () -> Unit = {}) = delivery.settle(
            key, { active }, recordClosed = {
                remember()
                if (key.postedReceipt !in receipts) receipts.add(key.closedReceipt)
            }, cancel = { tag -> cancelled.add(tag); visible.remove(tag) }
        )
    }

    @Test fun aLateMonitorPostCannotRecreateAnAlreadySettledTag() = runTest {
        val shade = Shade()
        shade.settle(key)
        shade.post(key)
        shade.delivery = ApprovalAlertDelivery()
        shade.post(key)
        assertEquals(0, shade.posted)
        assertEquals(setOf(key.closedReceipt), shade.receipts)
        assertEquals(listOf("approval:${key.value}"), shade.cancelled)
        val adjacent = ApprovalAlertKey.from(owner, request.copy(generation = 4))
        shade.post(adjacent)
        assertEquals(setOf(adjacent.notificationTag), shade.visible)
    }

    @Test fun pendingReceiptWriteFinishesBeforeOnlyItsOwnTagIsCancelled() = runTest {
        val shade = Shade()
        val other = ApprovalAlertKey.from(owner.copy(sessionId = "other"), request)
        shade.post(other)
        val finish = CompletableDeferred<Unit>()
        val posting = launch { shade.post(key) { finish.await() } }
        runCurrent()
        assertEquals(setOf(other.notificationTag, key.notificationTag), shade.visible)
        val closure = launch { shade.settle(key) }
        runCurrent()
        assertTrue(shade.cancelled.isEmpty())
        finish.complete(Unit)
        posting.join()
        closure.join()
        shade.settle(key)
        shade.post(key)
        assertEquals(listOf(key.notificationTag), shade.cancelled)
        assertEquals(setOf(other.notificationTag), shade.visible)
        assertEquals(setOf(key.postedReceipt, other.postedReceipt), shade.receipts)
    }

    @Test fun losingTheOriginalGrantBeforeOrDuringCleanupCannotCancelAnotherSelectionsNotice() = runTest {
        val shade = Shade()
        shade.post(key)
        shade.active = false
        shade.settle(key)
        shade.active = true
        shade.settle(key) { shade.active = false }
        assertTrue(shade.cancelled.isEmpty())
        assertEquals(setOf(key.notificationTag), shade.visible)
    }
}
