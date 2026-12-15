package org.hermesmobile.app

import kotlinx.serialization.json.*
import org.hermesmobile.app.network.*
import org.junit.Assert.*
import org.junit.Test

class ConfirmedApprovalTest {
    private val owner = CanonicalViewerFixtures.owner
    private val admission = SharedAdmissionReference("0".repeat(32), 9)
    private val claim = SharedAdmissionExecution(owner.authorityEpoch, 3)
    private fun item(id: String = "a".repeat(32), choice: String = "once") = buildJsonObject {
        put("prompt_id", id)
        put("choice", choice)
    }
    private fun result(vararg rows: JsonObject, status: String = "confirmed") = buildJsonObject {
        put("session_id", owner.sessionId)
        put("admission_id", admission.id)
        put("authority_epoch", owner.authorityEpoch)
        put("execution_generation", 3)
        put("status", status)
        put("decisions", JsonArray(rows.toList()))
    }
    private fun parse(input: JsonObject) = SharedChatProtocol.confirmedApprovals(owner, admission, claim, input)

    @Test fun onlyWitnessedChoicesFromTheExactHistoricalClaimAreVisible() {
        val pair = result(item(), item("b".repeat(32), "deny"))
        val answers = SharedChatProtocol.confirmedApprovals(
            owner.copy(authorityEpoch = owner.authorityEpoch + 1), admission, claim, pair
        )
        assertEquals(listOf(ConfirmedChoice.Once, ConfirmedChoice.Deny), answers.map { it.choice })
        assertEquals(listOf("a".repeat(32), "b".repeat(32)), answers.map { it.requestId })
        assertFalse(answers.toString().contains("a".repeat(32)))
        assertFalse(answers.toString().contains("Deny"))
        assertTrue(parse(result(status = "unknown")).isEmpty())
        for (field in listOf("session_id" to JsonPrimitive("other"), "admission_id" to JsonPrimitive("1".repeat(32)),
            "authority_epoch" to JsonPrimitive(owner.authorityEpoch + 1), "execution_generation" to JsonPrimitive(4),
            "execution_generation" to JsonPrimitive("3"), "actor" to JsonPrimitive("unverified"),
            "choice" to JsonPrimitive("once"), "status" to JsonPrimitive("unknown"))) {
            assertTrue(field.first, runCatching { parse(JsonObject(pair + field)) }.isFailure)
        }
        assertTrue(runCatching { SharedChatProtocol.confirmedApprovals(
            owner.copy(authorityEpoch = owner.authorityEpoch - 1), admission, claim, pair
        ) }.isFailure)
    }

    @Test fun ambiguousOrUnboundedEvidenceNeverConfirmsAnyChoice() {
        val mixed = JsonObject(item() + ("command" to JsonPrimitive("hidden")))
        for (value in listOf(result(), result(status = "settled"), result(item(), item()),
            result(item(), item(choice = "deny")), result(item("client-supplied")), result(item(choice = "always")),
            result(item(choice = "allow")), result(mixed), result(item("A".repeat(32))),
            result(*Array(17) { item(it.toString(16).padStart(32, '0')) }))) {
            assertTrue(runCatching { parse(value) }.isFailure)
        }
    }
}
