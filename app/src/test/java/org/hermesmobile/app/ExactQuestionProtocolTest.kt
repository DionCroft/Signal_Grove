package org.hermesmobile.app

import java.security.MessageDigest
import kotlinx.serialization.json.*
import org.hermesmobile.app.network.*
import org.junit.Assert.*
import org.junit.Test

class ExactQuestionProtocolTest {
    private val protocol = ExactQuestionProtocol
    private val row = buildJsonObject {
        put("kind", "clarify")
        put("prompt_id", "fa1234abcd")
        put("execution_generation", 7)
        put("question", "Which input? 你好")
        put("multi_select", false)
        put("choices", JsonArray(emptyList()))
    }
    private val q = requireNotNull(protocol.parse(row))
    private val claim = protocol.claim("chat", q)
    private fun JsonObject.changed(key: String, value: JsonElement) = JsonObject(this + (key to value))

    @Test fun strictDirectQuestionAndUtf8Answer() {
        for ((k, v) in listOf(
            "kind" to JsonPrimitive("approval"), "multi_select" to JsonPrimitive(true),
            "choices" to JsonArray(listOf(JsonPrimitive("red"))), "prompt_id" to JsonPrimitive("a"),
            "question" to JsonPrimitive(" "), "question" to JsonPrimitive("文".repeat(1366)),
            "execution_generation" to JsonPrimitive("7")
        )) assertNull(protocol.parse(row.changed(k, v)))
        for (bad in listOf(" ", "a\u0000", "a\u0081", "\ud800", "文".repeat(1366))) {
            assertFalse(protocol.validAnswer(bad))
        }
        assertTrue(protocol.validAnswer("文".repeat(1365) + "\n"))
        assertFalse(q.toString().contains(q.question))
    }

    @Test fun responsesRequireFullClaimExactDigestAndOneRecognizedStatus() {
        val digest = MessageDigest.getInstance("SHA-256").digest(q.question.toByteArray()).joinToString("") { "%02x".format(it) }
        val pending = claim.changed("status", JsonPrimitive("pending"))
            .changed("review_id", JsonPrimitive("c".repeat(32))).changed("question_sha256", JsonPrimitive(digest))
        val review = requireNotNull(protocol.review("chat", q, pending))
        assertFalse(review.toString().contains(review.reviewId))
        assertEquals(claim.keys + setOf("review_id", "answer"), protocol.answer("chat", review, "A").keys)
        assertNull(protocol.review("chat", q, claim.changed("status", JsonPrimitive("unavailable"))))
        val resolved = claim.changed("status", JsonPrimitive("resolved"))
        assertTrue(protocol.resolved("chat", review, resolved))
        assertFalse(protocol.resolved("chat", review, claim.changed("status", JsonPrimitive("unavailable"))))
        for (key in claim.keys + "extra") {
            assertTrue(runCatching { protocol.review("chat", q, pending.changed(key, JsonPrimitive("other"))) }.isFailure)
            assertTrue(runCatching { protocol.resolved("chat", review, resolved.changed(key, JsonPrimitive("other"))) }.isFailure)
        }
        for (key in listOf("review_id", "question_sha256", "status")) {
            assertTrue(runCatching { protocol.review("chat", q, pending.changed(key, JsonPrimitive("other"))) }.isFailure)
        }
        assertTrue(runCatching { protocol.resolved("chat", review, resolved.changed("status", JsonPrimitive("settled"))) }.isFailure)
    }
}
