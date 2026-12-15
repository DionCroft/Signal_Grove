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

    private fun v2Phase(ordinal: Long, kind: String = "claimed") =
        JsonObject(row(ordinal, 80, kind) + ("sequence" to JsonPrimitive(ordinal * 128)))

    private fun v2Tool(sequence: Long, kind: String = "tool_started", tool: String = "read_file") =
        JsonObject(row(sequence, 70, kind) + mapOf(
            "event_id" to JsonPrimitive("opaque-tool-event-$sequence"),
            "step_id" to JsonPrimitive("1234567890abcdef1234567890abcdef"),
            "tool" to JsonPrimitive(tool)
        ))

    private fun parseV2(after: Long, vararg rows: JsonObject) = SharedChatProtocol.admissionActivity(
        owner, admission, after, JsonObject(pending() + ("activity_v2" to JsonArray(rows.toList()))),
        SharedAdmissionActivityVersion.V2
    )

    @Test fun onlyVerifiedTerminalCompletionOffersReplyVoice() {
        fun activity(status: String, outcome: JsonElement) = SharedChatProtocol.admissionActivity(
            owner, admission, 0, JsonObject(pending() + mapOf(
                "status" to JsonPrimitive(status), "outcome" to outcome, "activity_v2" to JsonArray(emptyList())
            )), SharedAdmissionActivityVersion.V2
        )
        assertTrue(activity("terminal", JsonPrimitive("completed")).completedReply)
        assertFalse(activity("terminal", JsonPrimitive("cancelled")).completedReply)
        assertFalse(activity("unknown", JsonNull).completedReply)
        assertFalse(activity("started", JsonPrimitive("completed")).completedReply)
    }

    @Test fun latestAcceptsOnlyTerminalReceiptEvidenceForTheExactChatAndProfile() {
        fun latest(row: JsonElement) = SharedChatProtocol.latestAdmissionActivity(
            owner, buildJsonObject { put("receipt", row) }
        )
        val row = JsonObject(pending().filterKeys { it !in setOf("input_id", "text", "steering") } + mapOf(
            "status" to JsonPrimitive("terminal"), "outcome" to JsonPrimitive("completed")
        ))
        assertNull(latest(JsonNull))
        assertEquals(admission, latest(row))
        assertEquals(admission, latest(JsonObject(row + ("authority_epoch" to JsonPrimitive(owner.authorityEpoch - 1)))))
        for (bad in listOf(
            pending(),
            JsonObject(row + ("result" to JsonNull)),
            JsonObject(row + ("text" to JsonPrimitive("unexpected private prompt"))),
            JsonObject(row - "execution_generation"),
            JsonObject(row + ("ref" to JsonObject(row.getValue("ref").jsonObject +
                ("actor" to JsonPrimitive("unexpected actor text"))))),
            JsonObject(row + ("result" to buildJsonObject { put("final_response", "private fixture reply") })),
            JsonObject(row + ("authority_epoch" to JsonPrimitive(owner.authorityEpoch + 1))),
            JsonObject(row + ("ref" to buildJsonObject {
                put("session_id", "other-chat")
                put("profile_id", owner.profileId)
            })),
            JsonObject(row + ("ref" to buildJsonObject {
                put("session_id", owner.sessionId)
                put("profile_id", "other-profile")
            })),
            JsonPrimitive("bogus-row"),
        )) {
            assertTrue(runCatching { latest(bad) }.isFailure)
        }
        assertTrue(runCatching { SharedChatProtocol.latestAdmissionActivity(owner, buildJsonObject {}) }.isFailure)
        assertTrue(runCatching { SharedChatProtocol.latestAdmissionActivity(owner, buildJsonObject {
            put("receipt", JsonNull)
            put("reply", "unexpected content")
        }) }.isFailure)
    }

    @Test fun waitingDiscoveryRequiresAnOwnedQueuedReceiptWithNoClaimOrContent() {
        fun waiting(row: JsonElement) = SharedChatProtocol.latestWaitingActivity(
            owner, buildJsonObject { put("receipt", row) }
        )
        val queued = JsonObject(pending().filterKeys { it !in setOf("input_id", "text", "steering") } + mapOf(
            "status" to JsonPrimitive("queued"), "execution_generation" to JsonNull
        ))
        assertNull(waiting(JsonNull))
        assertEquals(admission, waiting(queued))
        for (bad in listOf(
            JsonObject(queued - "outcome"),
            JsonObject(queued + ("status" to JsonPrimitive("started"))),
            JsonObject(queued + ("status" to JsonPrimitive("terminal"))),
            JsonObject(queued + ("execution_generation" to JsonPrimitive(3))),
            JsonObject(queued + ("outcome" to JsonPrimitive("completed"))),
            JsonObject(queued + ("authority_epoch" to JsonPrimitive(owner.authorityEpoch + 1))),
            JsonObject(queued + ("ref" to buildJsonObject {
                put("session_id", "another-chat")
                put("profile_id", owner.profileId)
            })),
            JsonObject(queued + ("ref" to buildJsonObject {
                put("session_id", owner.sessionId)
                put("profile_id", "another-profile")
            })),
            JsonObject(queued + ("ref" to JsonObject(queued.getValue("ref").jsonObject +
                ("principal_id" to JsonPrimitive("private-principal"))))),
            JsonObject(queued + ("text" to JsonPrimitive("private fixture prompt"))),
            JsonObject(queued + ("result" to JsonNull))
        )) {
            assertTrue(runCatching { waiting(bad) }.isFailure)
        }
        assertTrue(runCatching { SharedChatProtocol.latestWaitingActivity(owner, buildJsonObject {
            put("receipt", JsonNull)
            put("text", "private fixture prompt")
        }) }.isFailure)
    }

    @Test fun onlyAcceptsBoundReplyFactsWithASafeModelAndStructuredWebPageCount() {
        val execution = SharedAdmissionExecution(owner.authorityEpoch, 3)
        val row = buildJsonObject {
            put("ref", buildJsonObject { put("session_id", owner.sessionId); put("profile_id", owner.profileId) })
            put("sequence", admission.sequence)
            put("admission_id", admission.id)
            put("authority_epoch", owner.authorityEpoch)
            put("execution_generation", 3)
            put("inference_endpoint", "spark")
            put("reported_model", "Fixture-3.2-Local")
        }
        fun result(value: JsonElement) = buildJsonObject { put("facts", value) }
        fun read(fields: JsonObject) = SharedChatProtocol.replyFacts(owner, admission, execution, result(fields))
        fun modified(vararg fields: Pair<String, JsonElement>) = JsonObject(row + fields.toMap())
        fun reject(vararg fields: Pair<String, JsonElement>) {
            assertTrue(runCatching { read(modified(*fields)) }.isFailure)
        }
        assertNull(SharedChatProtocol.replyFacts(owner, admission, execution, result(JsonNull)))
        val valid = checkNotNull(read(modified("web_pages_read" to JsonPrimitive(4))))
        val laterOwner = owner.copy(authorityEpoch = owner.authorityEpoch + 1)
        assertEquals(valid.model, SharedChatProtocol.replyFacts(laterOwner, admission, execution, result(row))?.model)
        assertEquals(4, valid.webPagesRead)
        assertEquals("Fixture-3.2-Local", valid.model)
        assertEquals(ReportedInferenceEndpoint.Spark, valid.endpoint)
        assertFalse(valid.toString().contains("Fixture"))
        val helper = checkNotNull(read(modified("inference_endpoint" to JsonPrimitive("pi_helper"))))
        assertEquals(ReportedInferenceEndpoint.PiHelper, helper.endpoint)
        assertNull(helper.webPagesRead)
        reject("ref" to JsonObject(row.getValue("ref").jsonObject + ("session_id" to JsonPrimitive("other"))))
        reject("ref" to JsonObject(row.getValue("ref").jsonObject + ("profile_id" to JsonPrimitive("other"))))
        reject("sequence" to JsonPrimitive(admission.sequence + 1))
        reject("admission_id" to JsonPrimitive("other"))
        reject("authority_epoch" to JsonPrimitive(owner.authorityEpoch + 1))
        reject("execution_generation" to JsonPrimitive(4))
        reject("execution_generation" to JsonPrimitive("3"))
        reject("inference_endpoint" to JsonPrimitive("other"))
        reject("arguments" to JsonPrimitive("hidden"))
        reject("inference_endpoint" to JsonPrimitive("pi_helper"), "web_pages_read" to JsonPrimitive(1))
        reject("reported_model" to JsonPrimitive("helper-fast"), "web_pages_read" to JsonPrimitive(1))
        for (bad in listOf(JsonNull, JsonPrimitive(true), JsonPrimitive(0), JsonPrimitive(5), JsonPrimitive("3"), JsonPrimitive(0.5))) {
            reject("web_pages_read" to bad)
        }
        for (bad in listOf("", "x".repeat(81), "https://fixture.invalid", "../local", "private path", "key\nid",
            "ghp_fixture", "sk-fixture", "fixture.net", "X".repeat(32), "0".repeat(64), "127.0.0.1", "model\u202eabc")) {
            reject("reported_model" to JsonPrimitive(bad))
        }
        assertTrue(runCatching {
            SharedChatProtocol.replyFacts(owner, admission, execution, JsonObject(result(row) + ("extra" to JsonNull)))
        }.isFailure)
    }

    @Test fun healthAcceptsOnlyClosedEvidenceForTheExactActiveClaim() {
        val claim = SharedAdmissionExecution(owner.authorityEpoch, 3)
        fun read(sample: JsonElement) = SharedChatProtocol.admissionHealth(owner, admission, claim,
            buildJsonObject { put("sample", sample) })
        val fields = setOf("admission_id", "sequence", "ref", "authority_epoch", "execution_generation")
        val sample = JsonObject(pending().filterKeys { it in fields } + mapOf(
            "source" to JsonPrimitive("provider_output"),
            "observation" to JsonPrimitive(2),
            "observed_at_ms" to JsonPrimitive(2000),
            "age_ms" to JsonPrimitive(5),
            "recovered_at_ms" to JsonNull
        ))
        assertNull(read(JsonNull))
        assertEquals(SharedAdmissionHealth(SharedAdmissionHealthSource.ProviderOutput, 2, 2000, 5, null), read(sample))
        assertEquals(SharedAdmissionHealth(SharedAdmissionHealthSource.WorkerControl, 2, 2000, 5, 2000),
            read(JsonObject(sample + mapOf("source" to JsonPrimitive("worker_control"),
                "recovered_at_ms" to JsonPrimitive(2000)))))
        val wrongFields = listOf(
            "admission_id" to JsonPrimitive("different-run"),
            "sequence" to JsonPrimitive(8),
            "authority_epoch" to JsonPrimitive(owner.authorityEpoch - 1),
            "execution_generation" to JsonPrimitive(4),
            "source" to JsonPrimitive("gateway_ping"),
            "observation" to JsonPrimitive(0),
            "observation" to JsonPrimitive("2"),
            "age_ms" to JsonPrimitive(-1),
            "age_ms" to JsonPrimitive(86_400_001),
            "observed_at_ms" to JsonPrimitive(0),
            "recovered_at_ms" to JsonPrimitive(0),
            "reply" to JsonPrimitive("unexpected reply text"),
            "ref" to JsonObject(sample.getValue("ref").jsonObject + ("session_id" to JsonPrimitive("other-chat"))),
            "ref" to JsonObject(sample.getValue("ref").jsonObject + ("profile_id" to JsonPrimitive("other-profile"))),
            "ref" to JsonObject(sample.getValue("ref").jsonObject + ("actor" to JsonPrimitive("unexpected actor")))
        )
        for (wrong in wrongFields) assertTrue(runCatching { read(JsonObject(sample + wrong)) }.isFailure)
        assertTrue(runCatching { read(JsonObject(sample - "recovered_at_ms")) }.isFailure)
        assertTrue(runCatching { SharedChatProtocol.admissionHealth(owner, admission, claim,
            buildJsonObject { put("sample", JsonNull); put("extra", "unexpected") }) }.isFailure)
    }

    @Test fun delegatedHealthRequiresOptInAnEnrolledLabelAndTheOuterPiClaim() {
        val claim = SharedAdmissionExecution(owner.authorityEpoch, 3)
        fun read(sample: JsonElement, includeDelegated: Boolean = true) = SharedChatProtocol.admissionHealth(
            owner, admission, claim, buildJsonObject { put("sample", sample) }, includeDelegated
        )
        val fields = setOf("admission_id", "sequence", "ref", "authority_epoch", "execution_generation")
        val health = JsonObject(pending().filterKeys { it in fields } + mapOf(
            "source" to JsonPrimitive("external_worker_control"),
            "device" to JsonPrimitive("WORKER-LAB"),
            "observation" to JsonPrimitive(2),
            "observed_at_ms" to JsonPrimitive(2000),
            "age_ms" to JsonPrimitive(65_000),
            "recovered_at_ms" to JsonNull
        ))
        assertNull(read(JsonNull))
        assertEquals(SharedAdmissionHealth(SharedAdmissionHealthSource.ExternalWorkerControl, 2, 2000, 65_000, null,
            "WORKER-LAB"), read(health))
        assertEquals(SharedAdmissionHealthSource.ExternalProviderOutput, read(JsonObject(health +
            ("source" to JsonPrimitive("external_provider_output"))))?.source)
        assertTrue(runCatching { read(health, includeDelegated = false) }.isFailure)
        assertTrue(runCatching { read(JsonObject(health - "device")) }.isFailure)
        for (device in listOf(JsonNull, JsonPrimitive(42), JsonPrimitive("https://HOST"), JsonPrimitive("WORKER LAB"),
            JsonPrimitive("A".repeat(33)), JsonPrimitive("A\u202eB"), JsonPrimitive("worker-lab"))) {
            assertTrue(runCatching { read(JsonObject(health + ("device" to device))) }.isFailure)
        }
        for (wrong in listOf(
            "source" to JsonPrimitive("worker_control"),
            "ref" to JsonObject(health.getValue("ref").jsonObject + ("session_id" to JsonPrimitive("worker-session"))),
            "authority_epoch" to JsonPrimitive(owner.authorityEpoch + 1),
            "execution_generation" to JsonPrimitive(4),
            "admission_id" to JsonPrimitive("worker-admission"),
            "sequence" to JsonPrimitive(admission.sequence + 1),
            "worker_claim" to JsonPrimitive("internal-claim")
        )) {
            assertTrue(runCatching { read(JsonObject(health + wrong)) }.isFailure)
        }
    }

    @Test fun followsSparseV2SequenceAndCorrelatesAStepAcrossPages() {
        val first = parseV2(0, v2Phase(1, "admitted"), v2Phase(2), v2Tool(257))
        val second = parseV2(257, v2Tool(258, "tool_completed"), v2Phase(3, "terminal"))
        val events = first.events + second.events
        assertEquals(SharedAdmissionActivityVersion.V2, first.version)
        assertEquals(listOf(128L, 256L, 257L, 258L, 384L), events.map { it.sequence })
        assertEquals(listOf(SharedAdmissionEventKind.ToolStarted, SharedAdmissionEventKind.ToolCompleted),
            events.filter { it.toolStep != null }.map { it.kind })
        val steps = events.mapNotNull { it.toolStep }
        assertEquals(setOf(SharedAdmissionTool.ReadFile), steps.map { it.tool }.toSet())
        assertEquals(1, steps.map { it.id }.distinct().size)
        assertFalse(first.toString().contains("opaque-tool-event"))
        SharedChatProtocol.verifyToolActivity(events, after = 0)
        assertTrue(
            runCatching {
                SharedChatProtocol.verifyToolActivity(first.events + parseV2(257,
                    v2Tool(258, "tool_completed", "search_files")).events, after = 0)
            }.isFailure
        )
    }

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

    @Test fun rejectsV2ShapesThatCannotProveASafeReadStep() {
        val claimed = v2Phase(2)
        val start = v2Tool(257)
        val end = v2Tool(258, "tool_completed")
        val duplicateId = JsonObject(end + ("event_id" to start.getValue("event_id")))
        assertTrue(parseV2(255, claimed).events.isNotEmpty())
        assertTrue(parseV2(257, v2Tool(258, "tool_completed", "search_files")).events.isNotEmpty())
        assertEquals(SharedAdmissionTool.SearchFiles, parseV2(0, claimed,
            v2Tool(257, tool = "search_files")).events.last().toolStep?.tool)
        for (bad in listOf(
            v2Tool(257, tool = "run_command"),
            v2Tool(321),
            JsonObject(start + ("args" to JsonPrimitive("private path"))),
            JsonObject(start + ("step_id" to JsonPrimitive("untrusted ID"))),
            JsonObject(start + ("execution_generation" to JsonPrimitive(4))),
            JsonObject(start + ("authority_epoch" to JsonPrimitive(owner.authorityEpoch + 1))),
            JsonObject(start + ("execution_generation" to JsonNull))
        )) {
            assertTrue(runCatching { parseV2(0, claimed, bad) }.isFailure)
        }
        assertTrue(runCatching { parseV2(0, v2Phase(2, "admitted"), start) }.isFailure)
        assertTrue(runCatching { parseV2(0, claimed, end) }.isFailure)
        assertTrue(runCatching { parseV2(0, claimed, start, duplicateId) }.isFailure)
        assertTrue(runCatching { parseV2(0, claimed, start, v2Tool(259)) }.isFailure)
        assertTrue(runCatching { parseV2(0, start) }.isFailure)
        assertTrue(runCatching { parseV2(0, JsonObject(claimed + ("event_id" to JsonPrimitive("${admission.id}:256")))) }.isFailure)
        assertTrue(runCatching { parseV2(0, JsonObject(claimed + ("sequence" to JsonPrimitive(255)))) }.isFailure)
        assertTrue(runCatching { parseV2(257, start) }.isFailure)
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
