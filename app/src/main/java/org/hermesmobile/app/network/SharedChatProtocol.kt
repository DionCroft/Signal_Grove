package org.hermesmobile.app.network

import java.security.MessageDigest
import kotlinx.serialization.json.*
import org.hermesmobile.app.data.CanonicalFeedEvent
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.data.CanonicalReviewChanged

internal class SharedChatRefused private constructor(
    code: Int, val missingReceiptEvidence: Boolean, val runtimeDraining: Boolean = false
) : GatewayRpcException(code) {
    companion object {
        fun parse(method: String, code: Int, error: JsonObject): SharedChatRefused? {
            if (code == -32601) return SharedChatRefused(code, missingReceiptEvidence = true)
            val data = error["data"] as? JsonObject
            val reason = data?.get("reason")
            if (code != 4001 || error["message"] != reason) return null
            // A fresh native submit gets this exact refusal before its admission is recorded.
            if (method == SharedChatProtocol.Submit && reason == JsonPrimitive("runtime_draining") && data?.size == 1) {
                return SharedChatRefused(code, missingReceiptEvidence = false, runtimeDraining = true)
            }
            return if (reason in listOf(
                    JsonPrimitive("permission_denied"), JsonPrimitive("not_found"), JsonPrimitive("invalid_params")))
                SharedChatRefused(code, missingReceiptEvidence = reason == JsonPrimitive("not_found")) else null
        }
    }
}

internal enum class SharedPromptStatus { Queued, Started, Unknown, Terminal }

internal class SharedPromptReceipt(
    val id: String,
    val sequence: Long,
    val status: SharedPromptStatus,
    val outcome: String?,
    val reply: String = "",
    val replyTruncated: Boolean = false
) {
    override fun toString() = "SharedPromptReceipt(redacted)"
}

internal data class SharedAdmissionReference(val id: String, val sequence: Long) {
    override fun toString() = "SharedAdmissionReference(redacted)"
}

internal enum class SharedAdmissionActivityVersion(val capability: String, val cursor: String, val field: String) {
    V1("admission-activity-v1", "activity_after", "activity"),
    V2("admission-activity-v2", "activity_v2_after", "activity_v2");

    companion object {
        fun negotiate(capabilities: Set<String>) = entries.lastOrNull { it.capability in capabilities }
    }
}

internal enum class SharedAdmissionEventKind { Admitted, Claimed, Unknown, Terminal, ToolStarted, ToolCompleted }
internal enum class SharedAdmissionTool { ReadFile, SearchFiles }

internal data class SharedAdmissionExecution(val epoch: Long?, val generation: Long?)

internal data class SharedAdmissionToolStep(val id: String, val eventId: String, val tool: SharedAdmissionTool) {
    override fun toString() = "SharedAdmissionToolStep(redacted)"
}

internal data class SharedAdmissionEvent(
    val sequence: Long,
    val kind: SharedAdmissionEventKind,
    val recordedAtMs: Long,
    val execution: SharedAdmissionExecution? = null,
    val toolStep: SharedAdmissionToolStep? = null
)

internal enum class ConfirmedChoice { Once, Deny }
internal class ConfirmedApproval(val requestId: String, val choice: ConfirmedChoice) {
    override fun toString() = "ConfirmedApproval(redacted)"
}

internal enum class ReportedInferenceEndpoint { Spark, PiHelper }

/** Attached to one completed admission. Never inferred from a saved route or a health observation. */
internal class SharedReplyFacts(
    val model: String, val endpoint: ReportedInferenceEndpoint, val webPagesRead: Int?
) {
    override fun toString() = "SharedReplyFacts(redacted)"
}

internal data class SharedAdmissionActivity(
    val status: SharedPromptStatus,
    val events: List<SharedAdmissionEvent>,
    val version: SharedAdmissionActivityVersion = SharedAdmissionActivityVersion.V1,
    val execution: SharedAdmissionExecution? = null,
    val completedReply: Boolean = false
)

internal enum class SharedAdmissionHealthSource(val delegated: Boolean) {
    ProviderOutput(false), WorkerControl(false), ExternalProviderOutput(true), ExternalWorkerControl(true)
}

internal data class SharedAdmissionHealth(
    val source: SharedAdmissionHealthSource,
    val observation: Long,
    val observedAtMs: Long,
    val ageMs: Long,
    val recoveredAtMs: Long?,
    val device: String? = null
) {
    override fun toString() = "SharedAdmissionHealth(redacted)"
}

