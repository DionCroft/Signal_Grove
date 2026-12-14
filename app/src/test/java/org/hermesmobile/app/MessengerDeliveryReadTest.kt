package org.hermesmobile.app

import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import org.junit.Assert.*
import org.junit.Test

class MessengerDeliveryReadTest {
    private val owner = CanonicalFeedOwner(
        ManagementTarget("a".repeat(64), "https://hermes.invalid/", "default", "fixture"),
        "b".repeat(64), "/fixture/home", "runtime", "one", 9
    )
    private val id = "d".repeat(64)
    private val other = "f".repeat(64)
    private val features = setOf("session-transcript-v1", "session-private-notes-v1", "session-delivery-identity-v1")
    private val note = buildJsonObject {
        put("row_kind", "message")
        put("display_kind", "internal_notification")
        put("row_id", 81)
        put("role", "user")
        put("text", "fixture")
        putJsonObject("delivery") { put("kind", "private"); put("id", id) }
    }

    private fun page(
        ids: JsonElement?, order: TranscriptOrder = TranscriptOrder.Latest, rows: List<JsonObject> = listOf(note)
    ) = CanonicalTranscriptPage.parse(buildJsonObject {
        put("session_id", owner.sessionId)
        put("rows", JsonArray(rows))
        put("reset", false)
        put("next_cursor", "cursor")
        if (ids != null) put("delivery_reads", ids)
    }, owner.sessionId, null, true, order, privateNoteOwner = owner)

    private fun runtime(from: CanonicalFeedOwner, capabilities: Set<String> = features) =
        CanonicalRuntimeBinding(from.target, from.homeId, from.profileId, from.instanceId, from.authorityEpoch, capabilities)

    @Test fun onlyNegotiatedOwnerReadBindsExactRowSessionInstanceAndEpoch() {
        assertNull(page(null).messages.single().deliveryRead)
        val receipt = checkNotNull(page(JsonArray(emptyList())).messages.single().deliveryRead)
        assertFalse(receipt.seen)
        assertTrue(receipt.availableOn(runtime(owner), owner))
        for (feature in features) assertFalse(receipt.availableOn(runtime(owner, features - feature), owner))
        for (foreign in listOf(
            owner.copy(profileId = "foreign"), owner.copy(homeId = other), owner.copy(instanceId = "another"),
            owner.copy(authorityEpoch = 10), owner.copy(target = owner.target.copy(actor = "other"))
        )) {
            assertFalse(receipt.availableOn(runtime(foreign), owner))
            assertFalse(receipt.availableOn(runtime(foreign), foreign))
        }
        assertFalse(receipt.availableOn(runtime(owner), owner.copy(sessionId = "other")))
        val expected = buildJsonObject {
            put("session_id", owner.sessionId)
            put("instance_id", "runtime")
            put("authority_epoch", 9)
            put("delivery_id", id)
            put("row_id", 81)
        }
        assertEquals(expected, receipt.request())
        val confirmed = JsonObject(expected + ("read" to JsonPrimitive(true)))
        receipt.requireAcknowledgement(confirmed)
        for (key in confirmed.keys + "unexpected") {
            val invalid = JsonObject(confirmed + (key to JsonPrimitive("other")))
            assertTrue(runCatching { receipt.requireAcknowledgement(invalid) }.exceptionOrNull() is GatewayProtocolException)
        }
    }

    @Test fun exactReceiptDeltasAreBoundedAndQuietPagesCanCarryEarlierReads() {
        val read = page(JsonArray(listOf(JsonPrimitive(id))))
        assertTrue(checkNotNull(read.messages.single().deliveryRead).seen)
        assertEquals(setOf(id), read.readIds)
        val quiet = page(JsonArray(listOf(JsonPrimitive(other))), TranscriptOrder.Oldest, emptyList())
        assertTrue(quiet.messages.isEmpty())
        assertEquals(setOf(other), quiet.readIds)
        assertEquals(setOf(other), CanonicalInboxPage("cursor", 0, emptyList(), readIds = quiet.readIds).readIds)
        for (invalid in listOf(
            JsonNull, JsonPrimitive(true), JsonArray(listOf(JsonPrimitive(id), JsonPrimitive(id))),
            JsonArray(listOf(JsonPrimitive("bad-id"))), JsonArray(listOf(JsonPrimitive(other))),
            JsonArray(List(CanonicalDeliveryRead.Limit + 1) { JsonPrimitive(it.toString().padStart(64, '0')) })
        )) {
            assertTrue(runCatching { page(invalid) }.exceptionOrNull() is GatewayProtocolException)
        }
    }
}
