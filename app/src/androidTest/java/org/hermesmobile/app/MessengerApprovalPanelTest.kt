package org.hermesmobile.app

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.serialization.json.*
import org.hermesmobile.app.background.ApprovalAlertKey
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import org.hermesmobile.app.ui.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real attachment, worker-root review, feed and decision controller. Only the transport is synthetic. */
class MessengerApprovalPanelTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val markers = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)

    private val target = ManagementTarget("a".repeat(64), "https://fixture.invalid/", "default", "fixture · owner")
    private val profile = "/fixture/approval"
    private val home = checkNotNull(PluginHome.project(JsonPrimitive(profile))).identity()
    private val session = "fixture-history"
    private val owner = CanonicalFeedOwner(target, home, profile, "runtime", session, 7)
    private val initial = CanonicalViewerSelection(target, home, 1, session)
    private var selection by mutableStateOf(initial)
    private var access: CanonicalViewerAccess? = null
    private val project = AttachedWorkerProject("fixture-project", "WORKER-A", "E:\\fixture\\checkout",
        "11111111-2222-4333-8444-555555555555")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val decisions = CopyOnWriteArrayList<Pair<SharedApproval, String>>()
    private val cursor = CanonicalReplayCursor("ring", 0)
    private val events = Channel<CanonicalFeedDelivery>(Channel.UNLIMITED)
    private val inventory = CanonicalSessionInventory(
        CanonicalRuntimeBinding(target, home, profile, owner.instanceId, owner.authorityEpoch),
        listOf(CanonicalStoredSession(session, session, session, "Fixture chat", "cli", null, 2, 1.0, true, "fixture"))
    )

    private fun request(generation: Long) = buildJsonObject {
        put("kind", "approval")
        put("prompt_id", "fixture-request")
        put("execution_generation", generation)
        put("command", "read fixture.txt")
        put("description", "Inspect a fixture")
        put("choices", buildJsonArray { add("once"); add("deny"); add("always") })
    }

    private var projectTest = false
    private val admission = SharedAdmissionReference("a".repeat(32), 50)
    private val execution = SharedAdmissionExecution(owner.authorityEpoch, 3)
    private val claim = ProjectActionBinding(owner, admission, execution)
    private val actionId = "c".repeat(32)
    private val writes = CopyOnWriteArrayList<ConfirmedChoice>()
    private var checks = 0
    private var lookups = 0
    private val pending = buildJsonArray {
        add(buildJsonObject {
            put("input_id", "9".repeat(32))
            put("steering", false)
            put("ref", buildJsonObject { put("session_id", session); put("profile_id", profile) })
            put("admission_id", admission.id)
            put("sequence", admission.sequence)
            put("authority_epoch", execution.epoch)
            put("execution_generation", execution.generation)
            put("status", "started")
            put("outcome", JsonNull)
        })
    }

    private inner class Transport : CanonicalViewerLink, CanonicalViewerRepository {
        override val sharedChatAvailable = true
        private val snapshot = CanonicalSessionSnapshot(owner, session, session, "subscription", cursor, 2, 3,
            true, 2, true, CanonicalWorkspaceDirectory.Reported("/fixture/server"),
            if (projectTest) JsonArray(emptyList()) else JsonArray(listOf(request(3))),
            if (projectTest) pending else JsonArray(emptyList()))
        override val attachment = CanonicalGatewayChannel.Attachment(snapshot,
            CanonicalFeedDelivery(CanonicalFeedStatus(CanonicalFeedPhase.Following, cursor, null, 0), emptyList()))
        override val receipt = ManagementOperation("test-resume", target.resourceScope, target.apiScope,
            target.url, target.profile, target.actor, CanonicalResumeAction.Id, session,
            inventory.review(session).summary(), "confirmed", snapshot.receiptSummary(), 1, home)
        override fun observations() = events.receiveAsFlow()
        override suspend fun heartbeat() = Unit
        override fun close() { events.close() }

        override suspend fun prepare(target: ManagementTarget, homeId: String, api: ManagementClient,
                                     tokens: ManagementTokens, scope: CanonicalSessionScope) = inventory
        override suspend fun adopt(review: CanonicalResumeReview, api: ManagementClient, tokens: ManagementTokens,
                                   previous: CanonicalReplayCheckpoint?, requireHeartbeat: Boolean): CanonicalViewerLink {
            review.consume(inventory)
            return this
        }
        override suspend fun lastApplied(target: ManagementTarget, homeId: String, requested: String): CanonicalReplayCheckpoint? = null
        override suspend fun recordApplied(key: String, owner: CanonicalFeedOwner, cursor: CanonicalReplayCursor) = Unit
        override suspend fun readContext(owner: CanonicalFeedOwner, api: ManagementClient, tokens: ManagementTokens) =
            throw CanonicalNotSupported()
        override suspend fun describeWorker() = project
        override suspend fun prepareWorker(project: AttachedWorkerProject) = AttachedWorkerBinding(project, "b".repeat(64))
        override suspend fun listWorker(binding: AttachedWorkerBinding, entry: AttachedWorkerEntry?): AttachedWorkerListing {
            assertSame(project, binding.project)
            assertNull(entry)
            return AttachedWorkerListing("", listOf(AttachedWorkerEntry("fixture.txt", "fixture.txt", false,
                "c".repeat(64))), false, 0)
        }
        override val projectActionsAvailable = projectTest
        override val admissionActivityVersion = SharedAdmissionActivityVersion.V2.takeIf { projectTest }
        override suspend fun readAdmissionActivity(admission: SharedAdmissionReference, after: Long): SharedAdmissionActivity {
            assertEquals(claim.admission, admission)
            val steps = listOf(SharedAdmissionEvent(1, SharedAdmissionEventKind.Admitted, 1_000),
                SharedAdmissionEvent(2, SharedAdmissionEventKind.Claimed, 1_010, execution))
            return SharedAdmissionActivity(SharedPromptStatus.Started, steps.filter { it.sequence > after },
                SharedAdmissionActivityVersion.V2, execution)
        }
        override suspend fun currentProjectAction(binding: ProjectActionBinding): ProjectActionReview {
            assertEquals(claim, binding)
            checks++
            val elapsed = android.os.SystemClock.elapsedRealtime()
            return ProjectActionReview(claim, actionId, "b".repeat(64),
                CronRunOnceScope("fixture-project", "test-worktree", "review/fixture", "WORKER-A",
                    "11111111-2222-4333-8444-555555555555", true, "Write one test marker", "f".repeat(40)),
                elapsed, elapsed + 90_000)
        }
        override suspend fun decideProjectAction(
            review: ProjectActionReview, choice: ConfirmedChoice, permitted: () -> Boolean
        ): ProjectActionReceipt {
            assertTrue(permitted())
            assertEquals(actionId, ProjectActionJournal(markers.root).lookup(claim))
            ProjectActionProtocol.decide(claim, review, choice, android.os.SystemClock.elapsedRealtime())
            writes.add(choice)
            throw GatewayUnavailable()
        }
        override suspend fun projectReceipt(
            binding: ProjectActionBinding, actionId: String, previous: ProjectActionReceipt?
        ): ProjectActionReceipt {
            assertEquals(claim, binding)
            assertEquals(this@MessengerApprovalPanelTest.actionId, actionId)
            lookups++
            return ProjectActionReceipt(binding, actionId, ConfirmedChoice.Once, ProjectActionExecution.Completed,
                "f".repeat(32))
        }
        override suspend fun answerApproval(approval: SharedApproval, choice: String): Boolean {
            decisions.add(approval to choice)
            return true
        }
    }

    private val viewer by lazy {
        CanonicalViewerController(scope, Transport(), { access }, { _, _ -> }, decisions = SharedDecisionStore(markers.root))
    }
    private val live get() = viewer.sharedChat
    private val check = "messenger-approval-checked"
    private val once = "messenger-approval-once"
    private val deny = "messenger-approval-deny"

    private var forwarded by mutableStateOf<ActiveApprovalReview?>(null)

    private fun install() {
        compose.runOnUiThread {
            val tokens = ManagementTokens("fixture-access", "fixture-refresh", "fixture", "owner", 4102444800)
            access = CanonicalViewerAccess(target, home, 1, ManagementClient(target.url, false), tokens)
            viewer.loadSelection(initial, continueChat = true)
        }
        compose.waitUntil(10_000) { viewer.state.value.review != null }
        compose.runOnUiThread { viewer.approve(checkNotNull(viewer.state.value.review), fresh = true) }
        compose.waitUntil(10_000) { viewer.state.value.phase == CanonicalViewerPhase.Following }
        compose.setContent {
            val state by viewer.state.collectAsState()
            val chat by live.state.collectAsState()
            HermesAppTheme(AppPreferences(chinese = false, pinyin = false, reducedMotion = true)) {
                forwarded?.let { ActiveApprovalDialog(it, viewer, { selection }) { forwarded = null } }
                MessengerActivityPanel(chat, live, selection, state, online = true) { selection == initial }
            }
        }
    }

    private fun listReviewedRoot() {
        compose.runOnIdle { viewer.reviewProjectFiles() }
        compose.waitUntil(10_000) { viewer.state.value.projectFiles is CanonicalProjectFiles.Review }
        assertNull(viewer.state.value.verifiedWorkspace)
        compose.runOnIdle { viewer.openProjectFiles(viewer.state.value.projectFiles as CanonicalProjectFiles.Review) }
        compose.waitUntil(10_000) { viewer.state.value.verifiedWorkspace != null && !viewer.state.value.projectReading }
        compose.runOnIdle { viewer.closeProjectFiles() }
    }

    private fun openReview(verified: Boolean): SharedApproval {
        val approval = live.state.value.approvals.single()
        compose.onNodeWithText(approval.command).assertDoesNotExist()
        compose.onNodeWithTag("messenger-activity").performClick()
        compose.onNodeWithTag("messenger-approval-detail").assertIsDisplayed()
        compose.onNodeWithText(Words.TodayApprovalRequestId.en + " · " + approval.id).assertExists()
        compose.onNodeWithText(Words.TodayApprovalGeneration.en + " · " + approval.generation).assertExists()
        compose.onNodeWithText(approval.command).assertExists()
        compose.onNodeWithText(target.profile + " · " + target.actor).assertExists()
        compose.onNodeWithText(session).assertExists()
        compose.onNodeWithText(DecisionWords.Scope.en).assertExists()
        compose.onNodeWithText(DecisionWords.Execution.en).assertExists()
        val worker = compose.onNodeWithText(project.projectId + " · " + project.device)
        val root = compose.onNodeWithText(project.root)
        val unknown = compose.onNodeWithText(DecisionWords.NoWorker.en)
        if (verified) {
            worker.performScrollTo().assertIsDisplayed()
            root.performScrollTo().assertIsDisplayed()
            unknown.assertDoesNotExist()
        } else {
            worker.assertDoesNotExist()
            root.assertDoesNotExist()
            unknown.performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithTag(once).assertIsNotEnabled()
        compose.onNodeWithTag(deny).assertIsNotEnabled()
        compose.onNodeWithTag(check).performScrollTo().assertIsOff().performClick()
        compose.onNodeWithTag(once).assertIsEnabled()
        compose.onNodeWithTag(deny).assertIsEnabled()
        return approval
    }

    private fun assertRecorded(request: SharedApproval, choice: String) {
        compose.waitUntil(10_000) { live.state.value.decision?.status == Words.SharedApprovalRecorded }
        val receipt = checkNotNull(live.state.value.decision)
        assertTrue(receipt.matches(request))
        assertEquals(owner, receipt.owner)
        compose.onNodeWithTag(once).assertDoesNotExist()
        compose.runOnIdle { live.decide(request, choice) }
        assertEquals(listOf(request to choice), decisions.toList())
    }

    private fun deliver(seq: Long, type: String, payload: JsonObject) {
        val event = CanonicalFeedEvent.parse(buildJsonObject {
            put("session_id", session)
            put("replay_epoch", cursor.epoch)
            put("seq", seq)
            put("type", type)
            put("payload", payload)
        }, owner, cursor, 8192)
        val next = cursor.copy(sequence = seq)
        val status = CanonicalFeedStatus(CanonicalFeedPhase.Following, next, null, 0)
        events.trySend(CanonicalFeedDelivery(status, listOf(event))).getOrThrow()
        compose.waitUntil(10_000) { viewer.state.value.cursor == next }
    }

    private fun reviewed(request: SharedApproval): CanonicalViewerSelection {
        val fingerprint = SharedChatProtocol.approvalFingerprint(
            request.id, request.command, request.description, request.choices)
        val notice = CanonicalApprovalNotice(inventory.binding, inventory.rows.single(),
            SharedApprovalNotice(request.id, true, fingerprint))
        return initial.copy(approval = notice.forAlert(request.generation))
    }

    @Test fun verifiedAlertUsesTheOpenWriterAndOnlyTheConfirmedRequestCanContinue() {
        install()
        listReviewedRoot()
        val approval = live.state.value.approvals.single()
        val hint = ApprovalAlertKey.from(owner, approval)
        val verified = reviewed(approval)
        val original = viewer.state.value.workspaceSnapshot
        compose.runOnIdle {
            assertNull(ActiveApprovalReview.from(hint.copy(generation = 4), verified, viewer, initial))
            assertNull(ActiveApprovalReview.from(hint, reviewed(approval.copy(command = "changed")), viewer, initial))
            assertNull(ActiveApprovalReview.from(hint, verified, viewer, initial.copy(contextGeneration = 2)))
            assertNull(ActiveApprovalReview.from(hint, verified.copy(sessionId = "other"), viewer, initial))
            forwarded = checkNotNull(ActiveApprovalReview.from(hint, verified, viewer, initial))
        }
        compose.onNodeWithTag(check).performScrollTo().assertIsOff()
        compose.onNodeWithTag(deny).assertIsNotEnabled()
        assertTrue(decisions.isEmpty())
        assertNull(completedAlertChat(hint, verified, viewer.state.value, live.state.value))
        compose.onNodeWithTag(check).performClick()
        compose.onNodeWithTag(deny).performClick()
        assertRecorded(approval, "deny")
        compose.runOnIdle {
            val state = viewer.state.value
            assertSame(original, state.workspaceSnapshot)
            assertEquals(CanonicalViewerPhase.Following, state.phase)
            assertNull(ActiveApprovalReview.from(hint, verified, viewer, initial))
            val decided = live.state.value
            assertEquals(initial, completedAlertChat(hint, verified, state, decided))
            assertNull(completedAlertChat(hint.copy(generation = 4), verified, state, decided))
            for (status in listOf(DecisionWords.Waiting, Words.SharedApprovalUnknown, Words.ManagementReviewChanged)) {
                val unverified = SharedDecisionReceipt(owner, approval.id, approval.generation, status)
                assertNull(completedAlertChat(hint, verified, state, decided.copy(decision = unverified)))
            }
            val foreign = SharedDecisionReceipt(owner.copy(authorityEpoch = 8), approval.id, approval.generation,
                Words.SharedApprovalRecorded)
            assertNull(completedAlertChat(hint, verified, state, decided.copy(decision = foreign)))
        }
    }

    @Test fun changingIdentityClosesAnAlertOnTheActiveWriterWithoutAnswering() {
        install()
        val request = live.state.value.approvals.single()
        val key = ApprovalAlertKey.from(owner, request)
        compose.runOnIdle { forwarded = checkNotNull(ActiveApprovalReview.from(key, reviewed(request), viewer, initial)) }
        compose.onNodeWithTag(check).performScrollTo().performClick()
        compose.runOnIdle { selection = initial.copy(contextGeneration = 2) }
        compose.waitUntil(5_000) { forwarded == null }
        compose.onNodeWithTag(once).assertDoesNotExist()
        assertTrue(decisions.isEmpty())
        assertEquals(CanonicalViewerPhase.Following, viewer.state.value.phase)
    }

    @Test fun workerAppearsOnlyAfterRootListingAndAllowOnceRecordsOneDecision() {
        install()
        openReview(verified = false)
        compose.onNodeWithText(Words.Cancel.en).performClick()
        assertTrue(decisions.isEmpty())
        listReviewedRoot()
        val approval = openReview(verified = true)
        compose.onNodeWithTag(once).performClick()
        assertRecorded(approval, "once")
    }

    private fun progress(epoch: Long) = buildJsonObject {
        put("stored_session_id", session)
        put("authority_epoch", epoch)
        put("desktop_protocol", "hermes-gateway-v1")
        put("execution_generation", 4)
        put("running", true)
        put("pending", JsonArray(emptyList()))
    }

    @Test fun alertCanFollowAnAdvancedWriterOnlyAfterMatchingSessionInfoWithoutBorrowingItsWorkspace() {
        install()
        listReviewedRoot()
        val original = checkNotNull(viewer.state.value.workspaceSnapshot)
        val previous = live.state.value.approvals.single()
        val oldKey = ApprovalAlertKey.from(owner, previous)
        deliver(1, "approval.request", request(4))
        val current = live.state.value.approvals.single()
        val hint = ApprovalAlertKey.from(owner, current)
        val verified = reviewed(current)
        assertEquals(4L, current.generation)
        assertEquals(3L, original.executionGeneration)
        // A fresh restricted opening must still supply a matching attachment.
        assertFalse(checkNotNull(verified.approval).matches(original, current))
        compose.runOnIdle { assertNull(ActiveApprovalReview.from(hint, verified, viewer, initial)) }
        deliver(2, "session.info", progress(owner.authorityEpoch - 1))
        compose.runOnIdle { assertNull(ActiveApprovalReview.from(hint, verified, viewer, initial)) }
        deliver(3, "session.info", progress(owner.authorityEpoch))
        compose.runOnIdle {
            assertNull(ActiveApprovalReview.from(oldKey, reviewed(previous), viewer, initial))
            assertNull(ActiveApprovalReview.from(hint, verified, viewer, initial.copy(contextGeneration = 2)))
            assertNull(ActiveApprovalReview.from(hint, reviewed(current.copy(command = "changed")), viewer, initial))
            val foreign = owner.copy(authorityEpoch = owner.authorityEpoch + 1)
            val foreignNotice = CanonicalApprovalNotice(
                CanonicalRuntimeBinding(target, home, profile, foreign.instanceId, foreign.authorityEpoch),
                inventory.rows.single(), checkNotNull(verified.approval).request
            ).forAlert(current.generation)
            assertNull(ActiveApprovalReview.from(ApprovalAlertKey.from(foreign, current),
                initial.copy(approval = foreignNotice), viewer, initial))
            forwarded = checkNotNull(ActiveApprovalReview.from(hint, verified, viewer, initial))
        }
        compose.onNodeWithText(DecisionWords.NoWorker.en).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(project.root).assertDoesNotExist()
        compose.onNodeWithText("/fixture/server").assertDoesNotExist()
        compose.onNodeWithTag(check).performScrollTo().assertIsOff().performClick()
        compose.onNodeWithTag(deny).assertIsEnabled().performClick()
        assertRecorded(current, "deny")
        assertSame(original, viewer.state.value.workspaceSnapshot)
        assertEquals(CanonicalViewerPhase.Following, viewer.state.value.phase)
    }

    @Test fun newerExecutionClosesACheckedAlertAndAmbiguousReplacementCannotBeForwarded() {
        install()
        val original = live.state.value.approvals.single()
        val hint = ApprovalAlertKey.from(owner, original)
        compose.runOnIdle { forwarded = checkNotNull(ActiveApprovalReview.from(hint, reviewed(original), viewer, initial)) }
        compose.onNodeWithTag(check).performScrollTo().performClick()
        deliver(1, "session.info", progress(owner.authorityEpoch))
        compose.waitUntil(5_000) { forwarded == null }
        compose.onNodeWithTag(once).assertDoesNotExist()
        deliver(2, "approval.request", request(4))
        deliver(3, "approval.request", JsonObject(request(4) + ("command" to JsonPrimitive("different request"))))
        val changed = live.state.value.approvals.single()
        assertEquals("different request", changed.command)
        compose.runOnIdle {
            assertNull(ActiveApprovalReview.from(ApprovalAlertKey.from(owner, changed), reviewed(changed), viewer, initial))
            assertNull(ActiveApprovalReview.from(hint, reviewed(original), viewer, initial))
        }
        assertTrue(decisions.isEmpty())
    }

    @Test fun advancedGenerationWithdrawsCheckedReviewAndCannotBorrowOldWorkspace() {
        install()
        listReviewedRoot()
        val old = openReview(verified = true)
        deliver(1, "session.info", progress(owner.authorityEpoch - 1))
        compose.onNodeWithTag(check).assertIsOn()
        deliver(2, "session.info", progress(owner.authorityEpoch))
        compose.onNodeWithTag(once).assertDoesNotExist()
        compose.runOnIdle { live.decide(old, "once") }
        deliver(3, "approval.request", request(3))
        assertTrue(live.state.value.approvals.isEmpty())
        assertTrue(decisions.isEmpty())
        deliver(4, "approval.request", request(4))
        val current = openReview(verified = false)
        assertEquals(4L, current.generation)
        compose.onNodeWithTag(deny).performClick()
        assertRecorded(current, "deny")
    }

    @Test fun changingProfilesClosesTheCheckedReviewWithoutRevealingOrAnsweringIt() {
        install()
        listReviewedRoot()
        val old = openReview(verified = true)
        compose.runOnIdle {
            access = null
            selection = initial.copy(target = target.copy(profile = "other"), contextGeneration = 2)
        }
        compose.onNodeWithTag("messenger-activity").assertDoesNotExist()
        compose.onNodeWithTag("messenger-approval-detail").assertDoesNotExist()
        compose.onNodeWithText(old.command).assertDoesNotExist()
        compose.onNodeWithText(project.root).assertDoesNotExist()
        compose.runOnIdle { live.decide(old, "deny") }
        assertTrue(decisions.isEmpty())
    }

    @Test fun activeChatLosesTheProjectDecisionResponseThenLooksUpTheOriginalReceipt() {
        projectTest = true
        install()
        compose.waitUntil(5_000) { live.state.value.activity?.checkedAt != null }
        compose.onNodeWithTag("messenger-activity").performClick()
        assertEquals(0, checks)
        val read = compose.onNodeWithTag("project-action-read")
        read.performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("project-action-check").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("test-worktree").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("project-action-check").performScrollTo().performClick()
        compose.onNodeWithTag("project-action-once").performScrollTo().performClick()
        compose.waitUntil(5_000) { writes.isNotEmpty() }
        compose.onNodeWithTag("project-action-status").assertTextContains("Decision unconfirmed", substring = true)
        compose.onNodeWithTag("project-action-once").assertDoesNotExist()
        read.assertTextContains("Check project receipt", substring = true).performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("project-action-outcome").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("project-action-outcome").assertTextContains("Worker completed", substring = true)
        assertEquals(1, checks)
        assertEquals(1, lookups)
        assertEquals(listOf(ConfirmedChoice.Once), writes.toList())
        assertTrue(decisions.isEmpty())
    }

    @After fun close() {
        compose.runOnUiThread { viewer.close(); scope.cancel() }
    }
}
