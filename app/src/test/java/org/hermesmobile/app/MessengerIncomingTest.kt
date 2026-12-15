package org.hermesmobile.app

import java.util.Base64
import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.GatewayProtocolException
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Test

class MessengerIncomingTest {
    private val chat = "fixture:test"

    @Test fun invalidReferencesCannotStandInForAnEmptyStoredMessage() {
        val local = ImageRef("a".repeat(64), "image/jpeg", 2, 2)
        val remote = ImageRef(url = "https://example.invalid/photo?private=1")
        val message = ChatMessage("m", chat, "assistant", "", imagesJson = ImageContent.encode(listOf(local, remote)))
        val bubble = storedBubbles(chat, listOf(message)).single()
        val attachments = bubble.incoming as MessengerIncoming.Stored
        assertEquals(chat, attachments.thread)
        assertEquals(listOf(local), ImageContent.refs(attachments.local!!))
        assertEquals(remote.url, attachments.remote.single().address)
        assertFalse(attachments.toString().contains("photo"))
        assertFalse(attachments.remote.single().toString().contains("private"))
        assertTrue(storedBubbles("other:test", listOf(message)).isEmpty())
        assertTrue(storedBubbles(chat, listOf(message.copy(role = "tool"))).isEmpty())
        assertNotNull(storedBubbles(chat, listOf(message.copy(role = "user"))).single().incoming)
        for (images in listOf(
            "[]", "[ ]", "", "[null]", "{}", "not-json",
            """[{"mime":"image/jpeg","unavailable":true}]""",
            ImageContent.encode(listOf(ImageRef(unavailable = true))).replace("true", "\"true\""),
            ImageContent.encode(listOf(remote.copy(unavailable = true))),
            ImageContent.encode(listOf(local.copy(unavailable = true))),
            ImageContent.encode(listOf(local.copy(url = remote.url))),
            ImageContent.encode(listOf(ImageRef(url = "http://example.invalid/photo")))
        )) {
            assertTrue(storedBubbles(chat, listOf(message.copy(imagesJson = images))).isEmpty())
            val kept = storedBubbles(chat, listOf(message.copy(content = "Caption", imagesJson = images))).single()
            assertEquals("Caption", kept.text)
            assertNull(kept.incoming)
        }
    }

    @Test fun unavailableImagesKeepTheOriginalRowWithoutCreatingTextOrActions() {
        val missing = ImageRef(unavailable = true)
        val refs = ImageContent.encode(listOf(missing, missing))
        val row = ChatMessage("m", chat, "assistant", "", timestamp = 1_700_000_000_000L, imagesJson = refs)
        for (role in listOf("assistant", "user", HermesActivityChatRole)) {
            val bubble = storedBubbles(chat, listOf(row.copy(role = role))).single()
            assertEquals("", bubble.text)
            assertEquals(row.timestamp, bubble.time)
            assertNull(bubble.regenerationText())
            val incoming = bubble.incoming as MessengerIncoming.Stored
            assertEquals(chat, incoming.thread)
            assertTrue(incoming.unavailableImage)
            assertNull(incoming.local)
            assertTrue(incoming.remote.isEmpty())
        }
        assertTrue(storedBubbles("other:test", listOf(row)).isEmpty())
        assertTrue(storedBubbles(chat, listOf(row.copy(role = "tool"))).isEmpty())
        assertTrue(storedBubbles(chat, listOf(row.copy(imagesJson = "[]"))).isEmpty())
        val local = ImageRef("a".repeat(64), "image/jpeg", 2, 2)
        val remote = ImageRef(url = "https://example.invalid/project")
        val mixed = row.copy(content = "Caption", imagesJson = ImageContent.encode(listOf(missing, local, remote)))
        val bubble = storedBubbles(chat, listOf(mixed)).single()
        assertEquals("Caption", bubble.text)
        val incoming = bubble.incoming as MessengerIncoming.Stored
        assertTrue(incoming.unavailableImage)
        assertEquals(listOf(local), ImageContent.refs(checkNotNull(incoming.local)))
        assertEquals(remote.url, incoming.remote.single().address)
        val valid = row.copy(imagesJson = ImageContent.encode(listOf(local, remote)))
        assertFalse(checkNotNull(messengerStoredIncoming(valid)).unavailableImage)
    }

