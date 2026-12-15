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
    val timestampMillis: Long? = null,
    val deliveryRead: CanonicalDeliveryRead? = null,
    val attachmentsUnavailable: Boolean = false
) {
    override fun toString() = "CanonicalTranscriptMessage(redacted)"
}

internal class CanonicalTranscriptPage(
    val messages: List<CanonicalTranscriptMessage>,
    val nextCursor: String?,
    val reset: Boolean,
    val projectedRowCount: Int = messages.size,
    val readIds: Set<String> = emptySet()
) {
    override fun toString() = "CanonicalTranscriptPage(redacted)"

    companion object {
        const val Limit = 20
        const val DeliveryCapability = "session-delivery-identity-v1"
        const val PrivateNotesCapability = "session-private-notes-v1"
        private val deliveryIdPattern = Regex("[a-f0-9]{64}")

        fun parse(
            result: JsonObject,
            sessionId: String,
            requestedCursor: String?,
            withDeliveryIdentity: Boolean = false,
            order: TranscriptOrder = TranscriptOrder.Latest,
            withMedia: Boolean = false,
            playableMediaOwner: CanonicalFeedOwner? = null,
            pictureOwner: CanonicalFeedOwner? = null,
            privateNoteOwner: CanonicalFeedOwner? = null,
            documentOwner: CanonicalFeedOwner? = null
        ): CanonicalTranscriptPage {
            val mediaOwner = playableMediaOwner ?: pictureOwner ?: documentOwner
            if (result["session_id"] != JsonPrimitive(sessionId) ||
                (privateNoteOwner != null && (!withDeliveryIdentity || privateNoteOwner.sessionId != sessionId ||
                    !privateNoteOwner.target.url.startsWith("https://") ||
                    (mediaOwner != null && mediaOwner != privateNoteOwner))) ||
                (mediaOwner != null && (mediaOwner.sessionId != sessionId ||
                    !withDeliveryIdentity || order != TranscriptOrder.Latest)) ||
                (documentOwner != null && (!documentOwner.target.url.startsWith("https://") || mediaOwner != documentOwner)) ||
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
            val reads = if (privateNoteOwner != null && "delivery_reads" in result)
                CanonicalDeliveryRead.ids(result["delivery_reads"]) else null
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
                    // Private notes are negotiated text deliveries. A note ID never grants
                    // access to a scheduled clip, picture or inline payload.
                    val privateNote = privateNoteOwner != null && delivery["kind"] == JsonPrimitive("private") &&
                        "playable_media" !in row && "scheduled_images" !in row && "media" !in row &&
                        "scheduled_documents" !in row
                    if (role != TranscriptRole.Activity || delivery.keys != setOf("kind", "id") ||
                        (!privateNote && delivery["kind"] != JsonPrimitive("scheduled")) || id == null ||
                        !deliveryIdPattern.matches(id) || !deliveryIds.add(id)
                    ) throw GatewayProtocolException()
                    id
                } else null
                // Hermes can supply a redacted display override. Honor even an empty override.
                val valueToShow = if (role == TranscriptRole.Assistant && "display_content" in row)
                    row["display_content"] else row["text"]
                val text = (valueToShow as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                    .filter { it == '\n' || it == '\t' || !it.isISOControl() }
                val inline = images[index].orEmpty()
                val offers = if (mediaOwner == null) emptyList() else CanonicalCompletionMedia.projectOffers(
                    mediaOwner, row, deliveryId, includePlayableMedia = playableMediaOwner != null,
                    includePictures = pictureOwner != null, includeDocuments = documentOwner != null
                )
                if (text.isBlank()) {
                    // An explicit empty display override is redaction. Never reveal that assistant's media.
                    if (role == TranscriptRole.Assistant && "display_content" in row) return@mapIndexedNotNull null
                    // Accept a missing caption only for verified, negotiated foreground media.
                    // A blank delivery without a usable offer must not advance the inbox cursor.
                    if (deliveryId != null && offers.isNullOrEmpty()) throw GatewayProtocolException()
                    if (inline.isEmpty() && offers.isNullOrEmpty()) return@mapIndexedNotNull null
                }
                val clip = text.take(32_768).trimEnd(Char::isHighSurrogate)
                val trimmedByHermes = row["truncated"]?.let(::flag) ?: false
                CanonicalTranscriptMessage(
                    role, clip, trimmedByHermes || clip.length < text.length, deliveryId, inline, offers.orEmpty(),
                    timestampMillis = (row["timestamp"] as? JsonPrimitive)?.takeUnless { it.isString }
                        ?.doubleOrNull?.takeIf { it in 1.0..253402300799.0 }?.let { (it * 1_000).toLong() },
                    deliveryRead = if (privateNoteOwner != null && reads != null && deliveryId != null && rowId != null)
                        CanonicalDeliveryRead(privateNoteOwner, deliveryId, rowId, deliveryId in reads) else null,
                    attachmentsUnavailable = offers == null
                )
            }
            if (order == TranscriptOrder.Latest && reads != null && !deliveryIds.containsAll(reads))
                throw GatewayProtocolException()
            return CanonicalTranscriptPage(messages, cursor, reset, rows.size, reads.orEmpty())
        }

        private fun flag(value: kotlinx.serialization.json.JsonElement?): Boolean = when (value) {
            JsonPrimitive(true) -> true
            JsonPrimitive(false) -> false
            else -> throw GatewayProtocolException()
        }
    }
}
