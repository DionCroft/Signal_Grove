package org.hermesmobile.app.ui

import android.graphics.Bitmap
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.hermesmobile.app.HermesApplication
import org.hermesmobile.app.background.ApprovalNetworkChanges
import org.hermesmobile.app.data.CanonicalCompletionMedia
import org.hermesmobile.app.data.CanonicalCompletionMediaKind
import org.hermesmobile.app.data.CanonicalTranscriptImage
import org.hermesmobile.app.data.CanonicalRetainedMediaGrant
import org.hermesmobile.app.data.CanonicalRetainedMediaKeep
import org.hermesmobile.app.data.CanonicalRetainedMediaPresence
import org.hermesmobile.app.data.CanonicalRetainedMediaStore
import org.hermesmobile.app.data.CanonicalRetainedMediaUnavailable
import org.hermesmobile.app.data.CanonicalVerifiedCompletionMedia

private enum class CompletionPlaybackWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    ReviewFile("Review file", "检查文件", "Jiǎnchá wénjiàn"),
    FileReady("Verified. You can keep an encrypted copy on this phone. Verification cannot guarantee file safety.",
        "已验证。可在本机保留加密副本。验证无法保证文件安全。",
        "Yǐ yànzhèng. Kě zài běnjī bǎoliú jiāmì fùběn. Yànzhèng wúfǎ bǎozhèng wénjiàn ānquán."),
    FileFailed("Could not verify this file.", "无法验证此文件。", "Wúfǎ yànzhèng cǐ wénjiàn."),
    Audio("Play scheduled audio", "播放定时音频", "Bōfàng dìngshí yīnpín"),
    Video("Play scheduled video", "播放定时视频", "Bōfàng dìngshí shìpín"),
    Picture("View scheduled picture", "查看定时图片", "Chákàn dìngshí túpiàn"),
    PictureUnavailable("This picture could not be opened.", "无法打开此图片。", "Wúfǎ dǎkāi cǐ túpiàn."),
    Checking("Reading and verifying from Hermes…", "正在从 Hermes 读取并验证…", "Zhèngzài cóng Hermes dúqǔ bìng yànzhèng…"),
    Preparing("Preparing playback…", "正在准备播放…", "Zhèngzài zhǔnbèi bōfàng…"),
    Playing("Playing", "正在播放", "Zhèngzài bōfàng"),
    Paused("Paused", "已暂停", "Yǐ zàntíng"),
    Pause("Pause", "暂停", "Zàntíng"),
    Resume("Resume", "继续播放", "Jìxù bōfàng"),
    Seek("Playback position", "播放位置", "Bōfàng wèizhì"),
    Speed("Speed", "倍速", "Bèisù"),
    ResumeForSpeed("Resume to change speed", "继续播放后可调速", "Jìxù bōfàng hòu kě tiáosù"),
    Stopped("Playback stopped", "播放已停止", "Bōfàng yǐ tíngzhǐ"),
    Completed("Playback finished", "播放完毕", "Bōfàng wánbì"),
    Failed("This attachment could not be played.", "无法播放此附件。", "Wúfǎ bōfàng cǐ fùjiàn.")
}

private fun CanonicalCompletionMedia.title(): LocalizedText = when (kind) {
    CanonicalCompletionMediaKind.Audio -> if (isReplyVoice) ReplyVoiceWords.Play else CompletionPlaybackWords.Audio
    CanonicalCompletionMediaKind.Video -> CompletionPlaybackWords.Video
    CanonicalCompletionMediaKind.Png, CanonicalCompletionMediaKind.Jpeg,
    CanonicalCompletionMediaKind.Webp -> CompletionPlaybackWords.Picture
    else -> CompletionPlaybackWords.ReviewFile
}

@Composable
internal fun CanonicalCompletionMediaButton(offer: CanonicalCompletionMedia, enabled: Boolean, open: () -> Unit) {
    TextButton(
        open, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp).testTag(
            when {
                offer.kind.isPicture -> "canonical-completion-picture-open"
                offer.kind.isDocument -> "canonical-completion-document-review"
                else -> "canonical-completion-play"
            }
        )
    ) {
        Text(label(offer.title()))
    }
}

