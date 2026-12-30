package org.hermesmobile.app.data

import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal enum class BrowserReviewChoice(val wire: String) {
    AllowOnce("allow_once"), Deny("deny")
}

internal class BrowserReview(
    val owner: CanonicalFeedOwner,
    val id: String,
    val order: BrowserOrder,
    val destination: String,
    internal val body: JsonObject,
    private val deadline: Long,
    val sequence: Int,
    val preview: BrowserReviewPreview?,
    val lease: BrowserLease? = null
) {
    fun fresh(elapsed: Long) = elapsed in 0 until deadline
    fun remainingMs(elapsed: Long) = if (fresh(elapsed)) deadline - elapsed else 0L
    fun matches(current: CanonicalFeedOwner, timeline: BrowserTimeline): Boolean {
        val event = timeline.latest?.takeIf { it.step == BrowserStep.Review } ?: return false
        return timeline.canControl && lease == timeline.lease && owner == current && sequence == event.sequence && order == event.order &&
            body["run_id"] == JsonPrimitive(timeline.runId) &&
            body["revision"] == JsonPrimitive(checkNotNull(event.revision))
    }
    fun same(other: BrowserReview?) = other != null && owner == other.owner && sequence == other.sequence &&
        lease == other.lease && body == other.body
    override fun toString() = "BrowserReview(redacted)"
}

internal object BrowserReviewProtocol {
    const val Read = "plugin.signal-grove-browser-lab.review"
    const val Decide = "plugin.signal-grove-browser-lab.decide"
    private val Id = Regex("[a-f0-9]{32}")
    private const val MaxLifetime = 60_000L

    fun query(owner: CanonicalFeedOwner, timeline: BrowserTimeline) = buildJsonObject {
        require(timeline.canControl)
        val review = timeline.latest?.takeIf { it.step == BrowserStep.Review }
        put("session_id", owner.sessionId)
        put("profile", owner.target.profile)
        put("run_id", timeline.runId)
        put("revision", checkNotNull(review?.revision))
        put("preview", true)
    }

    fun read(result: JsonObject, owner: CanonicalFeedOwner, timeline: BrowserTimeline, elapsed: Long): BrowserReview? {
        require(timeline.canControl)
        require(result.keys - "preview" == setOf("version", "server_ms", "review") && result["version"] == JsonPrimitive(1))
        val raw = result["review"]
        if (raw == JsonNull) return null
        val row = raw as? JsonObject ?: error("Invalid browser review")
        require(row.keys == setOf("id", "run_id", "session_id", "profile", "revision", "operation",
            "destination", "order", "expires_ms"))
        val id = CanonicalFeedEvent.text(row, "id", 32).also { require(Id.matches(it)) }
        val event = timeline.latest?.takeIf { it.step == BrowserStep.Review } ?: error("No witnessed review")
        require(row["run_id"] == JsonPrimitive(timeline.runId) && row["session_id"] == JsonPrimitive(owner.sessionId) &&
            row["profile"] == JsonPrimitive(owner.target.profile) && row["revision"] == JsonPrimitive(checkNotNull(event.revision)) &&
            row["operation"] == JsonPrimitive("save_order"))
        val order = BrowserTimelineProtocol.fields(row["order"] as? JsonObject ?: error("Invalid order"))
        require(order == event.order)
        val destination = CanonicalFeedEvent.text(row, "destination", 200)
        val url = checkNotNull(destination.toHttpUrlOrNull())
        require(url.scheme == "http" && url.host == "127.0.0.1" && url.username.isEmpty() &&
            url.password.isEmpty() && url.query == null && url.fragment == null &&
            url.encodedPath == "/lab/" + timeline.runId + "/save" && url.toString() == destination)
        val remaining = CanonicalFeedEvent.number(row, "expires_ms") - CanonicalFeedEvent.number(result, "server_ms")
        if (remaining <= 0) return null
        require(remaining <= MaxLifetime && elapsed in 0 until (Long.MAX_VALUE - remaining))
        val preview = BrowserReviewPreview.read(result["preview"], row, event.sequence)
        return BrowserReview(owner, id, order, destination, row, elapsed + remaining, event.sequence, preview, timeline.lease)
    }

    fun decide(review: BrowserReview, choice: BrowserReviewChoice) = buildJsonObject {
        put("session_id", review.owner.sessionId)
        put("profile", review.owner.target.profile)
        put("review", review.body)
        put("choice", choice.wire)
        review.lease?.let {
            require(it.status == BrowserLeaseStatus.Held)
            put("generation", it.generation)
        }
    }

    fun recorded(result: JsonObject): Boolean {
        require(result.keys == setOf("version", "status") && result["version"] == JsonPrimitive(1))
        return when (result["status"]) {
            JsonPrimitive("recorded") -> true
            JsonPrimitive("expired"), JsonPrimitive("changed"), JsonPrimitive("decided"), JsonPrimitive("invalid") -> false
            else -> error("Unknown browser decision status")
        }
    }
}