internal data class SharedPromptReference(val admissionId: String, val sequence: Long?) {
    override fun toString() = "SharedPromptReference(redacted)"
}

internal data class SharedApproval(
    val id: String,
    val generation: Long,
    val command: String,
    val description: String,
    val choices: Set<String>
) {
    override fun toString() = "SharedApproval(redacted)"
}

/** Discovery proves a pending request, and a reviewed live snapshot supplies the generation. */
internal class SharedApprovalNotice(
    val id: String,
    val reviewable: Boolean,
    private val fingerprint: String
) {
    internal val alertFingerprint get() = fingerprint

    fun matches(approval: SharedApproval): Boolean =
        reviewable && id == approval.id &&
            fingerprint == SharedChatProtocol.approvalFingerprint(id, approval.command, approval.description, approval.choices)

    override fun toString() = "SharedApprovalNotice(redacted)"
}

internal object SharedChatProtocol {
    const val Submit = "prompt.submit"
    const val Receipt = "prompt.receipt"
    const val LatestActivity = "prompt.activity.latest"
    const val LatestActivityCapability = "admission-activity-latest-v1"
    const val WaitingActivity = "prompt.activity.waiting"
    const val WaitingActivityCapability = "admission-activity-waiting-v1"
    const val ActivityFacts = "prompt.activity.facts"
    const val ActivityFactsCapability = "admission-activity-facts-v1"
    const val ActivityHealth = "prompt.activity.health"
    const val ActivityHealthCapability = "admission-activity-health-v1"
    const val DelegatedActivityHealthCapability = "admission-activity-health-delegated-v1"
    const val MaxActivityHealthAgeMs = 86_400_000L
    const val Respond = "approval.respond"
    const val PendingApproval = "approval.pending"
    const val ApprovalOutcome = "approval.outcome"
    const val ApprovalOutcomeCapability = "approval-outcome-v1"
    const val ActionableApproval = "approval.actionable"
    const val ActionableCapability = "approval-actionable-v1"
    const val AdmissionActivityLimit = 25
    private const val ActivityPhaseStride = 128L
    const val ActivityToolLimit = 64
    private val stepIdPattern = Regex("[0-9a-f]{32}")
    private val phaseFields = setOf(
        "event_id", "sequence", "kind", "authority_epoch", "execution_generation", "recorded_at_ms"
    )
    private val toolFields = phaseFields + setOf("tool", "step_id")
    private val discoveredReceiptFields = setOf(
        "admission_id", "ref", "sequence", "authority_epoch", "execution_generation", "status", "outcome"
    )
    private val healthFields = setOf(
        "admission_id", "sequence", "ref", "authority_epoch", "execution_generation",
        "source", "observation", "observed_at_ms", "age_ms", "recovered_at_ms"
    )
    private val delegatedHealthFields = healthFields + "device"
    private val deviceLabel = Regex("[A-Z][A-Z0-9-]{0,31}")
    val methods = setOf(Submit, Receipt, LatestActivity, WaitingActivity, ActivityHealth, ActivityFacts, Respond, PendingApproval, ActionableApproval, ApprovalOutcome)
    const val MaxPrompt = 16_384
    private const val MaxReply = 32_768

    fun validPrompt(text: String) = text.isNotBlank() && text.length <= MaxPrompt &&
        text.none { it.isISOControl() && it !in setOf('\n', '\r', '\t') }

    fun submit(session: String, id: String, text: String): JsonObject {
        require(validPrompt(text))
        return buildJsonObject {
            put("session_id", session)
            put("submission_id", id)
            put("text", text)
        }
    }

