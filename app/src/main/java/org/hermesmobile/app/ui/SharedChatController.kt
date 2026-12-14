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
    val approvals: List<SharedApproval> = emptyList(),
    val busy: Boolean = false,
    val checking: Boolean = false,
    val timing: SharedChatTiming? = null,
    val activity: SharedChatActivityView? = null,
    val supportsFiles: Boolean = false,
    val uploadPercent: Int? = null,
    // A receipt identifies the operation. It does not identify a display row in the transcript.
    val terminalAdmission: SharedAdmissionReference? = null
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
    private val elapsedNow: () -> Long = SystemClock::elapsedRealtime
) {
    val state = MutableStateFlow(SharedChatState())
    private var attached: CanonicalViewerLink? = null
    private var isCurrent: (() -> Boolean)? = null
    private var action: Job? = null
    private var poll: Job? = null
    private var activityRead: Job? = null
    private var retainedActivity: RetainedChatActivity? = null
    private var canDiscoverLatest = false
    private var canDiscoverWaiting = false
    private var waitingDiscoveryDue = false
    private var liveObservedAdmission: SharedAdmissionReference? = null
    private var finalObservedReads: FinalObservedActivityReads? = null
    val activityReadInFlight get() = activityRead?.isActive == true
    private var ready = false
    private var approvalOnly: SharedApproval? = null

    suspend fun attach(link: CanonicalViewerLink, notice: CanonicalApprovalNotice? = null, current: () -> Boolean) {
        if (attached != null) close()
        val snapshot = link.attachment.snapshot
        val activityVersion = link.admissionActivityVersion
        retainedActivity = retainedActivity?.takeIf {
            notice == null && link.sharedChatAvailable && activityVersion == it.view.version &&
                snapshot.owner == it.owner && snapshot.requestedSessionId == snapshot.owner.sessionId
        }
        if (!link.sharedChatAvailable) {
            if (notice != null) throw CanonicalNotSupported()
            return
        }
        val pending = if (notice == null) link.pendingPrompt() else null
        if (!current()) return
        val approvals = snapshot.approvalRows.mapNotNull {
            SharedChatProtocol.approval(it as? JsonObject ?: throw GatewayProtocolException())
        }
        require(approvals.map { it.id }.distinct().size == approvals.size)
        val exact = notice?.let { selected ->
            approvals.singleOrNull { selected.matches(snapshot, it) } ?: throw CanonicalReviewChanged()
        }
        attached = link
        isCurrent = current
        approvalOnly = exact
        ready = false
        canDiscoverLatest = notice == null && pending == null && link.latestAdmissionActivityAvailable &&
            !snapshot.reportedRunning && snapshot.pendingPromptRows.isEmpty()
        canDiscoverWaiting = notice == null && pending == null && link.latestWaitingActivityAvailable &&
            !snapshot.reportedRunning && snapshot.pendingPromptRows.isNotEmpty()
        waitingDiscoveryDue = canDiscoverWaiting
        state.value = SharedChatState(
            available = true, supportsFiles = notice == null && link.privateFilesAvailable, approvals = exact?.let(::listOf) ?: approvals, pending = pending,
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
        var approvals = before
        val exact = approvalOnly
        val owner = link.attachment.snapshot.owner
        var discovered = liveObservedAdmission
        var confirmedPendingRows = false
        for (event in events) {
            if (event.sequence <= snapshotSequence) continue
            when (event.type) {
                "approval.request" -> SharedChatProtocol.approval(event.payload)?.let { approval ->
                    if (exact == null) {
                        approvals = (approvals.filterNot { it.id == approval.id } + approval).takeLast(64)
                    } else if (approval.id == exact.id && approval != exact) {
                        approvals = emptyList()
                    }
                }
                "approval.settled" -> approvals = approvals.filterNot { SharedChatProtocol.settled(it, event.payload) }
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
        if (approvals != before) state.value = state.value.copy(approvals = approvals,
            status = if (exact != null && approvals.isEmpty()) Words.ManagementReviewChanged else state.value.status)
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
                    SharedChatProtocol.ActivityToolLimit + 1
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
                    recordedTiming = working.timingAfter(page),
                    completedReply = page.completedReply
                )
                if (publish(working, observed) && claim != null) {
                    val health = readHealth(link, observed, claim)
                    publish(observed, observed.copy(healthEvidence = health))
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

    internal fun sendWithFiles(files: List<PrivateUpload>, onClaimed: (suspend (String) -> Unit)?) {
        val before = state.value
        val hasFiles = files.isNotEmpty()
        if (approvalOnly != null || before.pending != null || before.busy ||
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
                if (!current(link) || state.value.approvals.isNotEmpty()) throw CanonicalReviewChanged()
                state.value = state.value.copy(uploadPercent = null, status = SharedSendWords.Preparing)
                uploaded
            } catch (failure: Exception) {
                if (current(link)) state.value = state.value.copy(uploadPercent = null,
                    status = TransferWords.Stopped, timing = state.value.timing?.finish(now()))
                if (failure is CancellationException) throw failure
                return@run
            } finally { files.forEach(PrivateUpload::close) }
            val claimed: suspend () -> Unit = {
                if (onClaimed != null) onClaimed(checkNotNull(link.pendingPrompt()).key)
                if (current(link)) state.value = state.value.copy(status = SharedSendWords.AwaitingConfirmation)
            }
            val receipt = if (staged == null) link.sendPrompt(before.draft, claimed)
                else link.sendFiles(before.draft, staged, claimed)
            if (!current(link)) return@run
            val pending = link.pendingPrompt()
            if (!current(link)) return@run
            val timing = state.value.timing
            state.value = state.value.copy(draft = "", pending = pending, reply = "", replyTruncated = false,
                terminalAdmission = receipt?.terminalReference(),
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
            terminalAdmission = receipt?.terminalReference(),
            reply = receipt?.reply.orEmpty(), replyTruncated = receipt?.replyTruncated == true,
            timing = if (receipt?.status == SharedPromptStatus.Terminal || (pending == null && fallback == null))
                timing?.finish(now()) else timing
        )
        if (receipt != null) showActivity(link, SharedAdmissionReference(receipt.id, receipt.sequence), originatedHere = true)
        if (pending?.admissionId != null && receipt?.status != SharedPromptStatus.Unknown) watch(link, pending)
    }

    fun decide(approval: SharedApproval, choice: String) {
        val exact = approvalOnly
        if (approval !in state.value.approvals || choice !in approval.choices ||
            (exact != null && exact !== approval)) return
        run(Words.SharedApprovalUnknown) { link ->
            if (exact != null) state.value = state.value.copy(approvals = emptyList())
            val resolved = link.answerApproval(approval, choice)
            if (current(link)) state.value = state.value.copy(approvals = state.value.approvals - approval,
                status = if (resolved) Words.SharedApprovalRecorded else Words.SharedApprovalAlreadyResolved)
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
        }
        state.value = state.value.copy(
            busy = true, status = if (sending) SharedSendWords.Preparing else null,
            terminalAdmission = if (sending) null else state.value.terminalAdmission,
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
                            terminalAdmission = receipt.terminalReference(),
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
        if (!retainActivity) {
            retainedActivity = null
        } else if (owner != null) {
            retainedActivity = before.activity
                ?.takeIf { approvalOnly == null && it.events.isNotEmpty() && !it.unavailable }
                ?.let { RetainedChatActivity(owner,
                    it.copy(healthEvidence = it.healthEvidence?.copy(reported = false))) }
        }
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
        state.value = before.copy(available = false, busy = false, checking = false, approvals = emptyList(), uploadPercent = null, supportsFiles = false,
            status = if (before.busy) Words.SharedReceiptUnavailable else before.status,
            activity = before.activity?.copy(reading = false, healthEvidence = null))
    }

    fun discardRetainedActivity() {
        retainedActivity = null
    }

    fun close(retainActivity: Boolean = false) {
        hold(retainActivity)
        state.value = SharedChatState()
    }
}
