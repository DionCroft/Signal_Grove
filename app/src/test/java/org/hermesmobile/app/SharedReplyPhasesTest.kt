package org.hermesmobile.app

import kotlinx.serialization.json.*
import org.hermesmobile.app.network.*
import org.junit.Assert.*
import org.junit.Test

class SharedReplyPhasesTest {
    private val owner = CanonicalViewerFixtures.owner
    private val admission = SharedAdmissionReference("a".repeat(32), 1)
    private val execution = SharedAdmissionExecution(7, 4)
    private val phases = SharedReplyPhases
    private val reference = buildJsonObject {
        put("session_id", owner.sessionId)
        put("profile_id", owner.profileId)
    }
    private fun event(kind: String, after: Long, time: Long = 500) = buildJsonObject {
        put("event_id", "${admission.id}:${after / 128}:$kind")
        put("kind", kind)
        put("after_sequence", after)
        put("recorded_at_ms", time)
    }
    private val text = event("text_started", 258)
    private val saving = event("saving_reply", 258, 400)
    private fun body(vararg events: JsonElement) = buildJsonObject {
        put("ref", reference)
        put("admission_id", admission.id)
        put("sequence", admission.sequence)
        put("authority_epoch", 7)
        put("execution_generation", 4)
        put("events", JsonArray(events.toList()))
    }
    private fun result(value: JsonElement) = buildJsonObject { put("phases", value) }
    private fun parse(value: JsonElement) = phases.parse(owner, admission, execution, result(value))
    private fun JsonObject.with(key: String, value: JsonElement) = JsonObject(this + (key to value))
    private fun rejected(block: () -> Any?) {
        val error = runCatching(block).exceptionOrNull()
        assertTrue(error is GatewayProtocolException)
        assertNull(checkNotNull(error).cause)
        assertFalse(error.toString().contains("private"))
    }

    // Exercise the real V2 parser and its page boundary at 257, independently of the phase RPC.
    private fun journal(after: Long, vararg rows: Pair<Long, String>): List<SharedAdmissionEvent> {
        val terminal = rows.lastOrNull()?.second == "terminal"
        val wire = buildJsonObject {
            put("ref", reference)
            put("admission_id", admission.id)
            put("sequence", admission.sequence)
            put("authority_epoch", 7)
            put("execution_generation", 4)
            put("status", if (terminal) "terminal" else "started")
            put("outcome", if (terminal) JsonPrimitive("completed") else JsonNull)
            put("activity_v2", buildJsonArray {
                for ((seq, kind) in rows) add(buildJsonObject {
                    put("kind", kind)
                    put("sequence", seq)
                    put("recorded_at_ms", 1000 - seq)
                    put("authority_epoch", 7)
                    put("execution_generation", 4)
                    if (kind.startsWith("tool_")) {
                        put("event_id", "opaque-$seq")
                        put("tool", "read_file")
                        put("step_id", "b".repeat(32))
                    } else put("event_id", "${admission.id}:${seq / 128}")
                })
            })
        }
        return SharedChatProtocol.admissionActivity(
            owner, admission, after, wire, SharedAdmissionActivityVersion.V2
        ).events
    }
    private val prefix = journal(0, 128L to "admitted", 256L to "claimed", 257L to "tool_started")
    private val running = prefix + journal(257, 258L to "tool_completed")
    private val settled = running + journal(258, 384L to "terminal")

    @Test fun actualPageBoundaryWithEmptyTailAndBackwardsClockPreservesOrderAndCursor() {
        assertEquals("admission-reply-phases-v1", phases.Capability)
        assertEquals("prompt.activity.phases", phases.Method)
        val first = parse(body(text))
        assertTrue(phases.verified(prefix, first, emptyList()).isEmpty())
        assertEquals(first, phases.verified(running, first, emptyList()))
        val both = parse(body(text, saving))
        val retained = phases.verified(running + journal(258), both, first)
        assertEquals(listOf(SharedReplyPhaseKind.TextStarted, SharedReplyPhaseKind.SavingReply), retained.map { it.kind })
        assertEquals(listOf(500L, 400L), retained.map { it.recordedAtMs })
        assertEquals(listOf(258L, 258L), retained.map { it.afterSequence })
        assertEquals(258L, running.last().sequence)
        assertEquals(retained, phases.verified(running, both, retained))
        assertEquals(retained, phases.verified(running, parse(JsonNull), retained))
        val later = phases.parse(owner.copy(authorityEpoch = 8), admission, execution, result(body(text, saving)))
        assertEquals(retained, phases.verified(settled, later, retained))
        assertFalse(retained.toString().contains(admission.id))
    }

    @Test fun nonstreamingSaveAloneAndFirstTextBeforeAnotherToolAreIndependentFacts() {
        val saveOnly = parse(body(event("saving_reply", 256)))
        val claim = prefix.take(2)
        assertEquals(saveOnly, phases.verified(claim, saveOnly, emptyList()))
        val mixed = parse(body(event("text_started", 256), saving))
        assertTrue(phases.verified(claim.take(1), mixed, emptyList()).isEmpty())
        assertTrue(phases.verified(running.drop(2), mixed, emptyList()).isEmpty())
        val known = phases.verified(prefix, mixed, emptyList())
        assertEquals(mixed.take(1), known)
        assertEquals(mixed, phases.verified(running, mixed, known))
    }