    fun receipt(owner: CanonicalFeedOwner, j: JsonObject, expectedId: String? = null): SharedPromptReceipt {
        val ref = j["ref"] as? JsonObject ?: throw GatewayProtocolException()
        require(ref["session_id"] == JsonPrimitive(owner.sessionId) && ref["profile_id"] == JsonPrimitive(owner.profileId))
        val id = identifier(j["admission_id"])
        require(expectedId == null || expectedId == id)
        require(number(j["authority_epoch"]) <= owner.authorityEpoch)
        val sequence = number(j["sequence"])
        if (j["execution_generation"] != JsonNull) number(j["execution_generation"])
        val status = when (j["status"]) {
            JsonPrimitive("queued") -> SharedPromptStatus.Queued
            JsonPrimitive("started") -> SharedPromptStatus.Started
            JsonPrimitive("unknown") -> SharedPromptStatus.Unknown
            JsonPrimitive("terminal") -> SharedPromptStatus.Terminal
            else -> throw GatewayProtocolException()
        }
        val outcome = if (j["outcome"] == JsonNull) null else identifier(j["outcome"])
        val reply = if (status == SharedPromptStatus.Terminal) {
            (j["result"] as? JsonObject)?.get("final_response")?.let { value ->
                (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
            }.orEmpty()
        } else ""
        return SharedPromptReceipt(id, sequence, status, outcome,
            reply.take(MaxReply).trimEnd { Character.isHighSurrogate(it) }, reply.length > MaxReply)
    }

    fun latestAdmissionActivity(owner: CanonicalFeedOwner, result: JsonObject): SharedAdmissionReference? =
        discoveredAdmissionActivity(owner, result, SharedPromptStatus.Terminal)

    fun latestWaitingActivity(owner: CanonicalFeedOwner, result: JsonObject): SharedAdmissionReference? =
        discoveredAdmissionActivity(owner, result, SharedPromptStatus.Queued)

    private fun discoveredAdmissionActivity(
        owner: CanonicalFeedOwner, result: JsonObject, status: SharedPromptStatus
    ): SharedAdmissionReference? {
        require(result.keys == setOf("receipt"))
        val raw = result.getValue("receipt")
        if (raw == JsonNull) return null
        val row = raw as? JsonObject ?: throw GatewayProtocolException()
        require(row.keys == discoveredReceiptFields)
        val ref = row["ref"] as? JsonObject ?: throw GatewayProtocolException()
        require(ref.keys == setOf("session_id", "profile_id"))
        val found = receipt(owner, row)
        require(found.status == status)
        if (status == SharedPromptStatus.Queued) {
            require(found.outcome == null && row["execution_generation"] == JsonNull)
        }
        return SharedAdmissionReference(found.id, found.sequence)
    }

    // An approval settlement by itself does not identify the winning choice.
    fun confirmedApprovals(
        owner: CanonicalFeedOwner, admission: SharedAdmissionReference,
        execution: SharedAdmissionExecution, result: JsonObject
    ): List<ConfirmedApproval> {
        require(result.keys == setOf("session_id", "admission_id", "authority_epoch",
            "execution_generation", "status", "decisions"))
        require(result["session_id"] == JsonPrimitive(owner.sessionId) &&
            stepIdPattern.matches(admission.id) && result["admission_id"] == JsonPrimitive(admission.id))
        val epoch = number(result["authority_epoch"])
        val generation = number(result["execution_generation"])
        require(epoch in 1L..owner.authorityEpoch && generation > 0L &&
            execution == SharedAdmissionExecution(epoch, generation))
        val rows = result["decisions"] as? JsonArray ?: throw GatewayProtocolException()
        if (result["status"] == JsonPrimitive("unknown")) {
            require(rows.isEmpty())
            return emptyList()
        }
        require(result["status"] == JsonPrimitive("confirmed") && rows.size in 1..16)
        val ids = mutableSetOf<String>()
        return rows.map { item ->
            val row = item as? JsonObject ?: throw GatewayProtocolException()
            require(row.keys == setOf("prompt_id", "choice"))
            val id = identifier(row["prompt_id"])
            require(stepIdPattern.matches(id) && ids.add(id))
            val choice = when (row["choice"]) {
                JsonPrimitive("once") -> ConfirmedChoice.Once
                JsonPrimitive("deny") -> ConfirmedChoice.Deny
                else -> throw GatewayProtocolException()
            }
            ConfirmedApproval(id, choice)
        }
    }

    private val factKeys = setOf(
        "ref", "admission_id", "sequence", "authority_epoch", "execution_generation",
        "reported_model", "inference_endpoint"
    )
    private val modelLabel = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,79}")
    private val privateLabel = Regex(
        """(?i)^(?:sk[-_]|hf_|gh[pousr]_|github_pat_|glpat-|xox[baprs]-|AKIA|ASIA|AIza|eyJ|bearer|token|secret|password|""" +
            """https?(?:$|[._-])|www\.)|(?:^|[._-])(?:api[-_]?key|access[-_]?token|private[-_]?key)(?:$|[._-])|""" +
            """\.\.|[a-f0-9]{24,}|[a-z0-9]{32,}|^\d+(?:\.\d+){3}$|\.(?:com|net|org|io|dev|app|local|onion)$"""
    )

