package org.hermesmobile.app

import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.ConfirmedChoice
import org.hermesmobile.app.network.GatewayProtocolException
import org.hermesmobile.app.network.SharedAdmissionExecution
import org.hermesmobile.app.network.SharedAdmissionReference
import org.junit.Assert.*
import org.junit.Test

class ProjectActionProtocolTest {
    private val owner = CanonicalViewerFixtures.owner
    private val binding = ProjectActionBinding(owner, SharedAdmissionReference("a".repeat(32), 9),
        SharedAdmissionExecution(owner.authorityEpoch, 4))
    private val actionId = "b".repeat(32)
    private val executionId = "c".repeat(32)
    private val digest = "d".repeat(64)
    private val use = ProjectActionProtocol
    private val selector = buildJsonObject {
        put("profile", owner.target.profile)
        put("session_id", owner.sessionId)
        put("admission_id", binding.admission.id)
        put("authority_epoch", owner.authorityEpoch)
        put("execution_generation", 4)
    }
    private val scope = buildJsonObject {
        put("project", "fixture-project")
        put("workspace", "fixtures/工作区 🌱")
        put("branch", "feature/summary")
        put("commit", "e".repeat(40))
        put("worker", "FIXTURE-WORKER")
        put("worker_instance", "00000000-1111-4222-8333-444444444444")
        put("access", "write")
        put("task", "Write a short summary.\nKeep the original.")
    }

    private fun JsonObject.with(name: String, value: JsonElement) = JsonObject(this + (name to value))
    private fun JsonObject.with(name: String, value: String) = with(name, JsonPrimitive(value))
    private fun pending() = JsonObject(selector + buildJsonObject {
        put("status", "pending")
        put("action_id", actionId)
        put("review_digest", digest)
        put("expires_in_seconds", 180)
        put("choices", buildJsonArray { add("once"); add("deny") })
        put("scope", scope)
    })
    private fun reviewed() = checkNotNull(use.review(binding, pending(), 500))
    private fun result(status: String, choice: String?, execution: String, id: String?) =
        JsonObject(selector + buildJsonObject {
            put("action_id", actionId)
            put("status", status)
            put("decision", JsonPrimitive(choice))
            put("execution", execution)
            put("execution_id", JsonPrimitive(id))
        })
    private fun once(state: String = "unknown") = result("confirmed", "once", state, executionId)
    private fun deny() = result("confirmed", "deny", "not_started", null)
    private fun unknown() = result("unknown", null, "unknown", null)
    private fun invalid(block: () -> Unit) {
        val error = assertThrows(GatewayProtocolException::class.java) { block() }
        assertNull(error.cause)
        assertFalse(error.toString().contains("fixture"))
        assertFalse(error.toString().contains(actionId))
    }

    @Test fun reviewedParametersIncludeOnlyTheSelectorAndExactOneUseDecision() {
        assertEquals(selector, use.current(binding))
        assertNull(use.review(binding, selector.with("status", "none"), 500))
        val evidence = selector.with("action_id", actionId)
        assertEquals(evidence, use.receipt(binding, actionId))
        for ((choice, wire) in listOf(ConfirmedChoice.Once to "once", ConfirmedChoice.Deny to "deny")) {
            val review = reviewed()
            assertEquals(binding, review.binding)
            assertTrue(review.scope.writes)
            assertEquals("fixture-project", review.scope.project)
            assertEquals("fixtures/工作区 🌱", review.scope.workspace)
            assertEquals("feature/summary", review.scope.branch)
            assertEquals("e".repeat(40), review.scope.commit)
            assertEquals("FIXTURE-WORKER", review.scope.worker)
            assertEquals("00000000-1111-4222-8333-444444444444", review.scope.workerInstance)
            assertEquals("Write a short summary.\nKeep the original.", review.scope.task)
            assertEquals(180_500L, review.expiresAtMs)
            assertTrue(review.isCurrent(500L))
            assertEquals(evidence.with("review_digest", digest).with("choice", wire),
                use.decide(binding, review, choice, 180_499L))
            assertFalse(review.isCurrent(180_499L))
            for (again in ConfirmedChoice.entries) invalid { use.decide(binding, review, again, 180_499L) }
            assertEquals(evidence, use.receipt(binding, review.actionId))
        }
    }

