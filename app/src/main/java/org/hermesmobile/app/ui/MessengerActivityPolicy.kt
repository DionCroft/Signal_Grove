package org.hermesmobile.app.ui

import org.hermesmobile.app.network.ExactQuestion

import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.network.*

/** No elapsed timeout promotes a send to accepted or a worker to failed. */
internal const val MessengerWaitMs = 60_000L

internal enum class MessengerActivitySignal {
    WaitingForGateway, GatewayDelayed, WaitingForPickup, PickupDelayed,
    WorkerQuiet, WorkerRecovered, ProviderQuiet, ProviderRecovered, ProgressQuiet, ProgressResumed, Active, Unconfirmed, Ended
}

internal fun SharedChatState.messengerSignal(now: Long, monotonicNow: Long): MessengerActivitySignal {
    val remote = activity
    val observed = remote?.takeUnless { it.originatedHere }
    val received = if (observed == null) timing else observed.recordedTiming
    val delayed = received != null && received.endedAt == null && received.elapsedAt(now) >= MessengerWaitMs
    if (observed == null) {
        when (status) {
            SharedSendWords.Preparing, SharedSendWords.AwaitingConfirmation ->
                return if (delayed) MessengerActivitySignal.GatewayDelayed else MessengerActivitySignal.WaitingForGateway
            Words.SharedPromptCompleted, Words.SharedPromptEnded, Words.SharedChatRefused, Words.SharedChatMaintenance ->
                return MessengerActivitySignal.Ended
            Words.SharedReceiptUnavailable, Words.SharedPromptUnknown -> return MessengerActivitySignal.Unconfirmed
        }
    }
    if (remote?.status == SharedPromptStatus.Terminal) return MessengerActivitySignal.Ended
    if (remote?.status == SharedPromptStatus.Unknown) return MessengerActivitySignal.Unconfirmed
    if (observed == null && status == Words.SharedPromptQueued && remote?.status != SharedPromptStatus.Started ||
        remote?.status == SharedPromptStatus.Queued && (observed != null || status != Words.SharedPromptStarted)) {
        return if (delayed) MessengerActivitySignal.PickupDelayed else MessengerActivitySignal.WaitingForPickup
    }
    // A ping from the gateway is never a liveness sample from a model or worker.
    val health = remote?.health?.takeIf { remote.status == SharedPromptStatus.Started }
        ?: return MessengerActivitySignal.Active
    val worker = health.sample.source == SharedAdmissionHealthSource.WorkerControl ||
        health.sample.source == SharedAdmissionHealthSource.ExternalWorkerControl
    return when {
        health.freshForMs(monotonicNow) == 0L ->
            if (worker) MessengerActivitySignal.WorkerQuiet else MessengerActivitySignal.ProviderQuiet
        health.recentRecovery(monotonicNow) ->
            if (worker) MessengerActivitySignal.WorkerRecovered else MessengerActivitySignal.ProviderRecovered
        else -> MessengerActivitySignal.Active
    }
}

// Some hosts expose the request journal without a worker or model heartbeat. Keep a
// separate local observation window. Neither a successful poll nor a gateway ping is a step.
internal data class MessengerProgressPoint(
    val admission: SharedAdmissionReference, val cursor: Long, val phaseCount: Int = 0
) {
    fun observe(previous: MessengerProgressWatch?, elapsedMs: Long): MessengerProgressWatch {
        if (previous != null && previous.point.admission == admission && elapsedMs >= previous.sinceMs) {
            if (previous.point == this) return previous
            val advanced = cursor > previous.point.cursor ||
                (cursor == previous.point.cursor && phaseCount > previous.point.phaseCount)
            if (advanced && elapsedMs - previous.sinceMs >= MessengerWaitMs) {
                return MessengerProgressWatch(this, elapsedMs, resumed = true)
            }
        }
        return MessengerProgressWatch(this, elapsedMs)
    }
}

internal data class MessengerProgressWatch(
    val point: MessengerProgressPoint, val sinceMs: Long, val resumed: Boolean = false
) {
    fun signal(elapsedMs: Long): MessengerActivitySignal = when {
        elapsedMs - sinceMs >= MessengerWaitMs -> MessengerActivitySignal.ProgressQuiet
        resumed && elapsedMs - sinceMs in 0L until MessengerRecoveryMs -> MessengerActivitySignal.ProgressResumed
        else -> MessengerActivitySignal.Active
    }
}