/** Authorization for one explicit foreground preview of a verified completion offer. */
internal interface CanonicalCompletionPreview {
    val offer: CanonicalCompletionMedia
    val generation: Long
    val expiresAt: Long
    val allowRetention: Boolean
    fun current(): Boolean
    fun storageCurrent(): Boolean
    suspend fun authorizeRetention() = Unit
    suspend fun awaitInvalidation()
    suspend fun load(): CanonicalVerifiedCompletionMedia
}

@Composable
internal fun CanonicalCompletionMediaDialog(
    controller: CanonicalViewerController, request: CanonicalCompletionPlaybackRequest,
    routes: ApprovalNetworkChanges, routeRevision: Long, export: (() -> Unit)? = null, close: () -> Unit
) {
    val source = remember(controller, request) {
        object : CanonicalCompletionPreview {
            override val offer = request.offer
            override val generation = request.access.generation
            override val expiresAt = request.access.tokens.expiresAt
            override val allowRetention = true
            override fun current() = controller.completionPlaybackCurrent(request)
            override fun storageCurrent() = controller.completionStorageCurrent(request)
            override suspend fun authorizeRetention() = controller.verifyRetainedCompletion(request)
            override suspend fun awaitInvalidation() = controller.awaitCompletionPlaybackInvalidation(request)
            override suspend fun load() = controller.loadCompletionPlayback(request)
        }
    }
    CanonicalCompletionMediaDialog(source, routes, routeRevision, export, close)
}

