package org.hermesmobile.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import java.io.File
import java.nio.file.Files
import org.hermesmobile.app.data.ImageCodec
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.hermesmobile.app.data.ImageContent
import org.hermesmobile.app.network.SharedChatProtocol

internal class MessengerShare(
    val text: String = "",
    val pictures: List<Uri> = emptyList(),
    val document: Uri? = null,
    val destination: OutgoingDestination? = null,
    val files: List<Uri> = pictures.ifEmpty { listOfNotNull(document) },
    val type: String = "*/*",
    val fromPicker: Boolean = false,
    val camera: CameraDraft? = null,
    val compact: Boolean = false
) {
    override fun toString() = "MessengerShare(redacted)"
}

private fun allowedSource(uri: Uri, packageName: String): Boolean {
    val provider = uri.authority?.substringAfterLast('@') ?: return false
    return uri.scheme == "content" && provider.isNotBlank() && !provider.startsWith(packageName, ignoreCase = true)
}

/** Parse the envelope only. Data is never read, forwarded or added to a draft on receipt. */
@Suppress("DEPRECATION")
internal fun messengerShare(intent: Intent, packageName: String): MessengerShare? = runCatching {
    if (intent.action !in setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE) ||
        intent.data != null || intent.selector != null) return null
    val type = intent.type ?: return null
    val multiple = intent.action == Intent.ACTION_SEND_MULTIPLE
    val limit = if (multiple) ImageContent.MAX_IMAGES else 1
    val clip = intent.clipData
    if (clip != null && (clip.itemCount > limit ||
        (0 until clip.itemCount).any { clip.getItemAt(it).intent != null })) return null
    val streams = if (multiple) {
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
    } else {
        val stream = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        stream?.let { arrayListOf(it) }
    }
    if (intent.hasExtra(Intent.EXTRA_STREAM) && streams.isNullOrEmpty()) return null
    if (streams != null && streams.size > limit) return null
    val clipUris = if (clip == null) emptyList() else (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
    if (streams != null && clipUris.isNotEmpty() && clipUris != streams) return null
    val files = (streams ?: clipUris).distinct()
    if (files.any { !allowedSource(it, packageName) }) return null
    val first = clip?.takeIf { it.itemCount == 1 }?.getItemAt(0)
    val text = (intent.getCharSequenceExtra(Intent.EXTRA_TEXT) ?: first?.text)?.toString().orEmpty()
    if (text.isNotEmpty() && !SharedChatProtocol.validPrompt(text)) return null
    if (files.isEmpty()) {
        if (multiple || text.isEmpty() || !type.startsWith("text/")) return null
        return MessengerShare(text = text, type = type)
    }
    val document = MessengerOutgoingPolicy.acceptsDocument(type)
    val image = type.startsWith("image/")
    // Android uses */* for a mixed set. Each file still needs its own verified
    // provider MIME, extension, size and content before it can join a private draft.
    if (!document && !image && !MessengerOutgoingPolicy.acceptsBinary(type) && !(multiple && type == "*/*")) return null
    MessengerShare(text, pictures = if (image) files else emptyList(),
        document = files.singleOrNull()?.takeIf { document }, files = files, type = type)
}.getOrNull()

/** Scoped access only. The provider must return locally available, openable documents. */
private class LocalFiles : ActivityResultContracts.OpenMultipleDocuments() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).addCategory(Intent.CATEGORY_OPENABLE)
            .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

internal enum class OutgoingSource { Camera, Photos, Document, Files }