    fun replyFacts(
        owner: CanonicalFeedOwner, expected: SharedAdmissionReference, execution: SharedAdmissionExecution,
        result: JsonObject
    ): SharedReplyFacts? {
        require(result.keys == setOf("facts"))
        val value = result.getValue("facts")
        if (value == JsonNull) return null
        val row = value as? JsonObject ?: throw GatewayProtocolException()
        require(row.keys == factKeys || row.keys == factKeys + "web_pages_read")
        val ref = row["ref"] as? JsonObject ?: throw GatewayProtocolException()
        require(ref.keys == setOf("session_id", "profile_id") && ref["session_id"] == JsonPrimitive(owner.sessionId) &&
            ref["profile_id"] == JsonPrimitive(owner.profileId))
        require(identifier(row["admission_id"]) == expected.id && number(row["sequence"]) == expected.sequence)
        val epoch = number(row["authority_epoch"])
        val generation = number(row["execution_generation"])
        require(epoch in 1L..owner.authorityEpoch && generation > 0 &&
            execution == SharedAdmissionExecution(epoch, generation))
        val model = identifier(row["reported_model"])
        require(modelLabel.matches(model) && !privateLabel.containsMatchIn(model))
        val endpoint = when (row["inference_endpoint"]) {
            JsonPrimitive("spark") -> ReportedInferenceEndpoint.Spark
            JsonPrimitive("pi_helper") -> ReportedInferenceEndpoint.PiHelper
            else -> throw GatewayProtocolException()
        }
        val pages = row["web_pages_read"]?.let {
            require(endpoint == ReportedInferenceEndpoint.Spark && !model.endsWith("-fast", ignoreCase = true) &&
                !model.contains("helper", ignoreCase = true))
            number(it).also { count -> require(count in 1L..4L) }.toInt()
        }
        return SharedReplyFacts(model, endpoint, pages)
    }

    fun admissionHealth(
        owner: CanonicalFeedOwner, expected: SharedAdmissionReference, claim: SharedAdmissionExecution,
        result: JsonObject, includeDelegated: Boolean = false
    ): SharedAdmissionHealth? {
        require(result.keys == setOf("sample"))
        val value = result.getValue("sample")
        if (value == JsonNull) return null
        val sample = value as? JsonObject ?: throw GatewayProtocolException()
        val source = when (sample["source"]) {
            JsonPrimitive("provider_output") -> SharedAdmissionHealthSource.ProviderOutput
            JsonPrimitive("worker_control") -> SharedAdmissionHealthSource.WorkerControl
            JsonPrimitive("external_provider_output") -> SharedAdmissionHealthSource.ExternalProviderOutput
            JsonPrimitive("external_worker_control") -> SharedAdmissionHealthSource.ExternalWorkerControl
            else -> throw GatewayProtocolException()
        }
        val device = if (source.delegated) {
            require(includeDelegated && sample.keys == delegatedHealthFields)
            (sample["device"] as? JsonPrimitive)?.takeIf { it.isString && deviceLabel.matches(it.content) }?.content
                ?: throw GatewayProtocolException()
        } else {
            require(sample.keys == healthFields)
            null
        }
        val ref = sample["ref"] as? JsonObject ?: throw GatewayProtocolException()
        require(ref.keys == setOf("session_id", "profile_id"))
        require(ref["session_id"] == JsonPrimitive(owner.sessionId) && ref["profile_id"] == JsonPrimitive(owner.profileId))
        require(identifier(sample["admission_id"]) == expected.id && number(sample["sequence"]) == expected.sequence)
        val epoch = number(sample["authority_epoch"])
        val generation = number(sample["execution_generation"])
        require(epoch > 0 && generation > 0 && epoch == owner.authorityEpoch &&
            claim == SharedAdmissionExecution(epoch, generation))
        val observation = number(sample["observation"])
        val observedAtMs = number(sample["observed_at_ms"])
        val ageMs = number(sample["age_ms"])
        val recoveredAtMs = sample.getValue("recovered_at_ms").takeUnless { it == JsonNull }?.let(::number)
        require(observation > 0 && observedAtMs > 0 && ageMs <= MaxActivityHealthAgeMs &&
            recoveredAtMs != 0L)
        return SharedAdmissionHealth(source, observation, observedAtMs, ageMs, recoveredAtMs, device)
    }

