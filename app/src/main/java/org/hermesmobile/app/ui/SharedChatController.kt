package org.hermesmobile.app.ui

import android.os.SystemClock
import java.net.SocketException
import java.net.SocketTimeoutException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.hermesmobile.app.background.ApprovalAlertKey
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*

internal data class SharedChatTiming(val startedAt: Long, val endedAt: Long? = null) {
    fun elapsedAt(now: Long): Long = ((endedAt ?: now) - startedAt).coerceAtLeast(0)

    fun finish(now: Long): SharedChatTiming = if (endedAt == null) copy(endedAt = now) else this
}

private const val MaxAutomaticTerminalActivityPages = 4
private const val MaxFinalObservedActivityReads = 2

private data class FinalObservedActivityReads(val admission: SharedAdmissionReference, val count: Int = 0)
private class RetainedChatActivity(val owner: CanonicalFeedOwner, val view: SharedChatActivityView)

internal data class SharedChatHealthView(
    val claim: SharedAdmissionExecution,
    val sample: SharedAdmissionHealth,
    val checkedAtElapsedMs: Long,
    val reported: Boolean = true
) {
    private fun ageAt(elapsedMs: Long): Long =
        sample.ageMs + (elapsedMs - checkedAtElapsedMs).coerceIn(0, SharedChatProtocol.MaxActivityHealthAgeMs)

    fun freshForMs(elapsedMs: Long): Long = (60_000L - ageAt(elapsedMs)).coerceAtLeast(0)

    fun updated(next: SharedAdmissionHealth, receiptElapsedMs: Long): SharedChatHealthView? {
        if (next.source != sample.source || next.device != sample.device ||
            next.observation < sample.observation) return null
        if (next.observation == sample.observation) {
            if (next.observedAtMs != sample.observedAtMs || next.recoveredAtMs != sample.recoveredAtMs) return null
            val age = maxOf(next.ageMs, ageAt(receiptElapsedMs)).coerceAtMost(SharedChatProtocol.MaxActivityHealthAgeMs)
            return copy(sample = next.copy(ageMs = age), checkedAtElapsedMs = receiptElapsedMs, reported = true)
        }
        return copy(sample = next, checkedAtElapsedMs = receiptElapsedMs, reported = true)
    }

    override fun toString() = "SharedChatHealthView(redacted)"
}

internal data class SharedChatActivityView(
    val admission: SharedAdmissionReference,
    val originatedHere: Boolean,
    val version: SharedAdmissionActivityVersion,
    val status: SharedPromptStatus? = null,
    val events: List<SharedAdmissionEvent> = emptyList(),
    val checkedAt: Long? = null,
    val reading: Boolean = false,
    val unavailable: Boolean = false,
    val terminalPagesRead: Int = 0,
    val needsTerminalDrain: Boolean = false,
    val healthEvidence: SharedChatHealthView? = null,
    val recordedTiming: SharedChatTiming? = null,
    val completedReply: Boolean = false,
    val confirmedApprovals: List<ConfirmedApproval> = emptyList(),
    val replyPhases: List<SharedReplyPhase> = emptyList(),
    val replyFacts: SharedReplyFacts? = null,
    val retryAfterHeartbeat: Boolean = false
) {
    val cursor get() = events.lastOrNull()?.sequence ?: 0L
    val health get() = healthEvidence?.takeIf { it.reported }

    fun timingAfter(page: SharedAdmissionActivity): SharedChatTiming? {
        val started = recordedTiming?.startedAt
            ?: page.events.firstOrNull { it.kind == SharedAdmissionEventKind.Admitted }?.recordedAtMs
            ?: return null
        val finished = recordedTiming?.endedAt
            ?: page.events.firstOrNull { it.kind == SharedAdmissionEventKind.Terminal }?.recordedAtMs
        return SharedChatTiming(started, finished)
    }

    override fun toString() = "SharedChatActivityView(redacted)"
}

internal data class SharedChatState(
    val available: Boolean = false,
    val draft: String = "",
    val pending: SharedChatPending? = null,
    val status: LocalizedText? = null,
    val reply: String = "",
    val replyTruncated: Boolean = false,
    val questions: List<ExactQuestion> = emptyList(),
    val questionReview: QuestionReview? = null,
    val questionStatus: QuestionWords? = null,
    val approvals: List<SharedApproval> = emptyList(),
    val busy: Boolean = false,
    val checking: Boolean = false,
    val timing: SharedChatTiming? = null,
    val activity: SharedChatActivityView? = null,
    val supportsFiles: Boolean = false,
    val uploadPercent: Int? = null,
    // A receipt identifies the operation. It does not identify a display row in the transcript.
    val terminalAdmission: SharedAdmissionReference? = null,
    val decision: SharedDecisionReceipt? = null,
    val queueHeld: Boolean = false,
    val activeProjectRun: SharedAdmissionReference? = null,
    val unsavedReply: UnsavedReply? = null
) {
    fun confirmationDelayed(now: Long): Boolean =
        status == SharedSendWords.AwaitingConfirmation && (timing?.elapsedAt(now) ?: 0) >= 10_000

    override fun toString() = "SharedChatState(redacted)"
}

private fun SharedPromptReceipt.terminalReference() =
    if (status == SharedPromptStatus.Terminal) SharedAdmissionReference(id, sequence) else null

