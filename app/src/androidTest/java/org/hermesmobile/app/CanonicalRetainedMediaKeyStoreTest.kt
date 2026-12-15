package org.hermesmobile.app

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.hermesmobile.app.data.RetainedMediaProfile
import org.hermesmobile.app.ui.ProfileMediaCleanup
import org.hermesmobile.app.ui.Words
import org.junit.Rule
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.hermesmobile.app.data.CanonicalCompletionMedia
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.data.CanonicalRetainedMediaGrant
import org.hermesmobile.app.data.CanonicalRetainedMediaKeep
import org.hermesmobile.app.data.CanonicalRetainedMediaPresence
import org.hermesmobile.app.data.CanonicalRetainedMediaStore
import org.hermesmobile.app.data.CanonicalReviewChanged
import org.hermesmobile.app.data.CanonicalVerifiedCompletionMedia
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.ui.completionDecoderSupports
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CanonicalRetainedMediaKeyStoreTest {
    @get:Rule val compose = createComposeRule()

    @Test fun reviewWithRealKeysCancelsOnProfileSwitchAndRemovesOnlyReviewedCopies() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(context.noBackupFilesDir.toPath(), "retention-review-").toFile()
        val alias = "signal_grove_retention_fixture_" + UUID.randomUUID()
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val store = CanonicalRetainedMediaStore.forAndroidKeyStore(root, alias)
        val bytes = wavFixture()
        val first = offer(bytes)
        val second = offer(bytes, first.owner.copy(target = first.owner.target.copy(profile = "other")))
        val expires = System.currentTimeMillis() / 1000 + 180
        val selected = mutableStateOf(first.owner)
        val shown = mutableStateOf(true)
        fun grant(item: CanonicalCompletionMedia) = CanonicalRetainedMediaGrant(item.owner, 1, expires)
        fun reviewAll() {
            compose.onNodeWithTag("retained-media-review").performClick()
            val delete = compose.onNodeWithTag("retained-media-delete-reviewed")
            delete.assertIsNotEnabled()
            compose.onNodeWithTag("retained-media-age-0").performScrollTo().performClick()
            compose.waitUntil(15_000) {
                compose.onAllNodes(hasTestTag("retained-media-delete-reviewed") and isEnabled())
                    .fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithTag("retained-media-count").assertTextContains("1", substring = true)
        }
        try {
            listOf(first, second).forEach { item ->
                verified(item, bytes).use {
                    assertEquals(CanonicalRetainedMediaKeep.Kept, store.retain(it, grant(item)) { true })
                }
            }
            compose.setContent {
                val owner = selected.value
                val profile = RetainedMediaProfile(owner.target, owner.homeId, 1, expires)
                if (shown.value) MaterialTheme {
                    key(profile) { ProfileMediaCleanup(store, profile) { selected.value == owner } }
                }
            }
            reviewAll()
            compose.runOnIdle { selected.value = second.owner }
            compose.onNodeWithTag("retained-media-delete-reviewed").assertDoesNotExist()
            assertEquals(2, checkNotNull(root.listFiles()).size)
            reviewAll()
            compose.onNodeWithText(Words.Cancel.en, substring = true).performClick()
            assertEquals(2, checkNotNull(root.listFiles()).size)
            reviewAll()
            compose.onNodeWithTag("retained-media-delete-reviewed").performClick()
            compose.waitUntil(15_000) {
                compose.onAllNodesWithTag("retained-media-delete-reviewed").fetchSemanticsNodes().isEmpty()
            }
            assertEquals(CanonicalRetainedMediaPresence.Missing, store.status(second, grant(second)) { true })
            checkNotNull(store.open(first, grant(first)) { true }).close()
        } finally {
            compose.runOnIdle { shown.value = false }
            compose.waitForIdle()
            try {
                store.clearAll()
                assertTrue(root.delete())
            } finally {
                if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
            }
        }
    }

    @Test fun androidKeyStoreReopensMultiBlockMediaAndClearRemovesOnlyTheFixture() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(context.noBackupFilesDir.toPath(), "retained-media-fixture-").toFile()
        val alias = "signal_grove_retention_fixture_${UUID.randomUUID()}"
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val scoped = CanonicalRetainedMediaStore.forAndroidKeyStore(root, alias)
        val fixture = wavFixture()
        val offer = offer(fixture)
        val grant = CanonicalRetainedMediaGrant(offer.owner, 1, System.currentTimeMillis() / 1000 + 120)
        try {
            assertFalse(keyStore.containsAlias(alias))
            assertEquals(CanonicalRetainedMediaPresence.Missing, scoped.status(offer, grant) { it === grant })
            assertFalse(keyStore.containsAlias(alias))
            val first = verified(offer, fixture)
            try {
                assertTrue(completionDecoderSupports(first))
                assertEquals(CanonicalRetainedMediaKeep.Kept, scoped.retain(first, grant) { it === grant })
            } finally {
                first.close()
            }
            assertTrue(keyStore.containsAlias(alias))
            val savedFile = checkNotNull(root.listFiles()).single()
            val ciphertext = savedFile.readBytes()
            val restartedOwner = offer.owner.copy(instanceId = "fixture-restarted", authorityEpoch = 2)
            val renewedOffer = offer(fixture, restartedOwner)
            val renewedGrant = CanonicalRetainedMediaGrant(restartedOwner, 2, System.currentTimeMillis() / 1000 + 120)
            val reopened = CanonicalRetainedMediaStore.forAndroidKeyStore(root, alias)
            assertThrows(CanonicalReviewChanged::class.java) { reopened.open(renewedOffer, grant) { it === grant } }
            assertThrows(CanonicalReviewChanged::class.java) { reopened.open(offer, grant) { it === renewedGrant } }
            val fromVault = checkNotNull(reopened.open(renewedOffer, renewedGrant) { it === renewedGrant })
            try {
                assertTrue(completionDecoderSupports(fromVault))
                val readback = ByteArray(fromVault.sizeBytes)
                assertEquals(readback.size, fromVault.readAt(0, readback, 0, readback.size))
                assertArrayEquals(fixture, readback)
            } finally {
                fromVault.close()
            }
            assertEquals(listOf(savedFile), checkNotNull(root.listFiles()).toList())
            assertArrayEquals(ciphertext, savedFile.readBytes())
            assertEquals(1, reopened.clearAll().removedItems)
            assertEquals(CanonicalRetainedMediaPresence.Missing, reopened.status(renewedOffer, renewedGrant) { it === renewedGrant })
        } finally {
            try {
                scoped.clearAll()
                assertTrue(root.delete())
            } finally {
                if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
            }
        }
    }

    private fun wavFixture(): ByteArray {
        val sampleBytes = 300 * 1024
        return ByteBuffer.allocate(44 + sampleBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + sampleBytes); put("WAVEfmt ".toByteArray()); putInt(16)
            putShort(1); putShort(1); putInt(8_000); putInt(16_000); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(sampleBytes)
            repeat(sampleBytes) { put((it and 0x7f).toByte()) }
        }.array()
    }

    private fun offer(wave: ByteArray, currentOwner: CanonicalFeedOwner? = null): CanonicalCompletionMedia {
        val owner = currentOwner ?: CanonicalFeedOwner(ManagementTarget("a".repeat(64),
            "https://fixture.invalid/dashboard/", "fixture", "fixture · owner"),
            "b".repeat(64), "fixture", "fixture", "fixture", 1)
        val delivery = "c".repeat(64)
        val row = buildJsonObject {
            put("row_kind", "message"); put("role", "user"); put("row_id", 1)
            put("display_kind", "internal_notification")
            put("delivery", buildJsonObject { put("kind", "scheduled"); put("id", delivery) })
            put("playable_media", buildJsonArray {
                add(buildJsonObject {
                    put("kind", "audio"); put("mime_type", "audio/wav"); put("id", "d".repeat(64))
                    put("size_bytes", wave.size)
                    put("sha256", MessageDigest.getInstance("SHA-256").digest(wave).joinToString("") { "%02x".format(it) })
                })
            })
        }
        return CanonicalCompletionMedia.offersForRow(owner, row, delivery).single()
    }

    private fun verified(offer: CanonicalCompletionMedia, wave: ByteArray): CanonicalVerifiedCompletionMedia =
        offer.startTransfer(offer.owner).use { transfer ->
            while (true) {
                val chunk = transfer.nextRequest(offer.owner) ?: break
                val end = chunk.offset + chunk.limit
                transfer.accept(offer.owner, chunk, buildJsonObject {
                    put("session_id", offer.owner.sessionId); put("delivery_id", offer.deliveryId); put("attachment_id", offer.id)
                    put("offset", chunk.offset); put("next_offset", end); put("total_bytes", wave.size); put("done", end == wave.size)
                    put("content_base64", Base64.getEncoder().encodeToString(wave.copyOfRange(chunk.offset, end)))
                })
            }
            checkNotNull(transfer.takeVerified(offer.owner))
        }
}
