package org.hermesmobile.app.data

import kotlinx.serialization.json.*
import org.hermesmobile.app.network.CanonicalRuntimeBinding
import org.hermesmobile.app.network.GatewayProtocolException

/** Bound only from the authenticated transcript that offered this exact receipt protocol. */
internal class CanonicalDeliveryRead(
    val owner: CanonicalFeedOwner,
    val id: String,
    private val row: Long,
    val seen: Boolean
) {
    init {
        require(owner.target.url.startsWith("https://") && row > 0L && pattern.matches(id))
    }

    fun availableOn(binding: CanonicalRuntimeBinding, expected: CanonicalFeedOwner): Boolean =
        owner == expected && owner.target == binding.target && owner.homeId == binding.homeId &&
            owner.profileId == binding.profileId && owner.instanceId == binding.instanceId &&
            owner.authorityEpoch == binding.authorityEpoch &&
            binding.capabilities.containsAll(setOf("session-transcript-v1", CanonicalTranscriptPage.DeliveryCapability,
                CanonicalTranscriptPage.PrivateNotesCapability))

    fun request() = buildJsonObject {
        put("session_id", owner.sessionId)
        put("instance_id", owner.instanceId)
        put("authority_epoch", owner.authorityEpoch)
        put("delivery_id", id)
        put("row_id", row)
    }

    fun requireAcknowledgement(receipt: JsonObject) {
        if (receipt != JsonObject(request() + ("read" to JsonPrimitive(true)))) throw GatewayProtocolException()
    }

    override fun toString() = "CanonicalDeliveryRead(redacted)"

    companion object {
        // Twenty rows plus the bounded tool context and up to 32 earlier receipts per catch-up page.
        const val Limit = 116
        private val pattern = Regex("[0-9a-f]{64}")

        fun ids(value: JsonElement?): Set<String> {
            val ids = value as? JsonArray ?: throw GatewayProtocolException()
            if (ids.size > Limit) throw GatewayProtocolException()
            val unique = mutableSetOf<String>()
            for (item in ids) {
                val id = (item as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (id == null || !pattern.matches(id) || !unique.add(id)) throw GatewayProtocolException()
            }
            return unique
        }
    }
}
