package org.hermesmobile.app.ui

import android.media.MediaDataSource
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.hermesmobile.app.background.ApprovalNetworkChanges
import org.hermesmobile.app.data.CanonicalCompletionMedia
import org.hermesmobile.app.data.CanonicalCompletionMediaKind
import org.hermesmobile.app.data.CanonicalVerifiedCompletionMedia

private enum class CompletionPlaybackWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Audio("Play scheduled audio", "播放定时音频", "Bōfàng dìngshí yīnpín"),
    Video("Play scheduled video", "播放定时视频", "Bōfàng dìngshí shìpín"),
    Checking("Reading and verifying from Hermes…", "正在从 Hermes 读取并验证…", "Zhèngzài cóng Hermes dúqǔ bìng yànzhèng…"),
    Preparing("Preparing playback…", "正在准备播放…", "Zhèngzài zhǔnbèi bōfàng…"),
    Playing("Playing", "正在播放", "Zhèngzài bōfàng"),
    Stopped("Playback stopped", "播放已停止", "Bōfàng yǐ tíngzhǐ"),
    Completed("Playback finished", "播放完毕", "Bōfàng wánbì"),
    Failed("This attachment could not be played.", "无法播放此附件。", "Wúfǎ bōfàng cǐ fùjiàn.")
}

private fun CanonicalCompletionMedia.title(): CompletionPlaybackWords = when (kind) {
    CanonicalCompletionMediaKind.Audio -> CompletionPlaybackWords.Audio
    CanonicalCompletionMediaKind.Video -> CompletionPlaybackWords.Video
}

@Composable
internal fun CanonicalCompletionMediaPlayButton(offer: CanonicalCompletionMedia, enabled: Boolean, play: () -> Unit) {
    TextButton(play, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp).testTag("canonical-completion-play")) {
        Text(label(offer.title()))
    }
}

@Composable
internal fun CanonicalCompletionMediaDialog(
    controller: CanonicalViewerController, request: CanonicalCompletionPlaybackRequest,
    routes: ApprovalNetworkChanges, routeRevision: Long, close: () -> Unit
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val onClose by rememberUpdatedState(close)
    var player by remember(context, lifecycle, request) { mutableStateOf<CanonicalAttachmentPlayback?>(null) }
    DisposableEffect(context, lifecycle, request) {
        val active = CanonicalAttachmentPlayback(context, lifecycle)
        player = active
        onDispose { active.close() }
    }
    val active = player ?: return
    val status by active.status.collectAsStateWithLifecycle()
    val video = request.offer.kind == CanonicalCompletionMediaKind.Video
    var surface by remember(request) { mutableStateOf<Surface?>(null) }
    var fetching by remember(request) { mutableStateOf(true) }
    var failed by remember(request) { mutableStateOf(false) }
    var closing by remember(request) { mutableStateOf(false) }
    fun current(): Boolean = !closing && lifecycle.currentState == Lifecycle.State.RESUMED &&
        routes.current == routeRevision && controller.completionPlaybackCurrent(request)
    fun finish() {
        if (closing) return
        closing = true
        active.stop()
        onClose()
    }
    DisposableEffect(lifecycle, active, request) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_DESTROY) finish()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(controller, request, routes, routeRevision, active) {
        withContext(Dispatchers.Main.immediate) {
            if (!current()) {
                finish()
                return@withContext
            }
            coroutineScope {
                launch { routes.awaitChange(routeRevision); finish() }
                launch { controller.awaitCompletionPlaybackInvalidation(request); finish() }
                launch { awaitCompletionGrantExpiry(request.access.tokens.expiresAt); finish() }
                try {
                    val asset = controller.loadCompletionPlayback(request)
                    var handedOff = false
                    try {
                        val eligible = completionDecoderSupports(asset)
                        val target = if (eligible && video) withTimeoutOrNull(5_000) {
                            snapshotFlow { surface }.first { it?.isValid == true }
                        } else null
                        if (!current()) finish()
                        else if (!eligible || (video && target == null)) failed = true
                        else {
                            fetching = false
                            active.play(VerifiedCompletionSource(asset), video, target, ::current)
                            handedOff = true
                            if (!completionPreparationFinished(active.status)) {
                                active.stop()
                                if (current()) failed = true else finish()
                            }
                        }
                    } finally {
                        if (!handedOff) asset.close()
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    if (current()) failed = true else finish()
                } finally {
                    fetching = false
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = ::finish,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(label(request.offer.title())) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (video) SecureCompletionSurface(
                    created = { surface = it },
                    destroyed = {
                        val hadSurface = surface != null
                        surface = null
                        if (hadSurface) finish()
                    }
                )
                if (fetching) QuietProgress()
                Text(label(when {
                    failed || status == CanonicalPlaybackStatus.Failed -> CompletionPlaybackWords.Failed
                    fetching -> CompletionPlaybackWords.Checking
                    status == CanonicalPlaybackStatus.Playing -> CompletionPlaybackWords.Playing
                    status == CanonicalPlaybackStatus.Completed -> CompletionPlaybackWords.Completed
                    status == CanonicalPlaybackStatus.Preparing -> CompletionPlaybackWords.Preparing
                    else -> CompletionPlaybackWords.Stopped
                }))
            }
        },
        confirmButton = { TextButton(::finish, Modifier.heightIn(min = 48.dp)) { Text(label(Words.Close)) } }
    )
}

@Composable
private fun SecureCompletionSurface(created: (Surface) -> Unit, destroyed: () -> Unit) {
    val onCreated by rememberUpdatedState(created)
    val onDestroyed by rememberUpdatedState(destroyed)
    AndroidView(
        factory = { context ->
            SurfaceView(context).apply {
                setSecure(true)
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) = onCreated(holder.surface)

                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

                    override fun surfaceDestroyed(holder: SurfaceHolder) = onDestroyed()
                })
            }
        },
        modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).testTag("canonical-completion-secure-surface")
    )
}

/** An expired grant closes an otherwise idle viewer without waiting for another state emission. */
internal suspend fun awaitCompletionGrantExpiry(expiresAtSeconds: Long, now: () -> Long = System::currentTimeMillis) {
    while (true) {
        val nowMillis = now().coerceAtLeast(0L)
        val nowSeconds = nowMillis / 1000
        if (expiresAtSeconds <= nowSeconds) return
        // Recheck the wall clock so a system time correction cannot keep a stale grant indefinitely.
        delay(minOf(60L, expiresAtSeconds - nowSeconds) * 1000L - nowMillis % 1000L)
    }
}

internal suspend fun completionPreparationFinished(status: StateFlow<CanonicalPlaybackStatus>): Boolean =
    withTimeoutOrNull(10_000) { status.first { it != CanonicalPlaybackStatus.Preparing } } != null

private class VerifiedCompletionSource(private val asset: CanonicalVerifiedCompletionMedia) : MediaDataSource() {
    override fun getSize(): Long = asset.sizeBytes.toLong()
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
        asset.readAt(position, buffer, offset, size)
    override fun close() = asset.close()
}
