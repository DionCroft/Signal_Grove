package org.hermesmobile.app.data

import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.*
import org.hermesmobile.app.network.*

/** Only the canonical session.create contract. API-owned sessions are excluded from this inventory. */
internal class NativeFileChatReview private constructor(val binding: CanonicalRuntimeBinding, val generation: Long) {
    private val used = AtomicBoolean(false)
    val requestId = UUID.randomUUID().toString()

    fun consume(current: CanonicalRuntimeBinding): JsonObject {
        if (!used.compareAndSet(false, true)) throw CanonicalApprovalUsed()
        if (!binding.sameAuthority(current)) throw CanonicalReviewChanged()
        requireSupport(current)
        // A title is a lookup key in Hermes. Never let it reopen an older chat.
        return buildJsonObject {
            put("request_id", requestId)
            put("source", "gui")
        }
    }

    fun receipt() = with(binding.target) {
        ManagementOperation(requestId, resourceScope, apiScope, url, profile, actor, Action, requestId,
            """{"source":"gui"}""", "sending", "", System.currentTimeMillis(), binding.homeId)
    }

    override fun toString() = "NativeFileChatReview(redacted)"

    companion object {
        const val Action = "CanonicalCreate"
        private val localId = Regex("local-[a-f0-9]{64}")
        private val features = setOf("local-cli-create-v1", "durable-admission-v1", "event-replay-v1",
            "session-transcript-v1", MessengerFileProtocol.Capability)

        private fun requireSupport(binding: CanonicalRuntimeBinding) {
            if (!binding.target.url.startsWith("https://") || !binding.capabilities.containsAll(features) ||
                "gui" !in binding.createSources || !binding.createParameters.containsAll(setOf("request_id", "source"))) {
                throw CanonicalNotSupported()
            }
        }

        fun prepare(binding: CanonicalRuntimeBinding, generation: Long): NativeFileChatReview {
            requireSupport(binding)
            return NativeFileChatReview(binding, generation)
        }

        fun created(binding: CanonicalRuntimeBinding, result: JsonObject): CanonicalSessionSnapshot {
            val id = (result["session_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?.takeIf(localId::matches) ?: throw GatewayProtocolException()
            val snapshot = CanonicalSessionProtocol.snapshot(result, binding, id)
            if (snapshot.reportedStoredId != id || snapshot.reportedRunning || snapshot.messageCount != 0L ||
                snapshot.approvalRows.isNotEmpty() || result["pending"] != JsonArray(emptyList()) ||
                snapshot.queueHeld || result["open_requests"]?.let { it != JsonArray(emptyList()) } == true) {
                throw CanonicalReviewChanged()
            }
            return snapshot
        }

        /** Never synthesize a history entry or reuse a redirected, ambiguous or API-owned chat. */
        fun exactHistory(id: String, rows: List<RemoteSession>): RemoteSession? =
            rows.singleOrNull { it.id == id }?.takeIf {
                localId.matches(id) && it.source in setOf("local", "gui", "desktop")
            }
    }
}