    fun admissionActivity(
        owner: CanonicalFeedOwner, expected: SharedAdmissionReference, after: Long, result: JsonObject,
        version: SharedAdmissionActivityVersion = SharedAdmissionActivityVersion.V1
    ): SharedAdmissionActivity {
        require(after >= 0)
        val receipt = receipt(owner, result, expected.id)
        if (receipt.sequence != expected.sequence) throw CanonicalReviewChanged()
        val v2 = version == SharedAdmissionActivityVersion.V2
        val rows = result[version.field] as? JsonArray ?: throw GatewayProtocolException()
        require(rows.size <= AdmissionActivityLimit && (!v2 || SharedAdmissionActivityVersion.V1.field !in result))
        var ordinal = after
        val events = rows.map { value ->
            val row = value as? JsonObject ?: throw GatewayProtocolException()
            val sequence = number(row["sequence"])
            require(sequence > ordinal)
            val epoch = row.getValue("authority_epoch").takeUnless { it == JsonNull }?.let(::number)
            require(epoch == null || epoch <= owner.authorityEpoch)
            val generation = row.getValue("execution_generation").takeUnless { it == JsonNull }?.let(::number)
            val kind = when (row["kind"]) {
                JsonPrimitive("admitted") -> SharedAdmissionEventKind.Admitted
                JsonPrimitive("claimed") -> SharedAdmissionEventKind.Claimed
                JsonPrimitive("unknown") -> SharedAdmissionEventKind.Unknown
                JsonPrimitive("terminal") -> SharedAdmissionEventKind.Terminal
                JsonPrimitive("tool_started") -> SharedAdmissionEventKind.ToolStarted
                JsonPrimitive("tool_completed") -> SharedAdmissionEventKind.ToolCompleted
                else -> throw GatewayProtocolException()
            }
            ordinal = sequence
            val timestamp = number(row["recorded_at_ms"])
            val toolEvent = kind == SharedAdmissionEventKind.ToolStarted || kind == SharedAdmissionEventKind.ToolCompleted
            if (toolEvent) {
                require(v2 && row.keys == toolFields && epoch != null && epoch > 0 && generation != null && generation > 0)
                parseToolActivity(row, sequence, kind, timestamp, SharedAdmissionExecution(epoch, generation))
            } else {
                val phase = if (v2) sequence / ActivityPhaseStride else sequence
                require(!v2 || (phase > 0 && sequence % ActivityPhaseStride == 0L && row.keys == phaseFields))
                require(row["event_id"] == JsonPrimitive("${expected.id}:$phase"))
                SharedAdmissionEvent(sequence, kind, timestamp, if (v2) SharedAdmissionExecution(epoch, generation) else null)
            }
        }
        if (v2) verifyToolActivity(events, after)
        val execution = if (receipt.status == SharedPromptStatus.Started &&
            result["execution_generation"] != JsonNull && v2
        ) SharedAdmissionExecution(number(result["authority_epoch"]), number(result["execution_generation"])) else null
        return SharedAdmissionActivity(
            receipt.status, events, version, execution,
            completedReply = receipt.status == SharedPromptStatus.Terminal && receipt.outcome == "completed"
        )
    }

    private fun parseToolActivity(
        row: JsonObject, sequence: Long, kind: SharedAdmissionEventKind, timestamp: Long,
        execution: SharedAdmissionExecution
    ): SharedAdmissionEvent {
        require(sequence > ActivityPhaseStride && sequence % ActivityPhaseStride in 1L..ActivityToolLimit.toLong())
        val tool = when (row["tool"]) {
            JsonPrimitive("read_file") -> SharedAdmissionTool.ReadFile
            JsonPrimitive("search_files") -> SharedAdmissionTool.SearchFiles
            else -> throw GatewayProtocolException()
        }
        val step = identifier(row["step_id"])
        require(stepIdPattern.matches(step))
        return SharedAdmissionEvent(sequence, kind, timestamp, execution,
            SharedAdmissionToolStep(step, identifier(row["event_id"]), tool))
    }

