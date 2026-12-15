package org.hermesmobile.app

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.hermesmobile.app.data.CanonicalCompletionMedia
import org.hermesmobile.app.data.CanonicalReviewChanged
import org.hermesmobile.app.network.CanonicalReplyVoice
import org.hermesmobile.app.network.CanonicalReplyVoiceProtocol
import org.hermesmobile.app.network.CanonicalReplyVoiceStatus
import org.hermesmobile.app.network.GatewayProtocolException
import org.hermesmobile.app.network.SharedAdmissionReference
import org.hermesmobile.app.ui.ReplyVoiceSignals
import org.hermesmobile.app.ui.ReplyVoiceWords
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

    private fun confirmed(status: CanonicalReplyVoiceStatus) =
        CanonicalReplyVoiceProtocol.parse(owner, admission, response(status))

    @Test fun reopeningReusesTheBoundedReadAndNeverRearmsAnAlreadyReportedNote() = runTest {
        val signals = ReplyVoiceSignals(admission) { 1L }
        val calls = mutableListOf<Boolean>()
        val poll = launch(start = CoroutineStart.UNDISPATCHED) {
            signals.observe { generate ->
                calls += generate
                if (calls.size == 1) confirmed(CanonicalReplyVoiceStatus.Generating)
                else confirmed(CanonicalReplyVoiceStatus.Ready)
            }
        }
        signals.reopen()
        signals.observe { throw AssertionError("Reopen cannot start a parallel read") }
        poll.join()
        assertEquals(listOf(false, false), calls)
        assertEquals(ReplyVoiceWords.Ready, signals.feedback)
        signals.reopen()
        assertNull(signals.voice)
        assertEquals(ReplyVoiceWords.Checking, signals.feedback)
        signals.observe { calls += it; confirmed(CanonicalReplyVoiceStatus.Absent) }
        assertEquals(ReplyVoiceWords.Unconfirmed, signals.feedback)
        signals.generate()
        assertNull(signals.action)
        assertEquals(listOf(false, false, false), calls)
    }

    @Test fun aReadyNoteRecoveredOnASecondClientCannotBecomeANewGenerationAfterReopen() = runTest {
        val signals = ReplyVoiceSignals(admission) { 1L }
        signals.observe { assertFalse(it); confirmed(CanonicalReplyVoiceStatus.Ready) }
        signals.reopen()
        signals.observe { assertFalse(it); confirmed(CanonicalReplyVoiceStatus.Absent) }
        assertEquals(ReplyVoiceWords.Unconfirmed, signals.feedback)
        signals.generate()
        assertNull(signals.action)
    }

    @Test fun lostVoiceRequestShowsOnlyPhoneTimingAndChecksTheSameReplyWithoutRegenerating() = runTest {
        var clock = 5_000L
        val signals = ReplyVoiceSignals(admission) { clock }
        val calls = mutableListOf<Boolean>()
        signals.generate()
        signals.observe { calls += it; confirmed(CanonicalReplyVoiceStatus.Absent) }
        assertEquals(ReplyVoiceWords.Review, signals.feedback)
        assertNull(signals.timing())
        signals.generate()
        signals.generate()
        assertEquals(ReplyVoiceWords.Requesting, signals.feedback)
        assertNull(signals.voice)
        clock += 3_700
        assertEquals(ReplyVoiceWords.RequestAge to 3L, signals.timing())
        signals.observe { calls += it; throw IOException("response lost") }
        assertEquals(ReplyVoiceWords.Unconfirmed, signals.feedback)
        assertEquals(ReplyVoiceWords.RequestAge to 3L, signals.timing())
        signals.generate()
        signals.observe { throw AssertionError("No automatic retry") }
        signals.check()
        signals.observe { calls += it; confirmed(CanonicalReplyVoiceStatus.Absent) }
        assertEquals(ReplyVoiceWords.Unconfirmed, signals.feedback)
        signals.generate()
        assertNull(signals.action)
        signals.check()
        signals.observe { calls += it; confirmed(CanonicalReplyVoiceStatus.Ready) }
        assertEquals(ReplyVoiceWords.Ready, signals.feedback)
        assertEquals(admission, signals.voice?.admission)
        assertNotNull(signals.voice?.offer)
        assertNull(signals.timing())
        assertEquals(listOf(false, true, false, false), calls)
    }

    @Test fun onlyAnActualGenerationReportStartsItsClockAndALostPollKeepsHistoricalEvidence() = runTest {
        var clock = 10L
        val signals = ReplyVoiceSignals(admission) { clock }
        val calls = mutableListOf<Boolean>()
        signals.observe { confirmed(CanonicalReplyVoiceStatus.Absent) }
        signals.generate()
        val work = launch(start = CoroutineStart.UNDISPATCHED) {
            signals.observe { generate ->
                calls += generate
                if (generate) {
                    clock += 9_000
                    confirmed(CanonicalReplyVoiceStatus.Generating)
                } else throw IOException("poll lost")
            }
        }
        assertEquals(ReplyVoiceWords.Generating, signals.feedback)
        assertEquals(ReplyVoiceWords.ReportAge to 0L, signals.timing())
        signals.observe { throw AssertionError("Concurrent observer must not issue a request") }
        clock += 2_500
        work.join()
        assertEquals(ReplyVoiceWords.Unconfirmed, signals.feedback)
        assertEquals(ReplyVoiceWords.PreviousReportAge to 2L, signals.timing())
        signals.check()
        signals.observe { calls += it; confirmed(CanonicalReplyVoiceStatus.Unavailable) }
        assertEquals(ReplyVoiceWords.Unavailable, signals.feedback)
        assertNull(signals.timing())
        assertEquals(listOf(true, false, false), calls)
    }

    @Test fun openingDuringSomeoneElsesGenerationDoesOnlyBoundedStatusReads() = runTest {
        var clock = 5_000L
        val signals = ReplyVoiceSignals(admission) { clock }
        val calls = mutableListOf<Boolean>()
        signals.observe {
            calls += it
            clock += 2_500
            confirmed(CanonicalReplyVoiceStatus.Generating)
        }
        assertEquals(List(9) { false }, calls)
        assertNull(signals.action)
        clock += 90_000
        assertEquals(ReplyVoiceWords.ReportAge to 90L, signals.timing())
        signals.generate()
        signals.observe { throw AssertionError("Polling budget exhausted") }
        signals.check()
        signals.observe { calls += it; confirmed(CanonicalReplyVoiceStatus.Absent) }
        assertEquals(ReplyVoiceWords.Unconfirmed, signals.feedback)
        signals.generate()
        assertNull(signals.action)
        assertEquals(List(10) { false }, calls)
    }

    @Test fun cancellationAndForeignReportsCannotArmASecondGeneration() = runTest {
        val signals = ReplyVoiceSignals(admission) { 1L }
        signals.observe { confirmed(CanonicalReplyVoiceStatus.Absent) }
        signals.generate()
        val action = launch(start = CoroutineStart.UNDISPATCHED) {
            signals.observe {
                assertTrue(it)
                awaitCancellation()
            }
        }
        action.cancelAndJoin()
        assertEquals(ReplyVoiceWords.Unconfirmed, signals.feedback)
        signals.check()
        signals.observe {
            assertFalse(it)
            CanonicalReplyVoice(admission.copy(sequence = 8), CanonicalReplyVoiceStatus.Generating, null)
        }
        assertEquals(ReplyVoiceWords.Unconfirmed, signals.feedback)
        assertEquals(ReplyVoiceWords.RequestAge to 0L, signals.timing())
        signals.generate()
        assertNull(signals.action)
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
