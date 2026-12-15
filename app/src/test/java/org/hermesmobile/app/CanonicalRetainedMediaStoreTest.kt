package org.hermesmobile.app

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.hermesmobile.app.data.CanonicalCompletionMedia
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.data.CanonicalRetainedMediaClear
import org.hermesmobile.app.data.CanonicalRetainedMediaGrant
import org.hermesmobile.app.data.CanonicalRetainedMediaKeep
import org.hermesmobile.app.data.CanonicalRetainedMediaPresence
import org.hermesmobile.app.data.CanonicalRetainedMediaStore
import org.hermesmobile.app.data.CanonicalRetainedMediaUnavailable
import org.hermesmobile.app.data.CanonicalReviewChanged
import org.hermesmobile.app.data.CanonicalVerifiedCompletionMedia
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.data.RetainedMediaProfile
import org.hermesmobile.app.network.SharedAdmissionReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CanonicalRetainedMediaStoreTest {
    @get:Rule val working = TemporaryFolder()
    private val owner = CanonicalFeedOwner(
        ManagementTarget("a".repeat(64), "https://fixture.invalid/private/dashboard/", "fixture-profile", "fixture · keeper"),
        "b".repeat(64), "fixture-home", "fixture-runtime", "fixture-session", 3
    )
    private val secret = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    private var now = 1_735_000_000_000L
    private var revision = 4L
    private val keyCalls = mutableListOf<Boolean>()
    private fun grant(owner: CanonicalFeedOwner = this.owner, admission: String? = null) =
        CanonicalRetainedMediaGrant(owner, revision, now / 1000 + 2, admission)
    private fun current(grant: CanonicalRetainedMediaGrant): Boolean = grant.revision == revision
    private fun store(directory: File, limit: Int = 32, bytes: Long = 64L * 1024 * 1024) =
        CanonicalRetainedMediaStore(directory, { create -> keyCalls += create; secret }, { now }, bytes, limit)

    private fun wave(payload: Int = 512): ByteArray =
        ByteBuffer.allocate(44 + payload).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + payload); put("WAVEfmt ".toByteArray()); putInt(16)
            putShort(1); putShort(1); putInt(8_000); putInt(16_000); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(payload)
            repeat(payload) { put((it and 0x7f).toByte()) }
        }.array()

    private fun descriptor(bytes: ByteArray, id: String) = buildJsonObject {
        put("kind", "audio")
        put("id", id)
        put("mime_type", "audio/wav")
        put("size_bytes", bytes.size)
        put("sha256", MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
    }

    private fun replyVoiceOffer(
        bytes: ByteArray, admission: String, owner: CanonicalFeedOwner = this.owner, delivery: String = "c".repeat(64)
    ): CanonicalCompletionMedia = checkNotNull(CanonicalCompletionMedia.replyVoiceOffer(
        owner, SharedAdmissionReference(admission, 7), buildJsonObject {
            put("kind", "reply_voice")
            put("id", delivery)
            put("attachment", descriptor(bytes, "d".repeat(64)))
        }
    ))

    private fun offer(
        bytes: ByteArray, owner: CanonicalFeedOwner = this.owner, delivery: String = "c".repeat(64), id: String = "d".repeat(64)
    ): CanonicalCompletionMedia {
        val row = buildJsonObject {
            put("row_kind", "message"); put("role", "user"); put("display_kind", "internal_notification"); put("row_id", 5)
            put("delivery", buildJsonObject { put("kind", "scheduled"); put("id", delivery) })
            put("playable_media", buildJsonArray { add(descriptor(bytes, id)) })
        }
        return CanonicalCompletionMedia.offersForRow(owner, row, delivery).single()
    }

    private fun verify(offer: CanonicalCompletionMedia, bytes: ByteArray): CanonicalVerifiedCompletionMedia =
        offer.startTransfer(offer.owner).use { transfer ->
            while (true) {
                val request = transfer.nextRequest(offer.owner) ?: break
                val end = request.offset + request.limit
                val chunk = buildJsonObject {
                    put("session_id", offer.owner.sessionId); put("delivery_id", offer.deliveryId); put("attachment_id", offer.id)
                    put("offset", request.offset); put("next_offset", end); put("total_bytes", bytes.size); put("done", end == bytes.size)
                    put("content_base64", Base64.getEncoder().encodeToString(bytes.copyOfRange(request.offset, end)))
                }
                transfer.accept(offer.owner, request, chunk)
            }
            checkNotNull(transfer.takeVerified(offer.owner))
        }

    @Test fun absentPlayDoesNotCreateStorageAndExplicitKeepSurvivesAReopenedStore() {
        val location = File(working.root, "vault")
        val local = store(location)
        val bytes = wave(300 * 1024)
        val offer = offer(bytes)
        assertEquals(CanonicalRetainedMediaPresence.Missing, local.status(offer, grant(), ::current))
        assertNull(local.open(offer, grant(), ::current))
        assertFalse(location.exists())
        assertTrue(keyCalls.isEmpty())
        verify(offer, bytes).use { memory ->
            assertEquals(CanonicalRetainedMediaKeep.Kept, local.retain(memory, grant(), ::current))
            assertEquals(CanonicalRetainedMediaKeep.AlreadyKept, local.retain(memory, grant(), ::current))
            assertEquals(1, memory.readAt(0, ByteArray(1), 0, 1))
        }
        val file = checkNotNull(location.listFiles()).single()
        assertTrue(file.name.matches(Regex("[a-f0-9]{64}\\.vault")))
        val ciphertext = file.readBytes()
        assertTrue(ciphertext.size > bytes.size)
        assertFalse(ciphertext.toString(Charsets.ISO_8859_1).contains("WAVEfmt "))
        assertFalse(ciphertext.toString(Charsets.ISO_8859_1).contains(owner.target.url))
        revision++
        store(location).open(offer, grant(), ::current)!!.use { opened ->
            val read = ByteArray(opened.sizeBytes)
            assertEquals(read.size, opened.readAt(0, read, 0, read.size))
            assertArrayEquals(bytes, read)
        }
    }

    @Test fun wrongOwnerOrGrantNeverOpensOrDeletesAnExistingItem() {
        val location = File(working.root, "vault")
        val bytes = wave()
        val original = offer(bytes)
        val store = store(location)
        val prior = grant()
        verify(original, bytes).use { store.retain(it, prior, ::current) }
        val otherOwners = listOf(
            owner.copy(target = owner.target.copy(apiScope = "f".repeat(64))),
            owner.copy(target = owner.target.copy(url = "https://fixture.invalid/other/")),
            owner.copy(target = owner.target.copy(profile = "other")),
            owner.copy(target = owner.target.copy(actor = "different")),
            owner.copy(homeId = "f".repeat(64)), owner.copy(profileId = "other"),
            owner.copy(sessionId = "other")
        )
        for (other in otherOwners) {
            assertThrows(CanonicalReviewChanged::class.java) { store.open(original, grant(other), ::current) }
            assertThrows(CanonicalReviewChanged::class.java) { store.remove(original, grant(other), ::current) }
            assertNull(store.open(offer(bytes, owner = other), grant(other), ::current))
        }
        revision++
        assertThrows(CanonicalReviewChanged::class.java) { store.open(original, prior, ::current) }
        now += 2500
        val expired = CanonicalRetainedMediaGrant(owner, revision, now / 1000)
        assertThrows(CanonicalReviewChanged::class.java) { store.status(original, expired, ::current) }
        assertEquals(1, checkNotNull(location.listFiles()).size)
    }

    @Test fun keptCopySurvivesRestartOnlyWithFreshCurrentAuthorization() {
        val location = File(working.root, "vault")
        val bytes = wave()
        val original = offer(bytes)
        val prior = grant()
        val first = store(location, limit = 1)
        verify(original, bytes).use {
            assertEquals(CanonicalRetainedMediaKeep.Kept, first.retain(it, prior, ::current))
        }
        val previousFile = checkNotNull(location.listFiles()).single()
        val savedCiphertext = previousFile.readBytes()

        revision++
        val restarted = owner.copy(instanceId = "new-runtime", authorityEpoch = owner.authorityEpoch + 1)
        val renewedOffer = offer(bytes, owner = restarted)
        val renewedGrant = grant(restarted)
        val reopened = store(location, limit = 1)
        assertThrows(CanonicalReviewChanged::class.java) { reopened.open(original, prior, ::current) }
        assertThrows(CanonicalReviewChanged::class.java) { reopened.open(renewedOffer, prior, ::current) }
        assertThrows(CanonicalReviewChanged::class.java) { reopened.open(renewedOffer, grant(), ::current) }
        assertThrows(CanonicalReviewChanged::class.java) { reopened.open(original, renewedGrant, ::current) }
        assertThrows(CanonicalReviewChanged::class.java) { reopened.remove(renewedOffer, prior, ::current) }
        assertThrows(CanonicalReviewChanged::class.java) { reopened.open(renewedOffer, renewedGrant) { false } }
        assertEquals(CanonicalRetainedMediaPresence.Kept, reopened.status(renewedOffer, renewedGrant, ::current))
        assertSavedBytes(bytes, checkNotNull(reopened.open(renewedOffer, renewedGrant, ::current)))
        verify(renewedOffer, bytes).use {
            assertEquals(CanonicalRetainedMediaKeep.AlreadyKept, reopened.retain(it, renewedGrant, ::current))
        }
        assertEquals(listOf(previousFile), location.listFiles().orEmpty().toList())
        assertArrayEquals(savedCiphertext, previousFile.readBytes())
        assertTrue(reopened.remove(renewedOffer, renewedGrant, ::current))
        assertEquals(CanonicalRetainedMediaPresence.Missing, reopened.status(renewedOffer, renewedGrant, ::current))
    }

    @Test fun keptReplyVoiceReopensOnlyWithTheCurrentGrantForTheExactAdmission() {
        val location = File(working.root, "vault")
        val bytes = wave()
        val admission = "a".repeat(32)
        val original = replyVoiceOffer(bytes, admission)
        val first = store(location)
        val prior = grant(admission = admission)
        assertNull(first.open(original, prior, ::current))
        assertFalse(location.exists())
        assertTrue(keyCalls.isEmpty())
        verify(original, bytes).use { media ->
            assertThrows(CanonicalReviewChanged::class.java) { first.retain(media, grant(), ::current) }
            assertEquals(CanonicalRetainedMediaKeep.Kept, first.retain(media, prior, ::current))
        }
        val originalFile = checkNotNull(location.listFiles()).single()
        val ciphertext = originalFile.readBytes()
        assertTrue(ciphertext.size > bytes.size)
        assertFalse(ciphertext.toString(Charsets.ISO_8859_1).contains("WAVEfmt "))
        assertFalse(originalFile.name.contains(admission))

        revision++
        val restarted = owner.copy(instanceId = "new-runtime", authorityEpoch = owner.authorityEpoch + 1)
        val currentOffer = replyVoiceOffer(bytes, admission, restarted)
        val currentGrant = grant(restarted, admission)
        val reopened = store(location)
        assertThrows(CanonicalReviewChanged::class.java) { reopened.open(original, prior, ::current) }
        assertThrows(CanonicalReviewChanged::class.java) { reopened.open(original, currentGrant, ::current) }
        assertThrows(CanonicalReviewChanged::class.java) { reopened.open(currentOffer, currentGrant) { false } }

        val otherAdmission = "b".repeat(32)
        val wrongAdmission = grant(restarted, otherAdmission)
        assertThrows(CanonicalReviewChanged::class.java) { reopened.open(currentOffer, wrongAdmission, ::current) }
        assertThrows(CanonicalReviewChanged::class.java) { reopened.remove(currentOffer, wrongAdmission, ::current) }
        val otherReply = replyVoiceOffer(bytes, otherAdmission, restarted)
        assertNull(reopened.open(otherReply, wrongAdmission, ::current))
        assertFalse(reopened.remove(otherReply, wrongAdmission, ::current))
        for (other in listOf(
            restarted.copy(profileId = "other-profile"), restarted.copy(sessionId = "other-chat"),
            restarted.copy(target = restarted.target.copy(actor = "other-actor"))
        )) {
            val otherGrant = grant(other, admission)
            assertThrows(CanonicalReviewChanged::class.java) { reopened.open(currentOffer, otherGrant, ::current) }
            assertNull(reopened.open(replyVoiceOffer(bytes, admission, other), otherGrant, ::current))
        }
        // A new delivery identity covers a different native voice grant revision.
        assertNull(reopened.open(replyVoiceOffer(bytes, admission, restarted, "e".repeat(64)), currentGrant, ::current))
        assertSavedBytes(bytes, checkNotNull(reopened.open(currentOffer, currentGrant, ::current)))
        assertArrayEquals(ciphertext, originalFile.readBytes())
        assertTrue(reopened.remove(currentOffer, currentGrant, ::current))
        assertEquals(CanonicalRetainedMediaPresence.Missing, reopened.status(currentOffer, currentGrant, ::current))
    }

    @Test fun replyVoiceNeverLooksUpEitherScheduledStorageIdentity() {
        val location = File(working.root, "vault").apply { mkdirs() }
        val legacy = writeLegacyFixture(location)
        val bytes = wave(16)
        val scheduled = offer(bytes)
        val admission = "a".repeat(32)
        val reply = replyVoiceOffer(bytes, admission)
        val replyGrant = grant(admission = admission)
        val local = store(location)
        assertNull(local.open(reply, replyGrant, ::current))
        assertFalse(local.remove(reply, replyGrant, ::current))
        assertTrue(legacy.exists())

        val scheduledLocation = File(working.root, "separate-scheduled-vault")
        val seed = store(scheduledLocation)
        verify(scheduled, bytes).use { seed.retain(it, grant(), ::current) }
        val modern = checkNotNull(scheduledLocation.listFiles()).single()
        assertEquals("3db48c3312926cac9c30935b85d8bb454a06bc0db9151e3b3866f1d2979e1224.vault", modern.name)
        val scheduledFile = modern.copyTo(File(location, modern.name))
        assertNull(local.open(reply, replyGrant, ::current))
        verify(reply, bytes).use { media ->
            assertEquals(CanonicalRetainedMediaKeep.Kept, local.retain(media, replyGrant, ::current))
        }
        assertEquals(3, checkNotNull(location.listFiles()).size)
        assertSavedBytes(bytes, checkNotNull(local.open(reply, replyGrant, ::current)))
        assertTrue(local.remove(reply, replyGrant, ::current))
        assertTrue(legacy.exists())
        assertTrue(scheduledFile.exists())
        assertSavedBytes(bytes, checkNotNull(local.open(scheduled, grant(), ::current)))
        verify(reply, bytes).use { local.retain(it, replyGrant, ::current) }
        revision++
        assertEquals(CanonicalRetainedMediaClear(3, 0, 0), local.clearAll())
    }

    @Test fun replyVoiceVaultStopsOnRevocationDuringWriteOrRead() {
        val location = File(working.root, "vault")
        val bytes = wave(300 * 1024)
        val admission = "a".repeat(32)
        val reply = replyVoiceOffer(bytes, admission)
        val replyGrant = grant(admission = admission)
        val local = store(location)
        verify(reply, bytes).use { media ->
            assertThrows(CanonicalReviewChanged::class.java) {
                local.retain(media, replyGrant) { location.listFiles().orEmpty().none { it.name.endsWith(".vault") } }
            }
        }
        assertTrue(location.listFiles().orEmpty().isEmpty())
        verify(reply, bytes).use { local.retain(it, replyGrant, ::current) }
        var checks = 0
        assertThrows(CanonicalReviewChanged::class.java) {
            local.open(reply, replyGrant) { ++checks <= 2 }
        }
        assertEquals(3, checks)
        assertSavedBytes(bytes, checkNotNull(local.open(reply, replyGrant, ::current)))
    }

    @Test fun legacyCopyCanBeOpenedAndRemovedOnlyByItsExactGeneration() {
        val location = File(working.root, "vault").apply { mkdirs() }
        val legacy = writeLegacyFixture(location)
        val bytes = wave(16)
        val original = offer(bytes)
        val store = store(location)
        assertEquals(CanonicalRetainedMediaPresence.Kept, store.status(original, grant(), ::current))
        assertSavedBytes(bytes, checkNotNull(store.open(original, grant(), ::current)))
        verify(original, bytes).use {
            assertEquals(CanonicalRetainedMediaKeep.AlreadyKept, store.retain(it, grant(), ::current))
        }
        assertEquals(listOf(legacy), location.listFiles().orEmpty().toList())

        val restarted = owner.copy(instanceId = "new-runtime", authorityEpoch = owner.authorityEpoch + 1)
        val renewedOffer = offer(bytes, owner = restarted)
        assertNull(store.open(renewedOffer, grant(restarted), ::current))
        assertFalse(store.remove(renewedOffer, grant(restarted), ::current))
        assertTrue(legacy.exists())
        assertTrue(store.remove(original, grant(), ::current))
        assertFalse(legacy.exists())
    }

    @Test fun aDamagedCurrentCopyIsNeverOverwrittenOrBypassedByLegacy() {
        val location = File(working.root, "vault").apply { mkdirs() }
        val legacy = writeLegacyFixture(location)
        val bytes = wave(16)
        val restarted = owner.copy(instanceId = "new-runtime", authorityEpoch = owner.authorityEpoch + 1)
        val renewedOffer = offer(bytes, owner = restarted)
        val store = store(location)
        verify(renewedOffer, bytes).use {
            assertEquals(CanonicalRetainedMediaKeep.Kept, store.retain(it, grant(restarted), ::current))
        }
        val currentFile = location.listFiles().orEmpty().single { it != legacy }
        currentFile.writeBytes(byteArrayOf(1, 2, 3))
        val original = offer(bytes)
        assertThrows(CanonicalRetainedMediaUnavailable::class.java) { store.open(original, grant(), ::current) }
        verify(original, bytes).use { memory ->
            assertThrows(CanonicalRetainedMediaUnavailable::class.java) { store.retain(memory, grant(), ::current) }
        }
        assertArrayEquals(byteArrayOf(1, 2, 3), currentFile.readBytes())
        assertTrue(legacy.exists())
        assertTrue(store.remove(original, grant(), ::current))
        assertFalse(currentFile.exists())
        assertFalse(legacy.exists())
    }

    private fun assertSavedBytes(expected: ByteArray, source: CanonicalVerifiedCompletionMedia) {
        source.use {
            val read = ByteArray(it.sizeBytes)
            assertEquals(read.size, it.readAt(0, read, 0, read.size))
            assertArrayEquals(expected, read)
        }
    }

    private fun writeLegacyFixture(directory: File): File {
        // Fixed SGCM1 ciphertext for wave(16), encoded with the original v1 identity and AAD.
        return File(directory, "f1f98f8a896e79305390e49e5ccceca9f99d74251ddf1e24509e99b036deb06b.vault").apply {
            writeBytes(Base64.getDecoder().decode(
                "U0dDTTEBAgMEBQYHCAkKCwxXoxyT2JTwhhvjNQJ2fp4IUkPh/pZtUcXhQPkkHoh2xYbki98K1Jj+oKy6" +
                    "5cXa+l6a80nn3JA8ejpwAsJgulWR1lH5dvbiVCjTDt+B"
            ))
        }
    }

    @Test fun revokedCommitRollsBackOnlyThisWriteAndLeavesNoTemporaryFile() {
        val location = File(working.root, "vault")
        val local = store(location)
        val bytes = wave()
        val prior = offer(bytes)
        val pending = offer(bytes, id = "e".repeat(64))
        verify(prior, bytes).use { local.retain(it, grant(), ::current) }
        verify(pending, bytes).use { media ->
            assertThrows(CanonicalReviewChanged::class.java) {
                local.retain(media, grant()) { location.listFiles().orEmpty().count { it.name.endsWith(".vault") } < 2 }
            }
        }
        assertEquals(CanonicalRetainedMediaPresence.Kept, local.status(prior, grant(), ::current))
        assertEquals(CanonicalRetainedMediaPresence.Missing, local.status(pending, grant(), ::current))
        assertEquals(1, checkNotNull(location.listFiles()).size)
    }

    @Test fun revokedOpenDoesNotReturnPartialBytesOrRemoveTheKeptCopy() {
        val location = File(working.root, "vault")
        val local = store(location)
        val bytes = wave(300 * 1024)
        val offer = offer(bytes)
        verify(offer, bytes).use { local.retain(it, grant(), ::current) }
        var checks = 0
        assertThrows(CanonicalReviewChanged::class.java) {
            local.open(offer, grant()) { ++checks <= 2 }
        }
        assertEquals(3, checks)
        assertEquals(CanonicalRetainedMediaPresence.Kept, local.status(offer, grant(), ::current))
        checkNotNull(local.open(offer, grant(), ::current)).close()
    }

    @Test fun authTagRejectsCiphertextTransplantAndCorruptFileCanStillBeRemoved() {
        val location = File(working.root, "vault")
        val local = store(location)
        val bytes = wave()
        val a = offer(bytes)
        val b = offer(bytes, delivery = "e".repeat(64))
        verify(a, bytes).use { local.retain(it, grant(), ::current) }
        val fileA = checkNotNull(location.listFiles()).single()
        verify(b, bytes).use { local.retain(it, grant(), ::current) }
        val fileB = checkNotNull(location.listFiles()).single { it != fileA }
        fileB.writeBytes(fileA.readBytes())
        assertThrows(CanonicalRetainedMediaUnavailable::class.java) { local.open(b, grant(), ::current) }
        assertTrue(local.remove(b, grant(), ::current))
        assertFalse(local.remove(b, grant(), ::current))
        RandomAccessFile(fileA, "rw").use { file ->
            file.seek(file.length() - 1)
            val original = file.read()
            file.seek(file.length() - 1)
            file.write(original xor 0x40)
        }
        assertThrows(CanonicalRetainedMediaUnavailable::class.java) { local.open(a, grant(), ::current) }
        assertTrue(local.remove(a, grant(), ::current))
    }

    private fun profile(who: CanonicalFeedOwner = owner) =
        RetainedMediaProfile(who.target, who.homeId, revision, now / 1000 + 120)

    @Test fun reviewedAgeCleanupSkipsForeignProfilesLegacyCopiesAndExports() {
        val location = File(working.root, "vault").apply { mkdirs() }
        val legacy = writeLegacyFixture(location)
        val exported = File(working.root, "export.wav").apply { writeBytes(wave()) }
        val local = store(location)
        val bytes = wave()
        val old = offer(bytes)
        verify(old, bytes).use { local.retain(it, grant(), ::current) }
        val others = listOf(
            owner.copy(target = owner.target.copy(apiScope = "c".repeat(64))),
            owner.copy(target = owner.target.copy(profile = "other")),
            owner.copy(target = owner.target.copy(actor = "other")),
            owner.copy(target = owner.target.copy(url = "https://fixture.invalid/other/")),
            owner.copy(homeId = "a".repeat(64))
        )
        for (other in others) {
            verify(offer(bytes, other), bytes).use { local.retain(it, grant(other), ::current) }
        }
        now += 7 * 86_400_000L
        val reply = replyVoiceOffer(bytes, "a".repeat(32))
        verify(reply, bytes).use { local.retain(it, grant(admission = reply.replyVoiceAdmissionId), ::current) }
        // File timestamps are not authority for deletion. A changed device timestamp cannot age this reply.
        location.listFiles().orEmpty().forEach { it.setLastModified(1L) }
        val reopened = store(location)
        assertEquals(0, reopened.reviewCleanup(profile(), 30) { true }.count)
        assertEquals(2, reopened.reviewCleanup(profile(), 0) { true }.count)
        val review = reopened.reviewCleanup(profile(), 7) { true }
        assertEquals(1, review.count)
        assertFalse(review.toString().contains(owner.sessionId))
        assertThrows(CanonicalReviewChanged::class.java) {
            reopened.removeReviewed(review, profile(others.first())) { true }
        }
        assertEquals(CanonicalRetainedMediaClear(1, 0, 0), reopened.removeReviewed(review, profile()) { true })
        assertNull(reopened.open(old, grant(), ::current))
        assertSavedBytes(bytes, checkNotNull(reopened.open(reply, grant(admission = reply.replyVoiceAdmissionId), ::current)))
        for (other in others) {
            assertSavedBytes(bytes, checkNotNull(reopened.open(offer(bytes, other), grant(other), ::current)))
        }
        assertTrue(legacy.isFile)
        assertSavedBytes(wave(16), checkNotNull(reopened.open(offer(wave(16)), grant(), ::current)))
        assertArrayEquals(bytes, exported.readBytes())
    }

    @Test fun changedGrantExpiredReviewOrReplacementCopyCannotUsePriorCleanupConsent() {
        val location = File(working.root, "vault")
        val local = store(location)
        val bytes = wave()
        val original = offer(bytes)
        verify(original, bytes).use { local.retain(it, grant(), ::current) }
        val review = local.reviewCleanup(profile(), 0) { true }
        assertEquals(1, review.count)
        assertThrows(CanonicalReviewChanged::class.java) { local.removeReviewed(review, profile()) { false } }
        assertTrue(local.remove(original, grant(), ::current))
        verify(original, bytes).use { local.retain(it, grant(), ::current) }
        assertThrows(CanonicalReviewChanged::class.java) { local.removeReviewed(review, profile()) { true } }
        val renewal = local.reviewCleanup(profile(), 0) { true }
        now += 121_000L
        assertThrows(CanonicalReviewChanged::class.java) { local.removeReviewed(renewal, renewal.profile) { true } }
        assertSavedBytes(bytes, checkNotNull(local.open(original, grant(), ::current)))
    }

    @Test fun forgedAgeStampNeverGrantsRemovalOrReopening() {
        val location = File(working.root, "vault")
        val local = store(location)
        val bytes = wave()
        val original = offer(bytes)
        verify(original, bytes).use { local.retain(it, grant(), ::current) }
        val review = local.reviewCleanup(profile(), 0) { true }
        val file = checkNotNull(location.listFiles()).single()
        val data = file.readBytes()
        data[9] = (data[9].toInt() xor 1).toByte()
        file.writeBytes(data)
        assertEquals(0, local.reviewCleanup(profile(), 0) { true }.count)
        assertThrows(CanonicalReviewChanged::class.java) { local.removeReviewed(review, profile()) { true } }
        assertThrows(CanonicalRetainedMediaUnavailable::class.java) { local.open(original, grant(), ::current) }
        assertTrue(file.isFile)
        assertTrue(local.remove(original, grant(), ::current))
    }

    @Test fun quotaRefusesWithoutEvictionAndExplicitClearHasNoGrantDependency() {
        val location = File(working.root, "vault")
        val unrelated = File(working.root, "ordinary").apply { writeText("separate app data") }
        val bytes = wave()
        val first = offer(bytes)
        val second = offer(bytes, delivery = "e".repeat(64))
        val local = store(location, bytes = 640)
        verify(first, bytes).use { assertEquals(CanonicalRetainedMediaKeep.Kept, local.retain(it, grant(), ::current)) }
        verify(second, bytes).use { assertEquals(CanonicalRetainedMediaKeep.Full, local.retain(it, grant(), ::current)) }
        val unknown = File(location, "ordinary-note.txt").apply { writeText("not a vault item") }
        File(location, "pending-60000000-0000-0000-0000-000000000000.part").writeText("abandoned ciphertext")
        val unsafe = File(location, "0".repeat(64) + ".vault").apply { mkdir() }
        val old = grant()
        revision++
        assertThrows(CanonicalReviewChanged::class.java) { local.remove(first, old, ::current) }
        assertEquals(CanonicalRetainedMediaClear(1, 1, 1), local.clearAll())
        assertTrue(unrelated.isFile)
        assertTrue(unknown.isFile)
        assertTrue(unsafe.isDirectory)
        assertEquals(2, checkNotNull(location.listFiles()).size)
    }
}
