package org.hermesmobile.app.data

import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** Bytes belong to one displayed transcript page. They are never represented as a URI. */
internal class CanonicalTranscriptImage private constructor(
    val id: String,
    val mimeType: String,
    private val bytes: ByteArray
) {
    fun <T> decode(reader: (ByteArray) -> T): T = reader(bytes)

    override fun toString() = "CanonicalTranscriptImage(redacted)"

    companion object {
        const val Capability = "session-inline-media-v1"
        const val MaxImageSide = 2048
        const val MaxImageBytes = 131_072
        private const val MaxMediaRows = 4
        private const val MaxPerRow = 2
        private const val MaxPerPage = 8
        private val allowedMimeTypes = setOf("image/png", "image/jpeg", "image/webp")
        private val idPattern = Regex("[a-f0-9]{64}")
        private val imageFields = setOf("kind", "id", "mime_type", "size_bytes", "content_base64")

        /** A malformed attachment cannot change or hide the already reviewed text on its page. */
        fun pageImages(rows: JsonArray): Map<Int, List<CanonicalTranscriptImage>> {
            val present = linkedMapOf<Int, List<CanonicalTranscriptImage>>()
            val ids = mutableSetOf<String>()
            val projectedRows = mutableSetOf<Long>()
            for ((index, value) in rows.withIndex()) {
                val row = value as? JsonObject ?: continue
                if ("media" !in row) continue
                val images = row["media"] as? JsonArray ?: return emptyMap()
                val rowId = row["row_id"].transcriptRowId()
                if (row["row_kind"] != JsonPrimitive("message") ||
                    row["role"] != JsonPrimitive("assistant") ||
                    row["display_kind"] == JsonPrimitive("hidden") ||
                    rowId == null || !projectedRows.add(rowId) ||
                    present.size >= MaxMediaRows || images.size !in 1..MaxPerRow ||
                    ids.size + images.size > MaxPerPage
                ) return emptyMap()
                present[index] = images.map { element ->
                    val image = parse(element as? JsonObject ?: return emptyMap()) ?: return emptyMap()
                    if (!ids.add(image.id)) return emptyMap()
                    image
                }
            }
            return present
        }

        private fun parse(raw: JsonObject): CanonicalTranscriptImage? {
            if (raw.keys != imageFields || raw["kind"] != JsonPrimitive("image")) return null
            val id = raw.string("id")?.takeIf(idPattern::matches) ?: return null
            val mime = raw.string("mime_type")?.takeIf(allowedMimeTypes::contains) ?: return null
            val size = (raw["size_bytes"] as? JsonPrimitive)?.takeUnless { it.isString }
                ?.intOrNull?.takeIf { it in 1..MaxImageBytes } ?: return null
            val encoded = raw.string("content_base64")?.takeIf { it.length == ((size + 2) / 3) * 4 }
                ?: return null
            val bytes = try {
                Base64.getDecoder().decode(encoded)
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (bytes.size != size || Base64.getEncoder().encodeToString(bytes) != encoded ||
                !hasMimeSignature(mime, bytes)) return null
            return CanonicalTranscriptImage(id, mime, bytes)
        }

        private fun JsonObject.string(key: String): String? =
            (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

        internal fun hasMimeSignature(mime: String, bytes: ByteArray): Boolean = when (mime) {
            "image/png" -> bytes.matchesAt(0, 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
            "image/jpeg" -> bytes.matchesAt(0, 0xff, 0xd8, 0xff)
            "image/webp" -> bytes.matchesAt(0, 0x52, 0x49, 0x46, 0x46) &&
                bytes.matchesAt(8, 0x57, 0x45, 0x42, 0x50)
            else -> false
        }

        private fun ByteArray.matchesAt(offset: Int, vararg signature: Int): Boolean =
            size >= offset + signature.size && signature.indices.all {
                (this[offset + it].toInt() and 0xff) == signature[it]
            }
    }
}
