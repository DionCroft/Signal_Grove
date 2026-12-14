package org.hermesmobile.app.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.doubleOrNull
import org.hermesmobile.app.network.GatewayProtocolException

internal const val HermesActivityChatRole = "hermes_activity"
internal const val HermesInternalNotificationKind = "internal_notification"

internal fun JsonElement?.transcriptRowId(): Long? =
    (this as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0L }

internal enum class TranscriptRole { User, Assistant, Activity }

internal enum class TranscriptOrder(val wire: String) {
    Latest("latest"),
    Oldest("oldest")
}

internal class CanonicalTranscriptMessage(
    val role: TranscriptRole,
    val text: String,
    val truncated: Boolean,
    val deliveryId: String? = null,
    val images: List<CanonicalTranscriptImage> = emptyList(),
    val completionMedia: List<CanonicalCompletionMedia> = emptyList(),
    val timestampMillis: Long? = null
) {
    override fun toString() = "CanonicalTranscriptMessage(redacted)"
}

internal class CanonicalTranscriptPage(
    val messages: List<CanonicalTranscriptMessage>,
    val nextCursor: String?,
    val reset: Boolean,
    val projectedRowCount: Int = messages.size
) {
    override fun toString() = "CanonicalTranscriptPage(redacted)"

    companion object {
        const val Limit = 20
        const val DeliveryCapability = "session-delivery-identity-v1"
        private val deliveryIdPattern = Regex("[a-f0-9]{64}")

        fun parse(
            result: JsonObject,
            sessionId: String,
            requestedCursor: String?,
            withDeliveryIdentity: Boolean = false,
            order: TranscriptOrder = TranscriptOrder.Latest,
            withMedia: Boolean = false,
            playableMediaOwner: CanonicalFeedOwner? = null,
            pictureOwner: CanonicalFeedOwner? = null
        ): CanonicalTranscriptPage {
            val mediaOwner = playableMediaOwner ?: pictureOwner
            if (result["session_id"] != JsonPrimitive(sessionId) ||
                (mediaOwner != null && (mediaOwner.sessionId != sessionId ||
                    !withDeliveryIdentity || order != TranscriptOrder.Latest)) ||
                (playableMediaOwner != null && pictureOwner != null && playableMediaOwner != pictureOwner)
            ) throw GatewayProtocolException()
            val reset = flag(result["reset"])
            val cursor = when (val raw = result["next_cursor"]) {
                JsonNull -> null
                is JsonPrimitive -> raw.takeIf {
                    it.isString && it.content.isNotBlank() && it.content.length <= 1024 &&
                        it.content.none(Char::isISOControl)
                }?.content ?: throw GatewayProtocolException()
                else -> throw GatewayProtocolException()
            }
            val rows = result["rows"] as? JsonArray ?: throw GatewayProtocolException()
            if (rows.size > Limit + 64) throw GatewayProtocolException()
            when (order) {
                TranscriptOrder.Latest -> if (!reset && cursor != null && cursor == requestedCursor) {
                    throw GatewayProtocolException()
                }
                TranscriptOrder.Oldest -> if (cursor == null || (cursor == requestedCursor && rows.isNotEmpty())) {
                    throw GatewayProtocolException()
                }
            }
            val images = if (withMedia && order == TranscriptOrder.Latest)
                CanonicalTranscriptImage.pageImages(rows) else emptyMap()
            val deliveryIds = mutableSetOf<String>()
            val messages = rows.mapIndexedNotNull { index, value ->
                val row = value as? JsonObject ?: throw GatewayProtocolException()
                if (row["row_kind"] != JsonPrimitive("message") ||
                    row["display_kind"] == JsonPrimitive("hidden")) return@mapIndexedNotNull null
                val rowId = row["row_id"].transcriptRowId()
                val role = when (row["role"]) {
                    JsonPrimitive("user") -> if (rowId != null &&
                        row["display_kind"] == JsonPrimitive(HermesInternalNotificationKind)
                    ) TranscriptRole.Activity else TranscriptRole.User
                    JsonPrimitive("assistant") -> TranscriptRole.Assistant
                    else -> return@mapIndexedNotNull null
                }
                val deliveryId = if (withDeliveryIdentity && "delivery" in row) {
                    val delivery = row["delivery"] as? JsonObject ?: throw GatewayProtocolException()
                    val id = (delivery["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    if (role != TranscriptRole.Activity || delivery.keys != setOf("kind", "id") ||
                        delivery["kind"] != JsonPrimitive("scheduled") || id == null ||
                        !deliveryIdPattern.matches(id) || !deliveryIds.add(id)
                    ) throw GatewayProtocolException()
                    id
                } else null
                // Hermes can supply a redacted display override. Honor even an empty override.
                val valueToShow = if (role == TranscriptRole.Assistant && "display_content" in row)
                    row["display_content"] else row["text"]
                val text = (valueToShow as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                    .filter { it == '\n' || it == '\t' || !it.isISOControl() }
                if (text.isBlank()) {
                    if (deliveryId != null) throw GatewayProtocolException()
                    return@mapIndexedNotNull null
                }
                val clip = text.take(32_768).trimEnd(Char::isHighSurrogate)
                val trimmedByHermes = row["truncated"]?.let(::flag) ?: false
                CanonicalTranscriptMessage(
                    role, clip, trimmedByHermes || clip.length < text.length, deliveryId, images[index].orEmpty(),
                    mediaOwner?.let {
                        CanonicalCompletionMedia.offersForRow(
                            it, row, deliveryId, includePlayableMedia = playableMediaOwner != null,
                            includePictures = pictureOwner != null
                        )
                    }.orEmpty(),
                    timestampMillis = (row["timestamp"] as? JsonPrimitive)?.takeUnless { it.isString }
                        ?.doubleOrNull?.takeIf { it in 1.0..253402300799.0 }?.let { (it * 1_000).toLong() }
                )
            }
            return CanonicalTranscriptPage(messages, cursor, reset, rows.size)
        }

        private fun flag(value: kotlinx.serialization.json.JsonElement?): Boolean = when (value) {
            JsonPrimitive(true) -> true
            JsonPrimitive(false) -> false
            else -> throw GatewayProtocolException()
        }
    }
}