    @Test fun malformedClaimsAndChangedLocalOwnerCannotAuthorizeAnAction() {
        val target = owner.target
        for (changed in listOf(
            owner.copy(target = target.copy(url = "http://fixture.invalid/")),
            owner.copy(target = target.copy(url = "https://fixture.invalid/?scope=unverified")),
            owner.copy(target = target.copy(profile = "all")),
            owner.copy(target = target.copy(profile = "Upper")),
            owner.copy(target = target.copy(profile = "z".repeat(65))),
            owner.copy(sessionId = "x".repeat(257)), owner.copy(sessionId = "fixture\ud800")
        )) invalid { use.current(binding.copy(owner = changed)) }
        for (claim in listOf(SharedAdmissionExecution(0, 4), SharedAdmissionExecution(null, 4),
            SharedAdmissionExecution(owner.authorityEpoch + 1, 4), SharedAdmissionExecution(owner.authorityEpoch, 0),
            SharedAdmissionExecution(owner.authorityEpoch, null))) {
            invalid { use.receipt(binding.copy(execution = claim), actionId) }
        }
        invalid { use.current(binding.copy(admission = binding.admission.copy(id = "A".repeat(32)))) }
        invalid { use.receipt(binding, "short") }
        for (changed in listOf(owner.copy(homeId = "f".repeat(64)), owner.copy(profileId = "/fixture/alternate"),
            owner.copy(instanceId = "another"), owner.copy(sessionId = "other"),
            owner.copy(target = target.copy(apiScope = "e".repeat(64))),
            owner.copy(target = target.copy(actor = "new-owner")), owner.copy(target = target.copy(profile = "other")))) {
            invalid { use.decide(binding.copy(owner = changed), reviewed(), ConfirmedChoice.Once, 700) }
        }
        invalid { use.decide(binding.copy(admission = binding.admission.copy(sequence = 10)),
            reviewed(), ConfirmedChoice.Once, 700) }
    }

    @Test fun wireEchoIsExactAndDecisionExpiryStartsBeforeTheNetworkCall() {
        val none = selector.with("status", "none")
        for ((name, value) in listOf(
            "profile" to JsonPrimitive("other"), "session_id" to JsonPrimitive("elsewhere"),
            "admission_id" to JsonPrimitive("0".repeat(32)), "authority_epoch" to JsonPrimitive(99),
            "execution_generation" to JsonPrimitive(3), "authority_epoch" to JsonPrimitive(owner.authorityEpoch.toString()),
            "execution_generation" to JsonPrimitive(4.0), "extra" to JsonPrimitive("fixture")
        )) {
            invalid { use.review(binding, none.with(name, value), 0) }
            invalid { use.review(binding, pending().with(name, value), 0) }
            invalid { use.outcome(binding, actionId, unknown().with(name, value)) }
        }
        for (field in pending().keys) invalid { use.review(binding, JsonObject(pending() - field), 0) }
        for (field in once().keys) invalid { use.outcome(binding, actionId, JsonObject(once() - field)) }
        invalid { use.review(binding, pending().with("status", "none"), 0) }
        invalid { use.review(binding, pending(), -1) }
        invalid { use.review(binding, pending(), Long.MAX_VALUE - 1) }
        invalid { use.decide(binding, reviewed(), ConfirmedChoice.Once, 180_500) }
        invalid { use.decide(binding, reviewed(), ConfirmedChoice.Deny, 499) }
        for (value in listOf(JsonNull, JsonPrimitive(false), JsonPrimitive(181), JsonPrimitive(0),
            JsonPrimitive(4.0), JsonPrimitive("4"))) {
            invalid { use.review(binding, pending().with("expires_in_seconds", value), 500) }
        }
    }

