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

internal enum class CanonicalPlaybackStatus { Idle, Preparing, Playing, Completed, Failed }

/** Owns one foreground preview. All calls and player callbacks run on the main thread. */
internal class CanonicalAttachmentPlayback(
    context: Context,
    private val lifecycle: Lifecycle,
) : Closeable {
    private class Preview(val source: MediaDataSource, val player: MediaPlayer) {
        var focus: AudioFocusRequest? = null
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
        val preview = Preview(source, player)
        active = preview
        current.value = CanonicalPlaybackStatus.Preparing
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(if (video) AudioAttributes.CONTENT_TYPE_MOVIE else AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        try {
            player.setAudioAttributes(attributes)
            player.setDataSource(source)
            if (video) player.setSurface(surface)
            player.setOnPreparedListener {
                if (active === preview) startPrepared(preview, attributes, isCurrent)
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

    private fun startPrepared(preview: Preview, attributes: AudioAttributes, isCurrent: () -> Boolean) {
        if (lifecycle.currentState != Lifecycle.State.RESUMED || !isCurrent()) {
            finish(preview, CanonicalPlaybackStatus.Idle)
            return
        }
        try {
            val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attributes)
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener({ change ->
                    if (change < 0) finish(preview, CanonicalPlaybackStatus.Idle)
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