    /** A page may start after its claim or tool start. Recheck correlations when joining consecutive pages. */
    fun verifyToolActivity(events: List<SharedAdmissionEvent>, after: Long) {
        val ids = mutableSetOf<String>()
        for ((phase, rows) in events.groupBy { it.sequence / ActivityPhaseStride }) {
            val toolRows = rows.filter { it.toolStep != null }
            if (toolRows.isEmpty()) continue
            val first = rows.first()
            val phaseStart = phase * ActivityPhaseStride
            if (first.sequence == phaseStart) require(first.kind == SharedAdmissionEventKind.Claimed)
            else require(phaseStart <= after)
            require(toolRows.all { it.execution == first.execution && ids.add(requireNotNull(it.toolStep).eventId) })
            for (steps in toolRows.groupBy { requireNotNull(it.toolStep).id }.values) {
                val start = steps.first()
                if (start.kind == SharedAdmissionEventKind.ToolCompleted) {
                    require(steps.size == 1 && after > phaseStart)
                } else {
                    require(steps.size <= 2)
                    steps.getOrNull(1)?.let { end ->
                        require(end.kind == SharedAdmissionEventKind.ToolCompleted && end.toolStep?.tool == start.toolStep?.tool)
                    }
                }
            }
        }
    }

    /** Pick only the exact running-generation admission, excluding provisional steering. */
    fun activeAdmission(owner: CanonicalFeedOwner, rows: JsonArray, executionGeneration: Long): SharedAdmissionReference? {
        if (rows.size > 256) return null
        val row = rows.filterIsInstance<JsonObject>().filter {
            it["status"] == JsonPrimitive("started") && it["steering"] == JsonPrimitive(false) &&
                it["display_kind"] != JsonPrimitive("hidden") &&
                it["authority_epoch"] == JsonPrimitive(owner.authorityEpoch) &&
                it["execution_generation"] == JsonPrimitive(executionGeneration)
        }.singleOrNull() ?: return null
        return runCatching {
            val receipt = receipt(owner, row)
            SharedAdmissionReference(receipt.id, receipt.sequence)
        }.getOrNull()
    }

    /** Keep only correlation metadata from the snapshot; prompt bodies are not retained here. */
    fun pendingPromptMetadata(rows: JsonArray): JsonArray = buildJsonArray {
        for (value in rows) {
            val row = value as? JsonObject ?: continue
            val input = row["input_id"] as? JsonPrimitive ?: continue
            if (!input.isString) continue
            add(buildJsonObject {
                put("input_id", input)
                (row["admission_id"] as? JsonPrimitive)?.let { put("admission_id", it) }
                row["sequence"]?.let { put("sequence", it as? JsonPrimitive ?: JsonPrimitive("")) }
                for (field in listOf("status", "outcome", "authority_epoch", "execution_generation", "steering", "display_kind")) {
                    (row[field] as? JsonPrimitive)?.let { put(field, it) }
                }
                (row["ref"] as? JsonObject)?.let { ref ->
                    put("ref", buildJsonObject {
                        (ref["profile_id"] as? JsonPrimitive)?.let { put("profile_id", it) }
                        (ref["session_id"] as? JsonPrimitive)?.let { put("session_id", it) }
                    })
                }
            })
        }
    }

    fun recoveryReference(
        owner: CanonicalFeedOwner,
        submissionId: String,
        pending: JsonArray = JsonArray(emptyList()),
        replay: List<CanonicalFeedEvent> = emptyList()
    ): SharedPromptReference? {
        val input = JsonPrimitive(identifier(JsonPrimitive(submissionId)))
        var reference: SharedPromptReference? = null

        fun record(admissionId: JsonElement?, sequence: Long?) {
            val id = identifier(admissionId)
            val previous = reference
            if (previous != null && (previous.admissionId != id ||
                    (previous.sequence != null && sequence != null && previous.sequence != sequence))) {
                throw GatewayProtocolException()
            }
            reference = SharedPromptReference(id, sequence ?: previous?.sequence)
        }

        fun observePending(rows: JsonArray) {
            if (rows.size > 256) throw GatewayProtocolException()
            for (value in rows) {
                val row = value as? JsonObject ?: continue
                if (row["input_id"] != input) continue
                val ref = row["ref"] as? JsonObject ?: throw GatewayProtocolException()
                if (ref["profile_id"] != JsonPrimitive(owner.profileId) ||
                    ref["session_id"] != JsonPrimitive(owner.sessionId)) throw CanonicalReviewChanged()
                val sequence = row["sequence"]?.takeUnless { it == JsonNull }?.let(::number)
                record(row["admission_id"], sequence)
            }
        }

        observePending(pending)
        for (event in replay) {
            when (event.type) {
                "session.info" -> (event.payload["pending"] as? JsonArray)?.let(::observePending)
                "message.complete" -> {
                    val turn = event.payload["persisted_turn"] as? JsonObject
                    if (turn?.get("submission_id") == input) record(event.payload["admission_id"], null)
                }
            }
        }
        return reference
    }

