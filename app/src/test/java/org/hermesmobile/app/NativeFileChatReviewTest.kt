package org.hermesmobile.app

import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import org.junit.Assert.*
import org.junit.Test

class NativeFileChatReviewTest {
    private val f = CanonicalViewerFixtures
    private val id = "local-" + "a".repeat(64)
    private val capabilities = setOf("durable-admission-v1", "event-replay-v1", "session-transcript-v1",
        "local-cli-create-v1", MessengerFileProtocol.Capability)

    private fun binding(
        features: Set<String> = capabilities, source: String = "gui", params: List<String> = listOf("request_id", "source"),
        epoch: Long = 7, target: ManagementTarget = f.target
    ) = CanonicalRuntimeBinding.parse(buildJsonObject {
        put("instance_id", "runtime")
        put("profile_id", f.profile)
        put("authority_epoch", epoch)
        put("capabilities", JsonArray(features.map { JsonPrimitive(it) }))
        put("session_create", buildJsonObject {
            put("sources", buildJsonArray { add(source) })
            put("parameters", JsonArray(params.map { JsonPrimitive(it) }))
        })
    }, target, f.home)

    @Test fun requiresExplicitPrivateFilesAndCreationSupport() {
        for (unsupported in listOf(
            binding(capabilities - MessengerFileProtocol.Capability), binding(capabilities - "local-cli-create-v1"),
            binding(capabilities - "session-transcript-v1"), binding(source = "cli"),
            binding(params = listOf("title", "source")), binding(params = listOf("request_id")),
            binding(target = f.target.copy(url = "http://fixture.invalid/"))
        )) {
            assertThrows(CanonicalNotSupported::class.java) { NativeFileChatReview.prepare(unsupported, 1) }
        }
    }

    @Test fun oneShotCreationHasNoTitlePromptModelPathOrTools() {
        val review = NativeFileChatReview.prepare(binding(), 9)
        val request = review.consume(binding())
        assertEquals(setOf("request_id", "source"), request.keys)
        assertEquals(JsonPrimitive(review.requestId), request["request_id"])
        assertEquals(JsonPrimitive("gui"), request["source"])
        assertEquals(review.requestId, review.receipt().key)
        assertEquals(f.home, review.receipt().projectHome)
        assertThrows(CanonicalApprovalUsed::class.java) { review.consume(binding()) }
    }

    @Test fun changesBetweenReviewAndCreationConsumeTheReviewWithoutAuthorizingAnotherAttempt() {
        for (changed in listOf(binding(epoch = 8), binding(target = f.target.copy(actor = "fixture · other")),
            binding(target = f.target.copy(profile = "other")), binding(capabilities - MessengerFileProtocol.Capability))) {
            val review = NativeFileChatReview.prepare(binding(), 2)
            assertTrue(runCatching { review.consume(changed) }.isFailure)
            assertThrows(CanonicalApprovalUsed::class.java) { review.consume(binding()) }
        }
    }

    private fun response() = buildJsonObject {
        put("session_id", id)
        put("stored_session_id", id)
        put("replay_epoch", "ring")
        put("last_sequence", 0)
        put("authority_epoch", 7)
        put("subscription_id", "sub")
        put("revision", 1)
        put("execution_generation", 1)
        put("running", false)
        put("message_count", 0)
        for (key in listOf("messages", "pending", "prompts", "open_requests")) put(key, buildJsonArray {})
        put("info", buildJsonObject {
            put("desktop_protocol", "hermes-gateway-v1")
            put("profile_id", f.profile)
        })
    }

    @Test fun emptyExactNativeSnapshotRequired() {
        val result = response()
        assertEquals(id, NativeFileChatReview.created(binding(), result).owner.sessionId)
        val row = buildJsonArray { add(buildJsonObject {}) }
        for ((key, value) in listOf(
            "stored_session_id" to JsonPrimitive("other"), "authority_epoch" to JsonPrimitive(8),
            "running" to JsonPrimitive(true), "queue_held" to JsonPrimitive(true),
            "message_count" to JsonPrimitive(1), "messages" to row,
            "pending" to row, "prompts" to row, "open_requests" to row
        )) assertTrue(key, runCatching {
            NativeFileChatReview.created(binding(), JsonObject(result + (key to value)))
        }.isFailure)
        val alias = JsonPrimitive("api_mobile_other")
        assertTrue(runCatching {
            NativeFileChatReview.created(binding(), JsonObject(result + mapOf("session_id" to alias, "stored_session_id" to alias)))
        }.isFailure)
    }

    @Test fun selectOnlyTheCreatedIdentityFromHistory() {
        val chat = RemoteSession(id, "New", source = "local")
        val other = chat.copy(id = "local-" + "b".repeat(64))
        assertEquals(chat, NativeFileChatReview.exactHistory(id, listOf(other, chat)))
        assertNull(NativeFileChatReview.exactHistory(id, listOf(other)))
        assertNull(NativeFileChatReview.exactHistory(id, listOf(chat, chat)))
        for (source in listOf(SessionOrigin.Unknown, SessionOrigin.Api, "discord", "")) {
            assertNull(NativeFileChatReview.exactHistory(id, listOf(chat.copy(source = source))))
        }
    }
}