internal class CameraDraft(val file: File, val uri: Uri) {
    /** This object can only originate from a locally issued capture, never an external Intent. */
    fun review(context: Context, compact: Boolean = false): MessengerReviewedFile {
        val root = File(context.cacheDir, "messenger-camera")
        require(file.parentFile == root && file.name.startsWith("capture-") && file.extension == "jpg")
        require(!Files.isSymbolicLink(root.toPath()) && !Files.isSymbolicLink(file.toPath()) &&
            file.isFile && file.length() in 1..ImageContent.MAX_SOURCE_BYTES.toLong())
        require(FileProvider.getUriForFile(context, context.packageName + ".camera", file) == uri)
        val original = file.inputStream().use(ImageCodec::readBounded)
        val normalized = try { ImageCodec.normalize(original, compact).bytes } finally { original.fill(0) }
        return try {
            MessengerFilePolicy.read("camera-photo.jpg", "image/jpeg", normalized.size.toLong(), 0) {
                normalized.inputStream()
            }
        } finally { normalized.fill(0) }
    }
    fun discard() { file.delete() }
    override fun toString() = "CameraDraft(redacted)"
}

internal class OutgoingSelection(
    val source: OutgoingSource, val location: OutgoingDestination, val camera: CameraDraft?,
    val compact: Boolean, val origin: ShareProfile?
) {
    private var withdrawn = false

    fun reconcile(scope: String, thread: String, profile: ShareProfile?): Boolean {
        if (scope != location.scope || thread != location.thread || origin != profile ||
            (origin == null && scope != "demo") || (origin != null && origin.scope != scope)) withdrawn = true
        return !withdrawn
    }
}

/** In memory across rotation. A process restart deliberately forgets all unreviewed share grants. */
internal class MessengerOutgoingInbox : ViewModel() {
    var selection by mutableStateOf<OutgoingSelection?>(null)
    private var candidate by mutableStateOf<MessengerShare?>(null)
    var pending: MessengerShare?
        get() = candidate
        set(value) {
            if (candidate?.camera !== value?.camera) candidate?.camera?.discard()
            if (value !== candidate) reviewProfile = null
            candidate = value
        }
    var prompt by mutableStateOf<LocalizedText?>(null)
    private var account: String? = null
    private var reviewProfile: ShareProfile? = null

    /** The main app already obtained a Choose chat confirmation before navigating. */
    fun offerExternal(offer: MainShareOffer, current: ShareProfile?) {
        if (selection != null || pending != null) {
            prompt = OutgoingWords.Existing
            return
        }
        if (!offer.matches(current) || offer.profile == null || offer.share == null) {
            prompt = MainShareWords.ProfileChanged
            return
        }
        pending = offer.share
        account = offer.profile.scope
        reviewProfile = offer.profile
    }

    /** A tap can race the lifecycle collection that clears the old connection. */
    fun allows(share: MessengerShare, current: ShareProfile?) =
        pending === share && (reviewProfile == null || reviewProfile == current)

