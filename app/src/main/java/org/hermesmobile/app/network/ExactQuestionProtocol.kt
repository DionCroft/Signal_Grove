package org.hermesmobile.app.network

import java.security.MessageDigest
import kotlinx.serialization.json.*

/** The text belongs to this foreground review only. Never place it in diagnostics or history. */
internal class ExactQuestion(val id: String, val generation: Long, val question: String) {
    override fun toString() = "ExactQuestion(redacted)"
}

internal class QuestionReview(val question: ExactQuestion, val reviewId: String) {
    override fun toString() = "QuestionReview(redacted)"
}

internal object ExactQuestionProtocol {
    const val Capability = "clarify-exact-v1"
    const val Current = "clarify.current"
    const val Respond = "clarify.respond_exact"
    private val idPattern = Regex("[0-9a-f]{10}")
    private val reviewPattern = Regex("[0-9a-f]{32}")

    private fun JsonObject.string(field: String) = (get(field) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun valid(text: String, maxBytes: Int): Boolean {
        if (text.length > maxBytes || text.isBlank() || text.any { it.isISOControl() && it != '\n' }) return false
        val bytes = text.toByteArray(Charsets.UTF_8)
        return bytes.size <= maxBytes && bytes.toString(Charsets.UTF_8) == text
    }

    fun validAnswer(text: String) = valid(text, 4096)

    fun parse(obj: JsonObject): ExactQuestion? {
        if (obj["kind"] != JsonPrimitive("clarify") || obj["multi_select"] != JsonPrimitive(false) ||
            obj["choices"] != JsonArray(emptyList())) return null
        val id = obj.string("prompt_id")?.takeIf(idPattern::matches) ?: return null
        val generation = (obj["execution_generation"] as? JsonPrimitive)?.takeUnless { it.isString }
            ?.longOrNull?.takeIf { it > 0 } ?: return null
        val question = obj.string("question")?.takeIf { valid(it, 4096) } ?: return null
        return ExactQuestion(id, generation, question)
    }

    fun claim(session: String, q: ExactQuestion) = buildJsonObject {
        require(session.isNotBlank() && idPattern.matches(q.id) && q.generation > 0)
        put("session_id", session)
        put("execution_generation", q.generation)
        put("prompt_id", q.id)
    }

    private fun checkScope(result: JsonObject, session: String, q: ExactQuestion, vararg extra: String) {
        val expected = claim(session, q)
        if (result.keys != expected.keys + "status" + extra || expected.any { (k, v) -> result[k] != v }) {
            throw GatewayProtocolException()
        }
    }

    fun review(session: String, q: ExactQuestion, result: JsonObject): QuestionReview? {
        if (result.string("status") == "unavailable") {
            checkScope(result, session, q)
            return null
        }
        checkScope(result, session, q, "question_sha256", "review_id")
        val digest = MessageDigest.getInstance("SHA-256").digest(q.question.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val token = result.string("review_id")?.takeIf(reviewPattern::matches) ?: throw GatewayProtocolException()
        if (result.string("status") != "pending" || result.string("question_sha256") != digest) {
            throw GatewayProtocolException()
        }
        return QuestionReview(q, token)
    }

    fun answer(session: String, review: QuestionReview, text: String) = buildJsonObject {
        require(validAnswer(text) && reviewPattern.matches(review.reviewId))
        claim(session, review.question).forEach { (key, value) -> put(key, value) }
        put("review_id", review.reviewId)
        put("answer", text)
    }

    fun resolved(session: String, review: QuestionReview, result: JsonObject): Boolean {
        checkScope(result, session, review.question)
        return when (result.string("status")) {
            "resolved" -> true
            "unavailable" -> false
            else -> throw GatewayProtocolException()
        }
    }
}