@Composable
internal fun CanonicalCompletionMediaDialog(
    source: CanonicalCompletionPreview, routes: ApprovalNetworkChanges, routeRevision: Long,
    export: (() -> Unit)? = null, close: () -> Unit
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val onClose by rememberUpdatedState(close)
    val scope = rememberCoroutineScope()
    val store = (context.applicationContext as HermesApplication).retainedCompletionMedia
    val grant = remember(source) {
        CanonicalRetainedMediaGrant(
            source.offer.owner, source.generation, source.expiresAt, source.offer.replyVoiceAdmissionId
        )
    }
    val allowStorage = remember(source) { AtomicBoolean(true) }
    val activeRequest = remember(source) { AtomicReference<Job?>() }
    var heldAsset by remember(source) { mutableStateOf<CanonicalVerifiedCompletionMedia?>(null) }
    var picture by remember(source) { mutableStateOf<Bitmap?>(null) }
    var savedCopy by remember(source) { mutableStateOf<SavedCopy?>(null) }
    var storing by remember(source) { mutableStateOf(false) }
    var storageMessage by remember(source) { mutableStateOf<RetainedMediaWords?>(null) }
    var player by remember(context, lifecycle, source) { mutableStateOf<CanonicalAttachmentPlayback?>(null) }
    DisposableEffect(context, lifecycle, source) {
        val active = CanonicalAttachmentPlayback(context, lifecycle)
        player = active
        onDispose {
            allowStorage.set(false)
            activeRequest.getAndSet(null)?.cancel()
            active.close()
            heldAsset?.close()
        }
    }
    val active = player ?: return
    val status by active.status.collectAsStateWithLifecycle()
    val video = source.offer.kind == CanonicalCompletionMediaKind.Video
    val isPicture = source.offer.kind.isPicture
    var surface by remember(source) { mutableStateOf<Surface?>(null) }
    var fetching by remember(source) { mutableStateOf(true) }
    var failed by remember(source) { mutableStateOf(false) }
    var closing by remember(source) { mutableStateOf(false) }
    fun current(): Boolean = !closing && allowStorage.get() && lifecycle.currentState == Lifecycle.State.RESUMED &&
        routes.current == routeRevision && source.current()
    fun finish() {
        if (closing) return
        closing = true
        allowStorage.set(false)
        activeRequest.getAndSet(null)?.cancel()
        active.stop()
        heldAsset?.close()
        heldAsset = null
        picture = null
        onClose()
    }
    fun storageGuard(operation: CoroutineContext): (CanonicalRetainedMediaGrant) -> Boolean = {
        it === grant && operation.isActive && allowStorage.get() && routes.current == routeRevision &&
            source.storageCurrent()
    }
    fun changeStorage(keep: Boolean) {
        if (!current() || fetching || storing) return
        val asset = heldAsset
        if (keep && asset == null) return
        storing = true
        storageMessage = null
        scope.launch(Dispatchers.Main.immediate) {
            val guard = storageGuard(currentCoroutineContext())
            try {
                if (keep) {
                    source.authorizeRetention()
                    if (!current()) return@launch
                    val result = withContext(Dispatchers.IO) { store.retain(checkNotNull(asset), grant, guard) }
                    if (!current()) return@launch
                    if (result == CanonicalRetainedMediaKeep.Full) storageMessage = RetainedMediaWords.Full
                    else savedCopy = SavedCopy.Kept
                } else {
                    MessengerMediaShareProvider.revoke(context)
                    withContext(Dispatchers.IO) { store.remove(source.offer, grant, guard) }
                    if (current()) savedCopy = SavedCopy.Missing
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (current()) storageMessage = RetainedMediaWords.ChangeFailed
            } finally {
                storing = false
            }
        }
    }
    DisposableEffect(lifecycle, active, source) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_DESTROY) finish()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(source, routes, routeRevision, active) {
        withContext(Dispatchers.Main.immediate) {
            val transferJob = currentCoroutineContext().job
            activeRequest.set(transferJob)
            try {
                if (!current()) {
                    finish()
                    return@withContext
                }
                coroutineScope {
                    launch { routes.awaitChange(routeRevision); finish() }
                    launch { source.awaitInvalidation(); finish() }
                    launch { awaitCompletionGrantExpiry(source.expiresAt); finish() }
                    try {
                        val guard = storageGuard(currentCoroutineContext())
                        val retained = if (!source.allowRetention) null else try {
                            if (source.offer.isReplyVoice) {
                                source.authorizeRetention()
                                if (!current()) {
                                    finish()
                                    return@coroutineScope
                                }
                            }
                            val presence = withContext(Dispatchers.IO) { store.status(source.offer, grant, guard) }
                            if (presence == CanonicalRetainedMediaPresence.Kept) {
                                if (!source.offer.isReplyVoice) source.authorizeRetention()
                                if (!current()) {
                                    finish()
                                    return@coroutineScope
                                }
                                savedCopy = SavedCopy.Kept
                                openRetained(store, source.offer, grant, guard)
                            } else {
                                savedCopy = SavedCopy.Missing
                                null
                            }
                        } catch (_: CanonicalRetainedMediaUnavailable) {
                            savedCopy = SavedCopy.Unavailable
                            null
                        }
                        if (retained == null && savedCopy == SavedCopy.Kept) savedCopy = SavedCopy.Missing
                        if (retained == null && !current()) {
                            finish()
                            return@coroutineScope
                        }
                        val asset = retained ?: source.load()
                        try {
                            if (!current()) {
                                finish()
                                return@coroutineScope
                            }
                            if (source.offer.kind.isDocument) {
                                heldAsset = asset
                                return@coroutineScope
                            }
                            if (isPicture) {
                                var decoded: Bitmap? = null
                                try {
                                    withContext(Dispatchers.Default) { decoded = decodeCompletionPicture(asset) }
                                    val preview = decoded
                                    if (!current()) finish()
                                    else if (preview == null) failed = true
                                    else {
                                        picture = preview
                                        heldAsset = asset
                                        decoded = null
                                    }
                                } finally {
                                    // A bitmap that never reached Compose can be released immediately.
                                    decoded?.recycle()
                                }
                                return@coroutineScope
                            }
                            val eligible = completionDecoderSupports(asset)
                            val target = if (eligible && video) withTimeoutOrNull(5_000) {
                                snapshotFlow { surface }.first { it?.isValid == true }
                            } else null
                            if (!current()) finish()
                            else if (!eligible || (video && target == null)) failed = true
                            else {
                                fetching = false
                                heldAsset = asset
                                active.play(BorrowedCompletionSource(asset, allowStorage::get), video, target, ::current)
                                if (!completionPreparationFinished(active.status)) {
                                    active.stop()
                                    if (current()) failed = true else finish()
                                }
                            }
                        } finally {
                            if (heldAsset !== asset) asset.close()
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        if (current()) failed = true else finish()
                    } finally {
                        fetching = false
                    }
                }
            } finally {
                activeRequest.compareAndSet(transferJob, null)
            }
        }
    }

    AlertDialog(
        onDismissRequest = ::finish,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(label(source.offer.title())) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (video) SecureCompletionSurface(
                    created = { surface = it },
                    destroyed = {
                        val hadSurface = surface != null
                        surface = null
                        if (hadSurface) finish()
                    }
                )
                if (fetching) QuietProgress()
                if (source.offer.kind.isDocument) {
                    Text(source.offer.mimeType + " · " + android.text.format.Formatter.formatFileSize(
                        context, source.offer.sizeBytes.toLong()))
                    Text(label(when {
                        failed -> CompletionPlaybackWords.FileFailed
                        fetching || heldAsset == null -> CompletionPlaybackWords.Checking
                        else -> CompletionPlaybackWords.FileReady
                    }))
                    if (heldAsset != null) Text("SHA-256 · " + source.offer.sha256)
                } else if (isPicture) {
                    when {
                        failed -> Text(label(CompletionPlaybackWords.PictureUnavailable))
                        fetching -> Text(label(CompletionPlaybackWords.Checking))
                        else -> picture?.let { preview ->
                            MessengerPicture(preview, label(Words.ImagePreview),
                                Modifier.fillMaxWidth().heightIn(max = 320.dp)
                                    .testTag("canonical-completion-picture"), ::current)
                        }
                    }
                } else {
                    Text(label(when {
                        failed || status == CanonicalPlaybackStatus.Failed -> CompletionPlaybackWords.Failed
                        fetching -> CompletionPlaybackWords.Checking
                        status == CanonicalPlaybackStatus.Playing -> CompletionPlaybackWords.Playing
                        status == CanonicalPlaybackStatus.Paused -> CompletionPlaybackWords.Paused
                        status == CanonicalPlaybackStatus.Completed -> CompletionPlaybackWords.Completed
                        status == CanonicalPlaybackStatus.Preparing -> CompletionPlaybackWords.Preparing
                        else -> CompletionPlaybackWords.Stopped
                    }))
                    if (!fetching && !failed) CanonicalPlaybackControls(active, status, "canonical-completion")
                }
                if (savedCopy == SavedCopy.Kept) Text(label(RetainedMediaWords.Kept))
                if (savedCopy == SavedCopy.Unavailable) Text(label(RetainedMediaWords.Unavailable))
                storageMessage?.let { Text(label(it)) }
                if (storing) QuietProgress()
                if (savedCopy != null) {
                    val keep = savedCopy == SavedCopy.Missing
                    TextButton(
                        { changeStorage(keep) }, enabled = !fetching && !storing && (!keep || heldAsset != null),
                        modifier = Modifier.heightIn(min = 48.dp).testTag(
                            if (keep) "canonical-completion-keep" else "canonical-completion-remove"
                        )
                    ) { Text(label(if (keep) RetainedMediaWords.Keep else RetainedMediaWords.Remove)) }
                }
                if (export != null && source.offer.kind.isDocument && source.allowRetention &&
                    !fetching && !failed && !storing && heldAsset?.offer === source.offer) {
                    TextButton({
                        if (current() && heldAsset?.offer === source.offer && !storing) export()
                    }, Modifier.heightIn(min = 48.dp).testTag("messenger-document-review-export")) {
                        Text(label(DocumentExportWords.Review))
                    }
                }
                if (LocalOutgoingHost.current != null && source.allowRetention &&
                    !source.offer.kind.isDocument && !failed && !fetching &&
                    !storing && status != CanonicalPlaybackStatus.Failed
                ) heldAsset?.let { asset ->
                    MessengerShareMedia(asset, source.expiresAt) { current() && heldAsset === asset }
                }
            }
        },
        confirmButton = {
            TextButton(::finish, Modifier.heightIn(min = 48.dp).testTag("canonical-completion-close")) {
                Text(label(Words.Close))
            }
        }
    )
}

