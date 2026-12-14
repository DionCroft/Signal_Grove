package org.hermesmobile.app.ui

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
    WorkerQuiet, WorkerRecovered, ProviderQuiet, ProviderRecovered, Active, Unconfirmed, Ended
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
        health.sample.recoveredAtMs != null ->
            if (worker) MessengerActivitySignal.WorkerRecovered else MessengerActivitySignal.ProviderRecovered
        else -> MessengerActivitySignal.Active
    }
}

/** This is a request review, not a grant for a chat, profile or future generation. */
internal fun messengerApprovalCurrent(
    live: SharedChatState, approval: SharedApproval, choice: String,
    selection: CanonicalViewerSelection, owner: CanonicalFeedOwner
): Boolean = live.available && !live.busy && live.status != Words.SharedApprovalUnknown &&
    owner.target == selection.target && owner.homeId == selection.home && owner.sessionId == selection.sessionId &&
    live.approvals.singleOrNull { it.id == approval.id } === approval &&
    choice in setOf("once", "deny") && choice in approval.choices

/**
 * Spend the decision before the RPC. An interrupted write or an uncertain reply blocks a second
 * attempt, including after process loss. The server remains the sole source of a decision outcome.
 * Never persist the action, the answer, the endpoint, or the raw identifiers.
 */
internal class MessengerDecisionGuard(private val root: File) {
    private fun marker(owner: CanonicalFeedOwner, request: SharedApproval): File {
        val fields = listOf(owner.target.url, owner.homeId, owner.profileId, owner.sessionId,
            request.generation.toString(), request.id)
        val bytes = JsonArray(fields.map(::JsonPrimitive)).toString().toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return File(root, digest)
    }

    fun reserve(owner: CanonicalFeedOwner, request: SharedApproval): Boolean = try {
        val file = marker(owner, request)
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
