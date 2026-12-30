package org.hermesmobile.app.data

import kotlinx.serialization.json.*

internal enum class BrowserLeaseStatus { Available, Busy, Held, Closed, StopOnly }

/** An observation on one socket. Never persisted, sent as an identity or transferred to another socket. */
internal data class BrowserLease(
    val status: BrowserLeaseStatus, val generation: Long, internal val connection: Any? = null
) {
    override fun toString() = "BrowserLease($status)"
}

internal object BrowserLeaseProtocol {
    const val Method = "plugin.signal-grove-browser-lab.lease"

    private fun JsonObjectBuilder.scope(owner: CanonicalFeedOwner, runId: String, operation: String) {
        put("session_id", owner.sessionId)
        put("profile", owner.target.profile)
        put("run_id", runId)
        put("operation", operation)
    }

    fun status(owner: CanonicalFeedOwner, runId: String) = buildJsonObject { scope(owner, runId, "status") }

    fun acquire(owner: CanonicalFeedOwner, timeline: BrowserTimeline) = buildJsonObject {
        val lease = requireNotNull(timeline.lease)
        require(lease.status == BrowserLeaseStatus.Available && lease.generation in 0 until Long.MAX_VALUE)
        require(timeline.latest?.step in setOf(BrowserStep.Review, BrowserStep.Paused))
        scope(owner, timeline.runId, "acquire")
        put("sequence", timeline.sequence)
        put("generation", lease.generation)
    }

    fun seal(review: BrowserReview) = buildJsonObject {
        val lease = requireNotNull(review.lease)
        require(lease.status == BrowserLeaseStatus.Held)
        scope(review.owner, review.body.getValue("run_id").jsonPrimitive.content, "seal")
        put("sequence", review.sequence)
        put("generation", lease.generation)
        put("review_id", review.id)
    }

    private fun generation(result: JsonObject): Long {
        require(result.keys == setOf("version", "status", "generation") && result["version"] == JsonPrimitive(1))
        return CanonicalFeedEvent.number(result, "generation").also {
            require(it >= 0 && result["generation"] == JsonPrimitive(it))
        }
    }

    fun read(result: JsonObject, connection: Any): BrowserLease {
        // A sealed decision stays closed. Only the issuing socket can still request Stop.
        if ("stop_only" in result) {
            require(result["status"] == JsonPrimitive("closed") && result["stop_only"] == JsonPrimitive(true))
            val epoch = generation(JsonObject(result - "stop_only"))
            require(epoch > 0)
            return BrowserLease(BrowserLeaseStatus.StopOnly, epoch, connection)
        }
        val epoch = generation(result)
        val status = when (result["status"]) {
            JsonPrimitive("available") -> BrowserLeaseStatus.Available
            JsonPrimitive("held") -> BrowserLeaseStatus.Held
            JsonPrimitive("busy") -> BrowserLeaseStatus.Busy
            JsonPrimitive("closed") -> BrowserLeaseStatus.Closed
            else -> error("Missing browser control status")
        }
        if (status == BrowserLeaseStatus.Held || status == BrowserLeaseStatus.Busy) require(epoch > 0)
        return BrowserLease(status, epoch, connection)
    }

    fun acquired(result: JsonObject, prior: BrowserLease): Boolean {
        require(prior.status == BrowserLeaseStatus.Available && prior.generation in 0 until Long.MAX_VALUE)
        val epoch = generation(result)
        return result["status"] == JsonPrimitive("held") && epoch == prior.generation + 1
    }

    fun sealed(result: JsonObject, prior: BrowserLease): Boolean {
        require(prior.status == BrowserLeaseStatus.Held)
        return generation(result) == prior.generation && result["status"] == JsonPrimitive("sealed")
    }
}
