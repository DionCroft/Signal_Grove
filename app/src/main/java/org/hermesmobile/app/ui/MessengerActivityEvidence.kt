package org.hermesmobile.app.ui

import org.hermesmobile.app.network.*

internal const val MessengerRecoveryMs = 10_000L

/** Hermes retains the recovery timestamp on later observations. Do not restart its banner on every poll. */
internal fun SharedChatHealthView.recentRecovery(elapsedMs: Long): Boolean {
    val recovered = sample.recoveredAtMs ?: return false
    if (!reported || recovered !in 1L..sample.observedAtMs) return false
    // Both wall timestamps come from the producer. The remaining age comes from monotonic clocks.
    val gap = sample.observedAtMs - recovered
    if (gap >= MessengerRecoveryMs || sample.ageMs !in 0L until MessengerRecoveryMs) return false
    return (elapsedMs - checkedAtElapsedMs).coerceAtLeast(0L) < MessengerRecoveryMs - gap - sample.ageMs
}

internal fun SharedChatState.messengerTerminal(): LocalizedText {
    val run = activity
    // A different device's observed turn must never inherit our previous phone receipt.
    if (run?.originatedHere != false) {
        when (val local = status) {
            Words.SharedPromptCompleted, Words.SharedPromptEnded, Words.SharedChatRefused, Words.SharedChatMaintenance ->
                return checkNotNull(local)
        }
    }
    return when {
        run?.status != SharedPromptStatus.Terminal -> Words.HermesActivity
        run.completedReply -> Words.SharedPromptCompleted
        else -> SharedActivityWords.ReceiptFinal
    }
}

internal class MessengerHealthCaption(val words: SharedActivityWords, val time: Long, val device: String?) {
    override fun toString() = "MessengerHealthCaption(redacted)"
}

/** Only the current admission's health report identifies a reporting device. Chat settings are not evidence. */
internal fun SharedChatState.healthCaption(signal: MessengerActivitySignal): MessengerHealthCaption? {
    val run = activity ?: return null
    if (!available || run.status != SharedPromptStatus.Started || run.unavailable ||
        pending != null && (pending.admissionId != run.admission.id || pending.sequence != run.admission.sequence)) return null
    val health = run.health ?: return null
    if (run.events.lastOrNull { it.kind == SharedAdmissionEventKind.Claimed }?.execution != health.claim) return null
    val sample = health.sample
    val delegated = sample.source.delegated
    if (delegated == sample.device.isNullOrBlank()) return null
    val worker = sample.source == SharedAdmissionHealthSource.WorkerControl ||
        sample.source == SharedAdmissionHealthSource.ExternalWorkerControl
    if (worker && (signal == MessengerActivitySignal.ProviderQuiet || signal == MessengerActivitySignal.ProviderRecovered) ||
        !worker && (signal == MessengerActivitySignal.WorkerQuiet || signal == MessengerActivitySignal.WorkerRecovered)) return null
    val words = when (signal) {
        MessengerActivitySignal.WorkerQuiet -> if (delegated)
            SharedActivityWords.ExternalWorkerHeartbeatLate else SharedActivityWords.WorkerHeartbeatLate
        MessengerActivitySignal.ProviderQuiet -> if (delegated)
            SharedActivityWords.ExternalProviderQuiet else SharedActivityWords.ProviderQuiet
        MessengerActivitySignal.WorkerRecovered -> if (delegated)
            SharedActivityWords.ExternalWorkerRecovered else SharedActivityWords.WorkerRecovered
        MessengerActivitySignal.ProviderRecovered -> if (delegated)
            SharedActivityWords.ExternalProviderResumed else SharedActivityWords.ProviderResumed
        MessengerActivitySignal.Active -> when (sample.source) {
            SharedAdmissionHealthSource.WorkerControl -> SharedActivityWords.WorkerResponsive
            SharedAdmissionHealthSource.ExternalWorkerControl -> SharedActivityWords.ExternalWorkerResponsive
            SharedAdmissionHealthSource.ProviderOutput -> SharedActivityWords.ProviderOutput
            SharedAdmissionHealthSource.ExternalProviderOutput -> SharedActivityWords.ExternalProviderOutput
        }
        else -> return null
    }
    val time = when (signal) {
        MessengerActivitySignal.WorkerRecovered, MessengerActivitySignal.ProviderRecovered -> sample.recoveredAtMs ?: return null
        else -> sample.observedAtMs
    }
    return MessengerHealthCaption(words, time, sample.device)
}

/** The compact card and older event history can show only these protocol tool names. */
internal fun SharedAdmissionEvent.messengerToolName(): String? {
    if (kind != SharedAdmissionEventKind.ToolStarted && kind != SharedAdmissionEventKind.ToolCompleted) return null
    return when (toolStep?.tool) {
        SharedAdmissionTool.ReadFile -> "read_file"
        SharedAdmissionTool.SearchFiles -> "search_files"
        null -> null
    }
}
