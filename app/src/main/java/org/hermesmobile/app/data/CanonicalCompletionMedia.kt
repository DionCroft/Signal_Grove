package org.hermesmobile.app.data

import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import org.hermesmobile.app.network.CanonicalReplyVoiceProtocol
import org.hermesmobile.app.network.GatewayProtocolException
import org.hermesmobile.app.network.SharedAdmissionReference

internal enum class CanonicalCompletionMediaKind(val wire: String, val mimeType: String, val minBytes: Int, val maxBytes: Int) {
    Audio("audio", "audio/wav", 44, 2 * 1024 * 1024),
    Video("video", "video/mp4", 16, 16 * 1024 * 1024),
    Png("image", "image/png", 1, CanonicalTranscriptImage.MaxImageBytes),
    Jpeg("image", "image/jpeg", 1, CanonicalTranscriptImage.MaxImageBytes),
    Webp("image", "image/webp", 1, CanonicalTranscriptImage.MaxImageBytes),
    Pdf("document", "application/pdf", 12, 16 * 1024 * 1024),
    Text("document", "text/plain", 1, 1 * 1024 * 1024),
    Csv("document", "text/csv", 1, 1 * 1024 * 1024),
    Markdown("document", "text/markdown", 1, 1 * 1024 * 1024),
    Json("document", "application/json", 1, 1 * 1024 * 1024),
    Docx("document", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", 22, 16 * 1024 * 1024),
    Xlsx("document", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", 22, 16 * 1024 * 1024),
    Pptx("document", "application/vnd.openxmlformats-officedocument.presentationml.presentation", 22, 16 * 1024 * 1024),
    Odt("document", "application/vnd.oasis.opendocument.text", 22, 16 * 1024 * 1024),
    Ods("document", "application/vnd.oasis.opendocument.spreadsheet", 22, 16 * 1024 * 1024),
    Odp("document", "application/vnd.oasis.opendocument.presentation", 22, 16 * 1024 * 1024),
    Zip("document", "application/zip", 22, 16 * 1024 * 1024);

    val isDocument: Boolean get() = wire == "document"

    val isPicture: Boolean get() = wire == "image"
}

/** An authenticated scheduled attachment or explicit reply voice note. Parsing requests no bytes. */
internal class CanonicalCompletionMedia private constructor(
    val owner: CanonicalFeedOwner,
    val deliveryId: String,
    val id: String,
    val kind: CanonicalCompletionMediaKind,
    val sizeBytes: Int,
    val sha256: String,
    val replyVoiceAdmissionId: String?
) {
    val mimeType: String get() = kind.mimeType
    val isReplyVoice: Boolean get() = replyVoiceAdmissionId != null

    fun startTransfer(currentOwner: CanonicalFeedOwner): CanonicalCompletionMediaTransfer =
        CanonicalVerifiedCompletionMedia.Transfer.start(this, currentOwner)

    override fun toString() = "CanonicalCompletionMedia(redacted)"

    companion object {
        const val Capability = "session-completion-media-v1"
        const val IncludeParameter = "include_playable_media"
        const val ReadMethod = "session.media.read"
        const val PictureCapability = "session-scheduled-images-v1"
        const val IncludePictures = "include_scheduled_images"
        const val ReadPicture = "session.image.read"
        const val DocumentCapability = "session-scheduled-documents-v1"
        const val IncludeDocuments = "include_scheduled_documents"
        const val ReadDocument = "session.document.read"
        val RangeMethods = setOf(ReadMethod, ReadPicture, ReadDocument)
        const val MaxChunkBytes = 128 * 1024
        private const val MaxPerDelivery = 2
        private val digestPattern = Regex("[a-f0-9]{64}")
        private val descriptorFields = setOf("kind", "id", "mime_type", "size_bytes", "sha256")

        /** Call only on the foreground transcript negotiated for this owner, with its already-validated delivery ID. */
        fun offersForRow(
            owner: CanonicalFeedOwner, row: JsonObject, deliveryId: String?,
            includePlayableMedia: Boolean = true, includePictures: Boolean = false, includeDocuments: Boolean = false
        ): List<CanonicalCompletionMedia> =
            projectOffers(owner, row, deliveryId, includePlayableMedia, includePictures, includeDocuments).orEmpty()

        /** Null means an authenticated scheduled row had an invalid negotiated attachment batch.
         * Missing, empty and unnegotiated fields reveal nothing. Never expose a rejected sibling.
         */
        fun projectOffers(
            owner: CanonicalFeedOwner, row: JsonObject, deliveryId: String?,
            includePlayableMedia: Boolean, includePictures: Boolean, includeDocuments: Boolean
        ): List<CanonicalCompletionMedia>? {
            if (deliveryId == null || !digestPattern.matches(deliveryId) ||
                row["row_kind"] != JsonPrimitive("message") || row["role"] != JsonPrimitive("user") ||
                row["display_kind"] != JsonPrimitive(HermesInternalNotificationKind) ||
                row["row_id"].transcriptRowId() == null
            ) return emptyList()
            val delivery = row["delivery"] as? JsonObject ?: return emptyList()
            if (delivery.keys != setOf("kind", "id") || delivery["kind"] != JsonPrimitive("scheduled") ||
                delivery["id"] != JsonPrimitive(deliveryId)
            ) return emptyList()
            val playable = if (includePlayableMedia) {
                parseOffers(owner, deliveryId, row, "playable_media", picture = false) ?: return null
            } else emptyList()
            val pictures = if (includePictures) {
                parseOffers(owner, deliveryId, row, "scheduled_images", picture = true) ?: return null
            } else emptyList()
            val documents = if (includeDocuments && owner.target.url.startsWith("https://")) {
                parseOffers(owner, deliveryId, row, "scheduled_documents", picture = false, document = true)
                    ?: return null
            } else emptyList()
            val offers = playable + pictures + documents
            return offers.takeIf {
                it.size <= MaxPerDelivery && it.map { offer -> offer.id }.distinct().size == it.size
            }
        }

        fun replyVoiceOffer(
            owner: CanonicalFeedOwner, admission: SharedAdmissionReference, delivery: JsonObject
        ): CanonicalCompletionMedia? {
            if (!CanonicalReplyVoiceProtocol.supports(admission) || delivery.keys != setOf("kind", "id", "attachment") ||
                delivery["kind"] != JsonPrimitive("reply_voice")
            ) return null
            val deliveryId = delivery.string("id")?.takeIf(digestPattern::matches) ?: return null
            val descriptor = delivery["attachment"] as? JsonObject ?: return null
            return parseDescriptor(owner, deliveryId, descriptor, CanonicalCompletionMediaKind.Audio, admission.id)
        }

        private fun parseOffers(
            owner: CanonicalFeedOwner, deliveryId: String, row: JsonObject, field: String, picture: Boolean,
            document: Boolean = false
        ): List<CanonicalCompletionMedia>? {
            val raw = row[field] ?: return emptyList()
            val descriptors = raw as? JsonArray ?: return null
            if (descriptors.size > MaxPerDelivery) return null
            return descriptors.map { element ->
                val descriptor = element as? JsonObject ?: return null
                val kind = CanonicalCompletionMediaKind.entries.singleOrNull {
                    it.isPicture == picture && it.isDocument == document && descriptor["mime_type"] == JsonPrimitive(it.mimeType)
                } ?: return null
                parseDescriptor(owner, deliveryId, descriptor, kind) ?: return null
            }
        }

        private fun parseDescriptor(
            owner: CanonicalFeedOwner, deliveryId: String, descriptor: JsonObject,
            kind: CanonicalCompletionMediaKind, replyVoiceAdmissionId: String? = null
        ): CanonicalCompletionMedia? {
            if (descriptor.keys != descriptorFields || descriptor["kind"] != JsonPrimitive(kind.wire) ||
                descriptor["mime_type"] != JsonPrimitive(kind.mimeType)
            ) return null
            val id = descriptor.string("id")?.takeIf(digestPattern::matches) ?: return null
            val digest = descriptor.string("sha256")?.takeIf(digestPattern::matches) ?: return null
            val size = descriptor.int("size_bytes")?.takeIf { it in kind.minBytes..kind.maxBytes } ?: return null
            return CanonicalCompletionMedia(owner, deliveryId, id, kind, size, digest, replyVoiceAdmissionId)
        }
    }
}

/** Validated data for one player. No URI, path, raw byte access, or persistent staging. */
internal class CanonicalVerifiedCompletionMedia private constructor(
    val offer: CanonicalCompletionMedia,
    private var bytes: ByteArray?
) : AutoCloseable {
    val sizeBytes: Int get() = offer.sizeBytes

    @Synchronized
    fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        require(position >= 0 && offset in 0..buffer.size && size in 0..(buffer.size - offset))
        if (size == 0) return 0
        val source = bytes ?: return -1
        if (position >= source.size) return -1
        val start = position.toInt()
        val count = minOf(size, source.size - start)
        source.copyInto(buffer, offset, start, start + count)
        return count
    }

    @Synchronized
    override fun close() {
        bytes?.fill(0)
        bytes = null
    }

    companion object {
        internal fun restoreRetained(offer: CanonicalCompletionMedia, bytes: ByteArray): CanonicalVerifiedCompletionMedia {
            if (bytes.size != offer.sizeBytes || !validCompletedPayload(offer, bytes)) {
                bytes.fill(0)
                throw GatewayProtocolException()
            }
            return CanonicalVerifiedCompletionMedia(offer, bytes)
        }
    }

    override fun toString() = "CanonicalVerifiedCompletionMedia(redacted)"

    internal class Transfer private constructor(private val offer: CanonicalCompletionMedia) : AutoCloseable {
        private var bytes: ByteArray? = ByteArray(offer.sizeBytes)
        private var offset = 0
        private var pending: Read? = null

        /** Single outstanding request. On failure or cancellation the caller closes the transfer. */
        @Synchronized
        fun nextRequest(currentOwner: CanonicalFeedOwner): Read? {
            val payload = requireActive(currentOwner)
            if (pending != null) reject()
            if (offset == payload.size) return null
            return Read(offer, offset, minOf(CanonicalCompletionMedia.MaxChunkBytes, payload.size - offset))
                .also { pending = it }
        }

        @Synchronized
        fun accept(currentOwner: CanonicalFeedOwner, request: Read, response: JsonObject) {
            val payload = requireActive(currentOwner)
            if (pending !== request) reject()
            val chunk = decode(request, response) ?: reject()
            try {
                chunk.copyInto(payload, offset)
                offset += chunk.size
                pending = null
                if (offset == payload.size && !validCompletedPayload(offer, payload)) reject()
            } finally {
                chunk.fill(0)
            }
        }

        /** Transfer ownership once. Incomplete or rejected bytes never reach the player. */
        @Synchronized
        fun takeVerified(currentOwner: CanonicalFeedOwner): CanonicalVerifiedCompletionMedia? {
            val payload = requireActive(currentOwner)
            if (pending != null || offset != payload.size) return null
            bytes = null
            return CanonicalVerifiedCompletionMedia(offer, payload)
        }

        @Synchronized
        override fun close() {
            bytes?.fill(0)
            bytes = null
            pending = null
        }

        private fun requireActive(currentOwner: CanonicalFeedOwner): ByteArray {
            if (currentOwner != offer.owner) {
                close()
                throw CanonicalReviewChanged()
            }
            return bytes ?: throw IllegalStateException("The media transfer is closed.")
        }

        private fun reject(): Nothing {
            close()
            throw GatewayProtocolException()
        }

        override fun toString() = "CanonicalCompletionMediaTransfer(redacted)"

        internal class Read internal constructor(
            private val offer: CanonicalCompletionMedia,
            val offset: Int,
            val limit: Int
        ) {
            val method: String get() = when {
                offer.isReplyVoice -> CanonicalReplyVoiceProtocol.Read
                offer.kind.isPicture -> CanonicalCompletionMedia.ReadPicture
                offer.kind.isDocument -> CanonicalCompletionMedia.ReadDocument
                else -> CanonicalCompletionMedia.ReadMethod
            }

            val capability: String get() = when {
                offer.isReplyVoice -> CanonicalReplyVoiceProtocol.Capability
                offer.kind.isPicture -> CanonicalCompletionMedia.PictureCapability
                offer.kind.isDocument -> CanonicalCompletionMedia.DocumentCapability
                else -> CanonicalCompletionMedia.Capability
            }

            fun belongsTo(owner: CanonicalFeedOwner): Boolean = offer.owner == owner

            fun params(): JsonObject = buildJsonObject {
                put("session_id", offer.owner.sessionId)
                put("delivery_id", offer.deliveryId)
                put("attachment_id", offer.id)
                put("offset", offset)
                put("limit", limit)
            }

            override fun toString() = "CanonicalCompletionMediaRead(redacted)"

        }

        private fun decode(request: Read, response: JsonObject): ByteArray? {
            val limit = request.limit
            val next = request.offset + limit
            if (response.keys != replyFields ||
                response["session_id"] != JsonPrimitive(offer.owner.sessionId) ||
                response["delivery_id"] != JsonPrimitive(offer.deliveryId) ||
                response["attachment_id"] != JsonPrimitive(offer.id) ||
                response.int("offset") != request.offset || response.int("next_offset") != next ||
                response.int("total_bytes") != offer.sizeBytes ||
                response["done"] != JsonPrimitive(next == offer.sizeBytes)
            ) return null
            val encoded = response.string("content_base64")?.takeIf { it.length == ((limit + 2) / 3) * 4 }
                ?: return null
            val chunk = try {
                Base64.getDecoder().decode(encoded)
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (chunk.size != limit || Base64.getEncoder().encodeToString(chunk) != encoded) {
                chunk.fill(0)
                return null
            }
            return chunk
        }

        companion object {
            private val replyFields = setOf(
                "session_id", "delivery_id", "attachment_id", "offset", "next_offset",
                "total_bytes", "content_base64", "done"
            )

            internal fun start(offer: CanonicalCompletionMedia, currentOwner: CanonicalFeedOwner): Transfer {
                if (currentOwner != offer.owner) throw CanonicalReviewChanged()
                return Transfer(offer)
            }
        }
    }
}

internal typealias CanonicalCompletionMediaTransfer = CanonicalVerifiedCompletionMedia.Transfer
internal typealias CanonicalCompletionMediaRead = CanonicalVerifiedCompletionMedia.Transfer.Read

private fun JsonObject.string(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.int(key: String): Int? =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

private fun validCompletedPayload(offer: CanonicalCompletionMedia, bytes: ByteArray): Boolean {
    val expected = ByteArray(32) { offer.sha256.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    if (!MessageDigest.isEqual(expected, MessageDigest.getInstance("SHA-256").digest(bytes))) return false
    return when (offer.kind) {
        CanonicalCompletionMediaKind.Audio -> bytes.hasAscii(0, "RIFF") && bytes.hasAscii(8, "WAVE") &&
            bytes.uint32(4, littleEndian = true) == bytes.size.toLong() - 8
        CanonicalCompletionMediaKind.Video -> bytes.hasAscii(4, "ftyp") &&
            bytes.uint32(0, littleEndian = false) in 16L..bytes.size.toLong()
        CanonicalCompletionMediaKind.Png, CanonicalCompletionMediaKind.Jpeg,
        CanonicalCompletionMediaKind.Webp -> CanonicalTranscriptImage.hasMimeSignature(offer.mimeType, bytes)
        CanonicalCompletionMediaKind.Pdf -> (bytes.hasAscii(0, "%PDF-1.") || bytes.hasAscii(0, "%PDF-2.")) &&
            (maxOf(8, bytes.size - 1024)..bytes.size - 5).any { bytes.hasAscii(it, "%%EOF") }
        CanonicalCompletionMediaKind.Text, CanonicalCompletionMediaKind.Csv,
        CanonicalCompletionMediaKind.Markdown, CanonicalCompletionMediaKind.Json -> try {
            val chars = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes))
            chars.none { it.isISOControl() && it !in "\n\r\t" }
        } catch (_: java.nio.charset.CharacterCodingException) {
            false
        }
        // Opaque only. Archive structure is checked at the producer; the phone never expands it.
        CanonicalCompletionMediaKind.Docx, CanonicalCompletionMediaKind.Xlsx, CanonicalCompletionMediaKind.Pptx,
        CanonicalCompletionMediaKind.Odt, CanonicalCompletionMediaKind.Ods, CanonicalCompletionMediaKind.Odp,
        CanonicalCompletionMediaKind.Zip -> bytes.hasAscii(0, "PK\u0003\u0004")
    }
}

private fun ByteArray.hasAscii(offset: Int, marker: String): Boolean =
    marker.indices.all { this[offset + it].toInt() == marker[it].code }

private fun ByteArray.uint32(offset: Int, littleEndian: Boolean): Long {
    val indices = if (littleEndian) 3 downTo 0 else 0..3
    return indices.fold(0L) { number, index -> (number shl 8) or (this[offset + index].toLong() and 255) }
}
