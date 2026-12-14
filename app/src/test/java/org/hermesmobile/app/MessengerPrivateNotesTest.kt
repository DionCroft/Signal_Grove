package org.hermesmobile.app

import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import org.junit.Assert.*
import org.junit.Test

class MessengerPrivateNotesTest {
    private val owner = CanonicalFeedOwner(
        ManagementTarget("a".repeat(64), "https://hermes.invalid/", "default", "test actor"),
        "b".repeat(64), "/fixture/home", "fixture", "one", 2
    )
    private val id = "d".repeat(64)
    private fun note(kind: String = "private", digest: String = id) = buildJsonObject {
        put("row_kind", "message")
        put("display_kind", "internal_notification")
        put("row_id", 8)
        put("role", "user")
        put("text", "Ready https://example.invalid/")
        putJsonObject("delivery") { put("kind", kind); put("id", digest) }
    }

    private fun parse(
        vararg rows: JsonObject,
        sender: CanonicalFeedOwner? = owner,
        identities: Boolean = true,
        order: TranscriptOrder = TranscriptOrder.Latest,
        media: CanonicalFeedOwner? = null
    ) = CanonicalTranscriptPage.parse(buildJsonObject {
        put("session_id", owner.sessionId)
        put("rows", JsonArray(rows.toList()))
        put("reset", false)
        put("next_cursor", "cursor")
    }, owner.sessionId, null, identities, order, playableMediaOwner = media, privateNoteOwner = sender)

    @Test fun foregroundAndInboxUseTheSameOpaqueIdentity() {
        for (order in TranscriptOrder.entries) {
            val message = parse(note(), order = order).messages.single()
            assertEquals(TranscriptRole.Activity, message.role)
            assertEquals(id, message.deliveryId)
            assertEquals("Ready https://example.invalid/", message.text)
            assertTrue(message.completionMedia.isEmpty())
        }
        assertEquals(id, parse(note("scheduled"), sender = null).messages.single().deliveryId)
        assertNull(parse(note(), sender = null, identities = false).messages.single().deliveryId)
    }

    @Test fun unnegotiatedForeignAndMalformedRowsCannotAdvanceTheInbox() {
        fun refused(block: () -> Unit) = assertTrue(runCatching(block).exceptionOrNull() is GatewayProtocolException)
        refused { parse(note(), sender = null) }
        refused { parse(note(), identities = false) }
        refused { parse(note(), sender = owner.copy(sessionId = "other")) }
        refused { parse(note(), sender = owner.copy(target = owner.target.copy(url = "http://hermes.invalid/"))) }
        refused { parse(note(), media = owner.copy(profileId = "other")) }
        refused { parse(note(), note()) }
        refused { parse(note(), note("scheduled")) }
        refused { parse(note("unexpected")) }
        refused { parse(note(digest = "d".repeat(63))) }
        for (altered in listOf(
            "row_id" to JsonPrimitive(0), "role" to JsonPrimitive("assistant"),
            "display_kind" to JsonPrimitive("ordinary"), "text" to JsonPrimitive(" "),
            "playable_media" to JsonArray(emptyList()), "scheduled_images" to JsonArray(emptyList()),
            "media" to JsonArray(emptyList())
        )) refused { parse(JsonObject(note() + altered)) }
    }
}