internal class SharedChatController(
    private val scope: CoroutineScope,
    private val guard: (Any, Boolean) -> Unit,
    private val pollDelay: Long = 2_500,
    private val now: () -> Long = System::currentTimeMillis,
    private val elapsedNow: () -> Long = SystemClock::elapsedRealtime,
    private val decisions: SharedDecisionStore? = null,
    private val decisionFresh: () -> Boolean = { true },
    private val withdrawApproval: (CanonicalFeedOwner, ApprovalAlertKey) -> Unit = { _, _ -> }
) {
    val state = MutableStateFlow(SharedChatState())
    private var attached: CanonicalViewerLink? = null
    private var isCurrent: (() -> Boolean)? = null
    private var action: Job? = null
    private var poll: Job? = null
    private var activityRead: Job? = null
    private var retainedActivity: RetainedChatActivity? = null
    private val replyStorage = ReplyStorageWarnings()
    private var canDiscoverLatest = false
    private var canDiscoverWaiting = false
    private var waitingDiscoveryDue = false
    private var liveObservedAdmission: SharedAdmissionReference? = null
    private var finalObservedReads: FinalObservedActivityReads? = null
    val activityReadInFlight get() = activityRead?.isActive == true
    private var ready = false
    private var approvalOnly: SharedApproval? = null
    private var minimumApprovalGeneration = 0L
    private var retainedDecision: SharedDecisionReceipt? = null
    private val spent = linkedSetOf<Pair<String, Long>>()

    // A settlement carries only an ID and generation. Keep the digest after the controls
    // disappear. Two different descriptors for one slot make its settlement ambiguous.
    private val approvalAlerts = linkedMapOf<Pair<String, Long>, ApprovalAlertKey?>()
    private var approvalSequence = 0L

    private fun trackAlert(owner: CanonicalFeedOwner, request: SharedApproval) {
        val slot = request.id to request.generation
        val key = ApprovalAlertKey.from(owner, request)
        if (slot !in approvalAlerts) approvalAlerts[slot] = key
        else if (approvalAlerts[slot] != key) approvalAlerts[slot] = null
        if (approvalAlerts.size > 256) approvalAlerts.remove(approvalAlerts.keys.first())
    }

    private fun confirmedClosure(link: CanonicalViewerLink, id: String, generation: Long) {
        if (!current(link)) return
        val key = approvalAlerts.remove(id to generation) ?: return
        try {
            withdrawApproval(link.attachment.snapshot.owner, key)
        } catch (_: Exception) {
            // Failure to dismiss a local notice cannot invalidate a gateway acknowledgement.
        }
    }

    private fun rememberSpent(id: String, generation: Long) {
        spent.add(id to generation)
        if (spent.size > 256) spent.remove(spent.first())
    }

    suspend fun attach(link: CanonicalViewerLink, notice: CanonicalApprovalNotice? = null, current: () -> Boolean) {
        if (attached != null) close()
        val snapshot = link.attachment.snapshot
        val activityVersion = link.admissionActivityVersion
        retainedActivity = retainedActivity?.takeIf {
            notice == null && link.sharedChatAvailable && activityVersion == it.view.version &&
                snapshot.owner == it.owner && snapshot.requestedSessionId == snapshot.owner.sessionId
        }
        if (notice != null || !link.sharedChatAvailable || snapshot.owner.sessionId != snapshot.requestedSessionId) {
            replyStorage.hold(null)
        }
        if (!link.sharedChatAvailable) {
            if (notice != null) throw CanonicalNotSupported()
            return
        }
        val questions = if (notice == null && link.exactQuestionAvailable && decisions != null &&
            snapshot.owner.sessionId == snapshot.requestedSessionId && snapshot.reportedRunning) {
            snapshot.approvalRows.mapNotNull { row -> (row as? JsonObject)?.let(ExactQuestionProtocol::parse) }
                .filter { it.generation == snapshot.executionGeneration }.groupBy { it.id }
                .values.mapNotNull { it.singleOrNull() }.take(8)
        } else emptyList()
        val pending = if (notice == null) link.pendingPrompt() else null
        if (!current()) return
        val approvals = snapshot.approvalRows.mapNotNull {
            SharedChatProtocol.approval(it as? JsonObject ?: throw GatewayProtocolException())
        }
        require(approvals.map { it.id }.distinct().size == approvals.size)
        val exact = notice?.let { selected ->
            approvals.singleOrNull { selected.matches(snapshot, it) } ?: throw CanonicalReviewChanged()
        }
        val candidates = exact?.let(::listOf) ?: approvals.filter { it.generation == snapshot.executionGeneration }
        val replayed = link.attachment.initial.events.mapNotNull {
            if (it.sequence > snapshot.cursor.sequence && it.type == "approval.request")
                SharedChatProtocol.approval(it.payload) else null
        }.filter { exact == null || it.id == exact.id && it.generation == exact.generation }
        val blocked = decisions?.blocked(snapshot.owner, (candidates + replayed).distinctBy { it.id to it.generation }).orEmpty()
        if (!current()) return
        val previous = retainedDecision?.takeIf {
            notice == null && snapshot.owner == it.owner && snapshot.requestedSessionId == it.owner.sessionId
        }
        approvalSequence = snapshot.cursor.sequence
        if (previous == null) approvalAlerts.clear()
        candidates.forEach { trackAlert(snapshot.owner, it) }
        retainedDecision = null
        previous?.let { rememberSpent(it.requestId, it.generation) }
        blocked.forEach { rememberSpent(it.id, it.generation) }
        val receipt = previous ?: blocked.firstOrNull()?.let {
            SharedDecisionReceipt(snapshot.owner, it.id, it.generation, Words.SharedApprovalUnknown)
        }
        attached = link
        isCurrent = current
        approvalOnly = exact
        minimumApprovalGeneration = snapshot.executionGeneration
        ready = false
        canDiscoverLatest = notice == null && pending == null && link.latestAdmissionActivityAvailable &&
            !snapshot.reportedRunning && snapshot.pendingPromptRows.isEmpty()
        canDiscoverWaiting = notice == null && pending == null && link.latestWaitingActivityAvailable &&
            !snapshot.reportedRunning && snapshot.pendingPromptRows.isNotEmpty()
        waitingDiscoveryDue = canDiscoverWaiting
        state.value = SharedChatState(
            activeProjectRun = if (notice == null && link.projectActionsAvailable && snapshot.reportedRunning)
                SharedChatProtocol.activeAdmission(snapshot.owner, snapshot.pendingPromptRows, snapshot.executionGeneration)
            else null,
            available = true, supportsFiles = notice == null && link.privateFilesAvailable, queueHeld = snapshot.queueHeld,
            unsavedReply = replyStorage.attach(snapshot.owner, pending),
            questions = questions,
            approvals = candidates.filterNot { (it.id to it.generation) in spent }, pending = pending, decision = receipt,
            status = pending?.let {
                if (it.admissionId == null) Words.SharedPromptUnknown else SharedSendWords.AcceptedEarlier
            },
            timing = pending?.createdAt?.let { SharedChatTiming(it) }
        )
        if (notice == null && activityVersion != null) {
            val admission = if (pending != null) pending.activityReference()
            else if (snapshot.reportedRunning) SharedChatProtocol.activeAdmission(
                snapshot.owner, snapshot.pendingPromptRows, snapshot.executionGeneration
            ) else null
            if (pending == null) liveObservedAdmission = admission
            showActivity(link, admission, originatedHere = pending != null)
        }
        if (!canDiscoverLatest && !canDiscoverWaiting) retainedActivity = null
    }

    fun start() {
        if (ready) return
        ready = true
        val before = state.value
        when {
            before.pending != null -> checkPending(before.pending)
            before.activity != null -> checkActivity(before.activity)
            canDiscoverWaiting -> discoverActivity(SharedPromptStatus.Queued)
            canDiscoverLatest -> discoverActivity(SharedPromptStatus.Terminal)
        }
    }

    private fun discoverActivity(status: SharedPromptStatus) {
        val link = attached ?: return
        val attachment = isCurrent ?: return
        val waiting = status == SharedPromptStatus.Queued
        fun eligible(): Boolean {
            val current = state.value
            if (current.pending != null || current.busy || current.checking) return false
            return if (waiting) canDiscoverWaiting &&
                (current.activity == null ||
                    (current.activity.status == SharedPromptStatus.Terminal && !current.activity.needsTerminalDrain))
            else canDiscoverLatest && current.activity == null
        }
        if (!ready || !current(link) || activityReadInFlight || !eligible() || (waiting && !waitingDiscoveryDue)) return
        if (waiting) waitingDiscoveryDue = false
        val read = scope.launch(start = CoroutineStart.LAZY) {
            fun stillAttached() = isCurrent === attachment && current(link)
            try {
                val admission = if (waiting) link.readLatestWaitingActivity() else link.readLatestAdmissionActivity()
                ensureActive()
                if (admission != null && stillAttached() && eligible()) {
                    if (waiting) {
                        liveObservedAdmission = admission
                        finalObservedReads = null
                    }
                    showActivity(link, admission, originatedHere = false, status = status)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // This optional read leaves the ordinary conversation and active receipt flow available.
            } finally {
                if (stillAttached()) {
                    retainedActivity = null
                    activityRead = null
                    val latest = state.value
                    if (isActive && latest.pending == null) {
                        latest.activity?.takeIf { it.checkedAt == null }?.let(::checkActivity)
                        if (!waiting) discoverActivity(SharedPromptStatus.Queued)
                    }
                }
            }
        }
        activityRead = read
        read.start()
    }

    fun apply(events: List<CanonicalFeedEvent>) {
        val link = attached ?: return
        if (!current(link)) return
        val snapshotSequence = link.attachment.snapshot.cursor.sequence
        val before = state.value.approvals
        var questions = state.value.questions
        var approvals = before
        var decision = state.value.decision
        val exact = approvalOnly
        val owner = link.attachment.snapshot.owner
        var discovered = liveObservedAdmission
        var confirmedPendingRows = false
        for (event in events) {
            // The snapshot does not include an earlier storage failure. Bind replay to the
            // original tracked admission even when the event predates the new snapshot.
            if (exact == null) replyStorage.remember(owner, event, state.value)
            if (event.sequence <= snapshotSequence) continue
            if (event.type == "approval.request" || event.type == "approval.settled") {
                if (event.sequence <= approvalSequence) continue
                approvalSequence = event.sequence
            }
            // Prompt submission can restart paused work. Hold until a fresh attachment,
            // even on gateways without the optional activity journal.
            if (event.type == "session.info" && CanonicalSessionProtocol.holdsQueue(event.payload)) {
                state.value = state.value.copy(queueHeld = true)
            }
            if (event.type == "session.info" && event.payload["stored_session_id"] == JsonPrimitive(owner.sessionId) &&
                event.payload["authority_epoch"] == JsonPrimitive(owner.authorityEpoch)) {
                val generation = event.payload["execution_generation"]
                val next = (generation as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
                if (link.projectActionsAvailable && exact == null) {
                    // A mere activity event, a command or the latest workspace never authorizes a write.
                    val pending = event.payload["pending"] as? JsonArray
                    val run = if (event.payload["desktop_protocol"] == JsonPrimitive("hermes-gateway-v1") &&
                        event.payload["running"] == JsonPrimitive(true) && pending != null &&
                        next != null && next >= minimumApprovalGeneration)
                        SharedChatProtocol.activeAdmission(owner, pending, next) else null
                    state.value = state.value.copy(activeProjectRun = run)
                }
                // A new execution can overtake the previous approval's settlement. Retire its
                // controls without inferring an answer, even if the old request is replayed.
                if (event.payload["desktop_protocol"] == JsonPrimitive("hermes-gateway-v1") &&
                    next != null && next > minimumApprovalGeneration) {
                    minimumApprovalGeneration = next
                    approvals = approvals.filter { it.generation >= next }
                }
                questions = questions.filter { event.payload["running"] != JsonPrimitive(false) &&
                    (generation == null || generation == JsonPrimitive(it.generation)) }
            }
            when (event.type) {
                "clarify.request", "clarify.settled" -> if (exact == null && link.exactQuestionAvailable && decisions != null &&
                    owner.sessionId == link.attachment.snapshot.requestedSessionId) {
                    val id = event.payload["prompt_id"]
                    val generation = event.payload["execution_generation"]
                    questions = questions.filterNot {
                        id == JsonPrimitive(it.id) && (event.type == "clarify.request" || generation == JsonPrimitive(it.generation))
                    }
                    if (event.type == "clarify.request") {
                        ExactQuestionProtocol.parse(event.payload)?.takeIf { it.generation >= minimumApprovalGeneration }?.let { questions = (questions + it).takeLast(8) }
                    }
                }
                "approval.request" -> {
                    val approval = SharedChatProtocol.approval(event.payload)
                    if (approval != null && (exact == null || approval.id == exact.id && approval.generation == exact.generation) &&
                        approval.generation >= minimumApprovalGeneration &&
                        ((approval.id to approval.generation) !in spent ||
                            (approval.id to approval.generation) in approvalAlerts)) {
                        trackAlert(owner, approval)
                    }
                    if (approval == null) {
                        // An unsupported replacement cannot supply the original fingerprint.
                        for (slot in approvalAlerts.keys) {
                            if (event.payload["prompt_id"] == JsonPrimitive(slot.first)) approvalAlerts[slot] = null
                        }
                        // A replacement without a supported action must retire the old review.
                        approvals = approvals.filterNot { event.payload["prompt_id"] == JsonPrimitive(it.id) }
                    } else if (approval.generation >= minimumApprovalGeneration &&
                        (approval.id to approval.generation) !in spent) {
                        if (exact == null) {
                            approvals = (approvals.filterNot { it.id == approval.id } + approval).takeLast(64)
                        } else if (approval.id == exact.id && approval != exact) {
                            approvals = emptyList()
                        }
                    }
                }
                "approval.settled" -> {
                    approvals = approvals.filterNot {
                        SharedChatProtocol.settled(it, event.payload).also { closed -> if (closed) rememberSpent(it.id, it.generation) }
                    }
                    decision = decision?.settled(event.payload)
                    val id = (event.payload["prompt_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    val generation = (event.payload["execution_generation"] as? JsonPrimitive)
                        ?.takeUnless { it.isString }?.longOrNull
                    if (id != null && generation != null && event.payload["execution_generation"] == JsonPrimitive(generation)) {
                        confirmedClosure(link, id, generation)
                    }
                }
                "session.info" -> if (exact == null && link.admissionActivityVersion != null) {
                    val payload = event.payload
                    if (payload["stored_session_id"] == JsonPrimitive(owner.sessionId) &&
                        payload["authority_epoch"] == JsonPrimitive(owner.authorityEpoch) &&
                        payload["desktop_protocol"] == JsonPrimitive("hermes-gateway-v1")
                    ) {
                        val generation = (payload["execution_generation"] as? JsonPrimitive)
                            ?.takeUnless { it.isString }?.longOrNull
                        val pending = payload["pending"] as? JsonArray
                        val running = payload["running"]
                        if (generation != null && generation >= 0 && pending != null && pending.size <= 256 &&
                            (running == JsonPrimitive(true) || running == JsonPrimitive(false))
                        ) {
                            confirmedPendingRows = true
                            if (running == JsonPrimitive(true) || pending.isNotEmpty()) canDiscoverLatest = false
                            canDiscoverWaiting = running == JsonPrimitive(false) && pending.isNotEmpty() &&
                                link.latestWaitingActivityAvailable
                            waitingDiscoveryDue = canDiscoverWaiting
                            discovered = if (running == JsonPrimitive(true)) {
                                SharedChatProtocol.activeAdmission(owner, pending, generation)
                            } else if (canDiscoverWaiting) {
                                // The queue update is a hint, never the source of an observed receipt.
                                liveObservedAdmission?.takeIf { admission ->
                                    state.value.activity?.let {
                                        it.admission == admission && it.status == SharedPromptStatus.Queued
                                    } == true
                                }
                            } else null
                        }
                    }
                }
            }
        }
        replyStorage.forAdmission(state.value.pending?.admissionId ?: state.value.terminalAdmission?.id)?.let {
            state.value = state.value.copy(unsavedReply = it)
        }
        val previous = state.value
        if (previous.questions != questions) {
            state.value = previous.copy(questions = questions,
                questionReview = previous.questionReview?.takeIf { it.question in questions })
        }
        if (approvals != before || decision !== previous.decision) {
            state.value = state.value.copy(approvals = approvals, decision = decision, status = when {
                decision !== previous.decision && previous.status == previous.decision?.status -> decision?.status
                exact != null && before.isNotEmpty() && approvals.isEmpty() -> Words.ManagementReviewChanged
                else -> previous.status
            })
        }
        if (confirmedPendingRows) {
            if (discovered == null) {
                liveObservedAdmission?.let { finalObservedReads = FinalObservedActivityReads(it) }
            } else {
                finalObservedReads = null
            }
            liveObservedAdmission = discovered
            if (state.value.pending == null && !state.value.busy) {
                showActivity(link, discovered, originatedHere = false)?.let(::checkActivity)
                if (discovered == null) discoverActivity(SharedPromptStatus.Queued)
            }
        }
    }

    private fun SharedChatPending.activityReference(): SharedAdmissionReference? {
        val id = admissionId ?: return null
        val sequence = sequence ?: return null
        return SharedAdmissionReference(id, sequence)
    }

    private fun showActivity(
        link: CanonicalViewerLink, admission: SharedAdmissionReference?, originatedHere: Boolean,
        status: SharedPromptStatus? = null
    ): SharedChatActivityView? {
        val version = link.admissionActivityVersion ?: return null
        if (admission == null || state.value.activity?.let { it.admission == admission && it.version == version } == true) return null
        val retained = retainedActivity?.view
        retainedActivity = null
        val activity = if (retained != null && retained.admission == admission && retained.version == version) {
            retained.copy(
                originatedHere = originatedHere,
                status = status ?: retained.status,
                checkedAt = null,
                replyPhases = emptyList(),
                replyFacts = null,
                confirmedApprovals = emptyList(),
                completedReply = false,
                reading = false,
                unavailable = false,
                terminalPagesRead = 0,
                needsTerminalDrain = false
            )
        } else SharedChatActivityView(admission, originatedHere, version, status)
        state.value = state.value.copy(activity = activity)
        return activity
    }

    /** Called after the attached viewer's gateway heartbeat. This is a read cadence, not worker liveness. */
    fun refreshActivityAfterHeartbeat() {
        val activity = state.value.activity
        if (activity != null && activity.retryAfterHeartbeat) {
            checkActivity(activity)
            return
        }
        if (activity == null || (activity.status == SharedPromptStatus.Terminal && !activity.needsTerminalDrain)) {
            discoverActivity(SharedPromptStatus.Queued)
            return
        }
        if (activity.unavailable) return
        val backed = activity.originatedHere || activity.admission == liveObservedAdmission
        if (backed || activity.needsTerminalDrain || finalObservedReads?.admission == activity.admission) {
            checkActivity(activity)
        }
    }

    fun checkActivity(expected: SharedChatActivityView) {
        val link = attached ?: return
        val version = link.admissionActivityVersion ?: return
        val stateBefore = state.value
        if (!ready || !current(link) || approvalOnly != null ||
            stateBefore.busy || stateBefore.checking || stateBefore.activity !== expected || activityReadInFlight
        ) return
        val working = if (expected.version == version) {
            expected.copy(reading = true, unavailable = false, retryAfterHeartbeat = false)
        } else SharedChatActivityView(expected.admission, expected.originatedHere, version, reading = true)
        state.value = stateBefore.copy(activity = working)
        activityRead = scope.launch {
            fun publish(expected: SharedChatActivityView, activity: SharedChatActivityView): Boolean {
                if (!current(link) || state.value.activity !== expected) return false
                state.value = state.value.copy(activity = activity)
                return true
            }
            try {
                val page = link.readAdmissionActivity(working.admission, working.cursor)
                require(page.version == working.version && link.admissionActivityVersion == working.version)
                require(working.status != SharedPromptStatus.Terminal || page.status == SharedPromptStatus.Terminal)
                val events = working.events + page.events
                // Keep the full latest claim for validation even when its start and completion span pages.
                val limit = if (page.version == SharedAdmissionActivityVersion.V2) {
                    SharedChatProtocol.verifyToolActivity(events, events.firstOrNull()?.sequence?.minus(1) ?: 0L)
                    SharedChatProtocol.ActivityToolLimit + 2 // Claim, all tools and terminal.
                } else 40
                if (current(link) && state.value.activity === working) {
                    finalObservedReads?.takeIf { it.admission == working.admission }?.let { followUp ->
                        val updated = followUp.copy(count = followUp.count + 1)
                        finalObservedReads = updated.takeIf {
                            it.count < MaxFinalObservedActivityReads && page.status != SharedPromptStatus.Terminal
                        }
                    }
                }
                val terminalPages = if (page.status == SharedPromptStatus.Terminal)
                    (working.terminalPagesRead + 1).coerceAtMost(MaxAutomaticTerminalActivityPages) else 0
                val claim = page.execution?.takeIf {
                    page.status == SharedPromptStatus.Started && link.admissionHealthAvailable &&
                        it.epoch == link.attachment.snapshot.owner.authorityEpoch && (it.generation ?: 0) > 0 &&
                        events.lastOrNull { event -> event.kind == SharedAdmissionEventKind.Claimed }?.execution == it
                }
                val witnessed = events.lastOrNull { it.kind == SharedAdmissionEventKind.Claimed }
                // A terminal page carries execution identity on the final event only.
                val phaseSource = if (page.status == SharedPromptStatus.Terminal) {
                    events.lastOrNull()?.takeIf { it.kind == SharedAdmissionEventKind.Terminal }?.execution
                } else page.execution
                val phaseClaim = phaseSource?.takeIf {
                    page.version == SharedAdmissionActivityVersion.V2 && link.replyPhasesAvailable &&
                        (page.status == SharedPromptStatus.Started || page.status == SharedPromptStatus.Terminal) &&
                        witnessed?.execution == it && events.lastOrNull()?.execution == it &&
                        (it.generation ?: 0L) > 0L && (it.epoch ?: 0L) in 1L..link.attachment.snapshot.owner.authorityEpoch &&
                        (page.status == SharedPromptStatus.Terminal || it.epoch == link.attachment.snapshot.owner.authorityEpoch)
                }
                val observed = working.copy(
                    status = page.status,
                    events = events.takeLast(limit),
                    checkedAt = now(),
                    reading = false,
                    terminalPagesRead = terminalPages,
                    needsTerminalDrain = terminalPages in 1 until MaxAutomaticTerminalActivityPages &&
                        page.events.size == SharedChatProtocol.AdmissionActivityLimit &&
                        page.events.none { it.kind == SharedAdmissionEventKind.Terminal },
                    healthEvidence = working.healthEvidence?.takeIf { it.claim == claim },
                    replyPhases = working.replyPhases.takeIf {
                        phaseClaim != null && working.events.lastOrNull { e -> e.kind == SharedAdmissionEventKind.Claimed } == witnessed
                    }.orEmpty(),
                    recordedTiming = working.timingAfter(page),
                    replyFacts = null,
                    confirmedApprovals = emptyList(),
                    completedReply = page.completedReply
                )
                if (!publish(working, observed)) return@launch
                var enriched = observed
                if (phaseClaim != null) {
                    // This read never advances the journal or settles the prompt. A new phase may
                    // be visible at the same cursor. Retain prior confirmations on transport loss.
                    val phases = optionalEvidence {
                        SharedReplyPhases.verified(observed.events,
                            link.readReplyPhases(observed.admission, phaseClaim), observed.replyPhases)
                    }
                    if (!current(link) || state.value.activity !== enriched) return@launch
                    if (phases != null && phases != observed.replyPhases) {
                        enriched = observed.copy(replyPhases = phases)
                        if (!publish(observed, enriched)) return@launch
                    }
                }
                if (claim != null) {
                    val health = readHealth(link, enriched, claim)
                    publish(enriched, enriched.copy(healthEvidence = health))
                } else if (observed.status == SharedPromptStatus.Terminal) {
                    // A terminal receipt can arrive before the last page of the journal.
                    val terminal = observed.events.lastOrNull()?.takeIf { it.kind == SharedAdmissionEventKind.Terminal }
                    val execution = terminal?.execution?.takeIf {
                        (it.epoch ?: 0L) in 1L..link.attachment.snapshot.owner.authorityEpoch && (it.generation ?: 0L) > 0L
                    } ?: return@launch
                    // Both reads are optional. Neither may invalidate a delivered answer or send a decision.
                    if (link.approvalOutcomesAvailable) {
                        val answers = optionalEvidence { link.readApprovalOutcomes(observed.admission, execution) }
                        if (!answers.isNullOrEmpty()) {
                            val updated = enriched.copy(confirmedApprovals = answers)
                            if (!publish(enriched, updated)) return@launch
                            enriched = updated
                        }
                    }
                    if (observed.completedReply && current(link) && state.value.activity === enriched &&
                        link.replyFactsAvailable) {
                        val facts = optionalEvidence { link.readReplyFacts(observed.admission, execution) }
                        if (facts != null) publish(enriched, enriched.copy(replyFacts = facts))
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // The verified-scope HTTPS reads can fail independently of the attached WebSocket.
                val transient = when (error) {
                    is HermesHttpException -> error.code in setOf(502, 503, 504)
                    is SocketException, is SocketTimeoutException -> true
                    else -> false
                }
                publish(working, working.copy(reading = false, unavailable = true,
                    healthEvidence = working.healthEvidence?.copy(reported = false),
                    retryAfterHeartbeat = transient && !expected.unavailable && expected.version == version))
            } finally {
                if (current(link)) {
                    activityRead = null
                    state.value.activity?.takeIf {
                        it.admission != working.admission && it.admission == liveObservedAdmission &&
                            it.checkedAt == null && state.value.pending == null
                    }?.let(::checkActivity)
                }
            }
        }
    }

    private suspend fun <T> optionalEvidence(read: suspend () -> T): T? = try {
        read()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    private suspend fun readHealth(
        link: CanonicalViewerLink, activity: SharedChatActivityView, claim: SharedAdmissionExecution
    ): SharedChatHealthView? {
        val previous = activity.healthEvidence
        val sample = try {
            link.readAdmissionHealth(activity.admission, claim)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // No active evidence from this optional read. The verified journal is already available.
            null
        } ?: return previous?.copy(reported = false)
        val elapsed = elapsedNow()
        if (previous == null) return SharedChatHealthView(claim, sample, elapsed)
        return previous.updated(sample, elapsed) ?: previous.copy(reported = false)
    }

    fun edit(text: String) {
        if (approvalOnly == null && ready && !state.value.busy && text.length <= SharedChatProtocol.MaxPrompt) {
            state.value = state.value.copy(draft = text)
        }
    }

    fun send() = sendTracked(null)

    internal fun cancelUpload() {
        if (state.value.uploadPercent != null) action?.cancel()
    }

    internal fun sendTracked(onClaimed: (suspend (String) -> Unit)?) = sendWithFiles(emptyList(), onClaimed)

    private class QueueHeld : Exception()

    private fun verifySubmission(link: CanonicalViewerLink) {
        if (!current(link)) throw CanonicalReviewChanged()
        if (state.value.queueHeld) throw QueueHeld()
    }

    internal fun sendWithFiles(files: List<PrivateUpload>, onClaimed: (suspend (String) -> Unit)?) {
        val before = state.value
        val hasFiles = files.isNotEmpty()
        if (approvalOnly != null || before.questions.isNotEmpty() || before.queueHeld || before.pending != null || before.busy ||
            (hasFiles && (!before.supportsFiles || !MessengerFileProtocol.valid(files) || before.approvals.isNotEmpty())) ||
            !(SharedChatProtocol.validPrompt(before.draft) || hasFiles && before.draft.isEmpty())) {
            files.forEach(PrivateUpload::close)
            return
        }
        run(Words.SharedPromptUnknown, sending = true, cleanup = { files.forEach(PrivateUpload::close) }) { link ->
            val staged = if (!hasFiles) null else try {
                val uploaded = link.stageFiles(files) { done, total ->
                    if (current(link)) state.value = state.value.copy(uploadPercent = (100L * done / total).toInt(),
                        status = TransferWords.Upload)
                }
                currentCoroutineContext().ensureActive()
                if (!current(link) || state.value.questions.isNotEmpty() || state.value.approvals.isNotEmpty()) throw CanonicalReviewChanged()
                state.value = state.value.copy(uploadPercent = null, status = SharedSendWords.Preparing)
                uploaded
            } catch (failure: Exception) {
                if (current(link)) state.value = state.value.copy(uploadPercent = null,
                    status = TransferWords.Stopped, timing = state.value.timing?.finish(now()))
                if (failure is CancellationException) throw failure
                return@run
            } finally { files.forEach(PrivateUpload::close) }
            verifySubmission(link)
            val claimed: suspend () -> Unit = {
                verifySubmission(link)
                if (onClaimed != null) {
                    val key = checkNotNull(link.pendingPrompt()).key
                    verifySubmission(link)
                    onClaimed(key)
                    verifySubmission(link)
                }
                state.value = state.value.copy(status = SharedSendWords.AwaitingConfirmation)
            }
            val receipt = if (staged == null) link.sendPrompt(before.draft, claimed)
                else link.sendFiles(before.draft, staged, claimed)
            if (!current(link)) return@run
            val pending = link.pendingPrompt()
            if (!current(link)) return@run
            val timing = state.value.timing
            state.value = state.value.copy(draft = "", pending = pending, reply = "", replyTruncated = false,
                terminalAdmission = receipt?.terminalReference(), unsavedReply = replyStorage.forAdmission(receipt?.id),
                status = if (receipt == null) Words.SharedVoiceStopped else status(receipt),
                timing = if (receipt == null || receipt.status == SharedPromptStatus.Terminal) timing?.finish(now()) else timing)
            if (receipt != null) showActivity(link, SharedAdmissionReference(receipt.id, receipt.sequence), originatedHere = true)
            if (pending != null) watch(link, pending)
        }
    }

    fun checkPending(pending: SharedChatPending) {
        val before = state.value
        if (before.pending !== pending || before.busy || before.checking) return
        val link = attached ?: return
        if (!ready || !current(link)) return
        if (pending.admissionId != null) {
            watch(link, pending)
            return
        }
        run(Words.SharedPromptUnknown) { link ->
            val receipt = link.recoverPrompt(pending)
            applyRecovery(link, receipt, Words.SharedPromptUnknown)
        }
    }

    fun reviewedUnknown(pending: SharedChatPending) {
        if (state.value.pending !== pending || pending.admissionId != null) return
        run(Words.SharedPromptUnknown) { link ->
            val receipt = link.reviewUnknownPrompt(pending)
            applyRecovery(link, receipt, null)
        }
    }

    private suspend fun applyRecovery(link: CanonicalViewerLink, receipt: SharedPromptReceipt?, fallback: Words?) {
        if (!current(link)) return
        val pending = link.pendingPrompt()
        if (!current(link)) return
        val timing = state.value.timing
        state.value = state.value.copy(
            pending = pending, draft = "", status = receipt?.let(::status) ?: fallback,
            terminalAdmission = receipt?.terminalReference(), unsavedReply = replyStorage.forAdmission(receipt?.id),
            reply = receipt?.reply.orEmpty(), replyTruncated = receipt?.replyTruncated == true,
            timing = if (receipt?.status == SharedPromptStatus.Terminal || (pending == null && fallback == null))
                timing?.finish(now()) else timing
        )
        if (receipt != null) showActivity(link, SharedAdmissionReference(receipt.id, receipt.sequence), originatedHere = true)
        if (pending?.admissionId != null && receipt?.status != SharedPromptStatus.Unknown) watch(link, pending)
    }

    /** Recheck after the durable reservation as the viewer, grant or prompt can change during I/O. */
    fun projectBinding(): ProjectActionBinding? {
        val link = attached ?: return null
        val live = state.value
        val snapshot = link.attachment.snapshot
        if (!ready || !live.available || !current(link) || !decisionFresh() || decisions == null ||
            approvalOnly != null || !link.projectActionsAvailable ||
            link.admissionActivityVersion != SharedAdmissionActivityVersion.V2 ||
            snapshot.owner.sessionId != snapshot.requestedSessionId) return null
        val activity = live.activity ?: return null
        if (activity.version != SharedAdmissionActivityVersion.V2 || activity.unavailable ||
            activity.checkedAt == null || activity.status !in listOf(SharedPromptStatus.Started, SharedPromptStatus.Terminal))
            return null
        val claim = activity.events.lastOrNull()?.execution ?: return null
        if ((claim.generation ?: 0) <= 0 || (claim.epoch ?: 0) !in 1L..snapshot.owner.authorityEpoch) return null
        return ProjectActionBinding(snapshot.owner, activity.admission, claim)
    }

    fun projectActions(
        binding: ProjectActionBinding, foreground: () -> Boolean
    ): ProjectActionController? {
        val link = attached ?: return null
        if (projectBinding() != binding) return null
        return ProjectActionController(scope, link, checkNotNull(decisions), binding, elapsedNow,
            visible = { attached === link && projectBinding() == binding && foreground() },
            canReview = {
                val live = state.value
                binding.execution.epoch == binding.owner.authorityEpoch &&
                    binding.execution.generation == minimumApprovalGeneration &&
                    live.activity?.status == SharedPromptStatus.Started && !live.queueHeld && !live.busy &&
                    live.activeProjectRun == binding.admission
            })
    }

    /** An open writer can advance to a new execution without taking a new workspace snapshot.
     * Require a generation confirmed by this attachment or an authoritative session.info event.
     * A replaced descriptor leaves a null digest and can never authorize a notification review.
     */
    fun activeApprovalCurrent(
        snapshot: CanonicalSessionSnapshot, request: SharedApproval, key: ApprovalAlertKey
    ): Boolean = approvalOnly == null && attached?.attachment?.snapshot === snapshot &&
        snapshot.requestedSessionId == snapshot.owner.sessionId &&
        request.generation == key.generation && request.generation == minimumApprovalGeneration &&
        approvalAlerts[request.id to request.generation] == key && decisionOwner(request) == snapshot.owner

    fun decisionOwner(request: SharedApproval): CanonicalFeedOwner? {
        val link = attached ?: return null
        val live = state.value
        if (!ready || !live.available || !current(link) || !decisionFresh() || decisions == null ||
            live.approvals.singleOrNull { it.id == request.id } !== request ||
            (approvalOnly != null && approvalOnly !== request) || (request.id to request.generation) in spent) return null
        return link.attachment.snapshot.owner
    }

    private fun questionIsCurrent(link: CanonicalViewerLink, question: ExactQuestion): Boolean =
        ready && current(link) && decisionFresh() && approvalOnly == null && decisions != null &&
            link.exactQuestionAvailable && state.value.available &&
            state.value.questions.any { it === question }

    fun dismissQuestion() {
        state.value = state.value.copy(questionReview = null)
    }

    fun reviewQuestion(question: ExactQuestion, foreground: () -> Boolean) {
        val store = decisions ?: return
        run(Words.SharedReceiptUnavailable) { link ->
            if (!foreground() || !questionIsCurrent(link, question)) return@run
            val owner = link.attachment.snapshot.owner
            val reserved = store.questionBlocked(owner, question)
            if (!foreground() || !questionIsCurrent(link, question)) return@run
            val review = if (reserved) null else try {
                link.reviewQuestion(question)
            } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            if (!foreground() || !questionIsCurrent(link, question)) return@run
            val valid = review?.takeIf { it.question === question }
            state.value = state.value.copy(questionReview = valid, questionStatus = when {
                reserved -> QuestionWords.Unknown
                valid == null -> QuestionWords.Unavailable
                else -> null
            }, questions = if (reserved) state.value.questions - question else state.value.questions)
        }
    }

    fun answerQuestion(review: QuestionReview, answer: String, foreground: () -> Boolean) {
        val store = decisions ?: return
        if (!ExactQuestionProtocol.validAnswer(answer)) return
        run(Words.SharedReceiptUnavailable) { link ->
            val q = review.question
            fun valid() = questionIsCurrent(link, q) && state.value.questionReview === review && foreground()
            if (!valid()) return@run
            val reserved = store.reserveQuestion(link.attachment.snapshot.owner, q)
            if (!current(link)) return@run
            val canAnswer = reserved && valid()
            // Consume before dispatch. A reconnect or lost acknowledgement must never resend text.
            state.value = state.value.copy(questions = state.value.questions - q, questionReview = null,
                questionStatus = QuestionWords.Unknown)
            if (!canAnswer) return@run
            val result = try {
                if (link.answerQuestion(review, answer)) QuestionWords.Recorded else QuestionWords.Unavailable
            } catch (e: CancellationException) { throw e } catch (_: Exception) { QuestionWords.Unknown }
            if (current(link)) state.value = state.value.copy(questionStatus = result)
        }
    }

    fun decide(approval: SharedApproval, choice: String, foreground: () -> Boolean = { true }) {
        val store = decisions ?: return
        val owner = decisionOwner(approval) ?: return
        if (choice !in setOf("once", "deny") || choice !in approval.choices || !foreground()) return
        run(Words.SharedApprovalUnknown) { link ->
            if (decisionOwner(approval) != owner || !foreground()) return@run
            val blocked = store.reserve(owner, approval)
            if (!current(link)) return@run
            val allowed = decisionOwner(approval) == owner && foreground()
            rememberSpent(approval.id, approval.generation)
            fun publish(status: LocalizedText) {
                val live = state.value
                state.value = live.copy(
                    approvals = live.approvals.filterNot { it.id == approval.id && it.generation == approval.generation },
                    decision = SharedDecisionReceipt(owner, approval.id, approval.generation, status),
                    status = if (live.pending != null || live.timing != null || live.activity != null) live.status else status
                )
            }
            if (blocked != null || !allowed) {
                publish(blocked ?: Words.ManagementReviewChanged)
                return@run
            }
            publish(DecisionWords.Waiting)
            val outcome: LocalizedText = try {
                if (link.answerApproval(approval, choice)) Words.SharedApprovalRecorded else Words.SharedApprovalAlreadyResolved
            } catch (cancelled: CancellationException) {
                if (current(link) && state.value.decision?.status == DecisionWords.Waiting) publish(Words.SharedApprovalUnknown)
                throw cancelled
            } catch (_: Exception) {
                // The exact settled event may have arrived before a lost RPC reply.
                if (state.value.decision?.status == DecisionWords.Closed) DecisionWords.Closed else Words.SharedApprovalUnknown
            }
            if (current(link)) {
                publish(outcome)
                if (outcome == Words.SharedApprovalRecorded || outcome == Words.SharedApprovalAlreadyResolved) {
                    confirmedClosure(link, approval.id, approval.generation)
                }
            }
        }
    }

    private fun current(link: CanonicalViewerLink) = attached === link && isCurrent?.invoke() == true

    private fun run(uncertain: Words, sending: Boolean = false, cleanup: () -> Unit = {},
                    block: suspend (CanonicalViewerLink) -> Unit) {
        val link = attached ?: return cleanup()
        if (!ready || !current(link) || state.value.busy) return cleanup()
        if (sending) {
            canDiscoverLatest = false
            retainedActivity = null
            replyStorage.hold(null)
        }
        state.value = state.value.copy(
            busy = true, status = when {
                sending -> SharedSendWords.Preparing
                uncertain == Words.SharedApprovalUnknown -> state.value.status
                else -> null
            },
            terminalAdmission = if (sending) null else state.value.terminalAdmission,
            unsavedReply = if (sending) null else state.value.unsavedReply,
            timing = if (sending) SharedChatTiming(now()) else state.value.timing,
            activity = if (sending) null else state.value.activity
        )
        val owner = Any()
        guard(owner, true)
        action = scope.launch {
            try {
                block(link)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (current(link)) {
                    val pending = if (approvalOnly != null) null
                    else runCatching { link.pendingPrompt() }.getOrNull() ?: state.value.pending
                    if (current(link)) state.value = state.value.copy(
                        pending = pending,
                        draft = if (pending?.admissionId == null && pending != null) "" else state.value.draft,
                        timing = if (sending && pending == null) state.value.timing?.finish(now()) else state.value.timing,
                        status = when (e) {
                            is QueueHeld -> null // The composer shows the persistent hold notice.
                            is SharedChatRefused -> if (e.runtimeDraining) Words.SharedChatMaintenance else Words.SharedChatRefused
                            is ManagementOutcomePending -> Words.ManagementOutcomePending
                            else -> uncertain
                        })
                }
            } finally {
                if (current(link)) state.value = state.value.copy(busy = false)
            }
        }.also { it.invokeOnCompletion { cleanup(); guard(owner, false) } }
    }

    private fun watch(link: CanonicalViewerLink, pending: SharedChatPending) {
        if (pending.admissionId == null) return
        poll?.cancel()
        poll = scope.launch {
            try {
                while (current(link)) {
                    if (!state.value.busy && !activityReadInFlight) {
                        state.value = state.value.copy(checking = true)
                        val receipt = try { link.checkPrompt(pending) }
                        finally { if (current(link)) state.value = state.value.copy(checking = false) }
                        if (!current(link)) break
                        val done = receipt.status == SharedPromptStatus.Terminal
                        val timing = state.value.timing
                        state.value = state.value.copy(pending = if (done) null else pending,
                            status = status(receipt), reply = receipt.reply, replyTruncated = receipt.replyTruncated,
                            terminalAdmission = receipt.terminalReference(), unsavedReply = replyStorage.forAdmission(receipt.id),
                            timing = if (done) timing?.finish(now()) else timing)
                        if (done || receipt.status == SharedPromptStatus.Unknown) break
                    }
                    delay(pollDelay)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (current(link)) state.value = state.value.copy(status = Words.SharedReceiptUnavailable)
            }
        }
    }

    private fun status(receipt: SharedPromptReceipt) = when (receipt.status) {
        SharedPromptStatus.Queued -> Words.SharedPromptQueued
        SharedPromptStatus.Started -> Words.SharedPromptStarted
        SharedPromptStatus.Unknown -> Words.SharedPromptUnknown
        SharedPromptStatus.Terminal -> when (receipt.outcome) {
            "completed", "success" -> Words.SharedPromptCompleted
            else -> Words.SharedPromptEnded
        }
    }

    fun hold(retainActivity: Boolean = false) {
        val before = state.value
        val owner = attached?.attachment?.snapshot?.owner
        spent.clear()
        if (!retainActivity || owner != null) replyStorage.hold(before.unsavedReply?.takeIf {
            retainActivity && approvalOnly == null && owner == it.owner
        })
        if (!retainActivity) {
            retainedActivity = null
            retainedDecision = null
        } else if (owner != null) {
            retainedDecision = before.decision?.takeIf { approvalOnly == null && it.owner == owner }?.interrupted()
            retainedActivity = before.activity
                ?.takeIf { approvalOnly == null && it.events.isNotEmpty() && !it.unavailable }
                ?.let { RetainedChatActivity(owner,
                    it.copy(healthEvidence = it.healthEvidence?.copy(reported = false), replyFacts = null,
                        replyPhases = emptyList(), confirmedApprovals = emptyList())) }
        }
        val retained = retainedDecision?.let { it.requestId to it.generation }
        approvalAlerts.keys.retainAll(listOfNotNull(retained))
        ready = false
        approvalOnly = null
        attached = null
        isCurrent = null
        action?.cancel()
        poll?.cancel()
        activityRead?.cancel()
        activityRead = null
        canDiscoverLatest = false
        canDiscoverWaiting = false
        waitingDiscoveryDue = false
        liveObservedAdmission = null
        finalObservedReads = null
        state.value = before.copy(available = false, busy = false, checking = false, approvals = emptyList(),
            questions = emptyList(), questionReview = null, questionStatus = null, decision = null, uploadPercent = null, supportsFiles = false,
            status = if (before.busy) Words.SharedReceiptUnavailable else before.status,
            activity = before.activity?.copy(reading = false, healthEvidence = null))
    }

    fun discardRetainedActivity() {
        replyStorage.hold(null)
        if (attached == null) approvalAlerts.clear()
        retainedDecision = null
        retainedActivity = null
    }

    fun close(retainActivity: Boolean = false) {
        hold(retainActivity)
        state.value = SharedChatState()
    }
}
