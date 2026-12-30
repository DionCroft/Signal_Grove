package org.hermesmobile.app.data

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.CRC32
import kotlinx.serialization.json.*

/** A single in-memory lab screenshot. It is never part of the order or the decision payload. */
internal class BrowserReviewPreview private constructor(
    val reviewId: String,
    val sequence: Int,
    val sha256: String,
    private val bytes: ByteArray
) {
    val width get() = Width
    val height get() = Height
    val size get() = bytes.size

    internal fun <T> decode(reader: (ByteArray) -> T): T = reader(bytes)
    override fun toString() = "BrowserReviewPreview(redacted)"

    companion object {
        private const val Width = 480
        private const val Height = 192
        private const val MaxBytes = 24_576
        private val fields = setOf("version", "review_id", "run_id", "session_id", "profile", "revision",
            "sequence", "mime", "width", "height", "sha256", "data")

        /** Compare with the already validated typed offer and the review event in this viewer. */
        fun read(value: JsonElement?, offer: JsonObject, sequence: Int): BrowserReviewPreview? {
            val image = value as? JsonObject ?: return null
            if (image.keys != fields || image["version"] != JsonPrimitive(1) ||
                image["review_id"] != offer["id"] || image["run_id"] != offer["run_id"] ||
                image["session_id"] != offer["session_id"] || image["profile"] != offer["profile"] ||
                image["revision"] != offer["revision"] || image["sequence"] != JsonPrimitive(sequence) ||
                image["mime"] != JsonPrimitive("image/png") || image["width"] != JsonPrimitive(Width) ||
                image["height"] != JsonPrimitive(Height)) return null

            val encoded = (image["data"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            if (encoded.length !in 4..(MaxBytes / 3 * 4) || encoded.length % 4 != 0) return null
            val bytes = try {
                Base64.getDecoder().decode(encoded)
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (bytes.size > MaxBytes || Base64.getEncoder().encodeToString(bytes) != encoded) return null
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
                (it.toInt() and 255).toString(16).padStart(2, '0')
            }
            if (image["sha256"] != JsonPrimitive(digest) || !isStillPng(bytes)) return null
            return BrowserReviewPreview(offer.getValue("id").jsonPrimitive.content, sequence, digest, bytes)
        }

        // The isolated Chromium capture is an 8-bit, non-interlaced RGB or RGBA PNG.
        // Check the bounded container before handing any bytes to the platform raster decoder.
        private fun isStillPng(bytes: ByteArray): Boolean {
            if (!CanonicalTranscriptImage.hasMimeSignature("image/png", bytes)) return false
            val input = ByteBuffer.wrap(bytes)
            input.position(8)
            val crc = CRC32()
            var pixels = false
            while (input.remaining() >= 12) {
                val length = input.int
                val tagOffset = input.position()
                if (length !in 0..(input.remaining() - 8)) return false
                val tag = String(bytes, tagOffset, 4, Charsets.US_ASCII)
                if (tagOffset == 12 && tag != "IHDR") return false
                crc.reset()
                crc.update(bytes, tagOffset, length + 4)
                input.position(tagOffset + 4 + length)
                if (input.int != crc.value.toInt()) return false
                when (tag) {
                    "IHDR" -> if (tagOffset != 12 || length != 13 || input.getInt(16) != Width ||
                        input.getInt(20) != Height || bytes[24].toInt() != 8 || bytes[25].toInt() !in setOf(2, 6) ||
                        bytes[26].toInt() != 0 || bytes[27].toInt() != 0 || bytes[28].toInt() != 0) return false
                    "IDAT" -> if (length > 0) pixels = true
                    "IEND" -> return length == 0 && pixels && !input.hasRemaining()
                    "sRGB", "gAMA", "cHRM", "pHYs" -> if (pixels) return false
                    else -> return false
                }
            }
            return false
        }
    }
}
