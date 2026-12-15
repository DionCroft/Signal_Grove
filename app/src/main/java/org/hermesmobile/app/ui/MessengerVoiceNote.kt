package org.hermesmobile.app.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private enum class NoteWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Title("Record a voice note", "录制语音消息", "Lùzhì yǔyīn xiāoxī"),
    Preview("Preview my microphone recording", "试听我的麦克风录音", "Shìtīng wǒ de màikèfēng lùyīn"),
    Consent("Record up to two minutes here. Leaving the app while recording discards the take. Listen before adding it to your draft.",
        "最长录制两分钟。录制时离开应用会丢弃录音。添加到草稿前可试听。",
        "Zuìcháng lùzhì liǎng fēnzhōng. Lùzhì shí líkāi yìngyòng huì diūqì lùyīn. Tiānjiā dào cǎogǎo qián kě shìtīng."),
    Grant("Allow microphone access", "允许使用麦克风", "Yǔnxǔ shǐyòng màikèfēng"),
    Recording("Recording", "录音中", "Lùyīn zhōng"),
    Interrupted("Recording was interrupted and discarded.", "录音已中断并丢弃。", "Lùyīn yǐ zhōngduàn bìng diūqì."),
    PlaybackFailed("Could not play this voice note.", "无法播放此语音消息。", "Wúfǎ bōfàng cǐ yǔyīn xiāoxī.")
}

internal interface VoiceEncoder {
    fun start(file: File, limit: () -> Unit, error: () -> Unit)
    /** Stop and return the duration of the finalized M4A recording. */
    fun finish(file: File): Long
    fun release()
}

/** A single foreground recording. No pending result can approve a later take or another chat. */
internal class MessengerVoiceTake(
    private val destination: String,
    private val file: File,
    private val encoder: VoiceEncoder
) {
    companion object {
        const val MaxMillis = 120_000
        const val MaxBytes = 2L * 1024 * 1024
    }

    enum class Phase { Initial, Recording, Finalizing, Review, Closed }
    var phase by mutableStateOf(Phase.Initial)
        private set
    var duration by mutableLongStateOf(0L)
        private set
    var error by mutableStateOf<LocalizedText?>(null)
        private set

    fun start(permitted: Boolean, foreground: Boolean) {
        if (phase != Phase.Initial) return
        if (!foreground || !permitted || destination.isBlank()) return discard(NoteWords.Interrupted)
        phase = Phase.Recording
        try {
            encoder.start(file, ::stop) { if (phase == Phase.Recording) discard(Words.MediaMicUnavailable) }
        } catch (_: Exception) {
            discard(Words.MediaMicUnavailable)
        }
    }

    fun stop() {
        if (phase != Phase.Recording) return
        phase = Phase.Finalizing
        try {
            duration = encoder.finish(file)
            if (!valid()) discard(Words.MediaRecordingEmpty) else phase = Phase.Review
        } catch (_: Exception) {
            discard(Words.MediaRecordingEmpty)
        } finally {
            encoder.release()
        }
    }

    fun interrupt() {
        if (phase == Phase.Recording) discard(NoteWords.Interrupted)
    }

    private fun valid() = duration in 1L..MaxMillis.toLong() && file.isFile && file.length() in 1L..MaxBytes

    fun preview(): File? = file.takeIf { phase == Phase.Review && valid() }

    /** Ownership moves to the ephemeral attachment draft only on an explicit confirmation. */
    fun takeForDraft(current: String, foreground: Boolean): File? {
        if (phase != Phase.Review) return null
        if (!foreground || current != destination || !valid()) {
            discard(NoteWords.Interrupted)
            return null
        }
        phase = Phase.Closed
        return file
    }

    fun discard(message: LocalizedText? = null) {
        if (phase == Phase.Closed) return
        val recording = phase == Phase.Recording
        phase = Phase.Closed
        if (recording) encoder.release()
        file.delete()
        error = message
    }
}

private class AndroidVoiceEncoder(private val context: Context) : VoiceEncoder {
    private var recorder: MediaRecorder? = null

    @Suppress("DEPRECATION")
    override fun start(file: File, limit: () -> Unit, error: () -> Unit) {
        val capture = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
        recorder = capture
        capture.apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setAudioChannels(1)
            setAudioSamplingRate(44_100)
            setAudioEncodingBitRate(64_000)
            setMaxDuration(MessengerVoiceTake.MaxMillis)
            setMaxFileSize(MessengerVoiceTake.MaxBytes)
            setOutputFile(file.absolutePath)
            setOnInfoListener { source, what, _ ->
                if (source === recorder && (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED ||
                    what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED)) limit()
            }
            setOnErrorListener { source, _, _ -> if (source === recorder) error() }
            prepare()
            start()
        }
    }

    override fun finish(file: File): Long {
        checkNotNull(recorder).stop()
        release()
        val reader = MediaMetadataRetriever()
        return try {
            reader.setDataSource(file.absolutePath)
            check(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes")
            reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } finally {
            reader.release()
        }
    }

    override fun release() {
        val active = recorder ?: return
        recorder = null
        runCatching { active.release() }
    }
}

private class VoicePreview(file: File) : MediaDataSource() {
    private val input = RandomAccessFile(file, "r")
    override fun getSize() = input.length()
    @Synchronized override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position < 0 || position >= input.length()) return -1
        input.seek(position)
        return input.read(buffer, offset, size)
    }
    @Synchronized override fun close() = input.close()
}

private fun noteTime(millis: Long): String {
    val seconds = millis / 1000
    return (seconds / 60).toString() + ":" + (seconds % 60).toString().padStart(2, '0')
}

