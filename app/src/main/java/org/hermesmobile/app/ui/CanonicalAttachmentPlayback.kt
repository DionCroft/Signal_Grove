package org.hermesmobile.app.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.io.Closeable
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class CanonicalPlaybackStatus {
    Idle, Preparing, Playing, Paused, Completed, Failed;

    val hasPreview: Boolean get() = this == Preparing || canControl
    val canControl: Boolean get() = this == Playing || this == Paused
}

internal data class CanonicalPlaybackPosition(val elapsedMs: Int, val durationMs: Int, val speed: Float) {
    fun seekTarget(fraction: Float): Long? {
        if (durationMs <= 0 || !fraction.isFinite()) return null
        return (durationMs * fraction.coerceIn(0f, 1f)).toLong().coerceIn(0L, durationMs - 1L)
    }

    fun nextSpeed(): Float = when (speed) {
        1f -> 1.25f
        1.25f -> 1.5f
        1.5f -> 2f
        2f -> 0.75f
        else -> 1f
    }
}

/** Owns one foreground preview. All calls and player callbacks run on the main thread. */
internal class CanonicalAttachmentPlayback(
    context: Context,
    private val lifecycle: Lifecycle,
) : Closeable {
    private class Preview(
        val source: MediaDataSource,
        val player: MediaPlayer,
        val attributes: AudioAttributes,
        val isCurrent: () -> Boolean
    ) {
        var focus: AudioFocusRequest? = null
        var focusRevision = 0
        var speed = 1f
    }

    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)
    private val observer = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_PAUSE) stop()
        if (event == Lifecycle.Event.ON_DESTROY) close()
    }
    private val current = MutableStateFlow(CanonicalPlaybackStatus.Idle)
    val status = current.asStateFlow()
    private var active: Preview? = null
    private var closed = false

    init {
        requireMainThread()
        lifecycle.addObserver(observer)
    }

    /**
     * Transfers ownership of already verified bytes, including on failure. The video surface
     * remains owned by its view. The caller stops the preview upon a conversation or grant change.
     */
    fun play(source: MediaDataSource, video: Boolean, surface: Surface? = null, isCurrent: () -> Boolean) {
        requireMainThread()
        stop()
        if (closed || lifecycle.currentState != Lifecycle.State.RESUMED || !isCurrent()) {
            closeSource(source)
            return
        }
        if ((video && surface?.isValid != true) || (!video && surface != null) || audio == null) {
            closeSource(source)
            current.value = CanonicalPlaybackStatus.Failed
            return
        }
        val player = try {
            MediaPlayer()
        } catch (_: RuntimeException) {
            closeSource(source)
            current.value = CanonicalPlaybackStatus.Failed
            return
        }
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(if (video) AudioAttributes.CONTENT_TYPE_MOVIE else AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val preview = Preview(source, player, attributes, isCurrent)
        active = preview
        current.value = CanonicalPlaybackStatus.Preparing
        try {
            player.setAudioAttributes(attributes)
            player.setDataSource(source)
            if (video) player.setSurface(surface)
            player.setOnPreparedListener {
                if (active === preview) startPrepared(preview)
            }
            player.setOnCompletionListener { finish(preview, CanonicalPlaybackStatus.Completed) }
            player.setOnErrorListener { _, _, _ ->
                finish(preview, CanonicalPlaybackStatus.Failed)
                true
            }
            player.prepareAsync()
        } catch (_: IOException) {
            finish(preview, CanonicalPlaybackStatus.Failed)
        } catch (_: RuntimeException) {
            finish(preview, CanonicalPlaybackStatus.Failed)
        }
    }

    private fun startPrepared(preview: Preview) {
        if (closed || lifecycle.currentState != Lifecycle.State.RESUMED || !preview.isCurrent()) {
            finish(preview, CanonicalPlaybackStatus.Idle)
            return
        }
        try {
            val revision = ++preview.focusRevision
            val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(preview.attributes)
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener({ change ->
                    if (change < 0 && preview.focusRevision == revision) finish(preview, CanonicalPlaybackStatus.Idle)
                }, main)
                .build()
            if (audio?.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                finish(preview, CanonicalPlaybackStatus.Failed)
                return
            }
            preview.focus = focus
            preview.player.start()
            current.value = CanonicalPlaybackStatus.Playing
        } catch (_: RuntimeException) {
            finish(preview, CanonicalPlaybackStatus.Failed)
        }
    }

    // Every interaction checks the same foreground, network and exact owner grant as initial playback.
    private inline fun <T> control(action: (Preview) -> T): T? {
        requireMainThread()
        val preview = active ?: return null
        if (!current.value.canControl) return null
        if (closed || lifecycle.currentState != Lifecycle.State.RESUMED || !preview.isCurrent()) {
            finish(preview, CanonicalPlaybackStatus.Idle)
            return null
        }
        return try {
            action(preview)
        } catch (_: RuntimeException) {
            finish(preview, CanonicalPlaybackStatus.Failed)
            null
        }
    }

    fun pause() {
        control<Unit> { preview ->
            if (current.value == CanonicalPlaybackStatus.Playing) {
                preview.player.pause()
                current.value = CanonicalPlaybackStatus.Paused
                preview.focusRevision++
                preview.focus?.let { audio?.abandonAudioFocusRequest(it) }
                preview.focus = null
            }
        }
    }

    fun resume() {
        control<Unit> { preview ->
            if (current.value == CanonicalPlaybackStatus.Paused) startPrepared(preview)
        }
    }

    private fun Preview.position() = CanonicalPlaybackPosition(player.currentPosition, player.duration, speed)

    fun position(): CanonicalPlaybackPosition? = control { it.position() }

    fun seek(fraction: Float) {
        control<Unit> { preview ->
            preview.position().seekTarget(fraction)?.let { target ->
                preview.player.seekTo(target, MediaPlayer.SEEK_CLOSEST)
            }
        }
    }

    fun cycleSpeed() {
        control<Unit> { preview ->
            // Android can start a paused player when playback parameters are changed.
            if (current.value == CanonicalPlaybackStatus.Playing) {
                val speed = preview.position().nextSpeed()
                preview.player.playbackParams = preview.player.playbackParams.setSpeed(speed)
                preview.speed = speed
            }
        }
    }

    fun stop() {
        requireMainThread()
        active?.let { finish(it, CanonicalPlaybackStatus.Idle) }
        current.value = CanonicalPlaybackStatus.Idle
    }

    private fun finish(preview: Preview, result: CanonicalPlaybackStatus) {
        if (active !== preview) return
        active = null
        runCatching { preview.player.release() }
        preview.focus?.let { focus -> runCatching { audio?.abandonAudioFocusRequest(focus) } }
        closeSource(preview.source)
        current.value = result
    }

    private fun closeSource(source: MediaDataSource) {
        runCatching { source.close() }
    }

    private fun requireMainThread() {
        check(Looper.myLooper() == main.looper) { "Attachment playback requires the main thread" }
    }

    override fun close() {
        requireMainThread()
        if (closed) return
        closed = true
        lifecycle.removeObserver(observer)
        stop()
    }
}
