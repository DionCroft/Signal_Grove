package org.hermesmobile.app.ui

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.hermesmobile.app.data.CanonicalCompletionMediaKind
import org.hermesmobile.app.data.CanonicalCompletionMedia
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.data.CanonicalVerifiedCompletionMedia
import org.hermesmobile.app.data.HermesInternalNotificationKind
import org.hermesmobile.app.data.ManagementTarget
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CanonicalCompletionDecoderDeviceTest {
    @Test fun validPcmExtractorLeavesTheVerifiedSourceAvailableToThePlayer() = runBlocking {
        for (pcm in listOf(wave(format = 1), wave(format = 1, sampleRate = 16_000, samples = 64_000))) {
            verified(pcm).use { asset ->
                assertTrue(completionDecoderSupports(asset))
                val read = ByteArray(pcm.size)
                assertEquals(pcm.size, asset.readAt(0, read, 0, read.size))
                assertArrayEquals(pcm, read)
            }
        }
    }

    @Test fun verifiedDigestAndWaveHeaderDoNotMakeAnUnsupportedTrackPlayable() = runBlocking {
        val unsupported = wave(format = 0x1234)
        verified(unsupported).use { asset ->
            assertFalse(completionDecoderSupports(asset))
        }
    }

    @Test fun realMuxedAvcAacVideosAllowBothOrdersAndRejectMp3() = runBlocking {
        val raw = InstrumentationRegistry.getInstrumentation().context.assets
            .open("canonical-aac-completion.synthetic.json").bufferedReader().use { it.readText() }
        val assets = Json.parseToJsonElement(raw).jsonObject
        val expectations = mapOf("avc-aac-lc.mp4" to true, "aac-lc-avc.mp4" to true, "avc-mp3.mp4" to false)
        for ((name, expected) in expectations) {
            val bytes = Base64.getDecoder().decode(assets.getValue(name).jsonPrimitive.content)
            verified(bytes, CanonicalCompletionMediaKind.Video).use { asset ->
                assertEquals(name, expected, completionDecoderSupports(asset))
                val read = ByteArray(bytes.size)
                assertEquals(read.size, asset.readAt(0L, read, 0, read.size))
                assertArrayEquals(bytes, read)
            }
        }
    }

    @Test fun verifiedMuxedAacProducesNonSilentPcm() = runBlocking {
        val raw = InstrumentationRegistry.getInstrumentation().context.assets
            .open("canonical-aac-completion.synthetic.json").bufferedReader().use { it.readText() }
        val video = Base64.getDecoder().decode(
            Json.parseToJsonElement(raw).jsonObject.getValue("avc-aac-lc.mp4").jsonPrimitive.content
        )
        verified(video, CanonicalCompletionMediaKind.Video).use { asset ->
            assertTrue(completionDecoderSupports(asset))
            val extractor = MediaExtractor()
            val source = BorrowedCompletionSource(asset) { true }
            try {
                extractor.setDataSource(source)
                val audio = (0 until extractor.trackCount).single {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC
                }
                extractor.selectTrack(audio)
                val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                try {
                    codec.configure(extractor.getTrackFormat(audio), null, null, 0)
                    codec.start()
                    assertTrue("The AAC sine fixture should produce non-silent PCM", hasNonSilentPcm(extractor, codec))
                } finally {
                    codec.release()
                }
            } finally {
                extractor.release()
                source.close()
            }
        }
    }

    private fun hasNonSilentPcm(extractor: MediaExtractor, codec: MediaCodec): Boolean {
        val info = MediaCodec.BufferInfo()
        val deadline = System.nanoTime() + 3_000_000_000L
        var inputDone = false
        while (System.nanoTime() < deadline) {
            if (!inputDone) {
                val index = codec.dequeueInputBuffer(5_000)
                if (index >= 0) {
                    val input = checkNotNull(codec.getInputBuffer(index))
                    input.clear()
                    val size = extractor.readSampleData(input, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val output = codec.dequeueOutputBuffer(info, 5_000)
            if (output >= 0) {
                val pcm = checkNotNull(codec.getOutputBuffer(output))
                val nonZero = (info.offset until info.offset + info.size).any { pcm.get(it) != 0.toByte() }
                codec.releaseOutputBuffer(output, false)
                if (nonZero) return true
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return false
            }
        }
        return false
    }

    private fun wave(format: Int, sampleRate: Int = 8_000, samples: Int = 1_600): ByteArray {
        val dataSize = samples * 2
        return ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + dataSize)
            .put("WAVEfmt ".toByteArray(Charsets.US_ASCII)).putInt(16)
            .putShort(format.toShort()).putShort(1).putInt(sampleRate).putInt(sampleRate * 2)
            .putShort(2).putShort(16)
            .put("data".toByteArray(Charsets.US_ASCII)).putInt(dataSize)
            .array()
    }

    private fun verified(
        bytes: ByteArray, kind: CanonicalCompletionMediaKind = CanonicalCompletionMediaKind.Audio
    ): CanonicalVerifiedCompletionMedia {
        val delivery = "a".repeat(64)
        val attachment = "b".repeat(64)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val owner = CanonicalFeedOwner(
            ManagementTarget("c".repeat(64), "https://fixture.invalid", "default", "fixture owner"),
            "d".repeat(64), "/fixture/default", "instance", "fixture-session", 4
        )
        val offer = CanonicalCompletionMedia.offersForRow(owner, buildJsonObject {
            put("row_kind", "message")
            put("role", "user")
            put("row_id", 1)
            put("display_kind", HermesInternalNotificationKind)
            put("delivery", buildJsonObject {
                put("kind", "scheduled")
                put("id", delivery)
            })
            put("playable_media", kotlinx.serialization.json.buildJsonArray {
                add(buildJsonObject {
                    put("kind", kind.wire)
                    put("id", attachment)
                    put("mime_type", kind.mimeType)
                    put("size_bytes", bytes.size)
                    put("sha256", digest)
                })
            })
        }, delivery).single()
        return offer.startTransfer(owner).use { transfer ->
            val request = checkNotNull(transfer.nextRequest(owner))
            transfer.accept(owner, request, buildJsonObject {
                put("session_id", owner.sessionId)
                put("delivery_id", delivery)
                put("attachment_id", attachment)
                put("offset", 0)
                put("next_offset", bytes.size)
                put("total_bytes", bytes.size)
                put("content_base64", Base64.getEncoder().encodeToString(bytes))
                put("done", true)
            })
            checkNotNull(transfer.takeVerified(owner))
        }
    }
}