/** onRecorded takes ownership of one private file. The caller adds it to a draft or deletes it. */
@Composable
internal fun MessengerVoiceNote(enabled: Boolean, destination: String, onRecorded: (File) -> Unit) {
    var opened by remember(enabled, destination) { mutableStateOf(false) }
    OutlinedButton({ opened = true }, Modifier.fillMaxWidth().testTag("messenger-voice"), enabled = enabled) {
        Text(label(NoteWords.Title))
    }
    if (!opened || !enabled) return
    key(destination) {
        VoiceNoteReview(destination, dismiss = { opened = false }, onRecorded = onRecorded)
    }
}

@Composable
private fun VoiceNoteReview(destination: String, dismiss: () -> Unit, onRecorded: (File) -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val folder = remember(context) { File(context.cacheDir, "messenger-voice") }
    fun foreground() = lifecycle.currentState == Lifecycle.State.RESUMED
    fun permitted() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED
    var granted by remember { mutableStateOf(permitted()) }
    var error by remember { mutableStateOf<LocalizedText?>(null) }
    var take by remember { mutableStateOf<MessengerVoiceTake?>(null) }
    var elapsed by remember { mutableLongStateOf(0L) }
    var started by remember { mutableLongStateOf(0L) }
    val player = remember(context, lifecycle) { CanonicalAttachmentPlayback(context, lifecycle) }
    val playback by player.status.collectAsState()
    val recording = take?.phase == MessengerVoiceTake.Phase.Recording
    val ready = take?.phase == MessengerVoiceTake.Phase.Review
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
        error = if (it) null else Words.MediaMicDenied
        // A permission result never starts or resumes recording. A fresh tap is required.
    }
    DisposableEffect(lifecycle, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) take?.interrupt()
            if (event == Lifecycle.Event.ON_RESUME) granted = permitted()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            player.close()
            take?.discard()
        }
    }
    LaunchedEffect(folder) {
        withContext(Dispatchers.IO) {
            val cutoff = System.currentTimeMillis() - 86_400_000L
            folder.listFiles()?.filter { it.isFile && it.name.startsWith("voice-") &&
                it.name.endsWith(".m4a") && it.lastModified() < cutoff }?.forEach { it.delete() }
        }
    }
    LaunchedEffect(take, recording) {
        val current = take ?: return@LaunchedEffect
        while (current.phase == MessengerVoiceTake.Phase.Recording) {
            elapsed = SystemClock.elapsedRealtime() - started
            // Stop just before Android's redundant hard duration limit finalizes the file.
            if (!foreground() || !permitted()) current.interrupt()
            else if (elapsed >= MessengerVoiceTake.MaxMillis - 500) current.stop()
            else delay(200)
        }
    }
    fun discard() {
        player.stop()
        take?.discard()
        take = null
        error = null
    }
    fun startRecording() {
        if (!foreground() || ready || recording) return
        discard()
        granted = permitted()
        if (!granted) {
            try { permission.launch(Manifest.permission.RECORD_AUDIO) }
            catch (_: Exception) { error = Words.MediaMicDenied }
            return
        }
        try {
            check(folder.isDirectory || folder.mkdir())
            val file = File.createTempFile("voice-", ".m4a", folder)
            val active = MessengerVoiceTake(destination, file, AndroidVoiceEncoder(context))
            take = active
            elapsed = 0L
            started = SystemClock.elapsedRealtime()
            active.start(permitted(), foreground())
        } catch (_: Exception) {
            take?.discard()
            error = Words.MediaMicUnavailable
        }
    }
    AlertDialog(onDismissRequest = dismiss, title = { Text(label(NoteWords.Title)) }, text = {
        Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(label(NoteWords.Consent), style = MaterialTheme.typography.bodySmall)
            (error ?: take?.error)?.let { Text(label(it), color = MaterialTheme.colorScheme.error) }
            if (recording) {
                Text(label(NoteWords.Recording) + " · " + noteTime(elapsed) + " / 2:00")
                LinearProgressIndicator(progress = { (elapsed.toFloat() / MessengerVoiceTake.MaxMillis).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth())
            } else if (ready) {
                Text(label(Words.MediaRecordingReady) + " · " + noteTime(take?.duration ?: 0))
                if (playback == CanonicalPlaybackStatus.Failed)
                    Text(label(NoteWords.PlaybackFailed), color = MaterialTheme.colorScheme.error)
                OutlinedButton({
                    if (playback.hasPreview) player.stop()
                    else {
                        val active = take ?: return@OutlinedButton
                        val file = active.preview() ?: return@OutlinedButton
                        try {
                            player.play(VoicePreview(file), video = false) {
                                take === active && active.phase == MessengerVoiceTake.Phase.Review
                            }
                        } catch (_: Exception) { error = NoteWords.PlaybackFailed }
                    }
                }, Modifier.fillMaxWidth().testTag("messenger-voice-play")) {
                    Text(label(if (playback.hasPreview) Words.Stop else NoteWords.Preview))
                }
                CanonicalPlaybackControls(player, playback, "messenger-voice")
                TextButton(::discard, Modifier.testTag("messenger-voice-discard")) { Text(label(Words.MediaDiscardRecording)) }
            }
        }
    }, confirmButton = {
        when {
            ready -> Button({
                player.stop()
                val file = take?.takeForDraft(destination, foreground()) ?: return@Button
                dismiss()
                onRecorded(file)
            }, Modifier.testTag("messenger-voice-add")) { Text(label(OutgoingWords.Insert)) }
            recording -> Button({ take?.stop() }, Modifier.testTag("messenger-voice-stop")) { Text(label(Words.Stop)) }
            else -> Button(::startRecording, Modifier.testTag("messenger-voice-start")) {
                Text(label(if (granted) Words.MediaStartRecording else NoteWords.Grant))
            }
        }
    }, dismissButton = { TextButton(dismiss) { Text(label(Words.Cancel)) } })
}
