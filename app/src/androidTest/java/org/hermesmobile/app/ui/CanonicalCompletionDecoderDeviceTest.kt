package org.hermesmobile.app.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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

    private fun verified(bytes: ByteArray): CanonicalVerifiedCompletionMedia {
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
                    put("kind", "audio")
                    put("id", attachment)
                    put("mime_type", "audio/wav")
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