/** Foreground controls for the current player only. A paused preview keeps its original source. */
@Composable
internal fun CanonicalPlaybackControls(
    active: CanonicalAttachmentPlayback, status: CanonicalPlaybackStatus, tagPrefix: String
) {
    if (!status.canControl) return
    var position by remember(active) { mutableStateOf<CanonicalPlaybackPosition?>(null) }
    var scrub by remember(active, status) { mutableStateOf<Float?>(null) }
    LaunchedEffect(active, status) {
        // MediaPlayer uses elapsed time. Keep polling on its main looper and independent of frame time.
        withContext(Dispatchers.Main.immediate) {
            while (isActive) {
                position = active.position() ?: break
                delay(300)
            }
        }
    }
    val current = position ?: return
    if (current.durationMs > 0) {
        val elapsed = scrub?.let { (it * current.durationMs).toInt() } ?: current.elapsedMs
        val description = label(CompletionPlaybackWords.Seek)
        Text(playbackClock(elapsed) + " / " + playbackClock(current.durationMs))
        Slider(
            value = scrub ?: (current.elapsedMs.toFloat() / current.durationMs).coerceIn(0f, 1f),
            onValueChange = { scrub = it },
            onValueChangeFinished = {
                scrub?.let { active.seek(it) }
                scrub = null
            },
            modifier = Modifier.fillMaxWidth().testTag("$tagPrefix-seek")
                .semantics { contentDescription = description }
        )
    }
    val playing = status == CanonicalPlaybackStatus.Playing
    Row(Modifier.fillMaxWidth()) {
        TextButton(
            { if (playing) active.pause() else active.resume() },
            Modifier.weight(1f).heightIn(min = 48.dp).testTag("$tagPrefix-pause-resume")
        ) {
            Text(label(if (playing) CompletionPlaybackWords.Pause else CompletionPlaybackWords.Resume))
        }
        TextButton(
            { active.cycleSpeed() },
            Modifier.weight(1f).heightIn(min = 48.dp).testTag("$tagPrefix-speed"),
            enabled = playing
        ) {
            val speedLabel = if (playing) CompletionPlaybackWords.Speed else CompletionPlaybackWords.ResumeForSpeed
            Text(label(speedLabel) + " · " + current.speed + "×")
        }
    }
}

