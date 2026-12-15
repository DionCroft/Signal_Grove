package org.hermesmobile.app.data

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.*
import org.hermesmobile.app.network.ConfirmedChoice
import org.hermesmobile.app.network.GatewayProtocolException
import org.hermesmobile.app.network.OkHttpHermesApiClient
import org.hermesmobile.app.network.SharedAdmissionExecution
import org.hermesmobile.app.network.SharedAdmissionReference

/** The attachment and claim must come from the authenticated chat, never from the approval payload. */
internal data class ProjectActionBinding(
    val owner: CanonicalFeedOwner,
    val admission: SharedAdmissionReference,
    val execution: SharedAdmissionExecution
) {
    override fun toString() = "ProjectActionBinding(redacted)"
}

internal class ProjectActionReview internal constructor(
    val binding: ProjectActionBinding,
    val actionId: String,
    val reviewDigest: String,
    val scope: CronRunOnceScope,
    private val startedAtMs: Long,
    val expiresAtMs: Long
) {
    private val consumed = AtomicBoolean()

    /** Both timestamps use the same monotonic clock. Time in transit consumes the review budget. */
    fun isCurrent(nowMs: Long) = !consumed.get() && nowMs >= startedAtMs && nowMs < expiresAtMs

    internal fun consume(nowMs: Long) = isCurrent(nowMs) && consumed.compareAndSet(false, true)

    override fun toString() = "ProjectActionReview(redacted)"
}

internal enum class ProjectActionExecution { Unknown, NotStarted, Completed, Failed }

internal class ProjectActionReceipt(
    val binding: ProjectActionBinding,
    val actionId: String,
    val decision: ConfirmedChoice?,
    val execution: ProjectActionExecution,
    val executionId: String?
) {
    val confirmed get() = decision != null
    override fun toString() = "ProjectActionReceipt(redacted)"
}

/**
 * Optional authenticated project decisions. No raw action, worker path or task is submitted
 * by this client. The host binds the opaque review digest to its live policy and original scope.
 */
internal object ProjectActionProtocol {
    const val Capability = "project-approval-v1"
    const val Current = "project.approval.current"
    const val Decide = "project.approval.decide"
    const val Receipt = "project.approval.receipt"

