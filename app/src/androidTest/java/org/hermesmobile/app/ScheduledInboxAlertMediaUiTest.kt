package org.hermesmobile.app

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.hermesmobile.app.background.ScheduledInboxAlert
import org.hermesmobile.app.background.ScheduledInboxAlertKey
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.ManagementClient
import org.hermesmobile.app.network.ManagementTokens
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ScheduledInboxAlertMediaUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun exactEarlierDeliveryExposesSafeLinksAndAnExplicitReadOnlyPicturePreview() {
        val target = ManagementTarget("a".repeat(64), "https://fixture.test/dashboard/", "default", "fixture · owner")
        val owner = CanonicalFeedOwner(target, "b".repeat(64), "/fixture/profile", "runtime", "saved-chat", 7)
        val access = CanonicalViewerAccess(target, owner.homeId, 2, ManagementClient(target.url, debugHttp = false),
            ManagementTokens("access-fixture", "refresh-fixture", "fixture", "owner", 4102444800))
        val hint = checkNotNull(ScheduledInboxAlertKey.parse("c".repeat(64)))
        val intent = Intent(ScheduledInboxAlert.Action).setData(Uri.parse(ScheduledInboxAlert.uri(hint)))
        val open = checkNotNull(ScheduledInboxAlert.read(intent))
        val notice = CanonicalInboxNotice(hint.value, owner.sessionId, "d".repeat(64), 1, 2, posted = true, seen = false)
        val picture = raster()
        val offer = pictureOffer(owner, notice.deliveryId, picture)
        val latest = CanonicalTranscriptPage(
            listOf(CanonicalTranscriptMessage(TranscriptRole.Activity, "Newer scheduled activity", false, "e".repeat(64))),
            "fixture-earlier-cursor", true
        )
        val earlier = CanonicalTranscriptPage(
            listOf(CanonicalTranscriptMessage(TranscriptRole.Activity,
                "Exact note. [Reference](https://fixture.test/a) [Local path](content://fixture/a)",
                false, notice.deliveryId, completionMedia = listOf(offer))),
            null, false
        )
        val granted = MutableStateFlow(true)
        val reads = AtomicInteger()
        val olderReads = AtomicInteger()
        val previews = AtomicInteger()
        val continues = AtomicInteger()
        val asset = AtomicReference<CanonicalVerifiedCompletionMedia>()
        val links = CopyOnWriteArrayList<String>()
        val browser = object : UriHandler {
            override fun openUri(uri: String) { links += uri }
        }
        fun verify(page: CanonicalTranscriptPage) = ScheduledInboxAlertView.verify(
            hint, access, access, OpenedScheduledInboxAlert(owner, notice, page)
        )

        compose.setContent {
            val current by granted.collectAsState()
            HermesAppTheme(AppPreferences(chinese = false, pinyin = false, reducedMotion = true)) {
                CompositionLocalProvider(LocalUriHandler provides browser) {
                    ScheduledInboxAlertPreview(
                        open, connecting = false, mayPresent = { true },
                        read = { supplied ->
                            assertEquals(hint, supplied)
                            reads.incrementAndGet()
                            verify(latest)
                        },
                        viewCurrent = { current && it.current(target.apiScope, access) },
                        continueConversation = { continues.incrementAndGet() },
                        close = {},
                        readEarlier = { present ->
                            assertSame(latest, present.opened.page)
                            olderReads.incrementAndGet()
                            verify(earlier)
                        },
                        reviewMedia = { present, chosen ->
                            assertTrue(present.opened.exposes(chosen))
                            assertSame(offer, chosen)
                            object : CanonicalCompletionPreview {
                                override val offer = chosen
                                override val generation = access.generation
                                override val expiresAt = access.tokens.expiresAt
                                override val allowRetention = false
                                override fun current() = granted.value
                                override fun storageCurrent() = false
                                override suspend fun awaitInvalidation() { granted.first { !it } }
                                override suspend fun load(): CanonicalVerifiedCompletionMedia {
                                    previews.incrementAndGet()
                                    return verified(chosen, picture).also(asset::set)
                                }
                            }
                        }
                    )
                }
            }
        }
        await("scheduled-inbox-alert-earlier")
        assertEquals(1, reads.get())
        assertEquals(0, olderReads.get())
        assertEquals(0, previews.get())
        compose.onNodeWithTag("canonical-completion-picture-open").assertDoesNotExist()
        compose.onNodeWithTag("scheduled-inbox-alert-earlier").performClick()
        await("canonical-completion-picture-open")
        assertEquals(1, olderReads.get())
        assertEquals(0, previews.get())
        assertTrue(links.isEmpty())
        val list = compose.onNodeWithTag("scheduled-inbox-alert-transcript")
        list.performScrollToNode(hasTestTag("canonical-transcript-link-0"))
        compose.onNodeWithTag("canonical-transcript-link-0").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { links.isNotEmpty() }
        assertEquals(listOf("https://fixture.test/a"), links.toList())
        compose.onNodeWithTag("canonical-transcript-link-1").assertDoesNotExist()

        list.performScrollToNode(hasTestTag("canonical-completion-picture-open"))
        compose.onNodeWithTag("canonical-completion-picture-open").assertIsEnabled().performClick()
        await("canonical-completion-picture")
        compose.onNodeWithTag("canonical-completion-keep").assertDoesNotExist()
        assertEquals(1, previews.get())
        assertEquals(0, continues.get())
        compose.runOnIdle { granted.value = false }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("canonical-completion-picture").fetchSemanticsNodes().isEmpty()
        }
        compose.runOnIdle {
            assertEquals(-1, checkNotNull(asset.get()).readAt(0L, ByteArray(1), 0, 1))
            assertEquals(0, continues.get())
        }
    }

    private fun await(tag: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1 }
    }

    private fun raster(): ByteArray = ByteArrayOutputStream().use { buffer ->
        Bitmap.createBitmap(32, 16, Bitmap.Config.ARGB_8888).let { bitmap ->
            try {
                bitmap.eraseColor(Color.GRAY)
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffer))
                buffer.toByteArray()
            } finally { bitmap.recycle() }
        }
    }

    private fun pictureOffer(owner: CanonicalFeedOwner, delivery: String, png: ByteArray): CanonicalCompletionMedia {
        val id = "f".repeat(64)
        val digest = MessageDigest.getInstance("SHA-256").digest(png).joinToString("") { "%02x".format(it) }
        return CanonicalCompletionMedia.offersForRow(owner, buildJsonObject {
            put("row_kind", "message"); put("role", "user"); put("row_id", 1)
            put("display_kind", "internal_notification")
            put("delivery", buildJsonObject { put("kind", "scheduled"); put("id", delivery) })
            put("scheduled_images", buildJsonArray {
                add(buildJsonObject {
                    put("kind", "image"); put("mime_type", "image/png"); put("id", id)
                    put("size_bytes", png.size); put("sha256", digest)
                })
            })
        }, delivery, includePictures = true).single()
    }

    private fun verified(offer: CanonicalCompletionMedia, bytes: ByteArray): CanonicalVerifiedCompletionMedia =
        offer.startTransfer(offer.owner).use { transfer ->
            val part = checkNotNull(transfer.nextRequest(offer.owner))
            assertEquals(bytes.size, part.limit)
            transfer.accept(offer.owner, part, buildJsonObject {
                put("session_id", offer.owner.sessionId); put("delivery_id", offer.deliveryId); put("attachment_id", offer.id)
                put("offset", 0); put("next_offset", bytes.size); put("total_bytes", bytes.size); put("done", true)
                put("content_base64", Base64.getEncoder().encodeToString(bytes))
            })
            checkNotNull(transfer.takeVerified(offer.owner))
        }
}