private fun playbackClock(milliseconds: Int): String {
    val seconds = milliseconds.coerceAtLeast(0) / 1000
    return (seconds / 60).toString() + ":" + (seconds % 60).toString().padStart(2, '0')
}

private fun decodeCompletionPicture(asset: CanonicalVerifiedCompletionMedia): Bitmap? {
    if (!asset.offer.kind.isPicture || asset.sizeBytes !in 1..CanonicalTranscriptImage.MaxImageBytes) return null
    val snapshot = ByteArray(asset.sizeBytes)
    return try {
        if (asset.readAt(0, snapshot, 0, snapshot.size) != snapshot.size) null
        else decodeCanonicalRaster(snapshot, asset.offer.mimeType)
    } finally {
        snapshot.fill(0)
    }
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

private enum class SavedCopy { Missing, Kept, Unavailable }

/** Close bytes on the I/O-to-main cancellation boundary before the preview owns them. */
private suspend fun openRetained(
    store: CanonicalRetainedMediaStore, offer: CanonicalCompletionMedia, grant: CanonicalRetainedMediaGrant,
    guard: (CanonicalRetainedMediaGrant) -> Boolean
): CanonicalVerifiedCompletionMedia? {
    var owned: CanonicalVerifiedCompletionMedia? = null
    try {
        val result = withContext(Dispatchers.IO) { store.open(offer, grant, guard).also { owned = it } }
        owned = null
        return result
    } finally {
        owned?.close()
    }
}
