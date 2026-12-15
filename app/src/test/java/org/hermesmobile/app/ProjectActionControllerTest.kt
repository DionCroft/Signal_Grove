package org.hermesmobile.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectActionControllerTest {
    @get:Rule val files = TemporaryFolder()
    private val owner = CanonicalViewerFixtures.owner
    private val admission = SharedAdmissionReference("c".repeat(32), 8)
    private val execution = SharedAdmissionExecution(owner.authorityEpoch, 3)
    private val binding = ProjectActionBinding(owner, admission, execution)
    private val action = "e".repeat(32)
    private var now = 99L
    private var valid = true
    private var beat = true

    private inner class Link(
        val claim: ProjectActionBinding = binding,
        val exact: Boolean = true,
        override val projectActionsAvailable: Boolean = true
    ) : CanonicalViewerLink {
        override val receipt: ManagementOperation get() = error("not used")
        override val sharedChatAvailable = true
        override val admissionActivityVersion = SharedAdmissionActivityVersion.V2
        val past = claim.owner.authorityEpoch != execution.epoch
        val rows = buildJsonArray {
            add(buildJsonObject {
                put("input_id", "a".repeat(32))
                put("steering", false)
                put("ref", buildJsonObject {
                    put("session_id", owner.sessionId)
                    put("profile_id", owner.profileId)
                })
                put("admission_id", admission.id)
                put("sequence", admission.sequence)
                put("authority_epoch", owner.authorityEpoch)
                put("execution_generation", 3)
                put("status", "started")
                put("outcome", JsonNull)
            })
        }
        override val attachment = CanonicalGatewayChannel.Attachment(
            CanonicalSessionSnapshot(claim.owner, if (exact) owner.sessionId else "alias",
                owner.sessionId, "test-subscription", CanonicalViewerFixtures.cursor, 1, 3, !past, 1, true,
                pendingPromptRows = if (past) JsonArray(emptyList()) else rows),
            CanonicalViewerFixtures.delivery())
        override fun observations() = emptyFlow<CanonicalFeedDelivery>()
        override suspend fun heartbeat() = Unit
        override fun close() = Unit
        override val latestAdmissionActivityAvailable = past
        override suspend fun readLatestAdmissionActivity() = admission
        override suspend fun readAdmissionActivity(admission: SharedAdmissionReference, after: Long) =
            SharedAdmissionActivity(if (past) SharedPromptStatus.Terminal else SharedPromptStatus.Started,
                listOf(SharedAdmissionEvent(1, SharedAdmissionEventKind.Admitted, 1000),
                    SharedAdmissionEvent(2, SharedAdmissionEventKind.Claimed, 1001, execution)) +
                    if (past) listOf(SharedAdmissionEvent(3, SharedAdmissionEventKind.Terminal, 1010, execution))
                    else emptyList(), admissionActivityVersion, execution)
        var questions = 0
        var writes = 0
        var receipts = 0
        var lose = false
        var noRequest = false
        var winner: ConfirmedChoice? = null
        var atSocket: () -> Unit = {}
        override suspend fun currentProjectAction(binding: ProjectActionBinding): ProjectActionReview? {
            check(claim == binding && !past)
            questions++
            return if (noRequest) null else ProjectActionReview(binding, action, "b".repeat(64),
                CronRunOnceScope("fixture", "checkout", "branch", "TEST",
                    "00112233-abcd-4123-a567-123456789012", true, "Write a marker", "a".repeat(40)),
                now, now + 10)
        }

        private fun receiptValue(): ProjectActionReceipt {
            val allowed = winner == ConfirmedChoice.Once
            return ProjectActionReceipt(claim, action, winner, when {
                winner == null -> ProjectActionExecution.Unknown
                allowed && receipts > 0 -> ProjectActionExecution.Completed
                allowed -> ProjectActionExecution.Unknown
                else -> ProjectActionExecution.NotStarted
            }, if (allowed) "8".repeat(32) else null)
        }

        override suspend fun decideProjectAction(
            review: ProjectActionReview, choice: ConfirmedChoice, permitted: () -> Boolean
        ): ProjectActionReceipt {
            atSocket()
            check(permitted())
            ProjectActionProtocol.decide(claim, review, choice, now)
            writes++
            winner = winner ?: choice
            if (lose) throw IOException("untrusted")
            return receiptValue()
        }

        override suspend fun projectReceipt(
            binding: ProjectActionBinding, actionId: String, previous: ProjectActionReceipt?
        ): ProjectActionReceipt {
            require(binding == claim && actionId == action)
            receipts++
            return receiptValue()
        }
    }

    private suspend fun TestScope.attach(link: Link): SharedChatController {
        val chat = SharedChatController(this, { _, _ -> }, elapsedNow = { now },
            decisions = SharedDecisionStore(files.root, StandardTestDispatcher(testScheduler)),
            decisionFresh = { beat })
        chat.attach(link) { valid }
        chat.start()
        runCurrent()
        return chat
    }

    private fun TestScope.open(chat: SharedChatController, expected: ProjectActionBinding = binding): ProjectActionController {
        assertEquals(expected, chat.projectBinding())
        val panel = checkNotNull(chat.projectActions(expected) { valid })
        panel.read()
        panel.read()
        runCurrent()
        return panel
    }

    @Test fun uncertainAllowRecoversWinnerOnNewConnectionWithoutReopeningOrResubmitting() = runTest {
        val link = Link().apply { lose = true }
        val chat = attach(link)
        val panel = open(chat)
        val review = checkNotNull(panel.state.value.review)
        panel.decide(review, ConfirmedChoice.Once)
        panel.decide(review, ConfirmedChoice.Deny)
        runCurrent()
        assertEquals(ProjectActionStatus.Uncertain, panel.state.value.status)
        assertEquals(1, link.questions)
        assertEquals(1, link.writes)
        panel.close()
        chat.close()
        val other = binding.copy(owner = owner.copy(authorityEpoch = owner.authorityEpoch + 1))
        val next = Link(other).also { it.winner = link.winner }
        val reopened = attach(next)
        val recovered = open(reopened, other)
        recovered.decide(review, ConfirmedChoice.Once)
        runCurrent()
        assertEquals(1, next.receipts)
        assertEquals(0, next.questions + next.writes)
        val receipt = checkNotNull(recovered.state.value.receipt)
        assertEquals(ConfirmedChoice.Once, receipt.decision)
        assertEquals(ProjectActionExecution.Completed, receipt.execution)
        assertFalse(recovered.state.value.toString().contains(action))
        reopened.close()
    }

    @Test fun competingViewsUseOneReservationAndDisplayTheActualWinner() = runTest {
        val link = Link().apply { winner = ConfirmedChoice.Deny }
        val chat = attach(link)
        val a = open(chat)
        val b = open(chat)
        for (view in listOf(a, b)) view.decide(checkNotNull(view.state.value.review), ConfirmedChoice.Once)
        runCurrent()
        assertEquals(1, link.writes)
        val found = listOf(a, b).single { it.state.value.receipt != null }
        assertEquals(ProjectActionExecution.NotStarted, found.state.value.receipt?.execution)
        assertEquals(ConfirmedChoice.Deny, found.state.value.receipt?.decision)
        val uncertain = if (found === a) b else a
        assertEquals(ProjectActionStatus.Uncertain, uncertain.state.value.status)
        uncertain.read()
        runCurrent()
        assertEquals(1, link.receipts)
        assertEquals(1, link.writes)
        assertEquals(ConfirmedChoice.Deny, uncertain.state.value.receipt?.decision)
        chat.close()
    }

    @Test fun missingHeartbeatExpiryDismissAndNewGenerationBlockAllWrites() = runTest {
        val link = Link()
        val chat = attach(link)
        val panel = open(chat)
        val expired = checkNotNull(panel.state.value.review)
        now = expired.expiresAtMs
        panel.decide(expired, ConfirmedChoice.Once)
        assertEquals(ProjectActionStatus.Expired, panel.state.value.status)
        val second = open(chat)
        val dismissed = checkNotNull(second.state.value.review)
        second.dismiss()
        second.decide(dismissed, ConfirmedChoice.Once)
        val next = open(chat)
        beat = false
        assertNull(chat.projectBinding())
        next.decide(checkNotNull(next.state.value.review), ConfirmedChoice.Once)
        beat = true
        val last = open(chat)
        chat.apply(listOf(CanonicalFeedEvent.parse(buildJsonObject {
            put("type", "session.info"); put("session_id", owner.sessionId)
            put("replay_epoch", "ring"); put("seq", 5)
            put("payload", buildJsonObject {
                put("stored_session_id", owner.sessionId); put("authority_epoch", owner.authorityEpoch)
                put("desktop_protocol", "hermes-gateway-v1")
                put("execution_generation", 4); put("running", true); put("pending", JsonArray(emptyList()))
            })
        }, owner, CanonicalViewerFixtures.cursor, 65536)))
        assertFalse(last.reviewable())
        last.decide(checkNotNull(last.state.value.review), ConfirmedChoice.Once)
        runCurrent()
        assertEquals(0, link.writes)
        assertNull(ProjectActionJournal(files.root).lookup(binding))
        chat.close()
    }

    @Test fun lossOfForegroundAtSocketLeavesOnlyAReceiptCheck() = runTest {
        val link = Link().apply { atSocket = { valid = false } }
        val chat = attach(link)
        val a = open(chat)
        a.decide(checkNotNull(a.state.value.review), ConfirmedChoice.Once)
        runCurrent()
        assertEquals(action, ProjectActionJournal(files.root).lookup(binding))
        assertEquals(0, link.writes)
        valid = true
        val b = open(chat)
        assertEquals(ProjectActionStatus.Uncertain, b.state.value.status)
        assertEquals(1, link.questions)
        assertEquals(1, link.receipts)
        assertNull(b.state.value.review)
        chat.close()
    }

    @Test fun capabilityExactIdAndValidLocalGuardAreMandatory() = runTest {
        for (invalid in listOf(Link(exact = false), Link(projectActionsAvailable = false))) {
            val chat = attach(invalid)
            assertNull(chat.projectBinding())
            assertNull(chat.projectActions(binding) { true })
            chat.close()
        }
        val link = Link().apply { noRequest = true }
        val chat = attach(link)
        assertEquals(ProjectActionStatus.NothingPending, open(chat).state.value.status)
        link.noRequest = false
        files.root.resolve("project-actions-v1").writeText("blocked")
        assertEquals(ProjectActionStatus.InvalidJournal, open(chat).state.value.status)
        assertEquals(1, link.questions)
        assertEquals(0, link.writes + link.receipts)
        chat.close()
    }
}
