package org.hermesmobile.app.data

import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import org.hermesmobile.app.network.*

/** Prompt text stays in the foreground composer. Durable records contain only owner and admission metadata. */
internal class SharedChatPending(
    val key: String,
    val admissionId: String?,
    val sequence: Long?,
    val createdAt: Long? = null
) {
    override fun toString() = "SharedChatPending(redacted)"
}

internal class SharedChatOperations(
    private val dao: HermesDao,
    private val channel: CanonicalGatewayChannel,
    private val snapshot: CanonicalSessionSnapshot,
    private val verifyScope: suspend () -> Unit
) {
    private val owner get() = snapshot.owner
    private val target get() = owner.target
    val available get() = owner.sessionId == snapshot.requestedSessionId

    private suspend fun active(): ManagementOperation? {
        val rows = dao.pendingSharedPrompts(owner.homeId, owner.sessionId)
        if (rows.size > 1) throw ManagementOutcomePending()
        return rows.singleOrNull()?.also { row ->
            if (row.apiScope != target.apiScope || row.resourceScope != target.resourceScope ||
                row.actor != target.actor || row.url != target.url || row.profile != target.profile ||
                row.requestSummary != identity()) throw ManagementOutcomePending()
        }
    }

    suspend fun pending(): SharedChatPending? = active()?.let { row ->
        val accepted = if (row.state == "acknowledged") Json.parseToJsonElement(row.resultSummary).jsonObject else null
        SharedChatPending(row.key, accepted?.getValue("admission_id")?.jsonPrimitive?.content,
            accepted?.getValue("sequence")?.jsonPrimitive?.long, row.createdAt)
    }

    private fun identity() = buildJsonObject { put("profile_id", owner.profileId) }.toString()

    suspend fun send(text: String, onClaimed: suspend () -> Unit, files: UploadedBatch? = null): SharedPromptReceipt? {
        require(available && !snapshot.queueHeld && (SharedChatProtocol.validPrompt(text) || files != null && text.isEmpty()))
        if (files != null && !channel.privateFilesAvailable) throw CanonicalNotSupported()
        verifyScope()
        val key = UUID.randomUUID().toString()
        val row = ManagementOperation(key, target.resourceScope, target.apiScope, target.url, target.profile, target.actor,
            "SharedChatPrompt", owner.sessionId, identity(), "sending", "", System.currentTimeMillis(), owner.homeId)
        var attempted = false
        try {
            dao.claimSharedPrompt(row)
            currentCoroutineContext().ensureActive()
            onClaimed()
            currentCoroutineContext().ensureActive()
            attempted = true
            val receipt = if (files == null) channel.submitPrompt(snapshot, key, text)
                else channel.submitFiles(snapshot, key, text, files)
            val status = if (receipt == null) "confirmed" else "acknowledged"
            withContext(NonCancellable) { dao.finishManagementOperation(key, status, summary(receipt)) }
            return receipt
        } catch (failure: Exception) {
            withContext(NonCancellable) {
                val state = if (!attempted || failure is SharedChatRefused) "refused" else "unknown"
                dao.finishManagementOperation(key, state, "")
            }
            throw failure
        }
    }

    suspend fun observe(expected: SharedChatPending): SharedPromptReceipt {
        require(available)
        val saved = pending() ?: throw CanonicalReviewChanged()
        if (saved.key != expected.key || saved.admissionId != expected.admissionId || saved.sequence != expected.sequence)
            throw CanonicalReviewChanged()
        val admissionId = saved.admissionId ?: throw CanonicalReviewChanged()
        val receipt = channel.promptReceipt(snapshot, admissionId)
        if (receipt.sequence != saved.sequence) throw CanonicalReviewChanged()
        if (receipt.status == SharedPromptStatus.Terminal) withContext(NonCancellable) {
            dao.confirmManagementOperation(saved.key, summary(receipt))
        }
        return receipt
    }

    suspend fun recover(expected: SharedChatPending): SharedPromptReceipt? {
        require(available && expected.admissionId == null)
        verifyScope()
        val row = active() ?: throw CanonicalReviewChanged()
        if (row.key != expected.key || row.state != "unknown") throw CanonicalReviewChanged()
        val receipt = channel.recoverPromptReceipt(snapshot, row.key) ?: return null
        verifyScope()
        val state = if (receipt.status == SharedPromptStatus.Terminal) "confirmed" else "acknowledged"
        withContext(NonCancellable) {
            if (dao.recoverUnknownSharedPrompt(row.key, state, summary(receipt)) != 1) throw CanonicalReviewChanged()
        }
        return receipt
    }

    suspend fun reviewUnknown(expected: SharedChatPending): SharedPromptReceipt? {
        recover(expected)?.let { return it }
        verifyScope()
        if (dao.dismissUnknownSharedPrompt(expected.key) != 1) throw CanonicalReviewChanged()
        return null
    }

    private fun summary(receipt: SharedPromptReceipt?) = SharedPromptSummary.encode(receipt)
}

/** Store only receipt metadata. A failed turn may have performed work, so this never authorizes a resend. */
internal object SharedPromptSummary {
    fun encode(receipt: SharedPromptReceipt?) = buildJsonObject {
        if (receipt != null) {
            put("admission_id", receipt.id)
            put("sequence", receipt.sequence)
            if (receipt.status == SharedPromptStatus.Terminal && receipt.outcome == "failed") {
                put("terminal_failure", true)
            }
        }
    }.toString()

    fun failed(summary: String): Boolean {
        val data = runCatching { Json.parseToJsonElement(summary) }.getOrNull() as? JsonObject ?: return false
        if (data.keys != setOf("admission_id", "sequence", "terminal_failure") ||
            data["terminal_failure"] != JsonPrimitive(true)) return false
        val id = data["admission_id"] as? JsonPrimitive ?: return false
        val sequence = data["sequence"] as? JsonPrimitive ?: return false
        return id.isString && id.content.isNotBlank() && id.content.length <= 256 && id.content.none(Char::isISOControl) &&
            !sequence.isString && (sequence.longOrNull ?: -1L) >= 0L
    }
}