    @Test fun ambiguousScopeOrChoicesCannotCreateAReview() {
        for (value in listOf(
            pending().with("action_id", "B".repeat(32)), pending().with("review_digest", "a".repeat(63)),
            pending().with("choices", buildJsonArray { add("once"); add("deny"); add("always") }),
            pending().with("choices", buildJsonArray { add("deny"); add("once") }),
            pending().with("choices", buildJsonArray { add("once"); add("once") }),
            pending().with("scope", JsonPrimitive("fixture-private"))
        )) invalid { use.review(binding, value, 0) }
        for (bad in listOf(
            scope.with("project", JsonNull), scope.with("project", "unreviewed.project"),
            scope.with("workspace", "x".repeat(4097)), scope.with("workspace", "fixture\u202e123"),
            scope.with("access", "read"), scope.with("branch", "a".repeat(1025)), scope.with("branch", JsonNull),
            scope.with("commit", "abc"), JsonObject(scope - "commit"), scope.with("worker", "wrong-case"),
            scope.with("worker_instance", "00000000-1111-5222-8333-444444444444"),
            scope.with("worker_instance", "00000000-1111-4222-4333-444444444444"),
            scope.with("task", "x".repeat(8193)), scope.with("task", "fixture\rhidden"),
            scope.with("task", "  "), scope.with("extra", "fixture")
        )) invalid { use.review(binding, pending().with("scope", bad), 500) }
        val extended = scope.with("commit", "f".repeat(64)).with("task", "read\tthen\nwrite")
        assertNotNull(use.review(binding, pending().with("scope", extended), 500))
    }

    @Test fun onlyTheFiveSupportedReceiptStatesAreRepresentable() {
        val valid = setOf(unknown(), deny(), once(), once("completed"), once("failed"))
        var accepted = 0
        for (status in listOf("unknown", "confirmed", "done"))
            for (decision in listOf(null, "once", "deny", "always"))
                for (execution in listOf("unknown", "not_started", "completed", "failed", "running"))
                    for (id in listOf(null, executionId, actionId, "not-an-id")) {
                        val wire = result(status, decision, execution, id)
                        if (wire !in valid) {
                            invalid { use.outcome(binding, actionId, wire) }
                            continue
                        }
                        val receipt = use.outcome(binding, actionId, wire)
                        assertEquals(decision != null, receipt.confirmed)
                        assertEquals(id, receipt.executionId)
                        accepted++
                    }
        assertEquals(valid.size, accepted)
        invalid { use.outcome(binding, "f".repeat(32), once()) }
        invalid { use.outcome(binding, actionId, once().with("execution_id", JsonPrimitive(1))) }
    }

    @Test fun reconnectReadsTheSameReceiptWithoutGivingAnOldReviewFreshAuthority() {
        val missing = use.outcome(binding, actionId, unknown())
        assertNull(missing.decision)
        val original = use.outcome(binding, actionId, once(), previous = missing)
        assertEquals(ConfirmedChoice.Once, original.decision)
        assertEquals(ProjectActionExecution.Unknown, original.execution)
        val reconnected = binding.copy(owner = owner.copy(authorityEpoch = owner.authorityEpoch + 1))
        invalid { use.current(reconnected) }
        invalid { use.review(reconnected, pending(), 0) }
        invalid { use.decide(reconnected, reviewed(), ConfirmedChoice.Once, 800) }
        assertEquals(use.receipt(binding, actionId), use.receipt(reconnected, actionId))
        val done = use.outcome(reconnected, actionId, once("completed"), previous = original)
        assertEquals(ProjectActionExecution.Completed, done.execution)
        assertEquals(executionId, done.executionId)
        assertEquals(ProjectActionExecution.Completed,
            use.outcome(reconnected, actionId, once("completed"), previous = done).execution)
        for (changed in listOf(deny(), unknown(), once(), once("failed"),
            once("completed").with("execution_id", "f".repeat(32)))) {
            invalid { use.outcome(reconnected, actionId, changed, previous = done) }
        }
        val rejected = use.outcome(binding, actionId, deny())
        assertEquals(ConfirmedChoice.Deny, rejected.decision)
        assertEquals(ProjectActionExecution.NotStarted, rejected.execution)
        invalid { use.outcome(binding, actionId, once(), previous = rejected) }
        invalid { use.outcome(binding.copy(owner = owner.copy(instanceId = "other")), actionId, once(), original) }
        invalid { use.outcome(binding, actionId, once(), previous = done) }
        for (record in listOf(binding, reviewed(), original, done, rejected)) {
            assertTrue(record.toString().endsWith("(redacted)"))
        }
    }
}