    @Test fun linksAreReviewedByActualDestinationAndIgnoreImagesLabelsAndCode() {
        val text = """
            [https://misleading.invalid/](https://real.invalid/a)
            https://bare.invalid/article. <https://real.invalid/a>
            ![https://alt.invalid/pic](https://image.invalid/photo)
            ~~~
            https://code.invalid/
            ~~~
        """.trimIndent()
        val actual = messengerLinks(text)
        assertEquals(listOf("real.invalid", "bare.invalid"), actual.map { it.host })
        assertEquals("https://bare.invalid/article", actual.last().address)
        assertTrue(messengerLinks("https://example.invalid/" + "a".repeat(33_000)).isEmpty())
        assertEquals(8, messengerLinks((1..15).joinToString(" ") { "https://example.invalid/" + it }).size)
    }

    @Test fun linksRejectCredentialsAmbiguousAuthorityAndUnsafeSchemes() {
        for (address in listOf(
            "http://unsigned.invalid", "file:///device", "content://example/a", "javascript:alert(1)",
            "https://me:password@example.invalid", "https://example.invalid:65536/", "https://example.invalid:0/",
            "https://example.invalid:/", "https://example.invalid\\@evil.invalid", "https://bad.invalid/\nother",
            "https://example.invalid/\u202eevil", "https:///missing", "https://example.invalid/" + "a".repeat(2048)
        )) assertNull(MessengerDestination.parse(address))
    }

    private val owner = CanonicalFeedOwner(
        ManagementTarget("a".repeat(64), "https://fixture.invalid/", "fixture", "fixture · owner"),
        "b".repeat(64), "fixture-profile", "fixture-runtime", "test", 7
    )

    private fun page(row: JsonObject, inline: Boolean = false, playable: Boolean = false) =
        CanonicalTranscriptPage.parse(
            buildJsonObject {
                put("session_id", "test")
                put("rows", JsonArray(listOf(row)))
                put("next_cursor", JsonNull)
                put("reset", false)
            }, "test", null, withMedia = inline, withDeliveryIdentity = true,
            playableMediaOwner = if (playable) owner else null
        )

    @Test fun anImageOnlyReplyRequiresNegotiatedValidatedMediaAndRespectsRedaction() {
        val image = buildJsonObject {
            put("kind", "image")
            put("id", "f".repeat(64))
            put("mime_type", "image/png")
            put("size_bytes", Base64.getDecoder().decode(CanonicalFixturePng).size)
            put("content_base64", CanonicalFixturePng)
        }
        val row = buildJsonObject {
            put("row_kind", "message")
            put("role", "assistant")
            put("row_id", 1)
            put("text", "")
            put("media", JsonArray(listOf(image)))
        }
        val incoming = liveBubbles(page(row, inline = true)).single().incoming as MessengerIncoming.Live
        assertEquals(1, incoming.message.images.size)
        assertTrue(incoming.message.text.isBlank())
        assertTrue(page(row).messages.isEmpty())
        val redacted = JsonObject(row + ("display_content" to JsonPrimitive("")))
        assertTrue(page(redacted, inline = true).messages.isEmpty())
        val invalid = JsonObject(row + ("media" to JsonArray(listOf(JsonNull))))
        assertTrue(page(invalid, inline = true).messages.isEmpty())
    }

