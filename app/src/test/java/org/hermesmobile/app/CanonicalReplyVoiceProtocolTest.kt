package org.hermesmobile.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.hermesmobile.app.data.CanonicalCompletionMedia
import org.hermesmobile.app.data.CanonicalReviewChanged
import org.hermesmobile.app.network.CanonicalReplyVoiceProtocol
import org.hermesmobile.app.network.CanonicalReplyVoiceStatus
import org.hermesmobile.app.network.GatewayProtocolException
import org.hermesmobile.app.network.SharedAdmissionReference
import org.junit.Assert.*
import org.junit.Test

class CanonicalReplyVoiceProtocolTest {
    private val owner = CanonicalViewerFixtures.owner
    private val admission = SharedAdmissionReference("a".repeat(32), 7)
    private val deliveryId = "b".repeat(64)
    private val attachmentId = "c".repeat(64)
    private val wave = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray())
        putInt(40)
        put("WAVEfmt ".toByteArray())
        putInt(16)
        putShort(1)
        putShort(1)
        putInt(24_000)
        putInt(48_000)
        putShort(2)
        putShort(16)
        put("data".toByteArray())
        putInt(4)
        putInt(128)
    }.array()
    private val descriptor = buildJsonObject {
        put("kind", "audio")
        put("mime_type", "audio/wav")
        put("id", attachmentId)
        put("size_bytes", wave.size)
        put("sha256", MessageDigest.getInstance("SHA-256").digest(wave).joinToString("") { "%02x".format(it) })
    }

    private fun delivery(attachment: JsonObject = descriptor) = buildJsonObject {
        put("kind", "reply_voice")
        put("id", deliveryId)
        put("attachment", attachment)
    }

    private fun response(
        status: CanonicalReplyVoiceStatus,
        attached: JsonElement = if (status == CanonicalReplyVoiceStatus.Ready) delivery() else JsonNull
    ) = buildJsonObject {
        put("ref", buildJsonObject {
            put("session_id", owner.sessionId)
            put("profile_id", owner.profileId)
        })
        put("admission_id", admission.id)
        put("sequence", status.sequence)
        put("status", status.wire)
        put("delivery", attached)
    }

    @Test fun repliesBindToTheExactOwnerAndAdmissionWithoutSendingTextOrProviderFields() {
        val params = CanonicalReplyVoiceProtocol.params(owner, admission)
        assertEquals(mapOf("session_id" to JsonPrimitive(owner.sessionId), "admission_id" to JsonPrimitive(admission.id)), params)
        assertThrows(IllegalArgumentException::class.java) {
            CanonicalReplyVoiceProtocol.params(owner, admission.copy(id = "fixture/foreign"))
        }
        for (status in CanonicalReplyVoiceStatus.entries) {
            val parsed = CanonicalReplyVoiceProtocol.parse(owner, admission, response(status))
            assertEquals(admission, parsed.admission)
            assertEquals(status, parsed.status)
            if (status == CanonicalReplyVoiceStatus.Ready) {
                val offer = checkNotNull(parsed.offer)
                assertEquals(owner, offer.owner)
                assertEquals(deliveryId, offer.deliveryId)
                assertEquals(attachmentId, offer.id)
                assertEquals("audio/wav", offer.mimeType)
                assertTrue(offer.isReplyVoice)
                assertEquals(admission.id, offer.replyVoiceAdmissionId)
            } else assertNull(parsed.offer)
        }
    }

    @Test fun statesAndDescriptorsRejectForeignIdentityUnexpectedFieldsAndMalformedMedia() {
        val ready = response(CanonicalReplyVoiceStatus.Ready)
        val absent = response(CanonicalReplyVoiceStatus.Absent)
        val ref = (ready.getValue("ref") as JsonObject)
        val invalid = listOf(
            JsonObject(ready + ("ref" to JsonObject(ref + ("profile_id" to JsonPrimitive("other-profile"))))),
            JsonObject(ready + ("ref" to JsonObject(ref + ("session_id" to JsonPrimitive("other-session"))))),
            JsonObject(ready + ("ref" to JsonObject(ref + ("actor" to JsonPrimitive("unexpected owner label"))))),
            JsonObject(ready + ("admission_id" to JsonPrimitive("d".repeat(32)))),
            JsonObject(ready + ("provider" to JsonPrimitive("unexpected provider metadata"))),
            JsonObject(ready + ("sequence" to JsonPrimitive("2"))),
            JsonObject(ready + ("sequence" to JsonPrimitive(1))),
            JsonObject(absent - "delivery"),
            response(CanonicalReplyVoiceStatus.Ready, JsonNull),
            response(CanonicalReplyVoiceStatus.Generating, delivery()),
            response(CanonicalReplyVoiceStatus.Unavailable, delivery()),
            response(CanonicalReplyVoiceStatus.Ready, JsonObject(delivery() + ("kind" to JsonPrimitive("scheduled")))),
            response(CanonicalReplyVoiceStatus.Ready, JsonObject(delivery() + ("id" to JsonPrimitive("D".repeat(64))))),
            response(CanonicalReplyVoiceStatus.Ready, delivery(JsonObject(descriptor + ("id" to JsonPrimitive("bad"))))),
            response(CanonicalReplyVoiceStatus.Ready, delivery(JsonObject(descriptor + ("url" to JsonPrimitive("https://fixture.invalid/clip"))))),
            response(CanonicalReplyVoiceStatus.Ready, delivery(JsonObject(descriptor + ("mime_type" to JsonPrimitive("video/mp4"))))),
            response(CanonicalReplyVoiceStatus.Ready, delivery(JsonObject(descriptor + ("size_bytes" to JsonPrimitive(43))))),
            response(CanonicalReplyVoiceStatus.Ready, delivery(JsonObject(descriptor + ("size_bytes" to JsonPrimitive(2_097_153))))),
            response(CanonicalReplyVoiceStatus.Ready, delivery(JsonObject(descriptor + ("sha256" to JsonPrimitive("D".repeat(64))))))
        )
        for (raw in invalid) assertThrows(GatewayProtocolException::class.java) {
            CanonicalReplyVoiceProtocol.parse(owner, admission, raw)
        }
    }

    @Test fun waveformUsesOnlyTheAttachedReplyVoiceRangeAndRequiresFullVerification() {
        val response = response(CanonicalReplyVoiceStatus.Ready)
        val offer = checkNotNull(CanonicalReplyVoiceProtocol.parse(owner, admission, response).offer)
        assertThrows(CanonicalReviewChanged::class.java) {
            offer.startTransfer(owner.copy(sessionId = "other-session"))
        }
        val range = buildJsonObject {
            put("session_id", owner.sessionId)
            put("delivery_id", deliveryId)
            put("attachment_id", attachmentId)
            put("offset", 0)
            put("next_offset", wave.size)
            put("total_bytes", wave.size)
            put("done", true)
            put("content_base64", Base64.getEncoder().encodeToString(wave))
        }
        offer.startTransfer(owner).use { transfer ->
            val request = checkNotNull(transfer.nextRequest(owner))
            assertEquals(CanonicalReplyVoiceProtocol.Read, request.method)
            assertEquals(CanonicalReplyVoiceProtocol.Capability, request.capability)
            assertFalse(request.method in CanonicalCompletionMedia.RangeMethods)
            assertEquals(buildJsonObject {
                put("session_id", owner.sessionId)
                put("delivery_id", deliveryId)
                put("attachment_id", attachmentId)
                put("offset", 0)
                put("limit", wave.size)
            }, request.params())
            assertNull(transfer.takeVerified(owner))
            transfer.accept(owner, request, range)
            checkNotNull(transfer.takeVerified(owner)).use { media ->
                val bytes = ByteArray(wave.size)
                assertEquals(wave.size, media.readAt(0, bytes, 0, bytes.size))
                assertArrayEquals(wave, bytes)
            }
        }
        offer.startTransfer(owner).use { transfer ->
            val request = checkNotNull(transfer.nextRequest(owner))
            val corrupt = wave.copyOf().also { it[it.lastIndex] = 1 }
            val bad = JsonObject(range + ("content_base64" to JsonPrimitive(Base64.getEncoder().encodeToString(corrupt))))
            assertThrows(GatewayProtocolException::class.java) { transfer.accept(owner, request, bad) }
            assertThrows(IllegalStateException::class.java) { transfer.takeVerified(owner) }
        }
    }
}