internal fun SharedChatState.progressPoint(signal: MessengerActivitySignal): MessengerProgressPoint? {
    if (!available || signal != MessengerActivitySignal.Active || approvals.isNotEmpty() ||
        (timing?.endedAt != null && activity?.originatedHere != false) || activity?.health != null) return null
    val remote = activity
    if (remote?.status == SharedPromptStatus.Started) {
        if (pending != null && (pending.admissionId != remote.admission.id || pending.sequence != remote.admission.sequence)) {
            return null
        }
        return MessengerProgressPoint(remote.admission, remote.cursor, remote.replyPhases.size)
    }
    // A verified started receipt can arrive before the journal, or on a host with no journal.
    if (status != Words.SharedPromptStarted || remote?.originatedHere == false) return null
    val request = pending ?: return null
    val admission = SharedAdmissionReference(request.admissionId ?: return null, request.sequence ?: return null)
    if (remote != null && remote.admission != admission) return null
    return MessengerProgressPoint(admission, remote?.cursor ?: 0L)
}

/** Only an actual root listing in the current attachment can identify a worker. */
internal fun CanonicalViewerState.workspaceForDecision(owner: CanonicalFeedOwner, generation: Long?): VerifiedWorkerWorkspace? {
    val snapshot = workspaceSnapshot ?: return null
    if (phase != CanonicalViewerPhase.Following || sessionId != owner.sessionId || snapshot.owner != owner ||
        workspaceChanging || projectReading || generation != null && snapshot.executionGeneration != generation) return null
    return verifiedWorkspace?.takeIf { !it.project.instance.isNullOrBlank() }
}

/** This is a request review, not a grant for a chat, profile or future generation. */
internal fun messengerApprovalCurrent(
    live: SharedChatState, approval: SharedApproval, choice: String,
    selection: CanonicalViewerSelection, owner: CanonicalFeedOwner
): Boolean = live.available && !live.busy &&
    (live.status != Words.SharedApprovalUnknown || live.decision?.matches(approval) == false) &&
    owner.target == selection.target && owner.homeId == selection.home && owner.sessionId == selection.sessionId &&
    live.approvals.singleOrNull { it.id == approval.id } === approval &&
    choice in setOf("once", "deny") && choice in approval.choices

/**
 * Spend the decision before the RPC. An interrupted write or an uncertain reply blocks a second
 * attempt, including after process loss. The server remains the sole source of a decision outcome.
 * Never persist the action, the answer, the endpoint, or the raw identifiers.
 */
internal class MessengerDecisionGuard(private val root: File) {
    private fun marker(owner: CanonicalFeedOwner, request: SharedApproval): File =
        marker(owner, request.generation, request.id)

    private fun marker(owner: CanonicalFeedOwner, generation: Long, id: String): File {
        val fields = listOf(owner.target.url, owner.homeId, owner.profileId, owner.sessionId,
            generation.toString(), id)
        val bytes = JsonArray(fields.map(::JsonPrimitive)).toString().toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return File(root, digest)
    }

    fun reserve(owner: CanonicalFeedOwner, request: SharedApproval): Boolean = reserveMarker(marker(owner, request))

    fun reserveQuestion(owner: CanonicalFeedOwner, q: ExactQuestion): Boolean =
        reserveMarker(marker(owner, q.generation, q.id))

    fun questionBlocked(owner: CanonicalFeedOwner, q: ExactQuestion): Boolean = try {
        marker(owner, q.generation, q.id).exists()
    } catch (_: Exception) { true }

    private fun reserveMarker(file: File): Boolean = try {
        if ((!root.isDirectory && !root.mkdirs()) || !file.createNewFile()) false
        else {
            FileOutputStream(file).use { it.write(1); it.fd.sync() }
            true
        }
    } catch (_: Exception) {
        false
    }

    fun blocked(owner: CanonicalFeedOwner, request: SharedApproval): Boolean = try {
        marker(owner, request).exists()
    } catch (_: Exception) {
        true
    }
}
