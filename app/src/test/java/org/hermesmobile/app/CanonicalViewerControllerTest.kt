package org.hermesmobile.app

import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException
import kotlinx.serialization.json.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CanonicalViewerControllerTest {
    private class Link:CanonicalViewerLink {
        override var attachment=CanonicalGatewayChannel.Attachment(CanonicalViewerFixtures.snapshot(CanonicalWorkspaceDirectory.Reported("/fixture/old")),CanonicalViewerFixtures.delivery())
        override val receipt=CanonicalViewerFixtures.receipt()
        val events=Channel<CanonicalFeedDelivery>(Channel.UNLIMITED)
        var beats=0;var closes=0;var beat:suspend ()->Unit={}
        override var sharedChatAvailable = false
        override var admissionActivityVersion: SharedAdmissionActivityVersion? = null
        override var latestAdmissionActivityAvailable = false
        override var admissionHealthAvailable = false
        var readHealth: suspend (SharedAdmissionReference, SharedAdmissionExecution) -> SharedAdmissionHealth? =
            { _, _ -> error("Unexpected admission health read") }
        override suspend fun readAdmissionHealth(admission: SharedAdmissionReference, claim: SharedAdmissionExecution) =
            readHealth(admission, claim)
        override var latestWaitingActivityAvailable = false
        var waitingReads = 0
        var waiting: suspend () -> SharedAdmissionReference? = { error("Unexpected waiting activity read") }
        override suspend fun readLatestWaitingActivity(): SharedAdmissionReference? {
            waitingReads++
            return waiting()
        }
        var latestReads = 0
        var latest: suspend () -> SharedAdmissionReference? = { error("Unexpected latest activity read") }
        override suspend fun readLatestAdmissionActivity(): SharedAdmissionReference? {
            latestReads++
            return latest()
        }
        var readActivity: suspend (SharedAdmissionReference, Long) -> SharedAdmissionActivity =
            { _, _ -> error("Unexpected admission activity read") }
        override suspend fun readAdmissionActivity(admission: SharedAdmissionReference, after: Long) =
            readActivity(admission, after)
        override var scheduledInboxAvailable = false
        var pending: SharedChatPending? = null
        var recover: suspend (SharedChatPending) -> SharedPromptReceipt? = { null }
        var readReceipt: suspend (SharedChatPending) -> SharedPromptReceipt = { error("Unexpected receipt read") }
        override var browserTimelineAvailable = false
        var browserRun: BrowserTimeline? = null
        override suspend fun readBrowserTimeline(previous: BrowserTimeline?) = browserRun
        var browserOffer: BrowserReview? = null
        var reviewReads = 0
        override suspend fun readBrowserReview(timeline: BrowserTimeline): BrowserReview? {
            reviewReads++
            return browserOffer
        }
        var claim: suspend (BrowserTimeline, () -> Boolean) -> Boolean = { _, _ -> error("Unexpected claim") }
        override suspend fun acquireBrowserControl(timeline: BrowserTimeline, permitted: () -> Boolean) =
            claim(timeline, permitted)
        var phoneProposal: suspend (BrowserTimeline, () -> Boolean) -> Boolean =
            { _, _ -> error("Unexpected phone proposal") }
        override suspend fun proposeBrowserStep(timeline: BrowserTimeline, permitted: () -> Boolean) =
            phoneProposal(timeline, permitted)
        var browserCommand: suspend (BrowserTimeline, BrowserControl, () -> Boolean) -> Boolean =
            { _, _, _ -> error("Unexpected browser control") }
        override suspend fun controlBrowser(
            timeline: BrowserTimeline, command: BrowserControl, permitted: () -> Boolean
        ) = browserCommand(timeline, command, permitted)
        var submissions = 0
        var beforeClaim: suspend () -> Unit = {}
        var submit: suspend (String) -> SharedPromptReceipt? = { error("Unexpected prompt submission") }
        override suspend fun pendingPrompt() = pending
        override suspend fun recoverPrompt(pending: SharedChatPending) = recover(pending)
        override suspend fun checkPrompt(pending: SharedChatPending) = readReceipt(pending)
        override suspend fun sendPrompt(text: String, onClaimed: suspend () -> Unit): SharedPromptReceipt? {
            submissions++
            beforeClaim()
            onClaimed()
            return submit(text)
        }
        val decisions = mutableListOf<Pair<SharedApproval, String>>()
        var decisionFailure: Exception? = null
        override suspend fun answerApproval(approval: SharedApproval, choice: String): Boolean {
            decisions.add(approval to choice)
            decisionFailure?.let { throw it }
            return true
        }
        override fun observations()=events.receiveAsFlow()
        override suspend fun heartbeat() {beats++;beat()}
        var onClose: () -> Unit = {}
        override fun close() {if(closes==0) {closes++;onClose();events.close()}}
    }
    private class Repo:CanonicalViewerRepository {
        var link=Link();var prepares=0;var adoptions=0;var cursorReads=0
        val storedSelections = mutableListOf<String>()
        var workspaceCalls=0;var workspaceGate:CompletableDeferred<Unit>?=null;var workspaceError:Exception?=null
        val contextOwners = mutableListOf<CanonicalFeedOwner>()
        val transcriptCursors = mutableListOf<String?>()
        var transcriptReader: suspend (String?) -> CanonicalTranscriptPage = { throw CanonicalNotSupported() }
        val completionOfferCursors = mutableListOf<String?>()
        var completionOffersReader: suspend (String?) -> CanonicalTranscriptPage = { throw CanonicalNotSupported() }
        val scheduledInboxOwners = mutableListOf<CanonicalFeedOwner>()
        val observedInboxOwners = mutableListOf<CanonicalFeedOwner>()
        var inboxStatuses: Flow<CanonicalInboxSyncStatus?> = emptyFlow()
        val markedDeliveries = mutableListOf<Pair<CanonicalFeedOwner, String>>()
        var inboxReader: suspend () -> CanonicalInboxSyncStatus = { throw CanonicalNotSupported() }
        var inboxMarkUnread = 0
        var contextReader: suspend () -> HermesContextStats = { HermesContextStats(8192, null, 1024, 1050, 3) }
        var requireHeartbeat=false;var previous:CanonicalReplayCheckpoint?=null
        var savedPrevious:CanonicalReplayCheckpoint?=null
        var reconnecting = false
        var prepareGate:CompletableDeferred<Unit>?=null;var adoptGate:CompletableDeferred<Unit>?=null
        var prepareError:Exception?=null;var adoptError:Exception?=null
        var inventoryReader: (CanonicalSessionScope) -> CanonicalSessionInventory =
            { CanonicalViewerFixtures.inventory(it) }
        val saves=mutableListOf<CanonicalReplayCheckpoint>();val savedKeys=mutableListOf<String>()
        var save:suspend ()->Unit={}
        override suspend fun prepare(target:ManagementTarget,homeId:String,api:ManagementClient,tokens:ManagementTokens,scope:CanonicalSessionScope):CanonicalSessionInventory {
            prepares++;prepareGate?.let {withContext(NonCancellable) {it.await()}};prepareError?.let {throw it}
            return inventoryReader(scope)
        }
        override suspend fun prepareStoredSelection(
            target: ManagementTarget, homeId: String, api: ManagementClient, tokens: ManagementTokens, sessionId: String
        ): CanonicalSessionInventory {
            storedSelections += sessionId
            return prepare(target, homeId, api, tokens, CanonicalSessionScope.Stored)
        }
        override suspend fun adopt(review:CanonicalResumeReview,api:ManagementClient,tokens:ManagementTokens,previous:CanonicalReplayCheckpoint?,requireHeartbeat:Boolean):CanonicalViewerLink {
            adoptions++;this.previous=previous;this.requireHeartbeat=requireHeartbeat
            reconnecting = review.continuingOpen
            adoptGate?.let {withContext(NonCancellable) {it.await()}};adoptError?.let {throw it}
            review.consume(review.expected);return link
        }
        override suspend fun changeWorkspace(review:CanonicalWorkspaceReview,api:ManagementClient,tokens:ManagementTokens):CanonicalWorkspaceAcknowledgement {
            workspaceCalls++;review.consume(review.expected)
            workspaceGate?.let {withContext(NonCancellable) {it.await()}};workspaceError?.let {throw it}
            return CanonicalWorkspaceAcknowledgement.parse(buildJsonObject {
                put("session_id",review.expected.owner.sessionId);put("operation","workspace");put("revision",3);put("execution_generation",4);put("cwd",review.requestedDirectory)
            },review)
        }
        override suspend fun readContext(owner: CanonicalFeedOwner, api: ManagementClient, tokens: ManagementTokens): HermesContextStats {
            contextOwners += owner
            return contextReader()
        }
        override suspend fun readTranscript(owner: CanonicalFeedOwner, api: ManagementClient, tokens: ManagementTokens,
                                            cursor: String?): CanonicalTranscriptPage {
            assertEquals(link.attachment.snapshot.owner, owner)
            transcriptCursors += cursor
            return transcriptReader(cursor)
        }
        override suspend fun readCompletionOffers(
            owner: CanonicalFeedOwner, api: ManagementClient, tokens: ManagementTokens, cursor: String?
        ): CanonicalTranscriptPage {
            assertEquals(link.attachment.snapshot.owner, owner)
            assertSame(CanonicalViewerFixtures.tokens, tokens)
            completionOfferCursors += cursor
            return completionOffersReader(cursor)
        }
        override fun observeScheduledInboxStatus(owner: CanonicalFeedOwner): Flow<CanonicalInboxSyncStatus?> {
            observedInboxOwners += owner
            return inboxStatuses
        }
        override suspend fun syncScheduledInbox(
            owner: CanonicalFeedOwner, api: ManagementClient, tokens: ManagementTokens
        ): CanonicalInboxSyncStatus {
            scheduledInboxOwners += owner
            return inboxReader()
        }
        override suspend fun markScheduledDeliverySeen(owner: CanonicalFeedOwner, deliveryId: String): Int {
            markedDeliveries += owner to deliveryId
            return inboxMarkUnread
        }
        override suspend fun lastApplied(target:ManagementTarget,homeId:String,requested:String):CanonicalReplayCheckpoint? {cursorReads++;return savedPrevious}
        override suspend fun recordApplied(key:String,owner:CanonicalFeedOwner,cursor:CanonicalReplayCursor) {save();savedKeys+=key;saves+=CanonicalReplayCheckpoint(owner,cursor)}
    }
    @get:org.junit.Rule val decisionFiles = org.junit.rules.TemporaryFolder()

    private class Harness(val tests:TestScope, val decisionRoot: java.io.File) {
        val decisions = SharedDecisionStore(decisionRoot, StandardTestDispatcher(tests.testScheduler))
        val f=CanonicalViewerFixtures;val repo=Repo();val guards=mutableSetOf<Any>()
        val gates=mutableListOf<CompletableDeferred<Unit>>()
        var access:CanonicalViewerAccess?=CanonicalViewerAccess(f.target,f.home,1,ManagementClient(f.target.url,false),f.tokens)
        val viewer=CanonicalViewerController(tests,repo,{access},{owner,busy->if(busy) guards.add(owner) else guards.remove(owner)},
            now={tests.testScheduler.currentTime},heartbeatDelay=100,heartbeatDeadline=200,decisions=decisions,
            browserElapsed = { tests.testScheduler.currentTime })
        suspend fun loaded(scope:CanonicalSessionScope=CanonicalSessionScope.Live) {viewer.load(scope);tests.runCurrent();assertEquals(CanonicalViewerPhase.Inventory,viewer.state.value.phase)}
        suspend fun opened(fresh:Boolean=false) {loaded();viewer.review("history");viewer.approve(checkNotNull(viewer.state.value.review),fresh);tests.runCurrent()}
    }
    private suspend fun TestScope.exercise(block:suspend Harness.()->Unit) {
        val h=Harness(this, decisionFiles.newFolder())
        try {block(h)} finally {h.repo.prepareGate?.complete(Unit);h.repo.adoptGate?.complete(Unit);h.viewer.close();h.gates.forEach {it.complete(Unit)};runCurrent()}
        assertTrue(h.guards.isEmpty())
    }

    private fun event(sequence:Long,type:String,values:Map<String,String>)=CanonicalFeedEvent.parse(kotlinx.serialization.json.buildJsonObject {
        put("type",kotlinx.serialization.json.JsonPrimitive(type));put("session_id",kotlinx.serialization.json.JsonPrimitive(CanonicalViewerFixtures.owner.sessionId))
        put("replay_epoch",kotlinx.serialization.json.JsonPrimitive(CanonicalViewerFixtures.cursor.epoch));put("seq",kotlinx.serialization.json.JsonPrimitive(sequence))
        put("payload",kotlinx.serialization.json.buildJsonObject {for((key,value) in values) put(key,kotlinx.serialization.json.JsonPrimitive(value))})
    },CanonicalViewerFixtures.owner,CanonicalViewerFixtures.cursor,65536)

    private fun Harness.approvalSelection(): CanonicalViewerSelection {
        val request = SharedChatProtocol.pendingApprovals(Json.parseToJsonElement(
            """{"approvals":[{"request_id":"exact-approval","command":"read fixture","description":"Reviewed action","choices":["once","deny"],"allow_permanent":false}]}"""
        ).jsonObject).single()
        val row = f.inventory().rows.single()
        return CanonicalViewerSelection(f.target, f.home, 1, row.sessionId, CanonicalApprovalNotice(f.binding, row, request))
    }

    private fun Harness.serveApprovals(generation: Long = 3, effectiveSession: String = "history") {
        val snapshot = CanonicalSessionSnapshot(f.owner.copy(sessionId = effectiveSession), "history", "reported-history",
            "subscription", f.cursor, 2, generation, true, 0, true, approvalRows = Json.parseToJsonElement(
                """[{"kind":"approval","prompt_id":"exact-approval","command":"read fixture","description":"Reviewed action","choices":["once","deny"],"execution_generation":3},
                    {"kind":"approval","prompt_id":"different-approval","command":"unrelated fixture","description":"Unrelated action","choices":["once","deny"],"execution_generation":3}]"""
            ).jsonArray)
        repo.link.attachment = CanonicalGatewayChannel.Attachment(snapshot, f.delivery())
        repo.link.sharedChatAvailable = true
    }

    private fun admissionUpdate(owner: CanonicalFeedOwner, sequence: Long, admission: SharedAdmissionReference?, held: JsonElement? = null) =
        CanonicalFeedEvent.parse(buildJsonObject {
            put("type", "session.info")
            put("session_id", owner.sessionId)
            put("seq", sequence)
            put("replay_epoch", CanonicalViewerFixtures.cursor.epoch)
            put("payload", buildJsonObject {
                put("stored_session_id", owner.sessionId)
                put("desktop_protocol", "hermes-gateway-v1")
                put("authority_epoch", owner.authorityEpoch)
                put("execution_generation", 3)
                held?.let { put("queue_held", it) }
                put("running", admission != null)
                put("pending", buildJsonArray {
                    if (admission != null) add(buildJsonObject {
                        put("status", "started")
                        put("outcome", JsonNull)
                        put("admission_id", admission.id)
                        put("input_id", "observed-fixture-input")
                        put("sequence", admission.sequence)
                        put("steering", false)
                        put("authority_epoch", owner.authorityEpoch)
                        put("execution_generation", 3)
                        put("ref", buildJsonObject {
                            put("session_id", owner.sessionId)
                            put("profile_id", owner.profileId)
                        })
                    })
                })
            })
        }, owner, CanonicalViewerFixtures.cursor, 65_536)

    private fun Harness.savingOrder(): ObservedBrowserTimeline {
        val event = BrowserObservation(5, 1000, BrowserStep.Saving, null, null, null)
        val observation = ObservedBrowserTimeline(repo.link.attachment.snapshot.owner,
            BrowserTimeline("c".repeat(32), 1010, 1005, listOf(event)), 200)
        viewer.state.value = viewer.state.value.copy(browserTimeline = observation)
        return observation
    }

    private fun Harness.phoneCatalogue(revision: String = "r123456789abc"): ObservedBrowserTimeline {
        val owner = repo.link.attachment.snapshot.owner
        val run = "c".repeat(32)
        val plan = BrowserPhonePlan(run, BrowserStep.Catalogue, revision, BrowserOrder("B2", 3, "B", 615), "e123456")
        val events = listOf(
            BrowserObservation(1, 900, BrowserStep.Received, null, null, null),
            BrowserObservation(2, 950, BrowserStep.GatewayStarted, null, null, null),
            BrowserObservation(3, 1000, BrowserStep.Catalogue, null, null, 6, plan = plan)
        )
        return ObservedBrowserTimeline(owner, BrowserTimeline(run, 1010, 1005, events,
            verifiedReceipt = true, phoneSteps = true, phoneOwner = owner), tests.testScheduler.currentTime)
    }

    @Test fun phoneStepRequiresBothAFreshPollAndAFreshPage() = runTest {
        exercise {
            val seen = phoneCatalogue()
            val run = seen.timeline
            assertTrue(seen.canPropose(seen.readAt + 3_999))
            assertFalse(seen.canPropose(seen.readAt + 4_000))
            assertFalse(seen.canPropose(seen.readAt - 1))
            assertFalse(seen.copy(connected = false).canPropose(seen.readAt))
            assertFalse(seen.copy(owner = seen.owner.copy(sessionId = "another")).canPropose(seen.readAt))
            assertFalse(seen.copy(timeline = run.copy(phoneSteps = false)).canPropose(seen.readAt))
            assertFalse(seen.copy(timeline = run.copy(heartbeatMs = null)).canPropose(seen.readAt))
            assertFalse(seen.copy(timeline = run.copy(events = run.events.dropLast(1))).canPropose(seen.readAt))
            val oldPage = seen.copy(timeline = run.copy(serverMs = 25_999, heartbeatMs = 25_999))
            assertTrue(oldPage.canPropose(seen.readAt))
            assertFalse(oldPage.canPropose(seen.readAt + 1))
        }
    }

    @Test fun phoneProposalRechecksUnlockAndPageAtDispatchAndNeverRepeatsAnUncertainRequest() = runTest {
        exercise {
            opened()
            val seen = phoneCatalogue()
            viewer.state.value = viewer.state.value.copy(browserTimeline = seen)
            var unlocked = false
            var checks = 0
            repo.link.phoneProposal = { timeline, permitted ->
                checks++
                assertEquals(seen.timeline, timeline)
                if (!permitted()) throw CanonicalReviewChanged()
                throw IOException("Lost proposal confirmation")
            }
            viewer.proposeBrowserStep(seen) { unlocked }
            viewer.proposeBrowserStep(phoneCatalogue("r111111111111")) { true }
            assertNull(viewer.state.value.browserControlFeedback)
            unlocked = true
            viewer.proposeBrowserStep(seen) { unlocked }
            assertEquals(BrowserDecisionFeedback.Sending, viewer.state.value.browserControlFeedback)
            unlocked = false
            tests.runCurrent()
            assertNull(viewer.state.value.browserControlFeedback)
            assertEquals(1, checks)
            unlocked = true
            repeat(2) { viewer.proposeBrowserStep(seen) { unlocked } }
            tests.runCurrent()
            viewer.proposeBrowserStep(seen) { true }
            tests.runCurrent()
            assertEquals(2, checks)
            assertEquals(BrowserDecisionFeedback.Unknown, viewer.state.value.browserControlFeedback)
            assertEquals(BrowserStep.Catalogue, viewer.state.value.browserTimeline?.timeline?.latest?.step)
            assertNull(viewer.state.value.browserReview)
        }
    }

    @Test fun phoneProposalCannotFollowAReplacementRevisionAcrossTheSocketQueue() = runTest {
        exercise {
            opened()
            val seen = phoneCatalogue()
            viewer.state.value = viewer.state.value.copy(browserTimeline = seen)
            var checks = 0
            repo.link.phoneProposal = { _, permitted ->
                checks++
                permitted()
                error("Stale proposal escaped the local guard")
            }
            viewer.proposeBrowserStep(seen) { true }
            val changed = phoneCatalogue("r222222222222")
            viewer.state.value = viewer.state.value.copy(browserTimeline = changed, browserControlFeedback = null)
            tests.runCurrent()
            assertEquals(1, checks)
            assertNull(viewer.state.value.browserControlFeedback)
            assertEquals(changed, viewer.state.value.browserTimeline)
        }
    }

    @Test fun phoneStepServerRefusalKeepsTheSamePageClosed() = runTest {
        exercise {
            opened()
            val seen = phoneCatalogue()
            viewer.state.value = viewer.state.value.copy(browserTimeline = seen)
            var sent = 0
            repo.link.phoneProposal = { _, permitted ->
                assertTrue(permitted())
                sent++
                false
            }
            repeat(2) {
                viewer.proposeBrowserStep(seen) { true }
                tests.runCurrent()
            }
            assertEquals(BrowserDecisionFeedback.Refused, viewer.state.value.browserControlFeedback)
            assertEquals(1, sent)
        }
    }

    @Test fun browserClaimNeedsAnExplicitTapAndAHeldPollBeforeRunningACommand() = runTest {
        exercise {
            val link = repo.link
            val paused = BrowserObservation(5, 1100, BrowserStep.Paused, null, null, null)
            val timeline = BrowserTimeline("c".repeat(32), 1110, 1105, listOf(paused))
            val socket = Any()
            link.sharedChatAvailable = true
            link.browserTimelineAvailable = true
            link.browserRun = timeline.copy(lease = BrowserLease(BrowserLeaseStatus.Busy, 1, socket))
            viewer.loadSelection(CanonicalViewerSelection(f.target, f.home, 1, "history"), continueChat = true)
            runCurrent()
            viewer.approve(checkNotNull(viewer.state.value.review), false)
            runCurrent()
            val busy = checkNotNull(viewer.state.value.browserTimeline)
            viewer.acquireBrowserControl(busy) { true }
            viewer.controlBrowser(busy, BrowserControl.Stop) { true }
            assertNull(viewer.state.value.browserControlFeedback)
            link.browserRun = timeline.copy(lease = BrowserLease(BrowserLeaseStatus.Available, 2, socket))
            advanceTimeBy(1_001)
            val available = checkNotNull(viewer.state.value.browserTimeline)
            assertFalse(available.sameBoundary(busy))
            var claims = 0
            link.claim = { snapshot, permitted ->
                claims++
                assertEquals(link.browserRun, snapshot)
                assertTrue(permitted())
                true
            }
            viewer.acquireBrowserControl(available) { false }
            assertNull(viewer.state.value.browserControlFeedback)
            repeat(2) { viewer.acquireBrowserControl(available) { true } }
            runCurrent()
            assertEquals(1, claims)
            assertEquals(BrowserDecisionFeedback.Recorded, viewer.state.value.browserControlFeedback)
            assertFalse(checkNotNull(viewer.state.value.browserTimeline).writable(currentTime))
            link.browserRun = timeline.copy(lease = BrowserLease(BrowserLeaseStatus.Held, 3, socket))
            advanceTimeBy(1_000)
            val held = checkNotNull(viewer.state.value.browserTimeline)
            assertTrue(held.writable(currentTime))
            assertNull(viewer.state.value.browserControlFeedback)
            link.browserRun = timeline.copy(lease = BrowserLease(BrowserLeaseStatus.Available, 4, socket))
            advanceTimeBy(1_000)
            viewer.controlBrowser(held, BrowserControl.Resume) { true }
            viewer.acquireBrowserControl(available) { true }
            runCurrent()
            assertEquals(1, claims)
            assertNull(viewer.state.value.browserControlFeedback)
        }
    }

    @Test fun lostBrowserLeaseDropsTheReviewEvenIfTheJournalDidNotAdvance() = runTest {
        exercise {
            val link = repo.link
            val order = BrowserOrder("B2", 3, "B", 615)
            val event = BrowserObservation(4, 1000, BrowserStep.Review, order, 1, 8)
            val held = BrowserLease(BrowserLeaseStatus.Held, 3, Any())
            val timeline = BrowserTimeline("c".repeat(32), 1010, 1005, listOf(event), held)
            val body = buildJsonObject { put("run_id", timeline.runId); put("revision", 1) }
            val owner = link.attachment.snapshot.owner
            val offer = BrowserReview(owner, "d".repeat(32), order, "http://127.0.0.1/save", body, 35000, 4, null, held)
            link.sharedChatAvailable = true
            link.browserTimelineAvailable = true
            link.browserRun = timeline
            link.browserOffer = offer
            viewer.loadSelection(CanonicalViewerSelection(f.target, f.home, 1, "history"), continueChat = true)
            runCurrent()
            viewer.approve(checkNotNull(viewer.state.value.review), false)
            runCurrent()
            assertSame(offer, viewer.state.value.browserReview)
            link.browserRun = timeline.copy(lease = held.copy(status = BrowserLeaseStatus.Closed))
            advanceTimeBy(1_001)
            assertNull(viewer.state.value.browserReview)
            assertEquals(1, link.reviewReads)
            viewer.decideBrowserReview(offer, BrowserReviewChoice.AllowOnce) { true }
            assertNull(viewer.state.value.browserDecision)
        }
    }

    @Test fun browserClaimRechecksTheForegroundAndExpiresIfThePollFreezes() = runTest {
        exercise {
            opened()
            val event = BrowserObservation(5, 1100, BrowserStep.Paused, null, null, null)
            val lease = BrowserLease(BrowserLeaseStatus.Available, 2, Any())
            val timeline = BrowserTimeline("c".repeat(32), 1110, 1105, listOf(event), lease)
            val seen = ObservedBrowserTimeline(repo.link.attachment.snapshot.owner, timeline, currentTime)
            viewer.state.value = viewer.state.value.copy(browserTimeline = seen)
            var unlocked = true
            repo.link.claim = { _, permitted ->
                assertFalse(permitted())
                throw CanonicalReviewChanged()
            }
            viewer.acquireBrowserControl(seen) { unlocked }
            unlocked = false
            runCurrent()
            assertEquals(BrowserDecisionFeedback.Refused, viewer.state.value.browserControlFeedback)
            viewer.state.value = viewer.state.value.copy(browserControlFeedback = null)
            advanceTimeBy(4_000)
            viewer.acquireBrowserControl(seen) { true }
            assertNull(viewer.state.value.browserControlFeedback)
            assertFalse(seen.sameBoundary(seen.copy(timeline = timeline.copy(lease = lease.copy(connection = Any())))))
        }
    }

    @Test fun socketFailureDropsTheBrowserOfferBeforeCloseEvenIfCloseThrows() = runTest {
        exercise {
            opened()
            val owner = repo.link.attachment.snapshot.owner
            val order = BrowserOrder("B2", 3, "B", 615)
            val event = BrowserObservation(4, 1000, BrowserStep.Review, order, 1, 8)
            val timeline = BrowserTimeline("c".repeat(32), 1010, 1005, listOf(event))
            val body = buildJsonObject { put("run_id", timeline.runId); put("revision", 1) }
            val offer = BrowserReview(owner, "d".repeat(32), order, "http://127.0.0.1/save", body, 35000, 4, null)
            viewer.state.value = viewer.state.value.copy(
                browserTimeline = ObservedBrowserTimeline(owner, timeline, 200), browserReview = offer,
                browserDecisionId = offer.id, browserDecision = BrowserDecisionFeedback.Unknown
            )
            fun assertDisconnected() {
                val state = viewer.state.value
                assertNull(state.browserReview)
                assertEquals(false, state.browserTimeline?.connected)
                assertSame(timeline, state.browserTimeline?.timeline)
                assertEquals(offer.id, state.browserDecisionId)
                assertEquals(BrowserDecisionFeedback.Unknown, state.browserDecision)
            }
            repo.link.onClose = {
                assertDisconnected()
                throw IOException("Socket failed during cleanup")
            }
            repo.link.events.close()
            tests.runCurrent()
            assertEquals(1, repo.link.closes)
            assertEquals(CanonicalViewerPhase.Held, viewer.state.value.phase)
            assertDisconnected()
        }
    }

    @Test fun browserStopChecksTheExactBoundaryAndUnlockAgainWhenTheSocketIsReady() = runTest {
        exercise {
            opened()
            val observed = savingOrder()
            var unlocked = false
            var checks = 0
            repo.link.browserCommand = { timeline, command, permitted ->
                checks++
                assertEquals(observed.timeline, timeline)
                assertEquals(BrowserControl.Stop, command)
                if (!permitted()) throw CanonicalReviewChanged()
                true
            }
            viewer.controlBrowser(observed, BrowserControl.Stop) { unlocked }
            viewer.controlBrowser(observed.copy(connected = false), BrowserControl.Stop) { true }
            viewer.controlBrowser(observed.copy(owner = observed.owner.copy(sessionId = "another")), BrowserControl.Stop) { true }
            viewer.controlBrowser(observed.copy(timeline = observed.timeline.copy(runId = "a".repeat(32))), BrowserControl.Stop) { true }
            viewer.controlBrowser(observed, BrowserControl.Resume) { true }
            assertNull(viewer.state.value.browserControlFeedback)
            unlocked = true
            viewer.controlBrowser(observed, BrowserControl.Stop) { unlocked }
            assertEquals(BrowserDecisionFeedback.Sending, viewer.state.value.browserControlFeedback)
            unlocked = false
            tests.runCurrent()
            assertEquals(1, checks)
            assertEquals(BrowserDecisionFeedback.Refused, viewer.state.value.browserControlFeedback)
        }
    }

    @Test fun correctedPickupRechecksThePreviousReviewAtTheSocketBoundary() = runTest {
        exercise {
            opened()
            val review = BrowserObservation(4, 1000, BrowserStep.Review, BrowserOrder("B2", 3, "B", 615), 1, 8)
            val paused = BrowserObservation(5, 1010, BrowserStep.Paused, null, null, null)
            val observed = ObservedBrowserTimeline(repo.link.attachment.snapshot.owner,
                BrowserTimeline("c".repeat(32), 1030, 1020, listOf(review, paused)), 200)
            viewer.state.value = viewer.state.value.copy(browserTimeline = observed)
            var attempts = 0
            repo.link.browserCommand = { _, command, permitted ->
                attempts++
                assertEquals(BrowserControl.ResumePickupA, command)
                assertFalse(permitted())
                throw CanonicalReviewChanged()
            }
            viewer.controlBrowser(observed, BrowserControl.ResumePickupB) { true }
            assertNull(viewer.state.value.browserControlFeedback)
            viewer.controlBrowser(observed, BrowserControl.ResumePickupA) { true }
            assertEquals(BrowserDecisionFeedback.Sending, viewer.state.value.browserControlFeedback)
            val revised = observed.copy(timeline = observed.timeline.copy(events = listOf(review.copy(revision = 2), paused)))
            viewer.state.value = viewer.state.value.copy(browserTimeline = revised, browserControlFeedback = null)
            tests.runCurrent()
            assertEquals(1, attempts)
            assertNull(viewer.state.value.browserControlFeedback)
        }
    }

    @Test fun browserStopNeverClaimsCancellationOrRepeatsWhenItsReplyIsLost() = runTest {
        exercise {
            opened()
            val observed = savingOrder()
            var issued = 0
            repo.link.browserCommand = { _, _, permitted ->
                assertTrue(permitted())
                issued++
                throw IOException("Confirmation lost")
            }
            repeat(2) { viewer.controlBrowser(observed, BrowserControl.Stop) { true } }
            tests.runCurrent()
            viewer.controlBrowser(observed, BrowserControl.Stop) { true }
            tests.runCurrent()
            assertEquals(1, issued)
            assertEquals(BrowserDecisionFeedback.Unknown, viewer.state.value.browserControlFeedback)
            assertEquals(BrowserStep.Saving, viewer.state.value.browserTimeline?.timeline?.latest?.step)
            assertEquals(0, repo.link.submissions)
        }
    }

    @Test fun idleContinuationReadsSettledActivityOnReopenAndDrainsWithHeartbeat() = runTest {
        exercise {
            val link = repo.link
            val admission = SharedAdmissionReference("settled-while-away", 7)
            val execution = SharedAdmissionExecution(1, 3)
            val toolRows = (1L..24L).map { index ->
                val sequence = 256 + index
                val toolStep = SharedAdmissionToolStep(((index + 1) / 2).toString(16).padStart(32, '0'),
                    "event-$sequence", SharedAdmissionTool.ReadFile)
                val kind = if (index % 2 == 1L) SharedAdmissionEventKind.ToolStarted else SharedAdmissionEventKind.ToolCompleted
                SharedAdmissionEvent(sequence, kind, 50, execution, toolStep)
            }
            val events = listOf(
                SharedAdmissionEvent(128, SharedAdmissionEventKind.Admitted, 40, SharedAdmissionExecution(1, null)),
                SharedAdmissionEvent(256, SharedAdmissionEventKind.Claimed, 45, execution)
            ) + toolRows + SharedAdmissionEvent(384, SharedAdmissionEventKind.Terminal, 100, execution)
            link.sharedChatAvailable = true
            link.admissionActivityVersion = SharedAdmissionActivityVersion.V2
            link.latestAdmissionActivityAvailable = true
            link.latest = { admission }
            val reads = mutableListOf<Pair<SharedAdmissionReference, Long>>()
            link.readActivity = { reference, after ->
                reads += reference to after
                SharedAdmissionActivity(SharedPromptStatus.Terminal,
                    events.filter { it.sequence > after }.take(SharedChatProtocol.AdmissionActivityLimit),
                    SharedAdmissionActivityVersion.V2)
            }
            viewer.loadSelection(CanonicalViewerSelection(f.target, f.home, 1, "history"), continueChat = true)
            runCurrent()
            assertEquals(0, link.latestReads)
            viewer.approve(checkNotNull(viewer.state.value.review), false)
            runCurrent()

            assertEquals(CanonicalViewerPhase.Following, viewer.state.value.phase)
            assertEquals(1, link.latestReads)
            assertEquals(listOf(admission to 0L), reads)
            assertTrue(checkNotNull(viewer.sharedChat.state.value.activity).needsTerminalDrain)
            advanceTimeBy(301)
            runCurrent()
            assertEquals(1, link.latestReads)
            assertEquals(listOf(admission to 0L, admission to 279L), reads)
            val state = viewer.sharedChat.state.value
            val activity = checkNotNull(state.activity)
            assertEquals(SharedPromptStatus.Terminal, activity.status)
            assertEquals(events, activity.events)
            assertFalse(activity.originatedHere)
            assertFalse(activity.needsTerminalDrain)
            assertNull(state.pending)
            assertEquals("", state.reply)
            assertEquals(0, link.submissions)
        }
    }

    private fun waitingQueueUpdate(owner: CanonicalFeedOwner, sequence: Long) =
        CanonicalFeedEvent.parse(buildJsonObject {
            put("type", "session.info")
            put("session_id", owner.sessionId)
            put("seq", sequence)
            put("replay_epoch", CanonicalViewerFixtures.cursor.epoch)
            put("payload", buildJsonObject {
                put("stored_session_id", owner.sessionId)
                put("desktop_protocol", "hermes-gateway-v1")
                put("authority_epoch", owner.authorityEpoch)
                put("execution_generation", 3)
                put("running", false)
                put("pending", buildJsonArray { add(buildJsonObject { put("status", "queued") }) })
            })
        }, owner, CanonicalViewerFixtures.cursor, 65536)

    @Test fun attachedViewerFollowsExactWaitingReceiptThroughClaimAndCompletion() = runTest {
        exercise {
            val link = repo.link
            val admission = SharedAdmissionReference("initially-waiting", 8)
            val admitted = SharedAdmissionEvent(128, SharedAdmissionEventKind.Admitted, 10,
                SharedAdmissionExecution(1, null))
            val execution = SharedAdmissionExecution(1, 3)
            val claimed = SharedAdmissionEvent(256, SharedAdmissionEventKind.Claimed, 30, execution)
            val finished = SharedAdmissionEvent(384, SharedAdmissionEventKind.Terminal, 60, execution)
            val initial = link.attachment
            val snapshot = initial.snapshot
            val hint = buildJsonArray { add(buildJsonObject { put("admission_id", "unverified-queue-hint") }) }
            link.attachment = CanonicalGatewayChannel.Attachment(
                CanonicalSessionSnapshot(snapshot.owner, snapshot.requestedSessionId, snapshot.reportedStoredId,
                    snapshot.subscriptionId, snapshot.cursor, snapshot.revision, snapshot.executionGeneration, false,
                    snapshot.messageCount, snapshot.messagesOmitted, pendingPromptRows = hint), initial.initial
            )
            link.sharedChatAvailable = true
            link.admissionActivityVersion = SharedAdmissionActivityVersion.V2
            link.latestWaitingActivityAvailable = true
            link.waiting = { admission }
            val cursors = mutableListOf<Long>()
            var status = SharedPromptStatus.Queued
            link.readActivity = { exact, after ->
                assertEquals(admission, exact)
                cursors += after
                val recorded = when (status) {
                    SharedPromptStatus.Queued -> listOf(admitted)
                    SharedPromptStatus.Started -> listOf(admitted, claimed)
                    else -> listOf(admitted, claimed, finished)
                }
                SharedAdmissionActivity(status, recorded.filter { it.sequence > after }, SharedAdmissionActivityVersion.V2)
            }

            viewer.loadSelection(CanonicalViewerSelection(f.target, f.home, 1, "history"), continueChat = true)
            runCurrent()
            assertEquals(0, link.waitingReads)
            viewer.approve(checkNotNull(viewer.state.value.review), false)
            runCurrent()
            assertEquals(1, link.waitingReads)
            assertEquals(SharedPromptStatus.Queued, viewer.sharedChat.state.value.activity?.status)
            assertEquals(listOf(admitted), viewer.sharedChat.state.value.activity?.events)
            assertEquals(SharedChatTiming(10), viewer.sharedChat.state.value.activity?.recordedTiming)
            status = SharedPromptStatus.Started
            viewer.sharedChat.apply(listOf(admissionUpdate(f.owner, f.cursor.sequence + 1, admission)))
            viewer.sharedChat.refreshActivityAfterHeartbeat()
            runCurrent()
            assertEquals(SharedPromptStatus.Started, viewer.sharedChat.state.value.activity?.status)
            status = SharedPromptStatus.Terminal
            viewer.sharedChat.apply(listOf(admissionUpdate(f.owner, f.cursor.sequence + 2, null)))
            viewer.sharedChat.refreshActivityAfterHeartbeat()
            runCurrent()
            viewer.sharedChat.refreshActivityAfterHeartbeat()
            runCurrent()
            assertEquals(listOf(admitted, claimed, finished), viewer.sharedChat.state.value.activity?.events)
            assertEquals(listOf(0L, 128L, 256L), cursors)
            assertEquals(1, link.waitingReads)
            assertEquals(0, link.submissions)
        }
    }

    @Test fun verifiedClaimTakesOverWhenAWaitingLookupIsInFlight() = runTest {
        exercise {
            val link = repo.link
            val claimed = SharedAdmissionReference("verified-running", 9)
            val delayed = CompletableDeferred<SharedAdmissionReference?>()
            gates += CompletableDeferred<Unit>().also { cancellation ->
                cancellation.invokeOnCompletion { delayed.complete(null) }
            }
            link.sharedChatAvailable = true
            link.admissionActivityVersion = SharedAdmissionActivityVersion.V2
            link.latestWaitingActivityAvailable = true
            link.waiting = { delayed.await() }
            val reads = mutableListOf<SharedAdmissionReference>()
            link.readActivity = { exact, _ ->
                reads += exact
                SharedAdmissionActivity(SharedPromptStatus.Started, emptyList(), SharedAdmissionActivityVersion.V2)
            }
            viewer.loadSelection(CanonicalViewerSelection(f.target, f.home, 1, "history"), continueChat = true)
            runCurrent()
            viewer.approve(checkNotNull(viewer.state.value.review), false)
            runCurrent()
            assertEquals(0, link.waitingReads)
            viewer.sharedChat.state.value = viewer.sharedChat.state.value.copy(busy = true)
            viewer.sharedChat.apply(listOf(waitingQueueUpdate(f.owner, f.cursor.sequence + 1)))
            runCurrent()
            assertEquals(0, link.waitingReads)
            viewer.sharedChat.state.value = viewer.sharedChat.state.value.copy(busy = false)
            viewer.sharedChat.refreshActivityAfterHeartbeat()
            runCurrent()
            assertEquals(1, link.waitingReads)
            viewer.sharedChat.apply(listOf(admissionUpdate(f.owner, f.cursor.sequence + 2, claimed)))
            runCurrent()
            assertEquals(emptyList<SharedAdmissionReference>(), reads)
            delayed.complete(SharedAdmissionReference("obsolete-waiting", 8))
            runCurrent()
            assertEquals(listOf(claimed), reads)
            assertEquals(claimed, viewer.sharedChat.state.value.activity?.admission)
            assertEquals(0, link.submissions)
        }
    }

    @Test fun exactReconnectReadsOnlyTheMissingEventsAfterTheInitialToolStart() = runTest {
        exercise {
            val owner = f.owner.copy(sessionId = "history")
            val admission = SharedAdmissionReference("same-run-across-reattach", 8)
            val selection = CanonicalViewerSelection(f.target, f.home, 1, owner.sessionId)
            val execution = SharedAdmissionExecution(owner.authorityEpoch, 3)
            val step = SharedAdmissionToolStep("a".repeat(32), "fixture-file-step-start", SharedAdmissionTool.ReadFile)
            val prefix = listOf(
                SharedAdmissionEvent(128, SharedAdmissionEventKind.Admitted, 20,
                    SharedAdmissionExecution(owner.authorityEpoch, null)),
                SharedAdmissionEvent(256, SharedAdmissionEventKind.Claimed, 100, execution),
                SharedAdmissionEvent(257, SharedAdmissionEventKind.ToolStarted, 130, execution, step)
            )
            val suffix = listOf(
                SharedAdmissionEvent(258, SharedAdmissionEventKind.ToolCompleted, 200, execution,
                    step.copy(eventId = "fixture-file-step-return")),
                SharedAdmissionEvent(384, SharedAdmissionEventKind.Terminal, 240, execution)
            )
            val first = repo.link
            fun Link.bind() {
                val snapshot = CanonicalSessionSnapshot(owner, owner.sessionId, owner.sessionId,
                    "activity-subscription", f.cursor, 2, 3, false, 2, true)
                attachment = CanonicalGatewayChannel.Attachment(snapshot, f.delivery())
                sharedChatAvailable = true
                admissionActivityVersion = SharedAdmissionActivityVersion.V2
            }
            val reads = mutableListOf<Pair<SharedAdmissionReference, Long>>()
            first.bind()
            first.readActivity = { ref, after ->
                reads += ref to after
                SharedAdmissionActivity(SharedPromptStatus.Started, prefix, SharedAdmissionActivityVersion.V2)
            }
            viewer.loadSelection(selection, continueChat = true)
            runCurrent()
            viewer.approve(checkNotNull(viewer.state.value.review), false)
            runCurrent()
            first.events.send(f.delivery(5, listOf(admissionUpdate(owner, 5, admission))))
            runCurrent()
            assertEquals(prefix, viewer.sharedChat.state.value.activity?.events)

            first.events.close()
            runCurrent()
            assertEquals(CanonicalViewerPhase.Held, viewer.state.value.phase)
            assertFalse(viewer.sharedChat.state.value.available)
            val second = Link().apply {
                bind()
                latestAdmissionActivityAvailable = true
                latest = { admission }
                readActivity = { ref, after ->
                    reads += ref to after
                    SharedAdmissionActivity(SharedPromptStatus.Terminal, suffix, SharedAdmissionActivityVersion.V2)
                }
            }
            repo.link = second
            viewer.reconnect(selection)
            runCurrent()
            assertNull(viewer.sharedChat.state.value.activity)
            assertEquals(0, second.latestReads)
            viewer.approve(checkNotNull(viewer.state.value.review), false)
            runCurrent()

            assertEquals(listOf(admission to 0L, admission to 257L), reads)
            assertEquals(prefix + suffix, viewer.sharedChat.state.value.activity?.events)
            assertEquals(SharedPromptStatus.Terminal, viewer.sharedChat.state.value.activity?.status)
            val timing = checkNotNull(viewer.sharedChat.state.value.activity?.recordedTiming)
            assertEquals(SharedChatTiming(20, 240), timing)
            assertEquals(220L, timing.elapsedAt(100_000))
            assertEquals(1, second.latestReads)
            assertEquals(0, first.submissions + second.submissions)
            advanceTimeBy(301)
            runCurrent()
            assertEquals(2, reads.size)
        }
    }

    @Test fun reattachDoesNotReuseActivityAcrossScopesOrAnotherAdmission() = runTest {
        val owner = CanonicalViewerFixtures.owner.copy(sessionId = "history")
        val admission = SharedAdmissionReference("activity-original", 7)
        val event = SharedAdmissionEvent(1, SharedAdmissionEventKind.Claimed, 100)
        val alternatives = listOf(
            Triple(owner.copy(target = owner.target.copy(actor = "other owner")), admission, SharedAdmissionActivityVersion.V1),
            Triple(owner.copy(sessionId = "other chat"), admission, SharedAdmissionActivityVersion.V1),
            Triple(owner.copy(instanceId = "other instance"), admission, SharedAdmissionActivityVersion.V1),
            Triple(owner.copy(authorityEpoch = owner.authorityEpoch + 1), admission, SharedAdmissionActivityVersion.V1),
            Triple(owner, admission.copy(id = "different run"), SharedAdmissionActivityVersion.V1),
            Triple(owner, admission.copy(sequence = 8), SharedAdmissionActivityVersion.V1),
            Triple(owner, admission, SharedAdmissionActivityVersion.V2)
        )
        for ((nextOwner, nextAdmission, nextVersion) in alternatives) {
            fun linkFor(target: CanonicalFeedOwner, version: SharedAdmissionActivityVersion) = Link().apply {
                val snapshot = CanonicalSessionSnapshot(target, target.sessionId, target.sessionId, "activity-sub",
                    CanonicalViewerFixtures.cursor, 2, 3, false, 2, true)
                attachment = CanonicalGatewayChannel.Attachment(snapshot, CanonicalViewerFixtures.delivery())
                sharedChatAvailable = true
                admissionActivityVersion = version
            }
            val first = linkFor(owner, SharedAdmissionActivityVersion.V1).apply {
                readActivity = { ref, after ->
                    assertEquals(admission, ref)
                    assertEquals(0L, after)
                    SharedAdmissionActivity(SharedPromptStatus.Started, listOf(event))
                }
            }
            val second = linkFor(nextOwner, nextVersion).apply {
                latestAdmissionActivityAvailable = true
                latest = { nextAdmission }
                readActivity = { ref, after ->
                    assertEquals(nextAdmission, ref)
                    assertEquals(0L, after)
                    SharedAdmissionActivity(SharedPromptStatus.Terminal, emptyList(), nextVersion)
                }
            }
            val chat = SharedChatController(this, { _, _ -> })
            try {
                chat.attach(first) { true }
                chat.start()
                chat.apply(listOf(admissionUpdate(owner, CanonicalViewerFixtures.cursor.sequence + 1, admission)))
                runCurrent()
                assertEquals(listOf(event), chat.state.value.activity?.events)
                chat.close(retainActivity = true)
                chat.attach(second) { true }
                chat.start()
                runCurrent()
                assertEquals(nextAdmission, chat.state.value.activity?.admission)
                assertEquals(emptyList<SharedAdmissionEvent>(), chat.state.value.activity?.events)
                assertEquals(0, first.submissions + second.submissions)
            } finally {
                chat.close()
                first.close()
                second.close()
            }
        }
    }

    @Test fun liveHoldBlocksPromptEvenWithoutActivityExtensionUntilFreshAttachment() = runTest {
        val link = Link().apply { sharedChatAvailable = true }
        val owner = link.attachment.snapshot.owner
        val chat = SharedChatController(this, { _, _ -> })
        try {
            chat.attach(link) { true }
            chat.start()
            chat.edit("Unsent")
            chat.apply(listOf(admissionUpdate(owner, 5, null, JsonPrimitive(true))))
            chat.apply(listOf(admissionUpdate(owner, 6, null), admissionUpdate(owner, 7, null, JsonPrimitive(false))))
            chat.send()
            runCurrent()
            assertTrue(chat.state.value.queueHeld)
            assertEquals(0, link.submissions)
            assertEquals("Unsent", chat.state.value.draft)
            chat.close()
            chat.attach(link) { true }
            chat.start()
            assertFalse(chat.state.value.queueHeld)
            chat.apply(listOf(admissionUpdate(owner, 8, null, JsonNull)))
            assertTrue(chat.state.value.queueHeld)
        } finally { chat.close() }
    }

    @Test fun holdDuringClaimPreventsDispatchAndDoesNotReportAnUncertainSend() = runTest {
        val chat = SharedChatController(this, { _, _ -> })
        var dispatched = false
        val link = Link().apply {
            sharedChatAvailable = true
            submit = { dispatched = true; null }
            beforeClaim = { chat.apply(listOf(admissionUpdate(attachment.snapshot.owner, 5, null, JsonPrimitive(true)))) }
        }
        try {
            chat.attach(link) { true }
            chat.start()
            chat.edit("Waiting draft")
            chat.send()
            runCurrent()
            assertTrue(chat.state.value.queueHeld)
            assertFalse(dispatched)
            assertNull(chat.state.value.status)
            assertFalse(chat.state.value.busy)
            assertEquals("Waiting draft", chat.state.value.draft)
        } finally { chat.close() }
    }

    @Test fun reviewedFollowUpSendsOnceAndNeverReplaysAfterLostReceipt() = runTest {
        val prompt = checkNotNull(MessengerBubble(true, "Original question", 1, savedText = true).regenerationText())
        val link = Link().apply {
            sharedChatAvailable = true
            submit = { text ->
                assertEquals(prompt, text)
                pending = SharedChatPending("new-operation", null, null)
                throw SocketException("test lost after submission")
            }
        }
        val chat = SharedChatController(this, { _, _ -> })
        try {
            chat.attach(link) { true }
            chat.start()
            chat.edit(prompt)
            chat.send()
            chat.send()
            runCurrent()
            assertEquals(1, link.submissions)
            assertEquals("new-operation", chat.state.value.pending?.key)
            chat.send()
            runCurrent()
            assertEquals(1, link.submissions)
        } finally {
            chat.close()
            link.close()
        }
    }

    @Test fun idleContinuationOnOlderGatewayKeepsTheChatUsableWithoutLatestRequest() = runTest {
        val link = Link().apply {
            sharedChatAvailable = true
            admissionActivityVersion = SharedAdmissionActivityVersion.V1
        }
        val chat = SharedChatController(this, { _, _ -> })
        try {
            chat.attach(link) { true }
            chat.start()
            runCurrent()
            chat.refreshActivityAfterHeartbeat()
            runCurrent()
            assertTrue(chat.state.value.available)
            assertNull(chat.state.value.activity)
            assertEquals(0, link.latestReads)
            assertEquals(0, link.submissions)
        } finally {
            chat.close()
            link.close()
        }
    }

    @Test fun activeAdmissionWinsWhenOlderSettledDiscoveryReturnsLate() = runTest {
        val result = CompletableDeferred<SharedAdmissionReference>()
        val settled = SharedAdmissionReference("settled-earlier", 7)
        val active = SharedAdmissionReference("started-during-discovery", 8)
        val reads = mutableListOf<Pair<SharedAdmissionReference, Long>>()
        val link = Link().apply {
            sharedChatAvailable = true
            admissionActivityVersion = SharedAdmissionActivityVersion.V1
            latestAdmissionActivityAvailable = true
            latest = { result.await() }
            readActivity = { reference, after ->
                reads += reference to after
                SharedAdmissionActivity(SharedPromptStatus.Started,
                    listOf(SharedAdmissionEvent(1, SharedAdmissionEventKind.Claimed, 50)))
            }
        }
        val chat = SharedChatController(this, { _, _ -> })
        try {
            chat.attach(link) { true }
            chat.start()
            runCurrent()
            assertEquals(1, link.latestReads)
            assertTrue(chat.activityReadInFlight)
            val snapshot = link.attachment.snapshot
            chat.apply(listOf(admissionUpdate(snapshot.owner, snapshot.cursor.sequence + 1, active)))
            runCurrent()
            assertTrue(reads.isEmpty())
            result.complete(settled)
            runCurrent()

            assertEquals(listOf(active to 0L), reads)
            assertEquals(active, chat.state.value.activity?.admission)
            assertEquals(SharedPromptStatus.Started, chat.state.value.activity?.status)
            assertFalse(chat.activityReadInFlight)
            assertEquals(0, link.submissions)
        } finally {
            chat.close()
            link.close()
        }
    }

    @Test fun settledDiscoveryCannotReplaceAPhoneSendThatAlreadyReturned() = runTest {
        val result = CompletableDeferred<SharedAdmissionReference>()
        val link = Link().apply {
            sharedChatAvailable = true
            admissionActivityVersion = SharedAdmissionActivityVersion.V1
            latestAdmissionActivityAvailable = true
            latest = { result.await() }
            // A voice stop acknowledges the phone action without creating a new admission.
            submit = { null }
        }
        val chat = SharedChatController(this, { _, _ -> })
        try {
            chat.attach(link) { true }
            chat.start()
            runCurrent()
            chat.edit("Send this phone prompt once")
            chat.send()
            runCurrent()
            assertEquals(Words.SharedVoiceStopped, chat.state.value.status)
            result.complete(SharedAdmissionReference("settled-earlier", 7))
            runCurrent()
            assertEquals(1, link.latestReads)
            assertEquals(1, link.submissions)
            assertNull(chat.state.value.activity)
            assertNull(chat.state.value.pending)
        } finally {
            chat.close()
            link.close()
        }
    }

    @Test fun followingDeviceDiscoversAnotherAdmissionAndReadsItsCursorWithoutSubmitting() = runTest {
        val calls = mutableListOf<Pair<SharedAdmissionReference, Long>>()
        val first = SharedAdmissionReference("first-fixture", 4)
        val second = SharedAdmissionReference("second-fixture", 5)
        val link = Link().apply {
            sharedChatAvailable = true
            admissionActivityVersion = SharedAdmissionActivityVersion.V1
            readActivity = { admission, after ->
                calls += admission to after
                val rows = if (after == 0L) listOf(SharedAdmissionEvent(1, SharedAdmissionEventKind.Admitted, 50))
                    else emptyList()
                SharedAdmissionActivity(SharedPromptStatus.Started, rows)
            }
        }
        val chat = SharedChatController(this, { _, _ -> }, now = { 1_500 + currentTime })
        try {
            chat.attach(link) { true }
            chat.start()
            assertNull(chat.state.value.activity)
            val owner = link.attachment.snapshot.owner
            val next = link.attachment.snapshot.cursor.sequence + 1
            chat.apply(listOf(admissionUpdate(owner, next, first)))
            runCurrent()
            var visible = checkNotNull(chat.state.value.activity)
            assertEquals(first, visible.admission)
            assertFalse(visible.originatedHere)
            assertEquals(1L, visible.cursor)
            assertEquals(1_500L, visible.checkedAt)
            assertEquals(listOf(first to 0L), calls)

            chat.apply(listOf(admissionUpdate(owner, next + 1, first)))
            runCurrent()
            assertEquals(1, calls.size)
            chat.checkActivity(visible)
            chat.checkActivity(visible)
            runCurrent()
            visible = checkNotNull(chat.state.value.activity)
            assertEquals(1L, visible.cursor)
            assertEquals(1, visible.events.size)
            chat.apply(listOf(admissionUpdate(owner, next + 2, second)))
            runCurrent()
            assertEquals(second, chat.state.value.activity?.admission)
            assertEquals(listOf(first to 0L, first to 1L, second to 0L), calls)
            assertNull(chat.state.value.pending)
            assertEquals(0, link.submissions)
        } finally {
            chat.close()
            link.close()
        }
    }

    @Test fun switchesJournalVersionsWithoutReusingTheOtherVersionsCursor() = runTest {
        val v1 = SharedAdmissionActivityVersion.V1
        val v2 = SharedAdmissionActivityVersion.V2
        val calls = mutableListOf<Pair<SharedAdmissionActivityVersion, Long>>()
        val link = Link().apply {
            sharedChatAvailable = true
            admissionActivityVersion = v1
            readActivity = { _, after ->
                val version = requireNotNull(admissionActivityVersion)
                calls += version to after
                val rows = if (after == 0L) listOf(
                    SharedAdmissionEvent(if (version == v2) 128 else 1, SharedAdmissionEventKind.Admitted, 50)
                ) else emptyList()
                SharedAdmissionActivity(SharedPromptStatus.Started, rows, version)
            }
        }
        val active = SharedAdmissionReference("fixture-active", 3)
        val chat = SharedChatController(this, { _, _ -> })
        try {
            chat.attach(link) { true }
            chat.start()
            val snapshot = link.attachment.snapshot
            chat.apply(listOf(admissionUpdate(snapshot.owner, snapshot.cursor.sequence + 1, active)))
            runCurrent()
            var activity = checkNotNull(chat.state.value.activity)
            assertEquals(1L, activity.cursor)

            link.admissionActivityVersion = v2
            chat.checkActivity(activity)
            runCurrent()
            activity = checkNotNull(chat.state.value.activity)
            assertEquals(v2, activity.version)
            assertEquals(listOf(128L), activity.events.map { it.sequence })
            chat.checkActivity(activity)
            runCurrent()

            link.admissionActivityVersion = v1
            chat.checkActivity(checkNotNull(chat.state.value.activity))
            runCurrent()
            assertEquals(v1, chat.state.value.activity?.version)
            assertEquals(listOf(v1 to 0L, v2 to 0L, v2 to 128L, v1 to 0L), calls)
            assertEquals(0, link.submissions)
        } finally {
            chat.close()
            link.close()
        }
    }

    @Test fun retainsTheEarliestOf32ConcurrentToolStartsForTheLastPagedReturn() = runTest {
        val version = SharedAdmissionActivityVersion.V2
        val execution = SharedAdmissionExecution(1, 1)
        val admission = SharedAdmissionReference("fixture-active", 3)
        fun step(index: Int, returning: Boolean, tool: SharedAdmissionTool = SharedAdmissionTool.ReadFile): SharedAdmissionEvent {
            val sequence = if (returning) 321L - index else 256L + index
            val kind = if (returning) SharedAdmissionEventKind.ToolCompleted else SharedAdmissionEventKind.ToolStarted
            val id = index.toString(16).padStart(32, '0')
            return SharedAdmissionEvent(sequence, kind, 50, execution, SharedAdmissionToolStep(id, "event-$sequence", tool))
        }
        val rows = listOf(SharedAdmissionEvent(256, SharedAdmissionEventKind.Claimed, 50, execution)) +
            (1..32).map { step(it, false) } + (32 downTo 1).map { step(it, true) }
        var mismatch = true
        val cursors = mutableListOf<Long>()
        val link = Link().apply {
            sharedChatAvailable = true
            admissionActivityVersion = version
            readActivity = { actual, after ->
                assertEquals(admission, actual)
                cursors += after
                val page = rows.filter { it.sequence > after }.take(SharedChatProtocol.AdmissionActivityLimit)
                val returned = if (after == 305L && mismatch) {
                    page.dropLast(1) + step(1, true, SharedAdmissionTool.SearchFiles)
                } else page
                SharedAdmissionActivity(SharedPromptStatus.Started, returned, version)
            }
        }
        val chat = SharedChatController(this, { _, _ -> })
        try {
            chat.attach(link) { true }
            chat.start()
            val snapshot = link.attachment.snapshot
            chat.apply(listOf(admissionUpdate(snapshot.owner, snapshot.cursor.sequence + 1, admission)))
            runCurrent()
            repeat(2) {
                chat.checkActivity(checkNotNull(chat.state.value.activity))
                runCurrent()
            }
            val held = checkNotNull(chat.state.value.activity)
            assertEquals(305L, held.cursor)
            assertEquals(50, held.events.size)
            assertTrue(held.unavailable)
            mismatch = false
            chat.checkActivity(held)
            runCurrent()
            val final = checkNotNull(chat.state.value.activity)
            assertEquals(320L, final.cursor)
            assertEquals(65, final.events.size)
            assertFalse(final.unavailable)
            assertEquals(listOf(0L, 280L, 305L, 305L), cursors)
            assertEquals(0, link.submissions)
        } finally {
            chat.close()
            link.close()
        }
    }

    @Test fun anotherDeviceCanReadTheExistingActiveAdmissionFromTheVerifiedAttach() = runTest {
        val link = Link().apply {
            sharedChatAvailable = true
            admissionActivityVersion = SharedAdmissionActivityVersion.V1
            latestAdmissionActivityAvailable = true
        }
        val before = link.attachment
        val original = before.snapshot
        val active = SharedAdmissionReference("existing-fixture", 9)
        val projected = SharedChatProtocol.pendingPromptMetadata(
            admissionUpdate(original.owner, original.cursor.sequence + 1, active).payload.getValue("pending").jsonArray
        )
        link.attachment = CanonicalGatewayChannel.Attachment(
            CanonicalSessionSnapshot(original.owner, original.requestedSessionId, original.reportedStoredId,
                original.subscriptionId, original.cursor, original.revision, 3, true, original.messageCount,
                original.messagesOmitted, pendingPromptRows = projected), before.initial
        )
        var reads = 0
        link.readActivity = { admission, after ->
            assertEquals(active, admission)
            assertEquals(0L, after)
            reads++
            SharedAdmissionActivity(SharedPromptStatus.Started, emptyList())
        }
        val chat = SharedChatController(this, { _, _ -> })
        try {
            chat.attach(link) { true }
            assertEquals(active, chat.state.value.activity?.admission)
            assertEquals(0, reads)
            chat.start()
            runCurrent()
            assertEquals(1, reads)
            assertEquals(SharedPromptStatus.Started, chat.state.value.activity?.status)
            assertNull(chat.state.value.pending)
            assertEquals(0, link.latestReads)
            assertEquals(0, link.submissions)
        } finally {
            chat.close()
            link.close()
        }
    }

    @Test fun exactClaimHealthIsOptionalAndDoesNotAffectTheJournalCursor() = runTest {
        val link = Link().apply {
            sharedChatAvailable = true
            admissionActivityVersion = SharedAdmissionActivityVersion.V2
            admissionHealthAvailable = true
        }
        val admission = SharedAdmissionReference("existing-health", 8)
        val owner = link.attachment.snapshot.owner
        val claim = SharedAdmissionExecution(owner.authorityEpoch, 3)
        val admitted = SharedAdmissionEvent(128, SharedAdmissionEventKind.Admitted, 50)
        val claimed = SharedAdmissionEvent(256, SharedAdmissionEventKind.Claimed, 60, claim)
        val cursors = mutableListOf<Long>()
        val healthClaims = mutableListOf<SharedAdmissionExecution>()
        var phase = 0
        var elapsed = 10_000L
        var wall = 1_000_000L
        link.readActivity = { ref, after ->
            assertEquals(admission, ref)
            cursors += after
            when (phase) {
                0 -> SharedAdmissionActivity(SharedPromptStatus.Queued, listOf(admitted), SharedAdmissionActivityVersion.V2)
                1 -> SharedAdmissionActivity(SharedPromptStatus.Started, listOf(claimed), SharedAdmissionActivityVersion.V2,
                    claim.copy(generation = 4))
                6 -> SharedAdmissionActivity(SharedPromptStatus.Terminal,
                    listOf(SharedAdmissionEvent(384, SharedAdmissionEventKind.Terminal, 90)), SharedAdmissionActivityVersion.V2)
                else -> SharedAdmissionActivity(SharedPromptStatus.Started, emptyList(), SharedAdmissionActivityVersion.V2, claim)
            }
        }
        val initial = SharedAdmissionHealth(SharedAdmissionHealthSource.WorkerControl, 1, 1_000, 30_000, null)
        link.readHealth = { ref, execution ->
            assertEquals(admission, ref)
            healthClaims += execution
            when (phase) {
                2 -> initial
                3 -> initial.copy(ageMs = 0)
                4 -> initial.copy(observation = 2, observedAtMs = 1_001, ageMs = 0, recoveredAtMs = 1_001)
                else -> throw IOException("optional health unavailable")
            }
        }
        val chat = SharedChatController(this, { _, _ -> }, now = { wall }, elapsedNow = { elapsed })
        val next = link.attachment.snapshot.cursor.sequence + 1
        try {
            chat.attach(link) { true }
            chat.start()
            chat.apply(listOf(admissionUpdate(owner, next, admission)))
            runCurrent()
            assertNull(chat.state.value.activity?.health)
            assertTrue(healthClaims.isEmpty())

            for (step in 1..6) {
                phase = step
                if (step == 3) {
                    elapsed += 30_000
                    wall -= 500_000
                }
                chat.refreshActivityAfterHeartbeat()
                runCurrent()
                val view = checkNotNull(chat.state.value.activity)
                assertFalse(view.unavailable)
                when (step) {
                    2 -> assertEquals(30_000L, view.health?.freshForMs(elapsed))
                    3 -> assertEquals(0L, view.health?.freshForMs(elapsed))
                    4 -> {
                        assertEquals(60_000L, view.health?.freshForMs(elapsed))
                        assertEquals(1_001L, view.health?.sample?.recoveredAtMs)
                    }
                    else -> assertNull(view.health)
                }
            }
            assertEquals(listOf(0L, 128L, 256L, 256L, 256L, 256L, 256L), cursors)
            assertEquals(List(4) { claim }, healthClaims)
            assertEquals(384L, chat.state.value.activity?.cursor)
            assertEquals(0, link.submissions)
        } finally {
            chat.close()
            link.close()
        }
    }

    @Test fun delegatedIdentityStaysPinnedWhenTheOptionalReportDisappears() = runTest {
        val link = Link().apply {
            sharedChatAvailable = true
            admissionActivityVersion = SharedAdmissionActivityVersion.V2
            admissionHealthAvailable = true
        }
        val admission = SharedAdmissionReference("existing-health", 8)
        val owner = link.attachment.snapshot.owner
        val claim = SharedAdmissionExecution(owner.authorityEpoch, 3)
        val first = SharedAdmissionHealth(SharedAdmissionHealthSource.ExternalWorkerControl, 2, 1_000,
            65_000, null, "WORKER-LAB")
        var report: SharedAdmissionHealth? = first
        var final = false
        val cursors = mutableListOf<Long>()
        link.readActivity = { ref, after ->
            assertEquals(admission, ref)
            cursors += after
            val events = when {
                final -> listOf(SharedAdmissionEvent(384, SharedAdmissionEventKind.Terminal, 110))
                after == 0L -> listOf(SharedAdmissionEvent(256, SharedAdmissionEventKind.Claimed, 60, claim))
                else -> emptyList()
            }
            SharedAdmissionActivity(if (final) SharedPromptStatus.Terminal else SharedPromptStatus.Started,
                events, SharedAdmissionActivityVersion.V2, claim.takeUnless { final })
        }
        link.readHealth = { ref, execution ->
            assertEquals(admission, ref)
            assertEquals(claim, execution)
            report
        }
        val chat = SharedChatController(this, { _, _ -> }, elapsedNow = { 10_000L })
        try {
            chat.attach(link) { true }
            chat.start()
            chat.apply(listOf(admissionUpdate(owner, link.attachment.snapshot.cursor.sequence + 1, admission)))
            runCurrent()
            assertEquals(first, chat.state.value.activity?.health?.sample)
            val mismatches = listOf(null, first.copy(device = "OTHER-WORKER", observation = 3),
                first.copy(source = SharedAdmissionHealthSource.ExternalProviderOutput, observation = 3),
                first.copy(observation = 1))
            for (next in mismatches) {
                report = next
                chat.refreshActivityAfterHeartbeat()
                runCurrent()
                val view = checkNotNull(chat.state.value.activity)
                assertNull(view.health)
                assertFalse(view.unavailable)
                assertEquals(256L, view.cursor)
            }
            val recovered = first.copy(observation = 3, observedAtMs = 1_050, ageMs = 100, recoveredAtMs = 1_050)
            report = recovered
            chat.refreshActivityAfterHeartbeat()
            runCurrent()
            assertEquals(recovered, chat.state.value.activity?.health?.sample)
            final = true
            chat.refreshActivityAfterHeartbeat()
            runCurrent()
            assertNull(chat.state.value.activity?.healthEvidence)
            assertEquals(384L, chat.state.value.activity?.cursor)
            assertEquals(listOf(0L) + List(6) { 256L }, cursors)
            assertEquals(0, link.submissions)
        } finally {
            chat.close()
            link.close()
        }
    }

    @Test fun suspensionDuringAHealthReadKeepsOnlyTheJournal() = runTest {
        val link = Link().apply {
            sharedChatAvailable = true
            admissionActivityVersion = SharedAdmissionActivityVersion.V2
            admissionHealthAvailable = true
        }
        val admission = SharedAdmissionReference("existing-health", 8)
        val owner = link.attachment.snapshot.owner
        val claim = SharedAdmissionExecution(owner.authorityEpoch, 3)
        var blocked = false
        link.readActivity = { _, after ->
            val rows = if (after == 0L) listOf(SharedAdmissionEvent(256, SharedAdmissionEventKind.Claimed, 60, claim))
                else emptyList()
            SharedAdmissionActivity(SharedPromptStatus.Started, rows, SharedAdmissionActivityVersion.V2, claim)
        }
        link.readHealth = { _, _ ->
            if (blocked) awaitCancellation()
            SharedAdmissionHealth(SharedAdmissionHealthSource.ProviderOutput, 1, 1_000, 0, null)
        }
        val chat = SharedChatController(this, { _, _ -> }, elapsedNow = { 10 })
        try {
            chat.attach(link) { true }
            chat.start()
            chat.apply(listOf(admissionUpdate(owner, link.attachment.snapshot.cursor.sequence + 1, admission)))
            runCurrent()
            assertNotNull(chat.state.value.activity?.health)
            blocked = true
            chat.refreshActivityAfterHeartbeat()
            runCurrent()
            assertTrue(chat.activityReadInFlight)
            chat.hold(retainActivity = true)
            runCurrent()
            assertNull(chat.state.value.activity?.health)
            assertEquals(256L, chat.state.value.activity?.cursor)
            assertFalse(chat.activityReadInFlight)
            assertEquals(0, link.submissions)
        } finally {
            chat.close()
            link.close()
        }
    }

    @Test fun verifiedGatewayHeartbeatsRefreshTheShownActivityAndStopAtTerminal() = runTest {
        exercise {
            val link = repo.link
            link.sharedChatAvailable = true
            link.admissionActivityVersion = SharedAdmissionActivityVersion.V1
            val admission = SharedAdmissionReference("own-admission", 7)
            link.pending = SharedChatPending("own-submission", admission.id, admission.sequence)
            link.readReceipt = { SharedPromptReceipt(admission.id, admission.sequence, SharedPromptStatus.Started, null) }
            val cursors = mutableListOf<Long>()
            link.readActivity = { requested, after ->
                assertEquals(admission, requested)
                cursors += after
                if (after == 0L) SharedAdmissionActivity(SharedPromptStatus.Started,
                    listOf(SharedAdmissionEvent(1, SharedAdmissionEventKind.Claimed, 50)))
                else SharedAdmissionActivity(SharedPromptStatus.Terminal,
                    listOf(SharedAdmissionEvent(2, SharedAdmissionEventKind.Terminal, 60)))
            }
            viewer.loadSelection(CanonicalViewerSelection(f.target, f.home, 1, "history"), continueChat = true)
            runCurrent()
            viewer.approve(checkNotNull(viewer.state.value.review), false)
            runCurrent()
            assertTrue(cursors.isEmpty())
            assertEquals(1, link.beats)

            advanceTimeBy(301)
            runCurrent()
            assertEquals(4, link.beats)
            assertEquals(listOf(0L, 1L), cursors)
            assertEquals(SharedPromptStatus.Terminal, viewer.sharedChat.state.value.activity?.status)
            assertEquals(0, link.submissions)
        }
    }

    @Test fun healthyHeartbeatRecoversTheExactJournalTailAfterATransientReadFailure() = runTest {
        exercise {
            val link = repo.link
            val admission = SharedAdmissionReference("existing-admission", 8)
            val execution = SharedAdmissionExecution(f.owner.authorityEpoch, 3)
            val events = listOf(
                SharedAdmissionEvent(128, SharedAdmissionEventKind.Admitted, 40),
                SharedAdmissionEvent(256, SharedAdmissionEventKind.Claimed, 50, execution),
                SharedAdmissionEvent(384, SharedAdmissionEventKind.Terminal, 60, execution)
            )
            link.sharedChatAvailable = true
            link.admissionActivityVersion = SharedAdmissionActivityVersion.V2
            val reads = mutableListOf<Pair<SharedAdmissionReference, Long>>()
            link.readActivity = { reference, after ->
                reads += reference to after
                when (reads.size) {
                    1 -> SharedAdmissionActivity(SharedPromptStatus.Started, events.take(2),
                        SharedAdmissionActivityVersion.V2, execution)
                    2 -> throw HermesHttpException(503)
                    else -> SharedAdmissionActivity(SharedPromptStatus.Terminal, listOf(events.last()),
                        SharedAdmissionActivityVersion.V2)
                }
            }

            viewer.loadSelection(CanonicalViewerSelection(f.target, f.home, 1, "history"), continueChat = true)
            runCurrent()
            viewer.approve(checkNotNull(viewer.state.value.review), false)
            runCurrent()
            viewer.sharedChat.apply(listOf(admissionUpdate(f.owner, f.cursor.sequence + 1, admission)))
            runCurrent()
            assertEquals(256L, viewer.sharedChat.state.value.activity?.cursor)

            advanceTimeBy(101)
            runCurrent()
            val held = checkNotNull(viewer.sharedChat.state.value.activity)
            assertTrue(held.unavailable)
            assertEquals(events.take(2), held.events)

            advanceTimeBy(401)
            runCurrent()
            val settled = checkNotNull(viewer.sharedChat.state.value.activity)
            assertFalse(settled.unavailable)
            assertEquals(SharedPromptStatus.Terminal, settled.status)
            assertEquals(events, settled.events)
            assertEquals(listOf(admission to 0L, admission to 256L, admission to 256L), reads)
            assertEquals(1, repo.adoptions)
            assertEquals(0, link.submissions)
        }
    }

    @Test fun aTransientFailureCanRecoverTheFirstTerminalPageAfterReopen() = runTest {
        exercise {
            val link = repo.link
            val admission = SharedAdmissionReference("settled-while-away", 7)
            link.sharedChatAvailable = true
            link.admissionActivityVersion = SharedAdmissionActivityVersion.V2
            link.latestAdmissionActivityAvailable = true
            link.latest = { admission }
            val reads = mutableListOf<Pair<SharedAdmissionReference, Long>>()
            val terminal = SharedAdmissionEvent(128, SharedAdmissionEventKind.Terminal, 70)
            link.readActivity = { reference, after ->
                reads += reference to after
                if (reads.size == 1) throw SocketTimeoutException()
                SharedAdmissionActivity(SharedPromptStatus.Terminal, listOf(terminal), SharedAdmissionActivityVersion.V2)
            }

            viewer.loadSelection(CanonicalViewerSelection(f.target, f.home, 1, "history"), continueChat = true)
            runCurrent()
            viewer.approve(checkNotNull(viewer.state.value.review), false)
            runCurrent()
            val held = checkNotNull(viewer.sharedChat.state.value.activity)
            assertTrue(held.unavailable)
            assertTrue(held.events.isEmpty())
            assertFalse(held.needsTerminalDrain)

            advanceTimeBy(401)
            runCurrent()
            val settled = checkNotNull(viewer.sharedChat.state.value.activity)
            assertFalse(settled.unavailable)
            assertEquals(listOf(terminal), settled.events)
            assertEquals(listOf(admission to 0L, admission to 0L), reads)
            assertEquals(1, link.latestReads)
            assertEquals(0, link.submissions)
        }
    }

    @Test fun activityReadRetriesOnceAndKeepsOtherFailuresManual() = runTest {
        val failures = listOf(
            HermesHttpException(502) to true,
            HermesHttpException(504) to true,
            SocketException() to true,
            IOException() to false,
            HermesHttpException(401) to false,
            HermesHttpException(403) to false,
            HermesHttpException(429) to false,
            HermesResponseTooLargeException() to false,
            SSLHandshakeException("fixture trust failure") to false,
            CanonicalScopeChanged() to false,
            GatewayProtocolException() to false,
            GatewayUnavailable() to false
        )
        for ((failure, retry) in failures) {
            val link = Link().apply { sharedChatAvailable = true; admissionActivityVersion = SharedAdmissionActivityVersion.V1 }
            val admission = SharedAdmissionReference("existing-admission", 8)
            val reads = mutableListOf<Pair<SharedAdmissionReference, Long>>()
            val terminal = SharedAdmissionEvent(1, SharedAdmissionEventKind.Terminal, 50)
            var fail = true
            link.readActivity = { reference, after ->
                reads += reference to after
                if (fail) throw failure
                SharedAdmissionActivity(SharedPromptStatus.Terminal, listOf(terminal))
            }
            val chat = SharedChatController(this, { _, _ -> })
            try {
                chat.attach(link) { true }
                chat.start()
                chat.apply(listOf(admissionUpdate(CanonicalViewerFixtures.owner, CanonicalViewerFixtures.cursor.sequence + 1, admission)))
                runCurrent()
                assertTrue(checkNotNull(chat.state.value.activity).unavailable)
                repeat(3) {
                    chat.refreshActivityAfterHeartbeat()
                    runCurrent()
                }
                val readsAfterHeartbeats = if (retry) 2 else 1
                assertEquals(List(readsAfterHeartbeats) { admission to 0L }, reads)
                assertTrue(checkNotNull(chat.state.value.activity).unavailable)

                fail = false
                chat.refreshActivityAfterHeartbeat()
                runCurrent()
                assertEquals(readsAfterHeartbeats, reads.size)
                chat.checkActivity(checkNotNull(chat.state.value.activity))
                runCurrent()
                assertEquals(List(readsAfterHeartbeats + 1) { admission to 0L }, reads)
                assertEquals(listOf(terminal), chat.state.value.activity?.events)
                assertEquals(0, link.submissions)
            } finally {
                chat.close()
                link.close()
            }
        }
    }

    @Test fun losingObservedBackingFollowsTheExactReceiptThroughSettlement() = runTest {
        val link = Link().apply { sharedChatAvailable = true; admissionActivityVersion = SharedAdmissionActivityVersion.V1 }
        val observed = SharedAdmissionReference("external-admission", 8)
        val calls = mutableListOf<Pair<SharedAdmissionReference, Long>>()
        link.readActivity = { ref, after ->
            calls += ref to after
            when (calls.size) {
                1 -> SharedAdmissionActivity(SharedPromptStatus.Started,
                    listOf(SharedAdmissionEvent(1, SharedAdmissionEventKind.Claimed, 50)))
                2 -> SharedAdmissionActivity(SharedPromptStatus.Started, emptyList())
                else -> SharedAdmissionActivity(SharedPromptStatus.Terminal,
                    listOf(SharedAdmissionEvent(2, SharedAdmissionEventKind.Terminal, 80)))
            }
        }
        val chat = SharedChatController(this, { _, _ -> })
        try {
            chat.attach(link) { true }
            chat.start()
            val owner = link.attachment.snapshot.owner
            val next = link.attachment.snapshot.cursor.sequence + 1
            chat.apply(listOf(admissionUpdate(owner, next, observed)))
            runCurrent()
            chat.apply(listOf(admissionUpdate(owner, next + 1, null)))
            chat.refreshActivityAfterHeartbeat()
            runCurrent()
            chat.apply(listOf(admissionUpdate(owner, next + 2, null)))
            chat.refreshActivityAfterHeartbeat()
            runCurrent()
            chat.refreshActivityAfterHeartbeat()
            runCurrent()
            assertEquals(listOf(observed to 0L, observed to 1L, observed to 1L), calls)
            assertEquals(SharedPromptStatus.Terminal, chat.state.value.activity?.status)
            assertEquals(0, link.submissions)
        } finally {
            chat.close()
            link.close()
        }
    }

    @Test fun boundedTerminalCatchUpStopsOnTheTerminalEventOrPageBudget() = runTest {
        for (shortTail in listOf(true, false)) {
            val link = Link().apply { sharedChatAvailable = true; admissionActivityVersion = SharedAdmissionActivityVersion.V1 }
            val admission = SharedAdmissionReference("local-admission", 7)
            link.pending = SharedChatPending("local-submission", admission.id, admission.sequence)
            link.readReceipt = { SharedPromptReceipt(admission.id, admission.sequence, SharedPromptStatus.Started, null) }
            val cursors = mutableListOf<Long>()
            link.readActivity = { requested, after ->
                assertEquals(admission, requested)
                cursors += after
                val rows = if (shortTail && after != 0L) listOf(
                    SharedAdmissionEvent(after + 1, SharedAdmissionEventKind.Terminal, 100)
                ) else (1L..25).map { SharedAdmissionEvent(after + it, SharedAdmissionEventKind.Claimed, 40) }
                SharedAdmissionActivity(SharedPromptStatus.Terminal, rows)
            }
            val chat = SharedChatController(this, { _, _ -> })
            try {
                chat.attach(link) { true }
                chat.start()
                runCurrent()
                repeat(6) {
                    chat.refreshActivityAfterHeartbeat()
                    runCurrent()
                }
                assertEquals(if (shortTail) listOf(0L, 25L) else listOf(0L, 25L, 50L, 75L), cursors)
                assertFalse(checkNotNull(chat.state.value.activity).needsTerminalDrain)
                assertEquals(0, link.submissions)
            } finally {
                chat.close()
                link.close()
            }
        }
    }

    @Test fun v2TerminalCatchUpRetainsToolPairsAcrossFullPages() = runTest {
        val link = Link().apply {
            sharedChatAvailable = true
            admissionActivityVersion = SharedAdmissionActivityVersion.V2
        }
        val admission = SharedAdmissionReference("local-admission", 7)
        link.pending = SharedChatPending("local-submission", admission.id, admission.sequence)
        link.readReceipt = { SharedPromptReceipt(admission.id, admission.sequence, SharedPromptStatus.Started, null) }
        val execution = SharedAdmissionExecution(1, 3)
        fun toolRows(offset: Long, kind: SharedAdmissionEventKind) = (1..24).map { index ->
            val sequence = offset + index
            val step = SharedAdmissionToolStep(index.toString(16).padStart(32, '0'),
                "event-$sequence", SharedAdmissionTool.ReadFile)
            SharedAdmissionEvent(sequence, kind, 50, execution, step)
        }
        val rows = listOf(SharedAdmissionEvent(256, SharedAdmissionEventKind.Claimed, 40, execution)) +
            toolRows(256, SharedAdmissionEventKind.ToolStarted) +
            toolRows(280, SharedAdmissionEventKind.ToolCompleted) +
            SharedAdmissionEvent(384, SharedAdmissionEventKind.Terminal, 80, execution)
        val cursors = mutableListOf<Long>()
        link.readActivity = { requested, after ->
            assertEquals(admission, requested)
            cursors += after
            SharedAdmissionActivity(SharedPromptStatus.Terminal,
                rows.filter { it.sequence > after }.take(SharedChatProtocol.AdmissionActivityLimit),
                SharedAdmissionActivityVersion.V2)
        }
        val chat = SharedChatController(this, { _, _ -> })
        try {
            chat.attach(link) { true }
            chat.start()
            runCurrent()
            repeat(3) {
                chat.refreshActivityAfterHeartbeat()
                runCurrent()
            }
            assertEquals(listOf(0L, 280L), cursors)
            val activity = checkNotNull(chat.state.value.activity)
            assertEquals(rows, activity.events)
            assertNull(activity.recordedTiming)
            assertEquals(SharedPromptStatus.Terminal, activity.status)
            assertFalse(activity.needsTerminalDrain)
            assertEquals(0, link.submissions)
        } finally {
            chat.close()
            link.close()
        }
    }

    @Test fun automaticRefreshWaitsForLocalReceiptChecksAndRequiresManualRetryAfterFailure() = runTest {
        val link = Link().apply { sharedChatAvailable = true; admissionActivityVersion = SharedAdmissionActivityVersion.V1 }
        val admission = SharedAdmissionReference("local-admission", 7)
        link.pending = SharedChatPending("local-submission", admission.id, admission.sequence)
        val allowLocalCheck = CompletableDeferred<Unit>()
        val allowActivity = CompletableDeferred<Unit>()
        link.readReceipt = {
            allowLocalCheck.await()
            SharedPromptReceipt(admission.id, admission.sequence, SharedPromptStatus.Started, null)
        }
        var activityReads = 0
        link.readActivity = { _, _ ->
            if (++activityReads == 1) {
                allowActivity.await()
                throw IOException("unavailable fixture")
            }
            SharedAdmissionActivity(SharedPromptStatus.Terminal, emptyList())
        }
        val chat = SharedChatController(this, { _, _ -> })
        try {
            chat.attach(link) { true }
            chat.start()
            runCurrent()
            assertTrue(chat.state.value.checking)
            chat.refreshActivityAfterHeartbeat()
            assertEquals(0, activityReads)

            allowLocalCheck.complete(Unit)
            runCurrent()
            chat.refreshActivityAfterHeartbeat()
            chat.refreshActivityAfterHeartbeat()
            runCurrent()
            assertEquals(1, activityReads)
            allowActivity.complete(Unit)
            runCurrent()
            assertTrue(checkNotNull(chat.state.value.activity).unavailable)
            chat.refreshActivityAfterHeartbeat()
            runCurrent()
            assertEquals(1, activityReads)

            chat.checkActivity(checkNotNull(chat.state.value.activity))
            runCurrent()
            assertEquals(2, activityReads)
            assertFalse(checkNotNull(chat.state.value.activity).unavailable)
            assertEquals(0, link.submissions)
        } finally {
            chat.close()
            link.close()
        }
    }

    @Test fun legacyAndHeldViewersCannotReadNewAdmissionActivity() = runTest {
        val link = Link().apply { sharedChatAvailable = true }
        val admission = SharedAdmissionReference("fixture", 7)
        val chat = SharedChatController(this, { _, _ -> })
        try {
            val owner = link.attachment.snapshot.owner
            val next = link.attachment.snapshot.cursor.sequence + 1
            val update = admissionUpdate(owner, next, admission)
            chat.attach(link) { true }
            chat.start()
            chat.apply(listOf(update))
            assertNull(chat.state.value.activity)

            val release = CompletableDeferred<Unit>()
            link.admissionActivityVersion = SharedAdmissionActivityVersion.V1
            link.readActivity = { _, _ ->
                withContext(NonCancellable) { release.await() }
                SharedAdmissionActivity(SharedPromptStatus.Started, listOf(
                    SharedAdmissionEvent(1, SharedAdmissionEventKind.Admitted, 50)
                ))
            }
            chat.apply(listOf(update))
            runCurrent()
            assertTrue(checkNotNull(chat.state.value.activity).reading)
            chat.hold()
            release.complete(Unit)
            runCurrent()
            assertTrue(checkNotNull(chat.state.value.activity).events.isEmpty())
            assertFalse(checkNotNull(chat.state.value.activity).reading)
            assertEquals(0, link.submissions)
        } finally {
            chat.close()
            link.close()
        }
    }

    @Test fun phoneSendShowsLocalStatusBeforeClaimThenWaitsForTheExactHermesReceipt() = runTest {
        val allowClaim = CompletableDeferred<Unit>()
        val allowReceipt = CompletableDeferred<Unit>()
        val allowClaimedStatus = CompletableDeferred<Unit>()
        val accepted = SharedChatPending("original-submission", "original-admission", 7, createdAt = 1_500)
        val link = Link().apply {
            sharedChatAvailable = true
            beforeClaim = { allowClaim.await() }
            submit = {
                allowReceipt.await()
                pending = accepted
                SharedPromptReceipt("original-admission", 7, SharedPromptStatus.Queued, null)
            }
            readReceipt = {
                assertSame(accepted, it)
                allowClaimedStatus.await()
                SharedPromptReceipt("original-admission", 7, SharedPromptStatus.Started, null)
            }
        }
        val chat = SharedChatController(this, { _, _ -> }, now = { 1_500 + currentTime })
        try {
            chat.attach(link) { true }
            chat.start()
            chat.edit("One fixture message")
            chat.send()
            assertEquals(SharedSendWords.Preparing, chat.state.value.status)
            assertEquals(0, link.submissions)
            runCurrent()
            assertEquals(SharedSendWords.Preparing, chat.state.value.status)
            assertFalse(chat.state.value.confirmationDelayed(11_500))

            allowClaim.complete(Unit)
            runCurrent()
            assertEquals(SharedSendWords.AwaitingConfirmation, chat.state.value.status)
            assertFalse(chat.state.value.confirmationDelayed(11_499))
            assertTrue(chat.state.value.confirmationDelayed(11_500))
            assertEquals(10_000L, chat.state.value.timing?.elapsedAt(11_500))
            assertNull(chat.state.value.pending)

            chat.send()
            allowReceipt.complete(Unit)
            runCurrent()
            assertEquals(Words.SharedPromptQueued, chat.state.value.status)
            assertFalse(chat.state.value.confirmationDelayed(12_000))
            assertSame(accepted, chat.state.value.pending)
            allowClaimedStatus.complete(Unit)
            runCurrent()
            assertEquals(Words.SharedPromptStarted, chat.state.value.status)
            assertEquals(1, link.submissions)
        } finally {
            chat.close()
            link.close()
        }
    }

    @Test fun maintenanceKeepsTheDraftWhileALostResponseKeepsTheOriginalSubmissionPending() = runTest {
        val maintenance = Json.parseToJsonElement("""
            {"code":4001,"message":"runtime_draining","data":{"reason":"runtime_draining"}}
        """).jsonObject
        val refusal = checkNotNull(SharedChatRefused.parse(SharedChatProtocol.Submit, 4001, maintenance))
        val original = SharedChatPending("original-submission", null, null)
        val link = Link().apply {
            sharedChatAvailable = true
            submit = { throw refusal }
        }
        val chat = SharedChatController(this, { _, _ -> })
        try {
            chat.attach(link) { true }
            chat.start()
            chat.edit("Fixture draft")
            chat.send()
            runCurrent()
            assertEquals(Words.SharedChatMaintenance, chat.state.value.status)
            assertEquals("Fixture draft", chat.state.value.draft)
            assertNull(chat.state.value.pending)
            assertFalse(chat.state.value.busy)
            assertEquals(1, link.submissions)

            link.submit = {
                assertEquals("Fixture draft", it)
                link.pending = original
                throw IOException("Fixture lost response")
            }
            chat.send()
            runCurrent()
            assertEquals(Words.SharedPromptUnknown, chat.state.value.status)
            assertSame(original, chat.state.value.pending)
            chat.edit("Blocked while the original outcome is unknown")
            chat.send()
            runCurrent()
            assertEquals(2, link.submissions)
        } finally {
            chat.close()
            link.close()
        }
    }

    @Test fun messengerAssociatesTheDraftBeforeSendingAndRecoversTheSameSubmissionOnlyOnce() = runTest {
        val claim = SharedChatPending("request-1", null, null, createdAt = 1000)
        val recorded = mutableListOf<String>()
        val recovered = mutableListOf<String>()
        val link = Link().apply {
            sharedChatAvailable = true
            beforeClaim = { pending = claim }
            submit = {
                assertEquals("Private fixture", it)
                assertEquals(listOf(claim.key), recorded)
                throw IOException("Response lost after submission")
            }
            recover = { original ->
                recovered += original.key
                pending = null
                SharedPromptReceipt("one-admission", 1, SharedPromptStatus.Terminal, "completed", "Only reply")
            }
        }
        val first = SharedChatController(this, { _, _ -> })
        val reopened = SharedChatController(this, { _, _ -> })
        try {
            first.attach(link) { true }
            first.start()
            first.edit("Private fixture")
            first.sendTracked { recorded += it }
            first.sendTracked { fail("A double tap must not claim another draft") }
            runCurrent()
            assertSame(claim, first.state.value.pending)
            assertEquals(Words.SharedPromptUnknown, first.state.value.status)
            first.close()
            reopened.attach(link) { true }
            reopened.start()
            runCurrent()
            assertEquals(listOf(claim.key), recovered)
            assertEquals(1, link.submissions)
            assertEquals("Only reply", reopened.state.value.reply)
            assertEquals(Words.SharedPromptCompleted, reopened.state.value.status)
            assertNull(reopened.state.value.pending)
            assertTrue(reopened.state.value.draft.isEmpty())
        } finally {
            first.close()
            reopened.close()
            link.close()
        }
    }

    @Test fun reconnectRecoversAnUnknownSubmissionWithoutSendingAgain() = runTest {
        val link = Link().apply { sharedChatAvailable = true }
        val pending = SharedChatPending("original-submission", null, null, createdAt = 123_456)
        link.pending = pending
        var receiptReads = 0
        link.recover = { requested ->
            assertSame(pending, requested)
            receiptReads++
            link.pending = null
            SharedPromptReceipt("original-admission", 7, SharedPromptStatus.Terminal, "completed", "Recovered reply")
        }
        val chat = SharedChatController(this, { _, _ -> })
        try {
            chat.attach(link) { true }
            chat.start()
            runCurrent()
            assertEquals(1, receiptReads)
            assertEquals(Words.SharedPromptCompleted, chat.state.value.status)
            assertEquals(123_456L, chat.state.value.timing?.startedAt)
            assertNotNull(chat.state.value.timing?.endedAt)
            assertEquals("Recovered reply", chat.state.value.reply)
            assertNull(chat.state.value.pending)
            assertEquals(0, link.submissions)
        } finally {
            chat.close()
            link.close()
        }
    }

    @Test fun missingRecoveryEvidenceKeepsTheOriginalSubmissionPending() = runTest {
        val link = Link().apply { sharedChatAvailable = true }
        val pending = SharedChatPending("original-submission", null, null)
        link.pending = pending
        var receiptReads = 0
        link.recover = {
            receiptReads++
            null
        }
        val chat = SharedChatController(this, { _, _ -> })
        try {
            chat.attach(link) { true }
            chat.start()
            runCurrent()
            chat.edit("Do not send")
            chat.send()
            chat.checkPending(pending)
            runCurrent()
            assertEquals(2, receiptReads)
            assertSame(pending, chat.state.value.pending)
            assertEquals(Words.SharedPromptUnknown, chat.state.value.status)
            assertEquals(0, link.submissions)
        } finally {
            chat.close()
            link.close()
        }
    }

    @Test fun knownAdmissionCanBeCheckedAgainAfterHermesReportsAnUnknownOutcome() = runTest {
        val link = Link().apply { sharedChatAvailable = true }
        val pending = SharedChatPending("original-submission", "original-admission", 7)
        link.pending = pending
        var receiptReads = 0
        link.readReceipt = { requested ->
            assertSame(pending, requested)
            if (++receiptReads == 1) SharedPromptReceipt("original-admission", 7, SharedPromptStatus.Unknown, null)
            else SharedPromptReceipt("original-admission", 7, SharedPromptStatus.Terminal, "completed", "Recovered reply")
        }
        val chat = SharedChatController(this, { _, _ -> })
        try {
            chat.attach(link) { true }
            chat.start()
            runCurrent()
            assertSame(pending, chat.state.value.pending)
            assertEquals(Words.SharedPromptUnknown, chat.state.value.status)
            chat.checkPending(pending)
            runCurrent()
            assertEquals(2, receiptReads)
            assertEquals(Words.SharedPromptCompleted, chat.state.value.status)
            assertEquals("Recovered reply", chat.state.value.reply)
            assertEquals(0, link.submissions)
        } finally {
            chat.close()
            link.close()
        }
    }

    @Test fun approvalSelectionFollowsOnlyTheExactReviewedRequestAndMakesOneDecision() = runTest {
        for (choice in listOf("once", "deny")) exercise {
            serveApprovals()
            repo.link.scheduledInboxAvailable = true
            viewer.loadSelection(approvalSelection(), continueChat = true)
            runCurrent()
            assertEquals(CanonicalSessionScope.Live, viewer.state.value.scope)
            val review = checkNotNull(viewer.state.value.review)
            assertEquals(0, repo.adoptions)
            assertTrue(repo.link.decisions.isEmpty())
            viewer.approve(review, false)
            runCurrent()
            assertEquals(1, repo.adoptions)
            assertEquals(0, repo.cursorReads)
            assertNull(viewer.state.value.scheduledInbox)
            assertTrue(repo.scheduledInboxOwners.isEmpty())
            val approval = viewer.sharedChat.state.value.approvals.single()
            assertEquals("exact-approval", approval.id)
            assertEquals(3L, approval.generation)

            viewer.sharedChat.edit("Unrelated prompt")
            viewer.sharedChat.send()
            assertTrue(viewer.sharedChat.state.value.draft.isEmpty())
            viewer.sharedChat.decide(approval.copy(), choice)
            viewer.sharedChat.decide(approval.copy(id = "different-approval"), choice)
            viewer.sharedChat.decide(approval, "always")
            runCurrent()
            assertTrue(repo.link.decisions.isEmpty())

            if (choice == "deny") repo.link.decisionFailure = IOException("Lost fixture decision receipt")
            viewer.sharedChat.decide(approval, choice)
            viewer.sharedChat.decide(approval, choice)
            runCurrent()
            viewer.sharedChat.decide(approval, choice)
            runCurrent()
            assertEquals(listOf(approval to choice), repo.link.decisions)
            assertTrue(viewer.sharedChat.state.value.approvals.isEmpty())
            assertEquals(if (choice == "deny") Words.SharedApprovalUnknown else Words.SharedApprovalRecorded,
                viewer.sharedChat.state.value.status)
        }
    }

    private fun decisionEvent(type: String, offset: Long, generation: Long = 3,
                              id: String = "exact-approval", kind: String = "approval") =
        CanonicalFeedEvent.parse(buildJsonObject {
            put("session_id", "history")
            put("replay_epoch", CanonicalViewerFixtures.cursor.epoch)
            put("seq", CanonicalViewerFixtures.cursor.sequence + offset)
            put("type", type)
            put("payload", buildJsonObject {
                put("prompt_id", id)
                put("execution_generation", generation)
                if (type == "approval.request") {
                    put("kind", kind)
                    put("command", "read fixture")
                    put("description", "Reviewed action")
                    put("choices", buildJsonArray { add("once"); add("deny") })
                }
            })
        }, CanonicalViewerFixtures.owner.copy(sessionId = "history"), CanonicalViewerFixtures.cursor, 65_536)

    @Test fun lostChatDecisionRecoversOnlyExactClosureWithoutReissuingTheDecision() = runTest {
        exercise {
            serveApprovals()
            val link = repo.link
            val chat = SharedChatController(tests, { _, _ -> }, decisions = decisions)
            try {
                chat.attach(link) { true }
                chat.start()
                val request = chat.state.value.approvals.first()
                link.decisionFailure = IOException("Lost response")
                chat.decide(request.copy(), "once")
                chat.decide(request, "always")
                chat.decide(request, "deny")
                chat.decide(request, "once")
                runCurrent()
                assertEquals(listOf(request to "deny"), link.decisions)
                assertEquals("different-approval", chat.state.value.approvals.single().id)
                assertEquals(Words.SharedApprovalUnknown, chat.state.value.decision?.status)
                chat.apply(listOf(decisionEvent("approval.settled", 1, generation = 4),
                    decisionEvent("approval.settled", 2, id = "other"), decisionEvent("approval.request", 3)))
                assertEquals(Words.SharedApprovalUnknown, chat.state.value.decision?.status)
                chat.close(retainActivity = true)
                chat.attach(link) { true }
                chat.start()
                assertEquals("different-approval", chat.state.value.approvals.single().id)
                chat.apply(listOf(decisionEvent("approval.settled", 4), decisionEvent("approval.request", 5)))
                val receipt = checkNotNull(chat.state.value.decision)
                assertTrue(receipt.matches(request))
                assertEquals(DecisionWords.Closed, receipt.status)
                assertEquals("SharedDecisionReceipt(redacted)", receipt.toString())
                assertEquals("different-approval", chat.state.value.approvals.single().id)
                chat.decide(request, "deny")
                runCurrent()
                assertEquals(listOf(request to "deny"), link.decisions)
                assertEquals(0, link.submissions)
            } finally { chat.close() }
        }
    }

    @Test fun phoneAndAlertShareTheSameReservationAfterControllerRecreation() = runTest {
        exercise {
            serveApprovals()
            val link = repo.link
            val chat = SharedChatController(tests, { _, _ -> }, decisions = decisions)
            chat.attach(link) { true }
            chat.start()
            val request = chat.state.value.approvals.first()
            chat.decide(request, "once")
            runCurrent()
            assertEquals(Words.SharedApprovalRecorded, chat.state.value.decision?.status)
            chat.close()
            val restored = SharedDecisionStore(decisionRoot, StandardTestDispatcher(testScheduler))
            val fromAlert = SharedChatController(tests, { _, _ -> }, decisions = restored)
            try {
                fromAlert.attach(link, approvalSelection().approval) { true }
                fromAlert.start()
                assertTrue(fromAlert.state.value.approvals.isEmpty())
                // A marker is deliberately insufficient to assert success after process loss.
                assertEquals(Words.SharedApprovalUnknown, fromAlert.state.value.decision?.status)
                fromAlert.decide(request, "deny")
                runCurrent()
                assertEquals(listOf(request to "once"), link.decisions)
            } finally { fromAlert.close() }
        }
    }

    @Test fun onlyTheVerifiedChatWorkspaceCanBeShownAlongsideThisDecision() {
        val snapshot = CanonicalViewerFixtures.snapshot(CanonicalWorkspaceDirectory.Reported("/fixture/server"))
        val project = AttachedWorkerProject("fixture", "WORKER", "D:/fixture", "verified-instance")
        val verified = VerifiedWorkerWorkspace(project, 123)
        val owner = snapshot.owner
        val live = CanonicalViewerState(phase = CanonicalViewerPhase.Following, sessionId = owner.sessionId,
            workspaceSnapshot = snapshot, workspace = snapshot.workspace, verifiedWorkspace = verified)
        val generation = snapshot.executionGeneration
        assertSame(verified, live.workspaceForDecision(owner, generation))
        assertNull(live.workspaceForDecision(owner, generation + 1))
        assertNull(live.workspaceForDecision(owner.copy(profileId = "/fixture/other"), generation))
        val unavailable = VerifiedWorkerWorkspace(AttachedWorkerProject("fixture", "WORKER", "D:/fixture", null), 124)
        listOf(live.copy(sessionId = "other"), live.copy(workspaceChanging = true), live.copy(projectReading = true),
            live.copy(phase = CanonicalViewerPhase.Held), live.copy(workspaceSnapshot = null),
            live.copy(verifiedWorkspace = null), live.copy(verifiedWorkspace = unavailable)).forEach {
            assertNull(it.workspaceForDecision(owner, generation))
        }
    }

    @Test fun staleReviewReplacedActionAndGrantLossAfterReservationCannotDispatch() = runTest {
        exercise {
            serveApprovals()
            var fresh = false
            val link = repo.link
            val chat = SharedChatController(tests, { _, _ -> }, decisions = decisions, decisionFresh = { fresh })
            try {
                chat.attach(link) { true }
                chat.start()
                val old = chat.state.value.approvals.first()
                chat.decide(old, "once")
                runCurrent()
                assertTrue(link.decisions.isEmpty())
                fresh = true
                chat.apply(listOf(decisionEvent("approval.request", 1, kind = "clarification")))
                chat.decide(old, "once")
                runCurrent()
                assertTrue(link.decisions.isEmpty())
                val other = chat.state.value.approvals.single()
                val guard = MessengerDecisionGuard(decisionRoot)
                val owner = link.attachment.snapshot.owner
                chat.decide(other, "deny") { !guard.blocked(owner, other) }
                runCurrent()
                assertTrue(guard.blocked(owner, other))
                assertEquals(Words.ManagementReviewChanged, chat.state.value.decision?.status)
                assertTrue(chat.state.value.approvals.isEmpty())
                assertTrue(link.decisions.isEmpty())
            } finally { chat.close() }
        }
    }

    @Test fun approvalSelectionRejectsALiveAliasOrChangedExecutionBeforeEnablingDecisions() = runTest {
        for ((sessionId, generation) in listOf("resolved-history" to 3L, "history" to 4L)) exercise {
            serveApprovals(generation, sessionId)
            viewer.loadSelection(approvalSelection(), continueChat = true)
            runCurrent()
            viewer.approve(checkNotNull(viewer.state.value.review), false)
            runCurrent()
            assertEquals(CanonicalViewerPhase.Held, viewer.state.value.phase)
            assertEquals(Words.ManagementReviewChanged, viewer.state.value.error)
            assertFalse(viewer.sharedChat.state.value.available)
            assertTrue(repo.link.decisions.isEmpty())
            assertEquals(1, repo.link.closes)
        }
    }

    @Test fun contextRefreshIsExplicitAndCoalescesWhileTheBoundReadIsPending() = runTest { exercise {
        opened()
        assertTrue(repo.contextOwners.isEmpty())
        val gate = CompletableDeferred<Unit>().also { gates += it }
        repo.contextReader = { gate.await(); HermesContextStats(8192, 12288, 1024, 1050, 3) }
        viewer.readContext()
        viewer.readContext()
        runCurrent()
        assertEquals(HermesContextRead.Loading, viewer.state.value.hermesContext)
        assertEquals(listOf(repo.link.attachment.snapshot.owner), repo.contextOwners)
        gate.complete(Unit)
        runCurrent()
        assertEquals(HermesContextRead.Report(HermesContextStats(8192, 12288, 1024, 1050, 3), currentTime),
            viewer.state.value.hermesContext)
        assertEquals(1, repo.adoptions)
    } }

    @Test fun contextReadRefusalLeavesTheExistingViewerAndHeartbeatActive() = runTest { exercise {
        opened()
        repo.contextReader = { throw GatewayRpcException(-32601) }
        viewer.readContext()
        runCurrent()
        assertEquals(HermesContextRead.Unavailable(Words.ViewerContextUnsupported), viewer.state.value.hermesContext)
        assertEquals(CanonicalViewerPhase.Following, viewer.state.value.phase)
        val beats = repo.link.beats
        advanceTimeBy(101)
        runCurrent()
        assertTrue(repo.link.beats > beats)
        assertEquals(1, repo.contextOwners.size)
    } }

    @Test fun lateContextStatsCannotLeaveTheAuthenticatedSessionScope() = runTest { exercise {
        opened()
        val gate = CompletableDeferred<Unit>().also { gates += it }
        repo.contextReader = {
            withContext(NonCancellable) { gate.await() }
            HermesContextStats(8192, null, 1024, 1050, 3)
        }
        viewer.readContext()
        runCurrent()
        access = null
        gate.complete(Unit)
        runCurrent()
        assertNull(viewer.state.value.hermesContext)
        assertEquals(CanonicalViewerPhase.Closed, viewer.state.value.phase)
        assertEquals(1, repo.link.closes)
    } }

    @Test fun aLiveOnlySelectedChatStillNeedsExactResumeReview() = runTest { exercise {
        val reads = mutableListOf<CanonicalSessionScope>()
        repo.inventoryReader = { scope ->
            reads += scope
            if (scope == CanonicalSessionScope.Stored) CanonicalSessionInventory(f.binding, emptyList(), scope)
            else f.inventory(scope)
        }
        viewer.loadSelection(CanonicalViewerSelection(f.target, f.home, 1, "history"), continueChat = true)
        runCurrent()
        assertEquals(listOf(CanonicalSessionScope.Stored, CanonicalSessionScope.Live), reads)
        val review = checkNotNull(viewer.state.value.review)
        assertEquals(CanonicalSessionScope.Live, review.approval.expected.scope)
        assertEquals("history", review.approval.row.sessionId)
        assertEquals(0, repo.adoptions)
        viewer.approve(review, fresh = false)
        runCurrent()
        assertEquals(1, repo.adoptions)
    } }

    @Test fun liveFallbackRefusesAnAuthorityChangeBeforeReview() = runTest { exercise {
        val changed = CanonicalRuntimeBinding(f.target, f.home, f.profile, "other-instance", f.binding.authorityEpoch)
        repo.inventoryReader = { scope ->
            if (scope == CanonicalSessionScope.Stored) CanonicalSessionInventory(f.binding, emptyList(), scope)
            else CanonicalSessionInventory(changed, f.inventory(scope).rows, scope)
        }
        viewer.loadSelection(CanonicalViewerSelection(f.target, f.home, 1, "history"), continueChat = true)
        runCurrent()
        assertEquals(Words.ManagementReviewChanged, viewer.state.value.error)
        assertNull(viewer.state.value.review)
        assertEquals(0, repo.adoptions)
    } }

    @Test fun projectSelectionLoadsStoredInventoryAndRequiresSeparateResumeApproval()=runTest {exercise {
        viewer.loadSelection(CanonicalViewerSelection(f.target,f.home,1,"history"));runCurrent()
        assertEquals(CanonicalSessionScope.Stored,viewer.state.value.scope);assertNotNull(viewer.state.value.review)
        assertEquals(1,repo.prepares);assertEquals(0,repo.adoptions);assertEquals(0,repo.cursorReads)
        viewer.cancelReview();assertNull(viewer.state.value.review);assertEquals(0,repo.adoptions)
        viewer.review("history");viewer.approve(checkNotNull(viewer.state.value.review),false);runCurrent();assertEquals(1,repo.adoptions)
    }}
    @Test fun staleProjectOwnerHomeOrGenerationCannotPrepareAnySession()=runTest {exercise {
        for(selection in listOf(CanonicalViewerSelection(f.target.copy(profile="other"),f.home,1,"history"),CanonicalViewerSelection(f.target,"a".repeat(64),1,"history"),CanonicalViewerSelection(f.target,f.home,2,"history"))) {
            viewer.loadSelection(selection);runCurrent();assertEquals(Words.ManagementReviewChanged,viewer.state.value.error)
        }
        assertEquals(0,repo.prepares);assertEquals(0,repo.adoptions);assertEquals(0,repo.cursorReads)
    }}
    @Test fun boundedStoredLookupReportsTheUnsearchedPagesWithoutAdoptingAnything() = runTest { exercise {
        repo.inventoryReader = { scope ->
            val binding = f.inventory(scope).binding
            CanonicalSessionInventory(binding, emptyList(), scope,
                nextCursor = if (scope == CanonicalSessionScope.Stored) "additional-pages" else null)
        }
        viewer.loadSelection(CanonicalViewerSelection(f.target, f.home, 1, "older-history"), continueChat = true)
        runCurrent()
        assertEquals(listOf("older-history"), repo.storedSelections)
        assertEquals(2, repo.prepares) // Stored plus the original Live fallback.
        assertEquals(0, repo.adoptions)
        assertNull(viewer.state.value.review)
        assertTrue(checkNotNull(viewer.state.value.error).en.contains("more sessions"))
    } }

    @Test fun projectSelectionDoesNotGuessAnAliasOrAdoptAnAbsentSession()=runTest {exercise {
        viewer.loadSelection(CanonicalViewerSelection(f.target,f.home,1,"absent"));runCurrent()
        assertEquals(Words.ProjectConversationNotListed,viewer.state.value.error);assertNull(viewer.state.value.review);assertEquals(0,repo.adoptions)
    }}
    @Test fun delayedProjectSelectionCannotPublishAfterProfileContextChanges()=runTest {exercise {
        repo.prepareGate=CompletableDeferred();viewer.loadSelection(CanonicalViewerSelection(f.target,f.home,1,"history"));runCurrent()
        access=CanonicalViewerAccess(f.target,f.home,2,access!!.api,f.tokens);repo.prepareGate!!.complete(Unit);runCurrent()
        assertNull(viewer.state.value.review);assertNull(viewer.state.value.inventory);assertEquals(0,repo.adoptions)
    }}

    @Test fun allCanonicalReasoningAndThinkingTextIsOmittedWhileCursorsAdvance()=runTest {exercise {
        opened();val privateText="fixture-private-reasoning-sentinel"
        val types=listOf("reasoning.delta","reasoning.available","thinking.delta","subagent.thinking")
        val events=types.mapIndexed {index,type->event(5L+index,type,listOf("text","content","message","tool_name","name","summary").associateWith {privateText})}
        repo.link.events.send(f.delivery(8,events));runCurrent()
        assertEquals(4L,viewer.state.value.observed);assertEquals(8L,viewer.state.value.cursor!!.sequence)
        assertEquals(8L,repo.saves.last().cursor.sequence)
        assertTrue(viewer.state.value.activities.all {it.text.isEmpty() && it.kind.en=="Private reasoning is hidden."})
    }}
    @Test fun unknownCanonicalEventsCannotProjectArbitraryPayloadText()=runTest {exercise {
        opened();repo.link.events.send(f.delivery(5,listOf(event(5,"future.private.detail",mapOf("text" to "fixture-unknown-private-text")))));runCurrent()
        assertEquals("",viewer.state.value.activities.single().text);assertEquals(5L,repo.saves.last().cursor.sequence)
    }}
    @Test fun actualMessageDeltaUsesTheReplyLabelAndOnlyItsPublicText()=runTest {exercise {
        opened();repo.link.events.send(f.delivery(5,listOf(event(5,"message.delta",mapOf("text" to "Fixture public reply","content" to "fixture-private-content","reasoning" to "fixture-private-reasoning")))));runCurrent()
        val value=viewer.state.value.activities.single();assertEquals("Fixture public reply",value.text);assertEquals(Words.ViewerReplyActivity,value.kind)
    }}
    @Test fun subagentPublicSummaryDoesNotFallBackToItsRawText()=runTest {exercise {
        opened();repo.link.events.send(f.delivery(5,listOf(event(5,"subagent.progress",mapOf("summary" to "Fixture public child summary","text" to "fixture-private-child-text")))));runCurrent()
        assertEquals("Fixture public child summary",viewer.state.value.activities.single().text)
    }}
    @Test fun toolActivityUsesThePublicNameInsteadOfGenericTextOrArguments()=runTest {exercise {
        opened();repo.link.events.send(f.delivery(5,listOf(event(5,"tool.start",mapOf("name" to "fixture_tool","text" to "fixture-private-tool-text","arguments" to "fixture-private-arguments")))));runCurrent()
        val value=viewer.state.value.activities.single();assertEquals("fixture_tool",value.text);assertEquals(Words.ViewerToolActivity,value.kind)
    }}
    @Test fun mixedPublicAndPrivateActivityAppliesEverySequenceOnce()=runTest {exercise {
        opened();val events=listOf(event(5,"status.update",mapOf("kind" to "status","text" to "Fixture status one")),
            event(6,"reasoning.delta",mapOf("text" to "fixture-private-reasoning")),event(7,"message.delta",mapOf("text" to "Fixture reply two")))
        repo.link.events.send(f.delivery(7,events));runCurrent()
        assertEquals(listOf(5L,6L,7L),viewer.state.value.activities.map {it.sequence})
        assertEquals(listOf("Fixture status one","","Fixture reply two"),viewer.state.value.activities.map {it.text})
        assertEquals(3L,viewer.state.value.observed);assertEquals(7L,repo.saves.last().cursor.sequence)
    }}

    @Test fun explicitlyPrivateStatusKindsCannotFallBackToVisibleStatusText()=runTest {exercise {
        opened();repo.link.events.send(f.delivery(5,listOf(event(5,"status.update",mapOf("kind" to "thinking","text" to "fixture-private-status-text")))));runCurrent()
        assertEquals("",viewer.state.value.activities.single().text);assertEquals(Words.ViewerPrivateActivity,viewer.state.value.activities.single().kind)
        assertEquals(5L,repo.saves.last().cursor.sequence)
    }}

    @Test fun missingAuthenticatedContextCannotReadOrOpenAnything()=runTest {exercise {
        access=null;viewer.load(CanonicalSessionScope.Live);runCurrent()
        assertEquals(Words.ManagementVerify,viewer.state.value.error);assertEquals(0,repo.prepares);assertEquals(0,repo.adoptions)
    }}
    @Test fun inventoryAndCancelledReviewNeverAdoptOrKeepTheUpdateGuard()=runTest {exercise {
        loaded(CanonicalSessionScope.Stored);assertTrue(guards.isEmpty());assertEquals(CanonicalSessionScope.Stored,viewer.state.value.scope)
        viewer.review("history");assertNotNull(viewer.state.value.review);viewer.cancelReview()
        assertNull(viewer.state.value.review);assertEquals(0,repo.adoptions);assertEquals(0,repo.cursorReads)
    }}
    @Test fun duplicateConfirmationMakesOneOpeningAndReleasesTheUpdateGuardOnClose()=runTest {exercise {
        loaded();viewer.review("history");val review=checkNotNull(viewer.state.value.review)
        viewer.approve(review,false);viewer.approve(review,false);runCurrent()
        assertEquals(1,repo.adoptions);assertTrue(repo.requireHeartbeat);assertEquals(CanonicalViewerPhase.Following,viewer.state.value.phase)
        assertEquals(1,guards.size);assertEquals(listOf(repo.link.receipt.key),repo.savedKeys)
        viewer.close();runCurrent();assertEquals(1,repo.link.closes);assertTrue(guards.isEmpty());assertEquals(CanonicalViewerPhase.Closed,viewer.state.value.phase)
    }}
    private fun Harness.exactInventory(scope: CanonicalSessionScope) = CanonicalSessionInventory(f.binding.run {
        CanonicalRuntimeBinding(target, homeId, profileId, instanceId, authorityEpoch, setOf("session-reconnect-exact-v1"))
    }, listOf(
        CanonicalStoredSession(f.owner.sessionId, f.owner.sessionId, f.owner.sessionId, "Fixture",
            "cli", "fixture-model", 2, 1.0, false, "fixture")
    ), scope)

    @Test fun automaticReconnectRequiresMatchingConsentAndAPersistedCheckpoint() = runTest {
        for (mode in listOf("valid", "missing", "different")) exercise {
            val selected = CanonicalViewerSelection(f.target, f.home, 1, f.owner.sessionId)
            repo.inventoryReader = { exactInventory(it) }
            if (mode != "missing") repo.savedPrevious = CanonicalReplayCheckpoint(f.owner, f.cursor)
            val prior = exactInventory(if (mode == "different") CanonicalSessionScope.Live else CanonicalSessionScope.Stored)
            val consent = MessengerResume(prior.review(f.owner.sessionId))
            viewer.reconnect(selected)
            runCurrent()
            viewer.approve(checkNotNull(viewer.state.value.review), fresh = false, reconnect = consent)
            runCurrent()
            if (mode == "valid") {
                assertEquals(1, repo.adoptions)
                assertTrue(repo.reconnecting)
                assertSame(repo.savedPrevious, repo.previous)
                assertEquals(CanonicalViewerPhase.Following, viewer.state.value.phase)
            } else {
                assertEquals(0, repo.adoptions)
                assertEquals(CanonicalViewerPhase.Held, viewer.state.value.phase)
                assertEquals(Words.ManagementReviewChanged, viewer.state.value.error)
            }
        }
    }

    @Test fun normalOpeningResumesOnlyThePersistedAppliedCursor()=runTest {exercise {
        repo.savedPrevious=CanonicalReplayCheckpoint(f.owner,f.cursor);opened()
        assertEquals(1,repo.cursorReads);assertSame(repo.savedPrevious,repo.previous)
        assertFalse(repo.reconnecting)
        assertEquals(CanonicalReplayCheckpoint(f.owner,f.cursor),repo.saves.single())
    }}
    @Test fun desktopLeaseRefusalRequiresManualReopeningWithoutASecondAdoption() = runTest { exercise {
        val reason = "runtime_coordination_required"
        repo.adoptError = checkNotNull(CanonicalOpenInUse.parse("session.resume", buildJsonObject {
            put("code", 4001); put("message", reason); putJsonObject("data") { put("reason", reason) }
        }))
        opened(true)
        assertEquals(ChatInUse, viewer.state.value.error)
        assertEquals(CanonicalViewerPhase.Held, viewer.state.value.phase)
        assertEquals(1, repo.adoptions)
        assertNull(viewer.state.value.review)
    } }
    @Test fun explicitlyFreshOpeningDoesNotReadOrReuseAnOlderCursor()=runTest {exercise {
        repo.savedPrevious=CanonicalReplayCheckpoint(f.owner,f.cursor);opened(true)
        assertEquals(0,repo.cursorReads);assertNull(repo.previous);assertEquals(CanonicalViewerPhase.Following,viewer.state.value.phase)
    }}
    @Test fun closedInventoryReadCannotPublishALateResult()=runTest {exercise {
        val gate=CompletableDeferred<Unit>();repo.prepareGate=gate;viewer.load(CanonicalSessionScope.Live);runCurrent()
        assertEquals(CanonicalViewerPhase.Loading,viewer.state.value.phase);viewer.close();gate.complete(Unit);runCurrent()
        assertEquals(CanonicalViewerPhase.Closed,viewer.state.value.phase);assertNull(viewer.state.value.inventory);assertEquals(0,repo.adoptions)
    }}
    @Test fun lateAcknowledgedLinkIsClosedAfterCancellationWithoutPublishingOrReopening()=runTest {exercise {
        loaded();repo.adoptGate=CompletableDeferred();viewer.review("history")
        viewer.approve(checkNotNull(viewer.state.value.review),false);runCurrent()
        assertEquals(CanonicalViewerPhase.Opening,viewer.state.value.phase);viewer.close();repo.adoptGate!!.complete(Unit);runCurrent()
        assertEquals(1,repo.adoptions);assertEquals(1,repo.link.closes);assertTrue(repo.saves.isEmpty());assertEquals(CanonicalViewerPhase.Closed,viewer.state.value.phase)
    }}
    @Test fun changedContextClosesBeforeTheNextHeartbeatOrAnotherRequest()=runTest {exercise {
        opened();access=CanonicalViewerAccess(f.target,f.home,2,checkNotNull(access).api,f.tokens)
        advanceTimeBy(100);runCurrent()
        assertEquals(CanonicalViewerPhase.Closed,viewer.state.value.phase);assertEquals(Words.ManagementReviewChanged,viewer.state.value.error)
        assertEquals(1,repo.link.beats);assertEquals(1,repo.link.closes);assertEquals(1,repo.adoptions)
    }}
    @Test fun messengerTerminalReceiptQueuesAFreshReadWithoutResendingOrChangingOwner() = runTest { exercise {
        val gate = CompletableDeferred<Unit>().also { gates.add(it) }
        val selection = CanonicalViewerSelection(f.target, f.home, 1, "history")
        val admission = SharedAdmissionReference("terminal", 7)
        // This positive case needs an exact attachment. The default fixture resolves to another session.
        val owner = f.owner.copy(sessionId = selection.sessionId)
        val snapshot = CanonicalSessionSnapshot(owner, "history", "reported-history", "subscription",
            f.cursor, 2, 3, false, 2, true)
        repo.link.attachment = CanonicalGatewayChannel.Attachment(snapshot, f.delivery())
        repo.link.sharedChatAvailable = true
        repo.link.submit = {
            SharedPromptReceipt(admission.id, admission.sequence, SharedPromptStatus.Terminal, "completed", "Answer")
        }
        repo.transcriptReader = { cursor ->
            val text = when {
                cursor != null -> "Earlier"
                repo.transcriptCursors.size == 1 -> { gate.await(); "Before" }
                else -> "Answer"
            }
            CanonicalTranscriptPage(listOf(CanonicalTranscriptMessage(TranscriptRole.Assistant, text, false)),
                if (cursor == null) "older" else null, false)
        }
        viewer.loadSelection(selection, continueChat = true)
        runCurrent()
        viewer.approve(checkNotNull(viewer.state.value.review), false)
        runCurrent()
        assertTrue(viewer.state.value.transcript.reading)
        viewer.sharedChat.edit("Question")
        viewer.sharedChat.send()
        runCurrent()
        assertEquals(admission, viewer.sharedChat.state.value.terminalAdmission)
        repeat(2) { viewer.refreshMessengerReceipt(selection, admission) }
        assertEquals(1, repo.transcriptCursors.size)
        gate.complete(Unit)
        runCurrent()
        assertEquals(2, repo.transcriptCursors.size)
        assertEquals("Answer", viewer.state.value.transcript.page?.messages?.single()?.text)
        viewer.refreshMessengerReceipt(selection.copy(sessionId = "different"), admission)
        viewer.refreshMessengerReceipt(selection.copy(contextGeneration = 2), admission)
        viewer.refreshMessengerReceipt(selection, admission.copy(id = "different"))
        runCurrent()
        assertEquals(2, repo.transcriptCursors.size)
        viewer.readTranscript(older = true)
        runCurrent()
        viewer.refreshMessengerReceipt(selection, admission)
        runCurrent()
        assertEquals(listOf(null, null, "older"), repo.transcriptCursors)
        assertEquals("Earlier", viewer.state.value.transcript.page?.messages?.single()?.text)
        assertEquals(1, repo.link.submissions)
    } }

    @Test fun liveReplyRefreshesLatestSavedMessagesWhileEarlierPageKeepsItsPlace() = runTest { exercise {
        var reply = "Saved reply"
        repo.transcriptReader = { cursor ->
            val text = if (cursor == null) reply else "Earlier reply"
            CanonicalTranscriptPage(listOf(CanonicalTranscriptMessage(TranscriptRole.Assistant, text, false)),
                if (cursor == null) "older" else null, false)
        }
        viewer.loadSelection(CanonicalViewerSelection(f.target, f.home, 1, "history"), continueChat = true)
        runCurrent()
        assertTrue(repo.transcriptCursors.isEmpty())
        viewer.approve(checkNotNull(viewer.state.value.review), false)
        runCurrent()
        assertEquals("Saved reply", viewer.state.value.transcript.page?.messages?.single()?.text)
        assertNull(viewer.state.value.scheduledInbox)
        assertTrue(repo.scheduledInboxOwners.isEmpty())

        reply = "Desktop reply persisted"
        repo.link.events.send(f.delivery(5, listOf(f.event(5, "message.complete"))))
        runCurrent()
        assertEquals("Desktop reply persisted", viewer.state.value.transcript.page?.messages?.single()?.text)
        viewer.readTranscript(older = true)
        runCurrent()
        assertTrue(viewer.state.value.transcript.older)
        assertEquals("Earlier reply", viewer.state.value.transcript.page?.messages?.single()?.text)

        reply = "Another desktop reply"
        repo.link.events.send(f.delivery(6, listOf(f.event(6, "message.complete"))))
        runCurrent()
        assertEquals(listOf(null, null, "older"), repo.transcriptCursors)
        assertEquals("Earlier reply", viewer.state.value.transcript.page?.messages?.single()?.text)
        viewer.readTranscript()
        runCurrent()
        assertEquals("Another desktop reply", viewer.state.value.transcript.page?.messages?.single()?.text)
        assertEquals(1, repo.adoptions)
    } }

    private fun Harness.openRetainedMediaFixture(olderCursor: String? = null): CanonicalCompletionPlaybackRequest {
        val owner = repo.link.attachment.snapshot.owner
        val delivery = "a".repeat(64)
        val row = Json.parseToJsonElement(
            """{"row_kind":"message","role":"user","display_kind":"internal_notification","row_id":1,"delivery":{"kind":"scheduled","id":"$delivery"},"playable_media":[{"kind":"audio","id":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","mime_type":"audio/wav","size_bytes":44,"sha256":"cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"}]}"""
        ).jsonObject
        val offer = CanonicalCompletionMedia.offersForRow(owner, row, delivery).single()
        repo.transcriptReader = { cursor -> CanonicalTranscriptPage(listOf(CanonicalTranscriptMessage(
            TranscriptRole.Activity, "Scheduled audio fixture", false, delivery, completionMedia = listOf(offer)
        )), if (cursor == null) olderCursor else null, false) }
        viewer.loadSelection(CanonicalViewerSelection(f.target, f.home, 1, "history"), continueChat = true)
        tests.runCurrent()
        viewer.approve(checkNotNull(viewer.state.value.review), false)
        tests.runCurrent()
        assertEquals(CanonicalViewerPhase.Following, viewer.state.value.phase)
        if (olderCursor != null) {
            viewer.readTranscript(older = true)
            tests.runCurrent()
            assertTrue(viewer.state.value.transcript.older)
        }
        return checkNotNull(viewer.reviewCompletionPlayback(offer))
    }

    @Test fun retainedScheduledMediaRechecksTheExactOlderPageAndRefusesCursorReset() = runTest { exercise {
        val olderCursor = "older-review-page"
        val request = openRetainedMediaFixture(olderCursor)
        val oldPage = checkNotNull(viewer.state.value.transcript.page)
        assertEquals(olderCursor, request.transcriptCursor)
        repo.completionOffersReader = { oldPage }
        viewer.verifyRetainedCompletion(request)
        assertEquals(listOf(olderCursor), repo.completionOfferCursors)
        assertSame(oldPage, viewer.state.value.transcript.page)

        repo.completionOffersReader = { CanonicalTranscriptPage(oldPage.messages, null, true) }
        assertTrue(runCatching { viewer.verifyRetainedCompletion(request) }.exceptionOrNull() is CanonicalReviewChanged)

        repo.completionOffersReader = { CanonicalTranscriptPage(emptyList(), null, false) }
        assertTrue(runCatching { viewer.verifyRetainedCompletion(request) }.exceptionOrNull() is CanonicalReviewChanged)
        assertEquals(listOf(olderCursor, olderCursor, olderCursor), repo.completionOfferCursors)
        assertSame(oldPage, viewer.state.value.transcript.page)
    } }

    @Test fun retainedMediaStorageLosesTheClosedViewerBeforeDisposalOrGrantChange() = runTest { exercise {
        val request = openRetainedMediaFixture()
        assertTrue(viewer.completionStorageCurrent(request))
        var deniedDuringClose: Boolean? = null
        repo.link.onClose = {
            assertEquals(CanonicalViewerPhase.Following, viewer.state.value.phase)
            assertTrue(viewer.completionGrantRevisionCurrent(request.access.generation))
            deniedDuringClose = !viewer.completionStorageCurrent(request)
        }
        viewer.close()
        assertEquals(true, deniedDuringClose)
        assertFalse(viewer.completionStorageCurrent(request))
    } }

    @Test fun retainedMediaStorageLosesADisconnectedLinkBeforeSocketCleanupReturns() = runTest { exercise {
        val request = openRetainedMediaFixture()
        assertTrue(viewer.completionStorageCurrent(request))
        var deniedDuringClose: Boolean? = null
        repo.link.onClose = {
            assertEquals(CanonicalViewerPhase.Following, viewer.state.value.phase)
            assertTrue(viewer.completionGrantRevisionCurrent(request.access.generation))
            deniedDuringClose = !viewer.completionStorageCurrent(request)
        }
        repo.link.events.close()
        runCurrent()
        assertEquals(true, deniedDuringClose)
        assertFalse(viewer.completionStorageCurrent(request))
    } }

    @Test fun backgroundInboxProgressSurvivesAnOlderSyncResultAndClearsOnScopeChange() = runTest { exercise {
        fun snapshot(revision: Long, unread: Int, caughtUp: Boolean, alerts: Boolean) = CanonicalInboxSyncStatus(
            unread, caughtUp, ScheduledInboxConsent(
                CanonicalInboxCheckpoint("profile", "session", "runtime", 3, "cursor-$revision", revision, caughtUp),
                CanonicalInboxSubscription("profile", "session", "history", if (alerts) 1 else 2, alerts)
            )
        )
        val initial = snapshot(1, 3, caughtUp = true, alerts = true)
        val statuses = MutableStateFlow<CanonicalInboxSyncStatus?>(initial)
        repo.inboxStatuses = statuses
        repo.inboxReader = { initial }
        repo.link.scheduledInboxAvailable = true
        val selection = CanonicalViewerSelection(f.target, f.home, 1, f.inventory().rows.single().sessionId)
        viewer.loadSelection(selection, continueChat = true)
        runCurrent()
        assertTrue(repo.observedInboxOwners.isEmpty())
        viewer.approve(checkNotNull(viewer.state.value.review), false)
        runCurrent()
        assertEquals(listOf(repo.link.attachment.snapshot.owner), repo.observedInboxOwners)
        assertEquals(3, viewer.state.value.scheduledInbox?.unreadCount)
        assertTrue(checkNotNull(viewer.state.value.scheduledInbox?.status).caughtUp)

        val refresh = CompletableDeferred<Unit>().also(gates::add)
        repo.inboxReader = {
            refresh.await()
            initial
        }
        viewer.refreshScheduledInbox()
        runCurrent()
        statuses.value = snapshot(2, 5, caughtUp = false, alerts = false)
        runCurrent()
        assertTrue(checkNotNull(viewer.state.value.scheduledInbox).busy)
        assertEquals(5, viewer.state.value.scheduledInbox?.unreadCount)
        assertFalse(checkNotNull(viewer.state.value.scheduledInbox?.status).caughtUp)
        refresh.complete(Unit)
        runCurrent()
        val inbox = checkNotNull(viewer.state.value.scheduledInbox)
        assertFalse(inbox.busy)
        assertEquals(5, inbox.unreadCount)
        val latestConsent = checkNotNull(inbox.status?.consent)
        assertEquals(2L, latestConsent.checkpoint.revision)
        assertFalse(latestConsent.checkpoint.caughtUp)
        assertFalse(latestConsent.enabled)

        statuses.value = snapshot(3, 5, caughtUp = true, alerts = false)
        runCurrent()
        assertTrue(checkNotNull(viewer.state.value.scheduledInbox?.status).caughtUp)
        assertTrue(repo.markedDeliveries.isEmpty())
        assertEquals(2, repo.scheduledInboxOwners.size)

        access = CanonicalViewerAccess(f.target, f.home, 2, ManagementClient(f.target.url, false), f.tokens)
        statuses.value = snapshot(4, 6, caughtUp = false, alerts = false)
        runCurrent()
        assertNull(viewer.state.value.scheduledInbox)
        assertEquals(0, statuses.subscriptionCount.value)
    } }

    @Test fun scheduledInboxResumesBoundedChecksAndMarksOnlyTheCurrentlyDisplayedMessage() = runTest { exercise {
        val latest = CanonicalTranscriptMessage(TranscriptRole.Activity, "Newest scheduled result", false, "a".repeat(64))
        val earlier = CanonicalTranscriptMessage(TranscriptRole.Activity, "Earlier scheduled result", false, "b".repeat(64))
        repo.link.scheduledInboxAvailable = true
        repo.transcriptReader = { cursor -> CanonicalTranscriptPage(
            listOf(if (cursor == null) latest else earlier), if (cursor == null) "older" else null, false
        ) }
        repo.inboxReader = { CanonicalInboxSyncStatus(3, caughtUp = false) }

        viewer.loadSelection(CanonicalViewerSelection(f.target, f.home, 1, "history"), continueChat = true)
        runCurrent()
        assertTrue(repo.scheduledInboxOwners.isEmpty())
        viewer.approve(checkNotNull(viewer.state.value.review), false)
        runCurrent()
        val owner = repo.link.attachment.snapshot.owner
        assertEquals(listOf(owner), repo.scheduledInboxOwners)
        assertEquals(CanonicalInboxSyncStatus(3, false), viewer.state.value.scheduledInbox?.status)
        viewer.markScheduledMessageRead(latest)
        assertTrue(repo.markedDeliveries.isEmpty())

        repo.inboxReader = { CanonicalInboxSyncStatus(3, caughtUp = true) }
        viewer.refreshScheduledInbox()
        viewer.refreshScheduledInbox()
        runCurrent()
        assertEquals(listOf(owner, owner), repo.scheduledInboxOwners)
        assertEquals(CanonicalInboxSyncStatus(3, true), viewer.state.value.scheduledInbox?.status)
        viewer.readTranscript(older = true)
        runCurrent()
        assertTrue(viewer.state.value.transcript.older)
        viewer.markScheduledMessageRead(latest)
        val lookalike = CanonicalTranscriptMessage(earlier.role, earlier.text, earlier.truncated, earlier.deliveryId)
        viewer.markScheduledMessageRead(lookalike)
        assertTrue(repo.markedDeliveries.isEmpty())

        repo.inboxMarkUnread = 2
        viewer.markScheduledMessageRead(earlier)
        viewer.markScheduledMessageRead(earlier)
        runCurrent()
        assertEquals(listOf(owner to earlier.deliveryId), repo.markedDeliveries)
        assertEquals(CanonicalInboxSyncStatus(2, true), viewer.state.value.scheduledInbox?.status)
        assertEquals(setOf(earlier.deliveryId), viewer.state.value.scheduledInbox?.markedRead)
        viewer.markScheduledMessageRead(earlier)
        assertEquals(1, repo.markedDeliveries.size)

        repo.inboxReader = { throw IOException("fixture unavailable") }
        viewer.refreshScheduledInbox()
        runCurrent()
        assertEquals(ScheduledInboxWords.RefreshFailed, viewer.state.value.scheduledInbox?.problem)
        assertEquals(CanonicalInboxSyncStatus(2, true), viewer.state.value.scheduledInbox?.status)

        val gate = CompletableDeferred<Unit>().also { gates += it }
        repo.inboxReader = {
            withContext(NonCancellable) { gate.await() }
            CanonicalInboxSyncStatus(99, caughtUp = true)
        }
        viewer.refreshScheduledInbox()
        runCurrent()
        assertTrue(checkNotNull(viewer.state.value.scheduledInbox).busy)
        access = CanonicalViewerAccess(f.target, f.home, 2, checkNotNull(access).api, f.tokens)
        gate.complete(Unit)
        runCurrent()
        assertEquals(CanonicalViewerPhase.Closed, viewer.state.value.phase)
        assertNull(viewer.state.value.scheduledInbox)
        assertEquals(List(4) { owner }, repo.scheduledInboxOwners)
        assertEquals(1, repo.markedDeliveries.size)
    } }

    @Test fun aTranscriptReplyFromThePreviousProfileIsDiscarded() = runTest { exercise {
        val gate = CompletableDeferred<Unit>().also { gates += it }
        repo.transcriptReader = {
            withContext(NonCancellable) { gate.await() }
            CanonicalTranscriptPage(listOf(CanonicalTranscriptMessage(TranscriptRole.Assistant, "Previous profile", false)),
                null, false)
        }
        viewer.loadSelection(CanonicalViewerSelection(f.target, f.home, 1, "history"), continueChat = true)
        runCurrent()
        viewer.approve(checkNotNull(viewer.state.value.review), false)
        runCurrent()
        assertTrue(viewer.state.value.transcript.reading)

        access = CanonicalViewerAccess(f.target, f.home, 2, checkNotNull(access).api, f.tokens)
        gate.complete(Unit)
        runCurrent()
        assertEquals(CanonicalViewerPhase.Closed, viewer.state.value.phase)
        assertNull(viewer.state.value.transcript.page)
    } }

    @Test fun lastSyncAdvancesAfterSavedReplayAndReconnectUsesTheSameConversationCursor() = runTest { exercise {
        val selection = CanonicalViewerSelection(f.target, f.home, 1, "history")
        viewer.loadSelection(selection, continueChat = true)
        runCurrent()
        assertNull(viewer.state.value.lastSyncedAt)
        viewer.approve(checkNotNull(viewer.state.value.review), false)
        runCurrent()
        val firstSync = checkNotNull(viewer.state.value.lastSyncedAt)

        advanceTimeBy(105)
        runCurrent()
        assertTrue(checkNotNull(viewer.state.value.heartbeatAt) > firstSync)
        assertEquals(firstSync, viewer.state.value.lastSyncedAt)

        repo.link.events.send(f.delivery(5, listOf(event(5, "message.complete", mapOf("text" to "Reply from desktop")))))
        runCurrent()
        val latestSync = checkNotNull(viewer.state.value.lastSyncedAt)
        assertTrue(latestSync > firstSync)
        val lastApplied = repo.saves.last()
        assertEquals(5L, lastApplied.cursor.sequence)
        assertEquals("Reply from desktop", viewer.state.value.activities.single().text)

        repo.link.events.close()
        runCurrent()
        assertEquals(CanonicalViewerPhase.Held, viewer.state.value.phase)
        assertEquals(latestSync, viewer.state.value.lastSyncedAt)
        assertEquals(1, repo.adoptions)

        advanceTimeBy(25)
        repo.savedPrevious = lastApplied
        repo.link = Link().apply {
            attachment = CanonicalGatewayChannel.Attachment(attachment.snapshot, f.delivery(6,
                listOf(event(6, "message.complete", mapOf("text" to "Reply while disconnected")))))
        }
        viewer.loadSelection(selection, continueChat = true)
        runCurrent()
        assertEquals(1, repo.adoptions)
        viewer.approve(checkNotNull(viewer.state.value.review), false)
        runCurrent()
        assertEquals(2, repo.adoptions)
        assertEquals(lastApplied, repo.previous)
        assertEquals(lastApplied.owner.sessionId, viewer.state.value.sessionId)
        assertEquals(selection.sessionId, repo.link.attachment.snapshot.requestedSessionId)
        assertEquals("Reply while disconnected", viewer.state.value.activities.single().text)
        assertEquals(6L, repo.saves.last().cursor.sequence)
        assertEquals(currentTime, viewer.state.value.lastSyncedAt)
    } }

    @Test fun heartbeatTimeoutHoldsAndClosesWithoutAnAutomaticReopen()=runTest {exercise {
        opened();repo.link.beat={awaitCancellation()};advanceTimeBy(301);runCurrent()
        assertEquals(CanonicalViewerPhase.Held,viewer.state.value.phase);assertEquals(Words.ViewerHeld,viewer.state.value.error)
        assertEquals(1,repo.link.closes);assertTrue(guards.isEmpty());advanceTimeBy(1000);runCurrent();assertEquals(1,repo.adoptions)
    }}
    @Test fun replayDiscontinuityCannotAdvanceThePersistedCursorOrClaimCompletion()=runTest {exercise {
        opened();repo.link.events.send(f.delivery(5,phase=CanonicalFeedPhase.SnapshotRequired));runCurrent()
        assertEquals(CanonicalViewerPhase.Held,viewer.state.value.phase);assertEquals(4L,repo.saves.single().cursor.sequence)
        assertEquals(4L,viewer.state.value.cursor!!.sequence);assertEquals(1,repo.link.closes)
    }}
    @Test fun activityProjectionKeepsFortyEntriesAndPersistsItsExactAppliedCursor()=runTest {exercise {
        opened();repo.link.events.send(f.delivery(50,(5L..50L).map {f.event(it)}));runCurrent()
        val state=viewer.state.value;assertEquals(46L,state.observed);assertEquals(40,state.activities.size)
        assertEquals((11L..50L).toList(),state.activities.map {it.sequence});assertEquals(50L,state.cursor!!.sequence)
        assertEquals(CanonicalReplayCheckpoint(f.owner,state.cursor),repo.saves.last());assertEquals(2,repo.saves.size)
        assertEquals(CanonicalViewerPhase.Following,state.phase);assertFalse(state.toString().contains("Private fixture reply"))
    }}
    @Test fun failedCheckpointWriteHoldsWithoutReplayingTheSessionOperation()=runTest {exercise {
        opened()
        val lastSync = checkNotNull(viewer.state.value.lastSyncedAt)
        advanceTimeBy(10)
        repo.save={throw IOException("fixture failure")};repo.link.events.send(f.delivery(5,listOf(f.event(5))));runCurrent()
        assertEquals(CanonicalViewerPhase.Held,viewer.state.value.phase);assertEquals(4L,repo.saves.single().cursor.sequence)
        assertEquals(lastSync, viewer.state.value.lastSyncedAt)
        assertEquals(1,repo.adoptions);assertEquals(1,repo.link.closes);assertTrue(guards.isEmpty())
    }}
    @Test fun previewTruncationNeverSplitsAUnicodeScalar()=runTest {exercise {
        opened();val emoji=String(Character.toChars(0x1F331));val text="a".repeat(511)+emoji+"tail"
        repo.link.events.send(f.delivery(5,listOf(f.event(5,text=text))));runCurrent()
        assertEquals("a".repeat(511)+emoji,viewer.state.value.activities.single().text)
        assertTrue(viewer.state.value.activities.single().truncated)
    }}
    @Test fun lateCheckpointCompletionCannotReplaceANewerInventory()=runTest {exercise {
        opened();val gate=CompletableDeferred<Unit>();gates+=gate;repo.save={gate.await()}
        repo.link.events.send(f.delivery(5,listOf(f.event(5))));runCurrent();viewer.close()
        repo.save={};viewer.load(CanonicalSessionScope.Stored);runCurrent();assertEquals(CanonicalViewerPhase.Inventory,viewer.state.value.phase)
        gate.complete(Unit);runCurrent()
        assertEquals(CanonicalViewerPhase.Inventory,viewer.state.value.phase);assertEquals(CanonicalSessionScope.Stored,viewer.state.value.scope)
        assertTrue(viewer.state.value.activities.isEmpty());assertEquals(5L,repo.saves.last().cursor.sequence)
    }}
    @Test fun unsupportedHeartbeatIsAnExplainedHoldWithoutCursorPersistence()=runTest {exercise {
        repo.adoptError=CanonicalNotSupported();opened()
        assertEquals(CanonicalViewerPhase.Held,viewer.state.value.phase);assertEquals(Words.ViewerUnsupported,viewer.state.value.error)
        assertTrue(repo.saves.isEmpty());assertTrue(guards.isEmpty())
    }}
    @Test fun cancelledOrPreviousGenerationReviewCannotAuthorizeANewOpening()=runTest {exercise {
        loaded();viewer.review("history");val old=checkNotNull(viewer.state.value.review)
        viewer.cancelReview();viewer.approve(old,false);assertEquals(0,repo.adoptions)
        viewer.review("history");val previous=checkNotNull(viewer.state.value.review);viewer.load(CanonicalSessionScope.Stored);runCurrent()
        viewer.approve(previous,false);runCurrent();assertEquals(0,repo.adoptions);assertEquals(CanonicalViewerPhase.Inventory,viewer.state.value.phase)
    }}
    @Test fun aRemovedRowTapCannotCrashTheUiOrCreateAnApproval()=runTest {exercise {
        loaded();viewer.review("removed-history")
        assertNull(viewer.state.value.review);assertEquals(Words.ManagementReviewChanged,viewer.state.value.error);assertEquals(0,repo.adoptions)
    }}
    @Test fun shortPreviewKeepsNewlinesAndTabsWhileRemovingOtherControls()=runTest {exercise {
        opened();repo.link.events.send(f.delivery(5,listOf(f.event(5,text="line\n\tvalue"+27.toChar()))));runCurrent()
        val preview=viewer.state.value.activities.single();assertEquals("line\n\tvalue",preview.text);assertFalse(preview.truncated)
    }}
    @Test fun exactPreviewLimitIsNotLabelledTruncatedAndLongerPreviewIs()=runTest {exercise {
        opened();repo.link.events.send(f.delivery(5,listOf(f.event(5,text="a".repeat(512)))));runCurrent()
        assertFalse(viewer.state.value.activities.single().truncated)
        repo.link.events.send(f.delivery(6,listOf(f.event(6,text="b".repeat(513)))));runCurrent()
        assertEquals("b".repeat(512),viewer.state.value.activities.last().text);assertTrue(viewer.state.value.activities.last().truncated)
    }}
    @Test fun unavailableProfileTransportHasSpecificAdviceWithoutAnAdoption()=runTest {exercise {
        repo.prepareError=CanonicalProfileTransportUnavailable();viewer.load(CanonicalSessionScope.Live);runCurrent()
        assertEquals(CanonicalViewerPhase.Held,viewer.state.value.phase);assertEquals(Words.ViewerProfileTransportUnavailable,viewer.state.value.error)
        assertNull(viewer.state.value.inventory);assertEquals(0,repo.adoptions);assertTrue(repo.saves.isEmpty());assertTrue(guards.isEmpty())
    }}
    @Test fun anExpiredIdentityReadCannotBeReportedAsAnExecutionOutcome()=runTest {exercise {
        repo.prepareError=HermesHttpException(401,"fixture");viewer.load(CanonicalSessionScope.Live);runCurrent()
        assertEquals(CanonicalViewerPhase.Held,viewer.state.value.phase);assertEquals(Words.ManagementExpired,viewer.state.value.error)
        assertNull(viewer.state.value.inventory);assertEquals(0,repo.adoptions);assertTrue(guards.isEmpty())
    }}    @Test fun confirmedWorkspaceChangeClosesTheStaleViewerAndDuplicateClicksSendOnce()=runTest {exercise {
        opened();val snapshot=checkNotNull(viewer.state.value.workspaceSnapshot)
        val review=CanonicalWorkspaceReview.create(snapshot,"/fixture/new")
        viewer.changeWorkspace(review);viewer.changeWorkspace(review);runCurrent()
        assertEquals(1,repo.workspaceCalls);assertEquals(CanonicalViewerPhase.Closed,viewer.state.value.phase)
        assertEquals(Words.WorkspaceAcknowledged,viewer.state.value.workspaceNotice);assertNull(viewer.state.value.workspaceSnapshot)
        assertEquals(1,repo.link.closes);assertTrue(guards.isEmpty())
    }}
    @Test fun changedAuthenticationBeforeWorkspaceConfirmationCannotSend()=runTest {exercise {
        opened();val review=CanonicalWorkspaceReview.create(checkNotNull(viewer.state.value.workspaceSnapshot),"/fixture/new")
        access=null;viewer.changeWorkspace(review);runCurrent();assertEquals(0,repo.workspaceCalls)
    }}
    @Test fun closingDuringWorkspaceMutationClearsPrivateContextAndLateAckCannotReopen()=runTest {exercise {
        opened();val gate=CompletableDeferred<Unit>();gates+=gate;repo.workspaceGate=gate
        viewer.changeWorkspace(CanonicalWorkspaceReview.create(checkNotNull(viewer.state.value.workspaceSnapshot),"/fixture/new"));runCurrent()
        assertTrue(viewer.state.value.workspaceChanging);viewer.close();gate.complete(Unit);runCurrent()
        assertEquals(1,repo.workspaceCalls);assertNull(viewer.state.value.workspaceSnapshot);assertNull(viewer.state.value.workspaceNotice)
        assertEquals(CanonicalViewerPhase.Closed,viewer.state.value.phase);assertTrue(guards.isEmpty())
    }}
    @Test fun uncertainWorkspaceWritePreservesTheViewerAndDoesNotAutomaticallyRepeat()=runTest {exercise {
        opened();repo.workspaceError=IOException("fixture")
        viewer.changeWorkspace(CanonicalWorkspaceReview.create(checkNotNull(viewer.state.value.workspaceSnapshot),"/fixture/new"));runCurrent()
        assertEquals(Words.WorkspaceUncertain,viewer.state.value.workspaceNotice);assertEquals(CanonicalViewerPhase.Following,viewer.state.value.phase)
        advanceTimeBy(400);runCurrent();assertEquals(1,repo.workspaceCalls);assertFalse(viewer.state.value.workspaceChanging)
    }}
    @Test fun acknowledgedWorkspaceWithFailedLaterVerificationCannotReuseTheOldSnapshot()=runTest {exercise {
        opened();repo.workspaceError=CanonicalWorkspaceAcknowledged(repo.link.receipt,IOException("fixture"))
        val snapshot=checkNotNull(viewer.state.value.workspaceSnapshot)
        viewer.changeWorkspace(CanonicalWorkspaceReview.create(snapshot,"/fixture/new"));runCurrent()
        assertEquals(Words.WorkspaceAcknowledged,viewer.state.value.workspaceNotice);assertNull(viewer.state.value.workspaceSnapshot)
        assertFalse(viewer.workspaceCurrent(snapshot));assertEquals(1,repo.workspaceCalls)
    }}

}