    @Test fun envelopeAndOwnerFieldsMustMatchTheWholeAdmissionAndExecution() {
        val valid = body(text)
        val extra = JsonPrimitive("private")
        assertTrue(parse(JsonNull).isEmpty())
        for (bad in listOf(JsonObject(emptyMap()), result(JsonNull).with("extra", extra), result(valid).with("extra", extra))) {
            rejected { phases.parse(owner, admission, execution, bad) }
        }
        for (key in valid.keys) rejected { parse(JsonObject(valid - key)) }
        for (bad in listOf(
            valid.with("ref", reference.with("session_id", extra)),
            valid.with("ref", reference.with("profile_id", extra)),
            valid.with("ref", reference.with("actor", extra)),
            valid.with("admission_id", JsonPrimitive("b".repeat(32))),
            valid.with("sequence", JsonPrimitive(2)),
            valid.with("authority_epoch", JsonPrimitive(6)),
            valid.with("execution_generation", JsonPrimitive(5)),
            valid.with("content", extra), valid.with("events", JsonNull), valid.with("events", extra)
        )) rejected { parse(bad) }
        rejected { phases.parse(owner.copy(authorityEpoch = 6), admission, execution, result(valid)) }
        rejected { phases.parse(owner, admission, execution.copy(generation = null), result(valid)) }
        rejected { phases.parse(owner, admission.copy(sequence = 0), execution, result(valid.with("sequence", JsonPrimitive(0)))) }
        for (key in listOf("sequence", "authority_epoch", "execution_generation")) {
            rejected { parse(valid.with(key, JsonPrimitive(valid.getValue(key).jsonPrimitive.content))) }
        }
        val uppercase = admission.id.uppercase()
        val wrongId = text.with("event_id", JsonPrimitive("$uppercase:2:text_started"))
        rejected { phases.parse(owner, admission.copy(id = uppercase), execution,
            result(body(wrongId).with("admission_id", JsonPrimitive(uppercase)))) }
    }

    @Test fun eventIdentityOrderAnchorAndNumericTypesAreStrict() {
        val extra = JsonPrimitive("private")
        for (key in text.keys) rejected { parse(body(JsonObject(text - key))) }
        for (bad in listOf(
            body(), body(text, text), body(saving, text), body(saving, saving), body(text, saving, text),
            body(text, event("saving_reply", 257)), body(text, event("saving_reply", 384)),
            body(event("voice_started", 258)), body(event("text_started", 0)), body(event("text_started", 65)),
            body(event("text_started", 321)), body(event("text_started", 383)),
            body(event("text_started", 256, 0)), body(text.with("arguments", extra)),
            body(text.with("event_id", JsonPrimitive("${admission.id}:02:text_started"))),
            body(text.with("event_id", JsonPrimitive("${admission.id}:2:saving_reply"))),
            body(text.with("event_id", JsonPrimitive("private:2:text_started"))), body(extra)
        )) rejected { parse(bad) }
        for (key in listOf("after_sequence", "recorded_at_ms")) {
            for (bad in listOf(JsonNull, JsonPrimitive(true), JsonPrimitive(-1), JsonPrimitive(258.0),
                JsonPrimitive(text.getValue(key).jsonPrimitive.content), Json.parseToJsonElement("9223372036854775808"))) {
                rejected { parse(body(text.with(key, bad))) }
            }
        }
    }

    @Test fun onlyTheNewestWitnessedClaimAndItsExactToolOrClaimAnchorCanSupportAPhase() {
        val both = parse(body(text, saving))
        val claim = prefix[1]
        val other = execution.copy(generation = 5)
        val completed = running.last()
        val terminal = settled.last()
        for (bad in listOf(
            settled.map { it.copy(execution = other) },
            settled.map { it.copy(execution = execution.copy(epoch = 6)) },
            listOf(claim.copy(execution = null)),
            running + terminal.copy(execution = other),
            running + terminal.copy(kind = SharedAdmissionEventKind.Unknown),
            running + claim.copy(sequence = 384L, execution = other),
            running + completed,
            prefix + completed.copy(execution = other),
            prefix + completed.copy(toolStep = null),
            prefix + completed.copy(kind = SharedAdmissionEventKind.Admitted),
            prefix + completed.copy(sequence = 259),
            prefix + terminal
        )) rejected { phases.verified(bad, both, emptyList()) }
    }

    @Test fun fullClaimStillAnchorsTheLastToolAfterOlderPagesDropOut() {
        val latest = listOf(prefix[1]) + (1..64).map { n ->
            val template = if (n % 2 == 0) running.last() else prefix.last()
            val step = checkNotNull(template.toolStep)
            template.copy(sequence = 256L + n, toolStep = step.copy(
                id = ((n + 1) / 2).toString(16).padStart(32, '0'), eventId = "step-$n"
            ))
        } + settled.last()
        val save = parse(body(event("saving_reply", 320)))
        assertEquals(save, phases.verified(latest, save, emptyList()))
        assertTrue(phases.verified(latest.drop(1), save, emptyList()).isEmpty())
    }

    @Test fun conflictingPriorOrChangedIdsCannotRewriteConfirmedObservations() {
        val both = parse(body(text, saving))
        val first = both.first()
        for (bad in listOf(
            first.copy(id = "f".repeat(32) + ":2:text_started"),
            first.copy(execution = execution.copy(generation = 3)),
            first.copy(recordedAtMs = 499), first.copy(afterSequence = 257)
        )) rejected { phases.verified(running, both, listOf(bad)) }
        rejected { phases.verified(running, parse(body(saving)), listOf(first)) }
        rejected { phases.verified(running, parse(body(text)), both) }
        rejected { phases.verified(running, listOf(first.copy(id = "private")), emptyList()) }
    }
}
