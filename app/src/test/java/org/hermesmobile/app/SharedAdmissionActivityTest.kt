package org.hermesmobile.app

import kotlinx.serialization.json.*
import org.hermesmobile.app.network.*
import org.junit.Assert.*
import org.junit.Test

class SharedAdmissionActivityTest {
    private val owner = CanonicalViewerFixtures.owner
    private val admission = SharedAdmissionReference("observed-admission", 7)

    private fun row(sequence: Long, recordedAt: Long, kind: String = "claimed") = buildJsonObject {
        put("event_id", admission.id + ":" + sequence)
        put("sequence", sequence)
        put("kind", kind)
        put("authority_epoch", owner.authorityEpoch)
        put("execution_generation", 3)
        put("recorded_at_ms", recordedAt)
    }

    private fun pending(id: String = admission.id) = buildJsonObject {
        put("admission_id", id)
        put("sequence", admission.sequence)
        put("ref", buildJsonObject {
            put("profile_id", owner.profileId)
            put("session_id", owner.sessionId)
        })
        put("authority_epoch", owner.authorityEpoch)
        put("execution_generation", 3)
        put("status", "started")
        put("steering", false)
        put("outcome", JsonNull)
        put("input_id", "private-fixture-key")
        put("text", "private-fixture-prompt")
    }

    private fun parse(after: Long, vararg rows: JsonObject) = SharedChatProtocol.admissionActivity(
        owner, admission, after, JsonObject(pending() + ("activity" to JsonArray(rows.toList())))
    )

    @Test fun keepsActivityOrdinalsIndependentOfClockAndReceiptSequence() {
        val read = parse(0, row(1, 80, "admitted"), row(2, 70))
        assertEquals(SharedPromptStatus.Started, read.status)
        assertEquals(listOf(1L, 2L), read.events.map { it.sequence })
        assertEquals(listOf(80L, 70L), read.events.map { it.recordedAtMs })
        assertEquals(listOf(SharedAdmissionEventKind.Admitted, SharedAdmissionEventKind.Claimed), read.events.map { it.kind })
        assertTrue(parse(2).events.isEmpty())
        assertEquals(3L, parse(2, row(3, 90, "unknown")).events.single().sequence)
    }

    @Test fun rejectsDuplicateForeignAndOversizeActivityEvidence() {
        val foreign = JsonObject(row(1, 80) + ("event_id" to JsonPrimitive("other-admission:1")))
        val future = JsonObject(row(1, 80) + ("authority_epoch" to JsonPrimitive(owner.authorityEpoch + 1)))
        val malformed = JsonObject(row(1, 80) + ("recorded_at_ms" to JsonPrimitive("80")))
        for (bad in listOf(foreign, future, malformed, row(1, 80, "tool_started"))) {
            assertTrue(runCatching { parse(0, bad) }.isFailure)
        }
        assertTrue(runCatching { parse(1, row(1, 80)) }.isFailure)
        assertTrue(runCatching { parse(0, row(1, 80), row(1, 80)) }.isFailure)
        assertTrue(runCatching { parse(0, *(1L..26L).map { row(it, 80) }.toTypedArray()) }.isFailure)
        val emptyPage = JsonObject(pending() + ("activity" to JsonArray(emptyList())))
        assertTrue(runCatching { SharedChatProtocol.admissionActivity(owner, admission.copy(sequence = 8), 0, emptyPage) }.isFailure)
        assertTrue(runCatching { SharedChatProtocol.admissionActivity(owner.copy(sessionId = "different"), admission, 0, emptyPage) }.isFailure)
    }

    @Test fun discoveryKeepsOnlyAnExactUniqueActiveAdmissionAndDropsPromptText() {
        val active = pending()
        val projected = SharedChatProtocol.pendingPromptMetadata(JsonArray(listOf(active)))
        assertFalse(projected.toString().contains("private-fixture-prompt"))
        assertEquals(admission, SharedChatProtocol.activeAdmission(owner, projected, 3))
        assertNull(SharedChatProtocol.activeAdmission(owner, projected, 4))
        assertNull(SharedChatProtocol.activeAdmission(owner.copy(sessionId = "different"), projected, 3))
        assertNull(SharedChatProtocol.activeAdmission(owner.copy(authorityEpoch = owner.authorityEpoch + 1), projected, 3))
        assertNull(SharedChatProtocol.activeAdmission(owner, JsonArray(listOf(active, pending("other"))), 3))
        for ((key, value) in mapOf(
            "steering" to JsonPrimitive(true),
            "display_kind" to JsonPrimitive("hidden"),
            "status" to JsonPrimitive("queued")
        )) {
            assertNull(SharedChatProtocol.activeAdmission(owner, JsonArray(listOf(JsonObject(active + (key to value)))), 3))
        }
    }
}
