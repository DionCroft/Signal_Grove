package org.hermesmobile.app

import android.os.Build
import android.os.Bundle
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Test

/** CI checks the two pre-claim waits. scripts/paired_activity.py drives the cross-process phases. */
class MessengerCrossDeviceActivityTest {
    private val owner = CanonicalFeedOwner(
        ManagementTarget("a".repeat(64), "https://fixture.invalid/", "default", "fixture"),
        "b".repeat(64), "/fixture/default", "runtime", "chat", 7
    )
    private val prompt = "Read the synthetic chapter."
    private val answer = "Finished the synthetic chapter."
    private val base = 1_700_000_000_000L

    @Test fun delayedClaimAndQuietReadRecoverWithoutResubmission() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val paired = args.containsKey("pairedActivityFixture") || args.containsKey("activityFrame")
        val frame = if (paired) {
            check(args.getString("pairedActivityFixture") == "true")
            check(InstrumentationRegistry.getInstrumentation().targetContext.packageName == "org.hermesmobile.app.debug")
            check(Build.VERSION.SDK_INT in setOf(26, 37) && Build.HARDWARE in setOf("ranchu", "goldfish"))
            val encoded = checkNotNull(args.getString("activityFrame"))
            require(encoded.length in 1..3500)
            Json.parseToJsonElement(String(Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8)).jsonObject
        } else buildJsonObject {
            put("stage", "local")
            put("run", "a".repeat(32))
            put("events", buildJsonArray {})
        }
        val stage = frame.getValue("stage").jsonPrimitive.content
        val id = frame.getValue("run").jsonPrimitive.content
        require(id.matches(Regex("[0-9a-f]{32}")))
        val fixture = Journal(stage, id, frame.getValue("events").jsonArray, frame["phases"]?.jsonArray.orEmpty())
        val result = withTimeout(10_000) { exercise(fixture, frame) }
        if (paired) {
            InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                putString("pairedActivity", Base64.getUrlEncoder().withoutPadding().encodeToString(
                    result.toString().toByteArray(Charsets.UTF_8)))
            })
        }
    }

    // Only the transport, clock and pending-key lookup are synthetic. Every read goes through
    // the production wire parser, controller, stale-state policy and (at completion) bubble projection.
    private inner class Journal(
        val stage: String, val id: String, val rows: JsonArray, val phases: List<JsonElement>
    ) : CanonicalViewerLink {
        val admission = SharedAdmissionReference(id, 9)
        val pending = SharedChatPending("submission-$id", id, 9, base)
        val release = CompletableDeferred<Unit>()
        val submitted = mutableListOf<JsonObject>()
        val cursors = mutableListOf<Long>()
        var replayLast = false
        var elapsed = when (stage) {
            "local", "send" -> 0L
            "switch" -> 181_000L
            "owner", "reader" -> 184_000L
            else -> error("Unknown phase")
        }
        val wall get() = base + elapsed
        val terminal get() = elapsed >= 184_000L
        private val queued get() = elapsed < 121_000L
        private val cursor = CanonicalReplayCursor("ring", 0)
        override val sharedChatAvailable = true
        override val replyPhasesAvailable = true
        override suspend fun readReplyPhases(
            admission: SharedAdmissionReference, execution: SharedAdmissionExecution
        ): List<SharedReplyPhase> {
            assertFalse(queued)
            assertEquals(this.admission, admission)
            assertEquals(SharedAdmissionExecution(owner.authorityEpoch, 3), execution)
            val visible = phases.filter { it.jsonObject.getValue("recorded_at_ms").jsonPrimitive.long <= wall }
            return SharedReplyPhases.parse(owner, admission, execution, buildJsonObject {
                put("phases", if (visible.isEmpty()) JsonNull else buildJsonObject {
                    for ((key, value) in metadata()) if (key != "status" && key != "outcome") put(key, value)
                    put("events", JsonArray(visible))
                })
            })
        }
        override val approvalOutcomesAvailable = true
        var outcomeReads = 0
        override suspend fun readApprovalOutcomes(
            admission: SharedAdmissionReference, execution: SharedAdmissionExecution
        ): List<ConfirmedApproval> {
            assertTrue(terminal)
            assertEquals(this.admission, admission)
            assertEquals(SharedAdmissionExecution(owner.authorityEpoch, 3), execution)
            outcomeReads++
            return SharedChatProtocol.confirmedApprovals(owner, admission, execution, buildJsonObject {
                put("session_id", owner.sessionId)
                put("admission_id", admission.id)
                put("authority_epoch", owner.authorityEpoch)
                put("execution_generation", 3)
                put("status", "confirmed")
                put("decisions", buildJsonArray {
                    add(buildJsonObject { put("prompt_id", "a".repeat(32)); put("choice", "once") })
                    add(buildJsonObject { put("prompt_id", "b".repeat(32)); put("choice", "deny") })
                })
            })
        }
        override val replyFactsAvailable = true
        var factsReads = 0
        override suspend fun readReplyFacts(
            admission: SharedAdmissionReference, execution: SharedAdmissionExecution
        ): SharedReplyFacts? {
            assertTrue(terminal)
            assertEquals(this.admission, admission)
            assertEquals(SharedAdmissionExecution(owner.authorityEpoch, 3), execution)
            factsReads++
            return SharedChatProtocol.replyFacts(owner, admission, execution, buildJsonObject {
                put("facts", buildJsonObject {
                    for ((key, value) in metadata()) if (key != "status" && key != "outcome") put(key, value)
                    put("reported_model", "Test-Local-3")
                    put("inference_endpoint", "spark")
                })
            })
        }
        override val admissionHealthAvailable = true
        override val admissionActivityVersion = SharedAdmissionActivityVersion.V2
        override val latestAdmissionActivityAvailable = stage == "reader"
        override val receipt: ManagementOperation get() = error("No live management operation")
        override val attachment = CanonicalGatewayChannel.Attachment(
            CanonicalSessionSnapshot(owner, "chat", "chat", "subscription", cursor, 1, 3, stage == "switch", 0, true,
                pendingPromptRows = SharedChatProtocol.pendingPromptMetadata(buildJsonArray {
                    if (stage == "switch") add(buildJsonObject {
                        for ((name, value) in metadata()) put(name, value)
                        put("input_id", pending.key)
                        put("steering", false)
                    })
                })),
            CanonicalFeedDelivery(CanonicalFeedStatus(CanonicalFeedPhase.Following, cursor, null, 0), emptyList())
        )
        override fun observations() = emptyFlow<CanonicalFeedDelivery>()
        override suspend fun heartbeat() = Unit
        override fun close() = Unit

        private fun metadata() = buildJsonObject {
            put("ref", buildJsonObject { put("session_id", owner.sessionId); put("profile_id", owner.profileId) })
            put("admission_id", id)
            put("sequence", admission.sequence)
            put("authority_epoch", 7)
            put("execution_generation", if (queued) JsonNull else JsonPrimitive(3))
            put("status", if (terminal) "terminal" else if (queued) "queued" else "started")
            put("outcome", if (terminal) JsonPrimitive("completed") else JsonNull)
        }

        private fun receipt() = SharedChatProtocol.receipt(owner, buildJsonObject {
            for ((name, value) in metadata()) put(name, value)
            if (terminal) put("result", buildJsonObject { put("final_response", answer) })
        }, id)

        override suspend fun pendingPrompt() = pending.takeIf { stage == "owner" || submitted.isNotEmpty() }

        override suspend fun sendPrompt(text: String, onClaimed: suspend () -> Unit): SharedPromptReceipt {
            submitted += SharedChatProtocol.submit(owner.sessionId, pending.key, text)
            assertTrue(stage == "send" || stage == "local")
            assertEquals(1, submitted.size)
            onClaimed()
            release.await()
            return receipt()
        }

        override suspend fun checkPrompt(pending: SharedChatPending): SharedPromptReceipt {
            assertEquals(id, pending.admissionId)
            assertEquals(this.pending.key, pending.key)
            return receipt()
        }

        override suspend fun readLatestAdmissionActivity() = SharedChatProtocol.latestAdmissionActivity(
            owner, buildJsonObject { put("receipt", metadata()) }
        )

        override suspend fun readAdmissionActivity(admission: SharedAdmissionReference, after: Long): SharedAdmissionActivity {
            assertEquals(this.admission, admission)
            cursors += after
            val boundary = if (replayLast) after - 1 else after
            replayLast = false
            val visible = rows.filter {
                it.jsonObject.getValue("recorded_at_ms").jsonPrimitive.long <= wall &&
                    it.jsonObject.getValue("sequence").jsonPrimitive.long > boundary
            }
            return SharedChatProtocol.admissionActivity(owner, admission, after, buildJsonObject {
                for ((name, value) in metadata()) put(name, value)
                put("activity_v2", JsonArray(visible))
            }, admissionActivityVersion)
        }

        override suspend fun readAdmissionHealth(admission: SharedAdmissionReference, claim: SharedAdmissionExecution):
            SharedAdmissionHealth? {
            val recovered = elapsed >= 182_000L
            val observed = base + if (recovered) 182_000 else 121_000
            return SharedChatProtocol.admissionHealth(owner, admission, claim, buildJsonObject {
                put("sample", buildJsonObject {
                    for ((key, value) in metadata()) if (key != "status" && key != "outcome") put(key, value)
                    put("source", "worker_control")
                    put("observation", if (recovered) 2 else 1)
                    put("observed_at_ms", observed)
                    put("age_ms", wall - observed)
                    put("recovered_at_ms", if (recovered) JsonPrimitive(observed) else JsonNull)
                })
            })
        }
    }

    private suspend fun CoroutineScope.exercise(link: Journal, frame: JsonObject): JsonObject {
        val controller = SharedChatController(this, { _, _ -> }, pollDelay = 60_000,
            now = { link.wall }, elapsedNow = { link.elapsed })
        val signals = mutableListOf<String>()
        val checkpoints = mutableListOf<Long>()
        fun state() = controller.state.value
        fun activity() = checkNotNull(state().activity).also {
            assertFalse(it.unavailable || it.reading)
            assertEquals(link.admission, it.admission)
        }
        fun signal(expected: MessengerActivitySignal) {
            val actual = state().messengerSignal(link.wall, link.elapsed)
            assertEquals(expected, actual)
            signals += actual.name
        }
        suspend fun settle() {
            // The controller and test share the runBlocking event loop. Let pending reads and the
            // initial receipt check run. Later polls are deliberately driven by a viewer heartbeat.
            do { yield() } while (controller.activityReadInFlight || state().busy || state().checking)
        }
        suspend fun read(at: Long, cursor: Long, automatic: Boolean = true) {
            link.elapsed = at
            val count = link.cursors.size
            if (automatic) controller.refreshActivityAfterHeartbeat() else controller.checkActivity(checkNotNull(state().activity))
            settle()
            assertEquals(count + 1, link.cursors.size)
            assertEquals(cursor, activity().cursor)
            checkpoints += activity().cursor
        }
        fun quietRead() {
            signal(MessengerActivitySignal.WorkerQuiet)
            val step = activity().events.last()
            assertEquals(SharedAdmissionEventKind.ToolStarted, step.kind)
            assertEquals(SharedAdmissionTool.ReadFile, step.toolStep?.tool)
            assertEquals(base + 121_000, step.recordedAtMs)
            assertEquals(1L, checkNotNull(activity().health).sample.observation)
            assertEquals(121_000L, checkNotNull(activity().recordedTiming).elapsedAt(link.wall))
        }
        try {
            controller.attach(link) { true }
            controller.start()
            settle()
            when (link.stage) {
                "send", "local" -> {
                    controller.edit(prompt)
                    controller.send()
                    signal(MessengerActivitySignal.WaitingForGateway)
                    yield()
                    assertEquals(1, link.submitted.size)
                    link.elapsed = 59_999
                    signal(MessengerActivitySignal.WaitingForGateway)
                    link.elapsed = 60_000
                    signal(MessengerActivitySignal.GatewayDelayed)
                    assertNull(state().activity)
                    link.release.complete(Unit)
                    settle()
                    assertEquals(link.pending.key, state().pending?.key)
                    assertEquals("", state().draft)
                    signal(MessengerActivitySignal.PickupDelayed)
                    if (link.stage == "local") return buildJsonObject {}
                    read(120_000, 128)
                    assertEquals(listOf(SharedAdmissionEventKind.Admitted), activity().events.map { it.kind })
                    signal(MessengerActivitySignal.PickupDelayed)
                    read(121_000, 257)
                    signal(MessengerActivitySignal.Active)
                    link.elapsed = 180_999
                    signal(MessengerActivitySignal.Active)
                    link.elapsed++
                    quietRead()
                    read(181_000, 257) // An empty gateway poll is not a worker heartbeat.
                    quietRead()
                }
                "switch" -> {
                    assertFalse(activity().originatedHere)
                    assertNull(state().pending)
                    quietRead()
                    // An invalid overlapping page must not append the same start twice or
                    // discard the last confirmed step. Manual recovery retries the same cursor.
                    val original = activity().events
                    link.replayLast = true
                    controller.refreshActivityAfterHeartbeat()
                    settle()
                    val held = checkNotNull(state().activity)
                    assertTrue(held.unavailable)
                    assertEquals(original, held.events)
                    assertEquals(257L, held.cursor)
                    read(182_000, 257, automatic = false) // Health is independent of tool events.
                    signal(MessengerActivitySignal.WorkerRecovered)
                    assertEquals(2L, checkNotNull(activity().health).sample.observation)
                    read(183_000, 258)
                    assertEquals(SharedAdmissionEventKind.ToolCompleted, activity().events.last().kind)
                    signal(MessengerActivitySignal.WorkerRecovered)
                    assertTrue(activity().replyPhases.isEmpty())
                    read(183_250, 258)
                    assertEquals(SharedReplyPhaseKind.TextStarted, activity().replyPhases.single().kind)
                    read(183_500, 258)
                    assertEquals(listOf(SharedReplyPhaseKind.TextStarted, SharedReplyPhaseKind.SavingReply),
                        activity().replyPhases.map { it.kind })
                    read(184_000, 384)
                }
                "owner" -> {
                    assertNull(state().pending)
                    assertEquals(link.admission, state().terminalAdmission)
                    assertEquals(answer, state().reply)
                    read(184_000, 384)
                }
                "reader" -> {
                    assertFalse(activity().originatedHere)
                    assertEquals("", state().reply)
                }
            }
            val done = link.terminal
            val phases = activity().replyPhases
            assertEquals(if (done) 2 else 0, phases.size)
            assertEquals(done, link.outcomeReads > 0)
            val choices = if (done) listOf(ConfirmedChoice.Once, ConfirmedChoice.Deny) else emptyList()
            assertEquals(choices, activity().confirmedApprovals.map { it.choice })
            assertEquals(done, link.factsReads > 0)
            if (!done) assertNull(activity().replyFacts)
            val bubbles = if (done) {
                signal(MessengerActivitySignal.Ended)
                assertTrue(activity().completedReply)
                assertEquals(base + 184_000, activity().recordedTiming?.endedAt)
                val facts = checkNotNull(activity().replyFacts)
                assertEquals("Test-Local-3", facts.model)
                assertEquals(ReportedInferenceEndpoint.Spark, facts.endpoint)
                assertNull(facts.webPagesRead)
                val before = activity().events
                read(184_000, 384, automatic = false)
                assertEquals(phases, activity().replyPhases)
                assertEquals(before, activity().events)
                val page = CanonicalTranscriptPage.parse(frame.getValue("transcript").jsonObject, owner.sessionId, null)
                messengerReplyRows(emptyList(), CanonicalTranscriptRead(page), state(), following = true).also {
                    assertEquals(listOf(true to prompt, false to answer), it.map { row -> row.fromPhone to row.text })
                }
            } else emptyList()
            val events = activity().events
            val expected = listOf(128L, 256L, 257L, 258L, 384L).take(if (done) 5 else 3)
            assertEquals(expected, events.map { it.sequence })
            assertEquals(listOf("Admitted", "Claimed", "ToolStarted", "ToolCompleted", "Terminal").take(expected.size),
                events.map { it.kind.name })
            assertEquals(1, events.mapNotNull { it.toolStep?.id }.distinct().size)
            return buildJsonObject {
                put("stage", link.stage)
                put("run", activity().admission.id)
                put("pid", Process.myPid())
                put("submits", JsonArray(link.submitted))
                put("signals", JsonArray(signals.map { JsonPrimitive(it) }))
                put("after", JsonArray(link.cursors.map { JsonPrimitive(it) }))
                put("steps", JsonArray(checkpoints.map { JsonPrimitive(it) }))
                put("phases", JsonArray(phases.map { phase ->
                    buildJsonArray {
                        add(phase.id)
                        add(phase.kind.wire)
                        add(phase.afterSequence)
                        add(phase.recordedAtMs)
                    }
                }))
                put("events", JsonArray(events.map { event ->
                    buildJsonArray {
                        add(event.sequence)
                        add(event.recordedAtMs)
                        add(event.toolStep?.eventId ?: link.id + ":" + (event.sequence / 128))
                    }
                }))
                put("replies", bubbles.count { !it.fromPhone })
            }
        } finally {
            controller.close()
        }
    }
}