    fun accept(intent: Intent, packageName: String) {
        if (intent.action !in setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE) ||
            (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        val share = messengerShare(intent, packageName)
        if (selection != null || pending != null) {
            prompt = OutgoingWords.Existing
            return
        }
        pending = share
        prompt = if (share == null) OutgoingWords.Unsupported else OutgoingWords.ChooseChat
    }

    fun bind(scope: String, thread: String, current: ShareProfile? = null) {
        // Hold the launch slot until Android returns its result. Clearing it early could
        // attach a late camera or picker response to a newer launch on the same contract.
        selection?.reconcile(scope, thread, current)
        if (reviewProfile != null && reviewProfile != current) {
            pending = null
            prompt = MainShareWords.ProfileChanged
        }
        if (scope != account && account != null) {
            pending = null
            prompt = null
        }
        if (pending?.destination?.let { it.scope != scope || it.thread != thread } == true) pending = null
        account = scope.takeUnless { it == "demo" || it == "unconfigured" || it.isBlank() }
    }

    fun receive(source: OutgoingSource, uris: List<Uri>, vm: HermesViewModel, management: ManagementViewModel) {
        val from = selection?.takeIf { it.source == source } ?: return
        selection = null
        val dest = from.location
        if (uris.isEmpty()) { from.camera?.discard(); return }
        if (!from.reconcile(vm.profileScope.value, vm.selected.value,
                management.currentShareProfile(vm.profileScope.value)) || !dest.current(vm, management)) {
            from.camera?.discard()
            prompt = Words.ImageContextChanged
            return
        }
        if (source == OutgoingSource.Camera && dest.selection != null) {
            val capture = from.camera
            if (capture == null || uris.singleOrNull() != capture.uri) {
                capture?.discard()
                prompt = Words.ImageImportFailed
                return
            }
            holdPicked(from, MessengerShare(files = listOf(capture.uri), type = "image/jpeg",
                destination = dest, camera = capture, compact = from.compact))
        } else if (source == OutgoingSource.Files) {
            holdPicked(from, MessengerShare(files = uris.distinct(), destination = dest, fromPicker = true, compact = from.compact))
        } else if (source == OutgoingSource.Document) {
            holdPicked(from, MessengerShare(document = uris.single(), destination = dest))
        } else {
            prepare(vm, management, dest, uris, from.camera, compact = from.compact, profile = from.origin)
        }
    }

    internal fun holdPicked(from: OutgoingSelection, item: MessengerShare) {
        require(item.destination == from.location && item.camera === from.camera)
        pending = item
        reviewProfile = from.origin
    }

    /** Caption is added only after a complete import into the same still-empty picture slot. */
    fun prepare(
        vm: HermesViewModel, management: ManagementViewModel, dest: OutgoingDestination, uris: List<Uri>,
        camera: CameraDraft? = null, draft: MessengerDraft? = null, caption: String = "", compact: Boolean = false,
        profile: ShareProfile? = reviewProfile
    ) {
        // Capture before the composer consumes its pending share. Normalization can
        // finish after a Webapp account change, even with the same API token.
        fun permitted() = profile == null || management.currentShareProfile(vm.profileScope.value) == profile
        viewModelScope.launch {
            try {
                vm.connecting.first { !it }
                if (!dest.current(vm, management) || dest.owner != null || vm.imageDraft.value != null ||
                    vm.busy.value || vm.controlBusy.value || !permitted() ||
                    !vm.importImages(uris, dest.scope, dest.thread, compact = compact, permit = ::permitted)) {
                    prompt = Words.ImageImportFailed
                    return@launch
                }
                vm.imageLoading.first { !it }
                if (caption.isNotEmpty() && draft != null && draft.ready && permitted() && dest.current(vm, management) &&
                    dest.accepts(vm.imageDraft.value)) {
                    MessengerOutgoingPolicy.append(draft.text, caption)?.let(draft::edit)
                        ?: run { prompt = OutgoingWords.TooLong }
                }
            } finally {
                camera?.discard()
            }
        }
    }

    override fun onCleared() {
        selection?.camera?.discard()
        pending = null
    }
}

internal fun OutgoingDestination.current(vm: HermesViewModel, management: ManagementViewModel): Boolean {
    val target = if (owner == null) null else management.reviewTarget()
    val activeHome = if (owner == null) "" else management.projectReceiptHome(management.state.value)
    if (selection != null && (management.sharedChatSelection(scope, selection.sessionId) != selection ||
        vm.selectedConversation.value?.let { it.key == thread && it.remoteId == selection.sessionId } != true)) return false
    return matches(vm.profileScope.value, vm.selected.value, target, activeHome)
}

internal class OutgoingHostState(
    val vm: HermesViewModel, val management: ManagementViewModel, val inbox: MessengerOutgoingInbox,
    val request: (OutgoingSource, OutgoingDestination, Boolean) -> Unit
) {
    fun allows(share: MessengerShare) = inbox.allows(share, management.currentShareProfile(vm.profileScope.value))
}

internal val LocalOutgoingHost = staticCompositionLocalOf<OutgoingHostState?> { null }

internal fun cameraDraft(context: Context): CameraDraft {
    val folder = File(context.cacheDir, "messenger-camera").apply { check(isDirectory || mkdir()) }
    check(!Files.isSymbolicLink(folder.toPath()))
    val file = File.createTempFile("capture-", ".jpg", folder)
    try {
        return CameraDraft(file, FileProvider.getUriForFile(context, context.packageName + ".camera", file))
    } catch (error: Exception) {
        file.delete()
        throw error
    }
}

/** Keep launcher registrations above the shared-chat connection, which can suspend while picking. */
@Composable
internal fun MessengerOutgoingHost(
    vm: HermesViewModel, management: ManagementViewModel, inbox: MessengerOutgoingInbox,
    content: @Composable () -> Unit
) {
    val scope by vm.profileScope.collectAsStateWithLifecycle()
    val thread by vm.selected.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val account by management.state.collectAsStateWithLifecycle()
    val generation by management.reviewGeneration.collectAsStateWithLifecycle()
    LaunchedEffect(scope, thread, account.apiScope, account.signedIn, account.url, account.profile,
        account.identity, generation, inbox.pending) {
        inbox.bind(scope, thread, management.currentShareProfile(scope))
    }
    LaunchedEffect(Unit) {
        val keep = inbox.selection?.camera?.file ?: inbox.pending?.camera?.file
        withContext(Dispatchers.IO) {
            val cutoff = System.currentTimeMillis() - 60 * 60 * 1000
            File(context.cacheDir, "messenger-camera").listFiles()?.forEach {
                if (it != keep && it.isFile && it.name.startsWith("capture-") && it.lastModified() < cutoff) it.delete()
            }
        }
    }
    fun receiveExternal(source: OutgoingSource, uris: List<Uri>) {
        if (uris.size > ImageContent.MAX_IMAGES || uris.any { !allowedSource(it, context.packageName) }) {
            inbox.receive(source, emptyList(), vm, management)
            inbox.prompt = OutgoingWords.Unsupported
        } else inbox.receive(source, uris, vm, management)
    }
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(ImageContent.MAX_IMAGES)
    ) { receiveExternal(OutgoingSource.Photos, it) }
    val document = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        receiveExternal(OutgoingSource.Document, listOfNotNull(it))
    }
    val files = rememberLauncherForActivityResult(LocalFiles()) {
        receiveExternal(OutgoingSource.Files, it)
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val source = inbox.selection?.camera
        if (source != null) runCatching { context.revokeUriPermission(source.uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        inbox.receive(OutgoingSource.Camera, listOfNotNull(source?.uri?.takeIf { success }), vm, management)
    }
    val host = remember(vm, management, inbox, context) {
        OutgoingHostState(vm, management, inbox) { source, dest, compact ->
            if (inbox.selection == null && inbox.pending == null && dest.current(vm, management)) {
                try {
                    val origin = management.currentShareProfile(dest.scope)
                    if (origin == null && dest.scope != "demo") {
                        inbox.prompt = MainShareWords.ProfileChanged
                        return@OutgoingHostState
                    }
                    val file = if (source == OutgoingSource.Camera) cameraDraft(context) else null
                    inbox.selection = OutgoingSelection(source, dest, file, compact, origin)
                    when (source) {
                        OutgoingSource.Camera -> camera.launch(checkNotNull(file).uri)
                        OutgoingSource.Photos -> picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        OutgoingSource.Files -> files.launch(arrayOf("*/*"))
                        OutgoingSource.Document -> document.launch(MessengerOutgoingPolicy.documentTypes.toTypedArray())
                    }
                } catch (_: Exception) {
                    inbox.selection?.camera?.discard()
                    inbox.selection = null
                    inbox.prompt = if (source == OutgoingSource.Camera) OutgoingWords.NoCamera else Words.ImagePickerUnavailable
                }
            }
        }
    }
    CompositionLocalProvider(LocalOutgoingHost provides host) { content() }
    inbox.prompt?.let { message ->
        val selecting = message == OutgoingWords.ChooseChat
        fun close() {
            inbox.prompt = null
            if (selecting) inbox.pending = null
        }
        AlertDialog(onDismissRequest = ::close, title = { Text(label(OutgoingWords.Attachment)) },
            text = { Text(label(message)) },
            confirmButton = {
                TextButton({ inbox.prompt = null }, Modifier.testTag("messenger-share-choose")) {
                    Text(label(if (selecting) OutgoingWords.Select else Words.Close))
                }
            },
            dismissButton = { if (selecting) TextButton(::close) { Text(label(Words.Cancel)) } })
    }
}
