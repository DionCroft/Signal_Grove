package org.hermesmobile.app

import kotlinx.serialization.json.*
import org.hermesmobile.app.data.Conversation
import org.hermesmobile.app.network.ControlProtocol
import org.junit.Assert.*
import org.junit.Test

class ControlDecisionPreflightTest {
    private val chat = Conversation("c", "scope", "session", runId = "r", status = "running",
        admissionId = "a", executionGeneration = 3L)
    private val request = buildJsonObject {
        put("prompt_id", "p")
        put("kind", "clarify")
        put("question", "Which image?")
        put("execution_generation", 3)
    }
    private val run = buildJsonObject {
        put("status", "running")
        put("run_id", "r")
        put("session_id", "session")
        put("admission_id", "a")
        put("execution_generation", 3)
        put("pending_controls", JsonArray(listOf(request)))
    }
    private val reviewed = ControlProtocol.snapshot(run, chat.runId).single().stored(chat.key)
    private fun JsonObject.setField(key: String, value: JsonElement) = JsonObject(this + (key to value))
    private fun checkRows(vararg rows: JsonObject) = ControlProtocol.currentDecision(
        run.setField("pending_controls", JsonArray(rows.toList())), chat, reviewed
    )

    @Test fun staleEnvelopeCannotAuthorizeAnOtherwiseExactPrompt() {
        assertNotNull(ControlProtocol.currentDecision(run, chat, reviewed))
        for (state in listOf("completed", "failed", "cancelled", "interrupted", "unknown", "queued", "stopping")) {
            assertNull(ControlProtocol.currentDecision(run.setField("status", JsonPrimitive(state)), chat, reviewed))
        }
        for (key in listOf("run_id", "session_id", "admission_id")) {
            assertNull(ControlProtocol.currentDecision(run.setField(key, JsonPrimitive("other")), chat, reviewed))
            assertNull(checkRows(request.setField(key, JsonPrimitive("other"))))
        }
        for (wrong in listOf(JsonPrimitive(4), JsonPrimitive("3"), JsonNull)) {
            assertNull(ControlProtocol.currentDecision(run.setField("execution_generation", wrong), chat, reviewed))
            assertNull(checkRows(request.setField("execution_generation", wrong)))
        }
        assertNull(ControlProtocol.currentDecision(run, chat.copy(executionGeneration = 4L), reviewed))
    }

    @Test fun onlyOneUnambiguousPromptCanBeAnswered() {
        val inherited = JsonObject(request - "execution_generation")
        val alias = request.setField("request_id", JsonPrimitive("p"))
        val other = request.setField("prompt_id", JsonPrimitive("other"))
        assertNotNull(checkRows(inherited, other))
        assertNotNull(checkRows(alias))
        assertNull(checkRows())
        assertNull(checkRows(other))
        assertNull(checkRows(request, request))
        assertNull(checkRows(request.setField("request_id", JsonPrimitive("other"))))
        assertNull(checkRows(request, other.setField("request_id", JsonPrimitive("p"))
            .setField("kind", JsonPrimitive("secret"))))
        assertNull(checkRows(request.setField("question", JsonPrimitive("Different question?"))))
    }

    @Test fun legacyApprovalKeepsItsOwnIdentityAndNeverOverridesAnEmptyControlList() {
        val old = chat.copy(executionGeneration = null, admissionId = "")
        val legacy = buildJsonObject {
            put("status", "waiting_for_approval")
            put("approval", buildJsonObject {
                put("request_id", "p")
                put("description", "Sample approval")
                put("choices", buildJsonArray { add("once"); add("deny") })
            })
        }
        val prompt = ControlProtocol.snapshot(legacy, old.runId).single().stored(old.key)
        assertNotNull(ControlProtocol.currentDecision(legacy, old, prompt))
        assertNull(ControlProtocol.currentDecision(legacy.setField("pending_controls", JsonArray(emptyList())), old, prompt))
    }
}
