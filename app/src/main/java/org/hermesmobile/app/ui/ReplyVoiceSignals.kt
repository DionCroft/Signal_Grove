package org.hermesmobile.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.hermesmobile.app.network.CanonicalReplyVoice
import org.hermesmobile.app.network.CanonicalReplyVoiceStatus
import org.hermesmobile.app.network.SharedAdmissionReference

/** One reviewed reply. Only generate() can arm a request. All follow-up calls are status reads. */
internal class ReplyVoiceSignals(
    private val admission: SharedAdmissionReference,
    private val elapsed: () -> Long
) {
    internal enum class Action { Check, Generate }

    var action by mutableStateOf<Action?>(Action.Check)
        private set
    var voice by mutableStateOf<CanonicalReplyVoice?>(null)
        private set
    private var requestedAt by mutableStateOf<Long?>(null)
    private var observedGeneratingAt by mutableStateOf<Long?>(null)
    private var reading = false
    private var observedNote = false

    val feedback: ReplyVoiceWords get() = when (voice?.status) {
        CanonicalReplyVoiceStatus.Absent -> ReplyVoiceWords.Review
        CanonicalReplyVoiceStatus.Generating -> ReplyVoiceWords.Generating
        CanonicalReplyVoiceStatus.Ready -> ReplyVoiceWords.Ready
        CanonicalReplyVoiceStatus.Unavailable -> ReplyVoiceWords.Unavailable
        null -> when (action) {
            Action.Generate -> ReplyVoiceWords.Requesting
            Action.Check -> ReplyVoiceWords.Checking
            null -> ReplyVoiceWords.Unconfirmed
        }
    }

    /** Local elapsed clock only. The protocol has no provider start time, heartbeat or progress estimate. */
    fun timing(): Pair<ReplyVoiceWords, Long>? {
        if (voice != null && voice?.status != CanonicalReplyVoiceStatus.Generating) return null
        val report = observedGeneratingAt
        val start = report ?: requestedAt ?: return null
        val words = when {
            report == null -> ReplyVoiceWords.RequestAge
            voice == null -> ReplyVoiceWords.PreviousReportAge
            else -> ReplyVoiceWords.ReportAge
        }
        return words to ((elapsed() - start).coerceAtLeast(0L) / 1_000L)
    }

    fun generate() {
        if (action != null || requestedAt != null || observedGeneratingAt != null ||
            voice?.status != CanonicalReplyVoiceStatus.Absent) return
        requestedAt = elapsed()
        voice = null
        action = Action.Generate
    }

    // A tap on the collapsed control refreshes the same reviewed admission. During a
    // bounded read it simply expands the dialog without replacing or restarting the job.
    fun reopen() {
        if (action != null || reading) return
        voice = null
        action = Action.Check
    }

    fun check() {
        if (action == null && (voice == null || voice?.status == CanonicalReplyVoiceStatus.Generating)) {
            action = Action.Check
        }
    }

    suspend fun observe(read: suspend (generate: Boolean) -> CanonicalReplyVoice?) {
        val operation = action ?: return
        if (reading) return
        reading = true
        suspend fun update(generate: Boolean) {
            currentCoroutineContext().ensureActive()
            val response = read(generate)
            currentCoroutineContext().ensureActive()
            voice = response?.takeIf {
                it.admission == admission &&
                    (it.status != CanonicalReplyVoiceStatus.Absent || requestedAt == null && !observedNote)
            }
            if (voice != null && voice?.status != CanonicalReplyVoiceStatus.Absent) observedNote = true
            if (voice?.status == CanonicalReplyVoiceStatus.Generating) observedGeneratingAt = elapsed()
        }
        try {
            update(operation == Action.Generate)
            repeat(8) {
                if (voice?.status != CanonicalReplyVoiceStatus.Generating) return
                delay(2_500)
                update(false)
            }
        } catch (error: CancellationException) {
            voice = null
            throw error
        } catch (_: Exception) {
            voice = null
        } finally {
            reading = false
            action = null
        }
    }

    override fun toString() = "ReplyVoiceSignals(redacted)"
}
