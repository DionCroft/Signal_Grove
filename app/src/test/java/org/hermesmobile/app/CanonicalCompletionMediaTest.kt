package org.hermesmobile.app

import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import org.hermesmobile.app.data.CompletionMediaReader
import org.hermesmobile.app.data.readWithReconnect
import org.hermesmobile.app.network.GatewayUnavailable
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.hermesmobile.app.data.CanonicalCompletionMedia
import org.hermesmobile.app.data.CanonicalCompletionMediaKind
import org.hermesmobile.app.data.CanonicalCompletionMediaRead
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.data.CanonicalReviewChanged
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.network.GatewayProtocolException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CanonicalCompletionMediaTest {
    private val owner = CanonicalFeedOwner(
        ManagementTarget("a".repeat(64), "https://fixture.invalid/private/dashboard/", "fixture", "fixture · owner"),
        "b".repeat(64), "fixture-profile", "fixture-runtime", "exact-session", 7
    )
    private val delivery = "c".repeat(64)
    private val attachment = "d".repeat(64)

    private fun descriptor(
        bytes: ByteArray, kind: CanonicalCompletionMediaKind = CanonicalCompletionMediaKind.Audio, id: String = attachment
    ) = buildJsonObject {
        put("kind", kind.wire)
        put("id", id)
        put("mime_type", kind.mimeType)
        put("size_bytes", bytes.size)
        put("sha256", MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
    }

    private fun row(vararg descriptors: JsonObject) = buildJsonObject {
        put("row_kind", "message")
        put("role", "user")
        put("display_kind", "internal_notification")
        put("row_id", 12)
        put("text", "Scheduled completion")
        put("delivery", buildJsonObject {
            put("kind", "scheduled")
            put("id", delivery)
        })
        put("playable_media", JsonArray(descriptors.toList()))
    }

    private fun offer(bytes: ByteArray, kind: CanonicalCompletionMediaKind = CanonicalCompletionMediaKind.Audio) =
        CanonicalCompletionMedia.offersForRow(owner, row(descriptor(bytes, kind)), delivery).single()

    private fun validWave(dataBytes: Int = 4): ByteArray =
        ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + dataBytes)
            put("WAVEfmt ".toByteArray())
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(8_000)
            putInt(16_000)
            putShort(2)
            putShort(16)
            put("data".toByteArray())
            putInt(dataBytes)
            repeat(dataBytes) { put((it and 0x7f).toByte()) }
        }.array()

    private fun mp4HeaderFixture(): ByteArray =
        ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(24)
            put("ftypisom".toByteArray())
            putInt(0)
            put("isommp42".toByteArray())
            putInt(8)
            put("mdat".toByteArray())
        }.array()

    private fun reply(request: CanonicalCompletionMediaRead, bytes: ByteArray): JsonObject = buildJsonObject {
        val next = request.offset + request.limit
        put("session_id", owner.sessionId)
        put("delivery_id", delivery)
        put("attachment_id", attachment)
        put("offset", request.offset)
        put("next_offset", next)
        put("total_bytes", bytes.size)
        put("content_base64", Base64.getEncoder().encodeToString(bytes.copyOfRange(request.offset, next)))
        put("done", next == bytes.size)
    }

    @Test fun offersComeOnlyFromTheExactProjectedScheduledActivity() {
        val wave = descriptor(validWave())
        val video = descriptor(mp4HeaderFixture(), CanonicalCompletionMediaKind.Video, "e".repeat(64))
        val valid = row(wave, video)
        val offers = CanonicalCompletionMedia.offersForRow(owner, valid, delivery)
        assertEquals(listOf("audio/wav", "video/mp4"), offers.map { it.mimeType })
        assertTrue(offers.all { it.owner == owner && it.deliveryId == delivery })
        assertEquals("CanonicalCompletionMedia(redacted)", offers.first().toString())
        assertTrue(CanonicalCompletionMedia.offersForRow(owner, valid, null).isEmpty())
        assertTrue(CanonicalCompletionMedia.offersForRow(owner, valid, "0".repeat(64)).isEmpty())
        val invalid = listOf(
            JsonObject(valid + ("role" to JsonPrimitive("assistant"))),
            JsonObject(valid + ("display_kind" to JsonPrimitive("hidden"))),
            JsonObject(valid + ("row_id" to JsonPrimitive("12"))),
            JsonObject(valid + ("row_kind" to JsonPrimitive("tool"))),
            JsonObject(valid - "delivery"),
            JsonObject(valid + ("delivery" to JsonObject(mapOf("kind" to JsonPrimitive("manual"), "id" to JsonPrimitive(delivery)))))
        )
        assertTrue(invalid.all { CanonicalCompletionMedia.offersForRow(owner, it, delivery).isEmpty() })
    }

    @Test fun descriptorUnknownFieldsMimeDigestAndHardBoundsFailClosed() {
        val audio = descriptor(validWave())
        val video = descriptor(mp4HeaderFixture(), CanonicalCompletionMediaKind.Video, "e".repeat(64))
        val malformed = listOf(
            JsonObject(audio + ("path" to JsonPrimitive("private/file.wav"))),
            JsonObject(audio + ("url" to JsonPrimitive("https://fixture.invalid/private.wav"))),
            JsonObject(audio + ("mime_type" to JsonPrimitive("audio/x-wav"))),
            JsonObject(audio + ("kind" to JsonPrimitive("video"))),
            JsonObject(audio + ("sha256" to JsonPrimitive("E".repeat(64)))),
            JsonObject(audio + ("size_bytes" to JsonPrimitive("44"))),
            JsonObject(audio + ("size_bytes" to JsonPrimitive(43))),
            JsonObject(audio + ("size_bytes" to JsonPrimitive(2 * 1024 * 1024 + 1))),
            JsonObject(video + ("size_bytes" to JsonPrimitive(16 * 1024 * 1024 + 1)))
        )
        assertTrue(malformed.all { CanonicalCompletionMedia.offersForRow(owner, row(audio, it), delivery).isEmpty() })
        assertTrue(CanonicalCompletionMedia.offersForRow(owner, row(audio, audio), delivery).isEmpty())
        assertTrue(CanonicalCompletionMedia.offersForRow(owner, row(audio, video, audio), delivery).isEmpty())
    }

    @Test fun picturesRequireTheScheduledFieldAndShareTheTwoAttachmentLimit() {
        val png = Base64.getDecoder().decode(CanonicalFixturePng)
        val picture = descriptor(png, CanonicalCompletionMediaKind.Png, "f".repeat(64))
        val sound = descriptor(validWave())
        val audioPage = row(sound)
        val both = JsonObject(audioPage + ("scheduled_images" to JsonArray(listOf(picture))))
        assertEquals(listOf("audio/wav"),
            CanonicalCompletionMedia.offersForRow(owner, both, delivery).map { it.mimeType })
        assertEquals(listOf("audio/wav", "image/png"),
            CanonicalCompletionMedia.offersForRow(owner, both, delivery, includePictures = true).map { it.mimeType })
        assertEquals(listOf("image/png"),
            CanonicalCompletionMedia.offersForRow(owner, both, delivery, includePlayableMedia = false, includePictures = true)
                .map { it.mimeType })
        assertTrue(CanonicalCompletionMedia.offersForRow(owner, row(picture), delivery, includePictures = true).isEmpty())
        for (invalid in listOf(
            JsonObject(both + ("role" to JsonPrimitive("assistant"))),
            JsonObject(both + ("scheduled_images" to JsonArray(listOf(picture, picture)))),
            JsonObject(both + ("scheduled_images" to JsonArray(listOf(picture, sound)))),
            JsonObject(both + ("scheduled_images" to JsonArray(listOf(
                JsonObject(picture + ("id" to sound.getValue("id")))
            )))),
            JsonObject(both + ("scheduled_images" to JsonArray(listOf(
                JsonObject(picture + ("size_bytes" to JsonPrimitive(131_073)))
            )))),
            JsonObject(both + ("scheduled_images" to JsonArray(listOf(
                JsonObject(picture + ("url" to JsonPrimitive("https://fixture.invalid/picture.png")))
            ))))
        )) assertTrue(CanonicalCompletionMedia.offersForRow(owner, invalid, delivery, includePictures = true).isEmpty())
    }

    @Test fun chunksRequestExactlyTheReviewedScopeAndBecomeSeekableOnlyAfterWholeDigest() {
        val wave = validWave(CanonicalCompletionMedia.MaxChunkBytes)
        val offered = offer(wave)
        offered.startTransfer(owner).use { transfer ->
            assertNull(transfer.takeVerified(owner))
            val initial = checkNotNull(transfer.nextRequest(owner))
            assertEquals("session.media.read", initial.method)
            assertEquals(setOf("session_id", "delivery_id", "attachment_id", "offset", "limit"), initial.params().keys)
            assertEquals(JsonPrimitive(owner.sessionId), initial.params()["session_id"])
            assertEquals(JsonPrimitive(delivery), initial.params()["delivery_id"])
            assertEquals(JsonPrimitive(attachment), initial.params()["attachment_id"])
            assertEquals(0, initial.offset)
            assertEquals(CanonicalCompletionMedia.MaxChunkBytes, initial.limit)
            transfer.accept(owner, initial, reply(initial, wave))
            assertNull(transfer.takeVerified(owner))
            val tail = checkNotNull(transfer.nextRequest(owner))
            assertEquals(initial.limit, tail.offset)
            assertEquals(44, tail.limit)
            transfer.accept(owner, tail, reply(tail, wave))
            assertNull(transfer.nextRequest(owner))

            val verified = checkNotNull(transfer.takeVerified(owner))
            verified.use {
                assertEquals(offered, it.offer)
                assertEquals(wave.size, it.sizeBytes)
                val buffer = ByteArray(16)
                assertEquals(5, it.readAt(wave.size.toLong() - 5L, buffer, 2, 8))
                assertArrayEquals(wave.takeLast(5).toByteArray(), buffer.copyOfRange(2, 7))
                assertEquals(-1, it.readAt(wave.size.toLong(), buffer, 0, 1))
                assertThrows(IllegalArgumentException::class.java) { it.readAt(-1, buffer, 0, 1) }
                assertThrows(IllegalArgumentException::class.java) { it.readAt(0, buffer, 12, 5) }
            }
            assertEquals(-1, verified.readAt(0, ByteArray(1), 0, 1))
            assertEquals(0, verified.readAt(0, ByteArray(0), 0, 0))
            assertThrows(IllegalStateException::class.java) { transfer.takeVerified(owner) }
        }
    }

    @Test fun chunkSchemaMisshapenBase64AndWrongEofAbortTheTransfer() {
        val wave = validWave()
        val changes = listOf<Pair<String, JsonPrimitive>>(
            "session_id" to JsonPrimitive("foreign-session"),
            "delivery_id" to JsonPrimitive("0".repeat(64)),
            "attachment_id" to JsonPrimitive("0".repeat(64)),
            "offset" to JsonPrimitive(1),
            "next_offset" to JsonPrimitive(wave.size - 1),
            "total_bytes" to JsonPrimitive(wave.size + 1),
            "total_bytes" to JsonPrimitive(wave.size.toString()),
            "done" to JsonPrimitive(false),
            "filename" to JsonPrimitive("private.wav"),
            "content_base64" to JsonPrimitive(Base64.getEncoder().encodeToString(wave).replaceFirst("U", "!")),
            "content_base64" to JsonPrimitive(Base64.getEncoder().encodeToString(wave.copyOf(wave.size - 1)))
        )
        for (change in changes) {
            offer(wave).startTransfer(owner).use { transfer ->
                val request = checkNotNull(transfer.nextRequest(owner))
                assertThrows(GatewayProtocolException::class.java) {
                    transfer.accept(owner, request, JsonObject(reply(request, wave) + change))
                }
                assertThrows(IllegalStateException::class.java) { transfer.takeVerified(owner) }
            }
        }
    }

    @Test fun changedAuthorityAndAnotherTransferCannotProvideBytes() {
        val wave = validWave()
        val offered = offer(wave)
        val foreign = listOf(
            owner.copy(target = owner.target.copy(actor = "different")),
            owner.copy(target = owner.target.copy(apiScope = "f".repeat(64))),
            owner.copy(target = owner.target.copy(url = "https://fixture.invalid/other/")),
            owner.copy(target = owner.target.copy(profile = "other")),
            owner.copy(homeId = "f".repeat(64)),
            owner.copy(profileId = "other"),
            owner.copy(instanceId = "other"),
            owner.copy(authorityEpoch = 8),
            owner.copy(sessionId = "other")
        )
        for (different in foreign) {
            assertThrows(CanonicalReviewChanged::class.java) { offered.startTransfer(different) }
        }
        offered.startTransfer(owner).use { transfer ->
            val pending = checkNotNull(transfer.nextRequest(owner))
            assertThrows(CanonicalReviewChanged::class.java) { transfer.accept(foreign.last(), pending, reply(pending, wave)) }
        }
        offered.startTransfer(owner).use { transfer ->
            offered.startTransfer(owner).use { other ->
                checkNotNull(transfer.nextRequest(owner))
                val foreignRequest = checkNotNull(other.nextRequest(owner))
                assertThrows(GatewayProtocolException::class.java) {
                    transfer.accept(owner, foreignRequest, reply(foreignRequest, wave))
                }
            }
        }
    }

    @Test fun finalDigestAndDeclaredContainerMustBothMatch() {
        val wave = validWave()
        val tampered = wave.copyOf().apply { this[lastIndex] = 42 }
        offer(wave).startTransfer(owner).use { transfer ->
            val pending = checkNotNull(transfer.nextRequest(owner))
            assertThrows(GatewayProtocolException::class.java) { transfer.accept(owner, pending, reply(pending, tampered)) }
        }

        val wrongContainer = wave.copyOf().apply { this[8] = 0 }
        offer(wrongContainer).startTransfer(owner).use { transfer ->
            val pending = checkNotNull(transfer.nextRequest(owner))
            assertThrows(GatewayProtocolException::class.java) { transfer.accept(owner, pending, reply(pending, wrongContainer)) }
        }

        // Coarse container fixture only. The Android extractor independently validates playable H.264 tracks.
        val mp4 = mp4HeaderFixture()
        offer(mp4, CanonicalCompletionMediaKind.Video).startTransfer(owner).use { transfer ->
            val request = checkNotNull(transfer.nextRequest(owner))
            transfer.accept(owner, request, reply(request, mp4))
            checkNotNull(transfer.takeVerified(owner)).close()
        }
    }

    @Test fun aBrokenReadReauthenticatesAndResumesTheSameRangeOnly() = runBlocking<Unit> {
        val chunk = CanonicalCompletionMedia.MaxChunkBytes
        val bytes = validWave(chunk)
        val media = offer(bytes)
        val offsets = mutableListOf<Int>()
        val checks = mutableListOf<Int>()
        var attempts = 0
        var closes = 0
        var missing: CanonicalCompletionMediaRead? = null
        val result = media.readWithReconnect {
            val attempt = ++attempts
            assertEquals(attempt - 1, closes)
            object : CompletionMediaReader {
                override suspend fun checkAccess() { checks += attempt }
                override suspend fun read(request: CanonicalCompletionMediaRead): JsonObject {
                    assertTrue(request.belongsTo(owner))
                    offsets += request.offset
                    if (attempt == 1 && request.offset > 0) {
                        missing = request
                        throw GatewayUnavailable()
                    }
                    if (attempt == 2) assertTrue(missing === request)
                    return reply(request, bytes)
                }
                override fun close() { closes++ }
            }
        }
        result.use {
            val output = ByteArray(bytes.size)
            assertEquals(bytes.size, it.readAt(0L, output, 0, output.size))
            assertArrayEquals(bytes, output)
        }
        assertEquals(listOf(0, chunk, chunk), offsets)
        assertEquals(listOf(1, 2, 2), checks)
        assertEquals(2, closes)
    }

    @Test fun noReconnectAfterCancelDenialOrCorruptionAndNoThirdConnection() = runBlocking<Unit> {
        val bytes = validWave(CanonicalCompletionMedia.MaxChunkBytes)
        val media = offer(bytes)
        for (scenario in listOf("cancel", "initial", "wrong delivery", "drop twice", "revoked", "digest")) {
            var attempts = 0
            var reads = 0
            var closes = 0
            val exception = runCatching {
                media.readWithReconnect {
                    val attempt = ++attempts
                    object : CompletionMediaReader {
                        override suspend fun checkAccess() {
                            if (scenario == "revoked" && attempt == 2) throw CanonicalReviewChanged()
                        }
                        override suspend fun read(request: CanonicalCompletionMediaRead): JsonObject {
                            reads++
                            if (scenario == "initial") throw GatewayUnavailable()
                            if (request.offset == 0) return reply(request, bytes)
                            if (scenario == "cancel") throw CancellationException()
                            if (scenario == "wrong delivery") {
                                return JsonObject(reply(request, bytes) + ("delivery_id" to JsonPrimitive("e".repeat(64))))
                            }
                            if (attempt == 1 || scenario == "drop twice") throw GatewayUnavailable()
                            return reply(request, bytes.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() })
                        }
                        override fun close() { closes++ }
                    }
                }.close()
            }.exceptionOrNull()
            assertEquals(scenario, when (scenario) {
                "initial", "drop twice" -> GatewayUnavailable::class.java
                "cancel" -> CancellationException::class.java
                "revoked" -> CanonicalReviewChanged::class.java
                else -> GatewayProtocolException::class.java
            }, exception?.javaClass)
            assertEquals(scenario, if (scenario in listOf("cancel", "initial", "wrong delivery")) 1 else 2, attempts)
            assertEquals(scenario, attempts, closes)
            assertEquals(scenario, when (scenario) {
                "initial" -> 1
                "drop twice", "digest" -> 3
                else -> 2
            }, reads)
        }
    }
}