    @Test fun captionlessScheduledAudioAndVideoStayOnTheSameAuthorizedMessage() {
        fun descriptor(kind: String, mime: String, id: String) = buildJsonObject {
            put("kind", kind)
            put("mime_type", mime)
            put("id", id.repeat(64))
            put("size_bytes", 60)
            put("sha256", "e".repeat(64))
        }
        val row = buildJsonObject {
            put("row_kind", "message")
            put("role", "user")
            put("display_kind", "internal_notification")
            put("row_id", 1)
            put("text", "")
            put("delivery", buildJsonObject { put("kind", "scheduled"); put("id", "c".repeat(64)) })
            put("playable_media", JsonArray(listOf(
                descriptor("audio", "audio/wav", "d"), descriptor("video", "video/mp4", "f")
            )))
        }
        val bubble = liveBubbles(page(row, playable = true)).single()
        assertFalse(bubble.fromPhone)
        val media = (bubble.incoming as MessengerIncoming.Live).message.completionMedia
        assertEquals(listOf("audio/wav", "video/mp4"), media.map { it.mimeType })
        assertTrue(media.all { it.owner == owner && it.deliveryId == "c".repeat(64) })
        assertThrows(GatewayProtocolException::class.java) { page(row) }
        assertTrue(page(JsonObject(row - "delivery"), playable = true).messages.isEmpty())
        val invalid = JsonObject(row + ("playable_media" to JsonArray(listOf(JsonNull))))
        assertThrows(GatewayProtocolException::class.java) { page(invalid, playable = true) }
    }

    @Test fun unsupportedOrAmbiguousScheduledAttachmentsPreserveOnlyCaptionAndWarning() {
        fun sound(id: String, mime: String = "audio/wav") = buildJsonObject {
            put("kind", "audio"); put("mime_type", mime); put("id", id.repeat(64))
            put("size_bytes", 60); put("sha256", "e".repeat(64))
        }
        fun row(items: JsonElement) = buildJsonObject {
            put("row_kind", "message"); put("role", "user"); put("row_id", 1)
            put("display_kind", HermesInternalNotificationKind)
            put("delivery", buildJsonObject { put("kind", "scheduled"); put("id", "a".repeat(64)) })
            put("text", "Your report"); put("playable_media", items)
        }
        val valid = sound("1")
        val bad = sound("2", "audio/unknown")
        for (items in listOf(
            JsonArray(listOf(valid, bad)), JsonArray(listOf(valid, valid)),
            JsonArray(listOf(valid, sound("2"), sound("3"))),
            JsonObject(mapOf("url" to JsonPrimitive("https://private.invalid/file")))
        )) {
            val source = row(items)
            val bubble = liveBubbles(page(source, playable = true)).single()
            val message = (bubble.incoming as MessengerIncoming.Live).message
            assertEquals("Your report", bubble.text)
            assertTrue(message.attachmentsUnavailable)
            assertTrue(message.completionMedia.isEmpty())
            assertTrue(message.images.isEmpty())
            assertTrue(messengerLinks(bubble.text).isEmpty())
            assertFalse(message.toString().contains("private.invalid"))
            assertThrows(GatewayProtocolException::class.java) {
                page(JsonObject(source + ("text" to JsonPrimitive(""))), playable = true)
            }
            assertNull(liveBubbles(page(source)).single().incoming)
            assertNull(liveBubbles(page(JsonObject(source - "delivery"), playable = true)).single().incoming)
        }
        assertNull(liveBubbles(page(row(JsonArray(emptyList())), playable = true)).single().incoming)
        assertFalse(page(row(JsonArray(listOf(valid))), playable = true).messages.single().attachmentsUnavailable)
    }

    @Test fun seekIsBoundedAndSpeedReturnsToNormal() {
        var playback = CanonicalPlaybackPosition(0, 9000, 1f)
        assertEquals(0L, playback.seekTarget(-1f))
        assertEquals(4500L, playback.seekTarget(.5f))
        assertEquals(8999L, playback.seekTarget(2f))
        assertNull(playback.seekTarget(Float.NaN))
        assertNull(playback.copy(durationMs = 0).seekTarget(.5f))
        val speeds = (1..5).map {
            playback = playback.copy(speed = playback.nextSpeed())
            playback.speed
        }
        assertEquals(listOf(1.25f, 1.5f, 2f, .75f, 1f), speeds)
    }
}