    // The shared gateway can consume a typed stop phrase while voice mode is active.
    fun voiceStopped(j: JsonObject) = j == buildJsonObject { put("voice_stopped", true) }

    fun pendingApprovals(j: JsonObject): List<SharedApprovalNotice> {
        val rows = j["approvals"] as? JsonArray ?: throw GatewayProtocolException()
        require(rows.size <= 256)
        val notices = rows.map { value ->
            val row = value as? JsonObject ?: throw GatewayProtocolException()
            val id = identifier(row["request_id"])
            val command = approvalText(row["command"])
            val description = approvalText(row["description"])
            val choices = approvalChoices(row)
            require(choices.size == choices.toSet().size && row["allow_permanent"] == JsonPrimitive("always" in choices))
            val supported = decisionChoices(choices)
            SharedApprovalNotice(id, supported.isNotEmpty() && (command.isNotBlank() || description.isNotBlank()),
                approvalFingerprint(id, command, description, supported))
        }
        require(notices.map { it.id }.toSet().size == notices.size)
        return notices
    }

    internal fun approvalFingerprint(id: String, command: String, description: String, choices: Set<String>): String {
        val fields = JsonArray(listOf(JsonPrimitive(id), JsonPrimitive(command), JsonPrimitive(description),
            JsonArray(choices.sorted().map(::JsonPrimitive))))
        return MessageDigest.getInstance("SHA-256").digest(fields.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun approvalChoices(j: JsonObject): List<String> {
        val choices = j["choices"] as? JsonArray ?: throw GatewayProtocolException()
        require(choices.size in 1..8)
        return choices.map(::identifier)
    }

    private fun decisionChoices(choices: List<String>) = choices.filter { it == "once" || it == "deny" }.toSet()

    fun approval(j: JsonObject): SharedApproval? {
        if (j["kind"] != JsonPrimitive("approval")) return null
        val id = identifier(j["prompt_id"])
        val generation = number(j["execution_generation"])
        val supported = decisionChoices(approvalChoices(j))
        val command = approvalText(j["command"])
        val description = approvalText(j["description"])
        if (supported.isEmpty() || (command.isBlank() && description.isBlank())) return null
        return SharedApproval(id, generation, command, description, supported)
    }

    fun settled(approval: SharedApproval, j: JsonObject) =
        j["prompt_id"] == JsonPrimitive(approval.id) && j["execution_generation"] == JsonPrimitive(approval.generation)

    fun respond(session: String, approval: SharedApproval, choice: String): JsonObject {
        require(choice in approval.choices && choice in setOf("once", "deny"))
        return buildJsonObject {
            put("session_id", session)
            put("prompt_id", approval.id)
            put("execution_generation", approval.generation)
            put("choice", choice)
        }
    }

    fun approvalResult(j: JsonObject, expectedId: String): Boolean {
        require(j["prompt_id"] == JsonPrimitive(expectedId))
        return when (j["status"]) {
            JsonPrimitive("resolved") -> true
            JsonPrimitive("already_resolved") -> false
            else -> throw GatewayProtocolException()
        }
    }

    private fun identifier(value: JsonElement?) = (value as? JsonPrimitive)
        ?.takeIf { it.isString }?.content
        ?.takeIf { it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) }
        ?: throw GatewayProtocolException()

    private fun number(value: JsonElement?) =
        (value as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 }
            ?: throw GatewayProtocolException()

    private fun approvalText(value: JsonElement?): String =
        (value as? JsonPrimitive)?.takeIf { it.isString && it.content.length <= 16_384 }?.content
            ?.takeIf { it.none { c -> c.isISOControl() && c !in setOf('\n', '\r', '\t') } }
            ?: throw GatewayProtocolException()
}
