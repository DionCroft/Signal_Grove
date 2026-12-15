package org.hermesmobile.app.network

import kotlinx.serialization.json.*
import org.hermesmobile.app.data.CanonicalFeedOwner

internal enum class SharedReplyPhaseKind(val wire: String) {
    TextStarted("text_started"), SavingReply("saving_reply")
}

internal data class SharedReplyPhase(
    val id: String,
    val kind: SharedReplyPhaseKind,
    val afterSequence: Long,
    val recordedAtMs: Long,
    val execution: SharedAdmissionExecution
) {
    override fun toString() = "SharedReplyPhase(redacted)"
}

/** Optional observations for an attached V2 journal. They never advance its cursor or settle a run. */
internal object SharedReplyPhases {
    const val Capability = "admission-reply-phases-v1"
    const val Method = "prompt.activity.phases"
    private const val Stride = 128L
    private val admissionId = Regex("[a-f0-9]{32}")
    private val fields = setOf("ref", "admission_id", "sequence", "authority_epoch", "execution_generation", "events")
    private val eventFields = setOf("event_id", "kind", "after_sequence", "recorded_at_ms")

    fun parse(
        owner: CanonicalFeedOwner, admission: SharedAdmissionReference, execution: SharedAdmissionExecution,
        result: JsonObject
    ): List<SharedReplyPhase> = checked {
        require(result.keys == setOf("phases"))
        val raw = result.getValue("phases")
        if (raw == JsonNull) return@checked emptyList()
        val body = raw.jsonObject
        require(body.keys == fields && body["ref"] == buildJsonObject {
            put("profile_id", owner.profileId)
            put("session_id", owner.sessionId)
        })
        require(body["admission_id"] == JsonPrimitive(admission.id) && body.positive("sequence") == admission.sequence)
        val epoch = body.positive("authority_epoch")
        require(epoch <= owner.authorityEpoch && execution == SharedAdmissionExecution(epoch, body.positive("execution_generation")))
        val events = body.getValue("events").jsonArray
        require(events.size in 1..2)
        val phases = events.map {
            val event = it.jsonObject
            require(event.keys == eventFields)
            val kind = SharedReplyPhaseKind.entries.single { k -> event["kind"] == JsonPrimitive(k.wire) }
            val id = event.getValue("event_id").jsonPrimitive
            require(id.isString)
            SharedReplyPhase(id.content, kind, event.positive("after_sequence"), event.positive("recorded_at_ms"), execution)
        }
        validate(phases, admission.id)
        phases
    }

    private fun JsonObject.positive(key: String): Long {
        val value = getValue(key).jsonPrimitive
        val n = value.long
        require(n > 0 && value == JsonPrimitive(n))
        return n
    }

    private fun validate(rows: List<SharedReplyPhase>, admission: String) {
        require(rows.size in 1..2 && admissionId.matches(admission))
        val ordinal = rows.first().afterSequence / Stride
        val execution = rows.first().execution
        require(ordinal > 0 && (execution.epoch ?: 0L) > 0 && (execution.generation ?: 0L) > 0)
        if (rows.size == 2) require(rows.first().kind == SharedReplyPhaseKind.TextStarted &&
            rows.last().kind == SharedReplyPhaseKind.SavingReply && rows.first().afterSequence <= rows.last().afterSequence)
        for (row in rows) {
            require(row.execution == execution && row.recordedAtMs > 0 && row.afterSequence / Stride == ordinal &&
                row.afterSequence % Stride <= SharedChatProtocol.ActivityToolLimit &&
                row.id == "$admission:$ordinal:${row.kind.wire}")
        }
    }

    /**
     * Pass the retained journal for this admission, including all pages so far. A phase read can
     * race ahead of a tool page. Show only its witnessed prefix, preserving the wire order even
     * through wall-clock changes. A later read can extend an observation but never replace it.
     */
    fun verified(
        events: List<SharedAdmissionEvent>, phases: List<SharedReplyPhase>, prior: List<SharedReplyPhase>
    ): List<SharedReplyPhase> = checked {
        val snapshot = phases.ifEmpty { prior }
        if (snapshot.isEmpty()) return@checked emptyList()
        validate(snapshot, snapshot.first().id.take(32))
        require(prior.size <= snapshot.size && snapshot.take(prior.size) == prior)
        require(events.zipWithNext().all { (a, b) -> a.sequence < b.sequence })
        val start = events.indexOfLast { it.kind == SharedAdmissionEventKind.Claimed }
        if (start < 0) return@checked emptyList()
        val rows = events.subList(start, events.size)
        val claim = rows.first()
        val ordinal = snapshot.first().afterSequence / Stride
        require(claim.sequence == ordinal * Stride && claim.toolStep == null &&
            claim.execution == snapshot.first().execution)
        for (row in rows.drop(1)) {
            require(row.execution == claim.execution)
            when (row.kind) {
                SharedAdmissionEventKind.ToolStarted, SharedAdmissionEventKind.ToolCompleted ->
                    require(row.toolStep != null && row.sequence / Stride == ordinal &&
                        row.sequence % Stride in 1L..SharedChatProtocol.ActivityToolLimit.toLong())
                SharedAdmissionEventKind.Terminal ->
                    require(row === rows.last() && row.toolStep == null && row.sequence % Stride == 0L)
                else -> throw GatewayProtocolException()
            }
        }
        SharedChatProtocol.verifyToolActivity(rows, after = 0)
        snapshot.takeWhile { it.afterSequence <= rows.last().sequence }.onEach { phase ->
            require(rows.any { it.sequence == phase.afterSequence })
        }
    }

    // JSON conversion can include private fields in the original exception.
    private inline fun <T> checked(block: () -> T): T = try {
        block()
    } catch (_: Exception) {
        throw GatewayProtocolException()
    }
}