    private val profile = Regex("[a-z0-9][a-z0-9_-]{0,63}")
    private val id = Regex("[a-f0-9]{32}")
    private val digest = Regex("[a-f0-9]{64}")
    private val project = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,79}")
    private val worker = Regex("[A-Z0-9][A-Z0-9_-]{0,62}")
    private val instance = Regex("[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}")
    private val choices = buildJsonArray { add("once"); add("deny") }
    private val reviewFields = setOf("status", "action_id", "review_digest", "scope", "choices", "expires_in_seconds")
    private val receiptFields = setOf("status", "decision", "execution", "execution_id")

    private fun claim(binding: ProjectActionBinding, historical: Boolean): JsonObject {
        val owner = binding.owner
        val actor = owner.target
        require(OkHttpHermesApiClient.validateBaseUrl(actor.url, debugHttp = false, debugBuild = false).isHttps)
        require(actor.profile != "all" && profile.matches(actor.profile))
        require(owner.sessionId.codePointCount(0, owner.sessionId.length) in 1..256 &&
            owner.sessionId.codePoints().noneMatch { it in 0xd800..0xdfff })
        require(binding.admission.sequence >= 0 && id.matches(binding.admission.id))
        val epoch = requireNotNull(binding.execution.epoch)
        val generation = requireNotNull(binding.execution.generation)
        require(generation > 0 && epoch in 1L..owner.authorityEpoch && (historical || epoch == owner.authorityEpoch))
        return buildJsonObject {
            put("profile", actor.profile)
            put("session_id", owner.sessionId)
            put("admission_id", binding.admission.id)
            put("authority_epoch", epoch)
            put("execution_generation", generation)
        }
    }

    fun current(binding: ProjectActionBinding): JsonObject = checked { claim(binding, historical = false) }

    fun review(binding: ProjectActionBinding, result: JsonObject, startedAtMs: Long): ProjectActionReview? = checked {
        val expected = current(binding)
        require(startedAtMs >= 0)
        if (result["status"] == JsonPrimitive("none")) {
            verify(result, expected, setOf("status"))
            return@checked null
        }
        verify(result, expected, reviewFields)
        require(result["status"] == JsonPrimitive("pending") && result["choices"] == choices)
        val seconds = result.getValue("expires_in_seconds").jsonPrimitive.int
        require(seconds in 1..180 && result["expires_in_seconds"] == JsonPrimitive(seconds))
        val scope = CronRunOnceProtocol.parseScope(result.getValue("scope").jsonObject)
        require(scope.writes && project.matches(requireNotNull(scope.project)) && scope.commit != null)
        val branch = requireNotNull(scope.branch)
        require(branch.codePointCount(0, branch.length) <= 1024)
        require(worker.matches(scope.worker) && instance.matches(scope.workerInstance))
        ProjectActionReview(binding, result.text("action_id", id), result.text("review_digest", digest),
            scope, startedAtMs, Math.addExact(startedAtMs, seconds * 1_000L))
    }

    /** Build once at the final authorized send. A lost reply permits only a receipt lookup. */
    fun decide(
        binding: ProjectActionBinding, review: ProjectActionReview, choice: ConfirmedChoice, nowMs: Long
    ): JsonObject = checked {
        require(binding == review.binding && id.matches(review.actionId) && digest.matches(review.reviewDigest))
        val expected = current(binding)
        require(review.consume(nowMs))
        buildJsonObject {
            expected.forEach { (key, value) -> put(key, value) }
            put("action_id", review.actionId)
            put("review_digest", review.reviewDigest)
            put("choice", when (choice) {
                ConfirmedChoice.Once -> "once"
                ConfirmedChoice.Deny -> "deny"
            })
        }
    }

    fun receipt(binding: ProjectActionBinding, actionId: String): JsonObject = checked {
        require(id.matches(actionId))
        JsonObject(claim(binding, historical = true) + ("action_id" to JsonPrimitive(actionId)))
    }

    /** Both Decide and Receipt return the recorded winner, which can differ from this viewer's choice. */
    fun outcome(
        binding: ProjectActionBinding, actionId: String, result: JsonObject, previous: ProjectActionReceipt? = null
    ): ProjectActionReceipt = checked {
        verify(result, receipt(binding, actionId), receiptFields)
        val executionId = result.getValue("execution_id").takeUnless { it == JsonNull }
            ?.let { result.text("execution_id", id).also { value -> require(value != actionId) } }
        val confirmed = result["status"] == JsonPrimitive("confirmed")
        val decision = when (result["decision"]) {
            JsonNull -> null
            JsonPrimitive("once") -> ConfirmedChoice.Once
            JsonPrimitive("deny") -> ConfirmedChoice.Deny
            else -> throw GatewayProtocolException()
        }
        val execution = when (result["execution"]) {
            JsonPrimitive("unknown") -> ProjectActionExecution.Unknown
            JsonPrimitive("not_started") -> ProjectActionExecution.NotStarted
            JsonPrimitive("completed") -> ProjectActionExecution.Completed
            JsonPrimitive("failed") -> ProjectActionExecution.Failed
            else -> throw GatewayProtocolException()
        }
        when (decision) {
            null -> require(result["status"] == JsonPrimitive("unknown") &&
                execution == ProjectActionExecution.Unknown && executionId == null)
            ConfirmedChoice.Deny -> require(confirmed && execution == ProjectActionExecution.NotStarted && executionId == null)
            ConfirmedChoice.Once -> require(confirmed && execution != ProjectActionExecution.NotStarted && executionId != null)
        }
        if (previous != null) {
            val old = previous.binding
            require(previous.actionId == actionId && old.owner.authorityEpoch <= binding.owner.authorityEpoch &&
                old.copy(owner = old.owner.copy(authorityEpoch = binding.owner.authorityEpoch)) == binding)
            if (previous.confirmed) {
                require(previous.decision == decision && previous.executionId == executionId)
                require(previous.execution == ProjectActionExecution.Unknown || previous.execution == execution)
            }
        }
        ProjectActionReceipt(binding, actionId, decision, execution, executionId)
    }

    private fun verify(result: JsonObject, expected: JsonObject, fields: Set<String>) {
        require(result.keys == expected.keys + fields && expected.all { (key, value) -> result[key] == value })
    }

    private fun JsonObject.text(field: String, pattern: Regex): String =
        getValue(field).jsonPrimitive.also { require(it.isString && pattern.matches(it.content)) }.content

    // JSON conversion errors can quote private input. Never retain the underlying message or cause.
    private inline fun <T> checked(block: () -> T): T = try {
        block()
    } catch (_: Exception) {
        throw GatewayProtocolException()
    }
}
