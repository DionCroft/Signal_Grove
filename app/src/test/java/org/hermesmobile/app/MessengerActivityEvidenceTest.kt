package org.hermesmobile.app

import kotlinx.serialization.json.*
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.data.SharedChatPending
import org.hermesmobile.app.network.*
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Test

class MessengerActivityEvidenceTest {
    private val owner = CanonicalFeedOwner(
        ManagementTarget("a".repeat(64), "https://fixture.invalid/", "default", "owner"),
        "b".repeat(64), "profile", "instance", "chat", 2
    )
    private val admission = SharedAdmissionReference("fixture", 4)
    private val execution = SharedAdmissionExecution(2, 7)
    private val claimed = SharedAdmissionEvent(256, SharedAdmissionEventKind.Claimed, 9_000, execution)

    private fun health(source: String, recovered: Long? = 100_000L): SharedChatHealthView {
        val sample = SharedChatProtocol.admissionHealth(owner, admission, execution, buildJsonObject {
            put("sample", buildJsonObject {
                put("ref", buildJsonObject { put("session_id", owner.sessionId); put("profile_id", owner.profileId) })
                put("admission_id", admission.id)
                put("sequence", admission.sequence)
                put("authority_epoch", 2)
                put("execution_generation", 7)
                put("observation", 10)
                put("observed_at_ms", 104_000)
                put("recovered_at_ms", recovered?.let { JsonPrimitive(it) } ?: JsonNull)
                put("age_ms", 2_000)
                put("source", source)
                if (source.startsWith("external_")) put("device", "TEST-PEER")
            })
        }, includeDelegated = true)
        return SharedChatHealthView(execution, checkNotNull(sample), 700)
    }

    private fun runWith(report: SharedChatHealthView) = SharedChatState(available = true,
        activity = SharedChatActivityView(admission, false, SharedAdmissionActivityVersion.V2,
            status = SharedPromptStatus.Started, events = listOf(claimed), healthEvidence = report))

    @Test fun historicalRecoveryOnEveryPollDoesNotHideNewActivityOrDelayStall() {
        val report = health("external_worker_control")
        val state = runWith(report)
        assertEquals(MessengerActivitySignal.WorkerRecovered, state.messengerSignal(0, 4_699))
        assertEquals(MessengerActivitySignal.Active, state.messengerSignal(Long.MAX_VALUE, 4_700))
        val repeated = checkNotNull(report.updated(report.sample.copy(ageMs = 1), 4_710))
        assertEquals(MessengerActivitySignal.Active, runWith(repeated).messengerSignal(0, 4_710))
        assertEquals(MessengerActivitySignal.WorkerQuiet, runWith(repeated).messengerSignal(0, 58_700))
        val later = checkNotNull(report.updated(report.sample.copy(
            observation = 11, observedAtMs = 120_000, ageMs = 0
        ), 14_700))
        assertEquals(MessengerActivitySignal.Active, runWith(later).messengerSignal(0, 14_700))
        assertEquals(MessengerActivitySignal.WorkerQuiet, runWith(later).messengerSignal(0, 74_700))
        val future = runWith(health("provider_output", recovered = 110_000))
        assertEquals(MessengerActivitySignal.Active, future.messengerSignal(0, 700))
    }

    @Test fun sourceAndTimeComeFromTheCurrentSampleWithoutClaimingASelectedModel() {
        val provider = runWith(health("external_provider_output"))
        val restored = checkNotNull(provider.healthCaption(provider.messengerSignal(0, 700)))
        assertEquals(SharedActivityWords.ExternalProviderResumed, restored.words)
        assertEquals(100_000L, restored.time)
        assertEquals("TEST-PEER", restored.device)
        assertFalse(restored.toString().contains("TEST-PEER"))
        val running = checkNotNull(provider.healthCaption(provider.messengerSignal(0, 5_000)))
        assertEquals(SharedActivityWords.ExternalProviderOutput, running.words)
        assertEquals(104_000L, running.time)
        val quiet = checkNotNull(provider.healthCaption(provider.messengerSignal(0, 80_000)))
        assertEquals(SharedActivityWords.ExternalProviderQuiet, quiet.words)
        assertEquals(104_000L, quiet.time)
        val worker = runWith(health("external_worker_control", recovered = null))
        assertEquals(SharedActivityWords.ExternalWorkerResponsive, worker.healthCaption(MessengerActivitySignal.Active)?.words)
        assertEquals(SharedActivityWords.ExternalWorkerHeartbeatLate, worker.healthCaption(MessengerActivitySignal.WorkerQuiet)?.words)
        val direct = runWith(health("provider_output", recovered = null))
        val directReport = checkNotNull(direct.healthCaption(MessengerActivitySignal.Active))
        assertEquals(SharedActivityWords.ProviderOutput, directReport.words)
        assertNull(directReport.device)
    }

    @Test fun changedAdmissionOrClaimAndMissingReportsCannotNameAWorker() {
        val sample = health("external_worker_control")
        val state = runWith(sample)
        val run = checkNotNull(state.activity)
        for (other in listOf(
            state.copy(available = false),
            state.copy(pending = SharedChatPending("key", "other", admission.sequence)),
            state.copy(pending = SharedChatPending("key", admission.id, admission.sequence + 1)),
            state.copy(activity = run.copy(status = SharedPromptStatus.Terminal)),
            state.copy(activity = run.copy(unavailable = true)),
            state.copy(activity = run.copy(healthEvidence = sample.copy(reported = false))),
            state.copy(activity = run.copy(events = listOf(claimed.copy(execution = execution.copy(generation = 8)))))
        )) assertNull(other.healthCaption(MessengerActivitySignal.Active))
        assertNull(state.healthCaption(MessengerActivitySignal.ProviderQuiet))
        assertNull(state.healthCaption(MessengerActivitySignal.Unconfirmed))
    }

    @Test fun observedTerminalNeverInheritsThePreviousPhoneOutcome() {
        val previous = SharedChatState(status = Words.SharedPromptCompleted)
        assertEquals(Words.SharedPromptCompleted, previous.messengerTerminal())
        assertEquals(Words.SharedChatRefused, previous.copy(status = Words.SharedChatRefused).messengerTerminal())
        val finished = SharedChatActivityView(admission, false, SharedAdmissionActivityVersion.V2,
            status = SharedPromptStatus.Terminal)
        assertEquals(SharedActivityWords.ReceiptFinal, previous.copy(activity = finished).messengerTerminal())
        assertEquals(Words.SharedPromptCompleted, previous.copy(status = Words.SharedChatRefused,
            activity = finished.copy(completedReply = true)).messengerTerminal())
    }

    @Test fun displayUsesOnlyTheNegotiatedToolName() {
        val step = SharedAdmissionToolStep("private-step", "private-event", SharedAdmissionTool.ReadFile)
        val start = claimed.copy(kind = SharedAdmissionEventKind.ToolStarted, toolStep = step)
        assertEquals("read_file", start.messengerToolName())
        assertEquals("search_files", start.copy(kind = SharedAdmissionEventKind.ToolCompleted,
            toolStep = step.copy(tool = SharedAdmissionTool.SearchFiles)).messengerToolName())
        assertNull(claimed.copy(toolStep = step).messengerToolName())
        assertNull(start.copy(toolStep = null).messengerToolName())
    }
}
