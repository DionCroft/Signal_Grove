package org.hermesmobile.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*

internal enum class OutgoingFileWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Pick("Choose files", "选择文件", "Xuǎnzé wénjiàn"),
    Description("Choose up to three local images, documents, audio or video files. Review them before adding to your draft. Leaving this chat clears unsent files.",
        "最多选择三个本机图片、文档、音频或视频文件。添加到草稿前请核对。离开对话将清除未发送的文件。",
        "Zuìduō xuǎnzé sān gè běnjī túpiàn, wéndàng, yīnpín huò shìpín wénjiàn. Tiānjiā dào cǎogǎo qián qǐng héduì. Líkāi duìhuà jiāng qīngchú wèi fāsòng de wénjiàn."),
    PrivateOnly("This attachment needs a live Hermes conversation with private file support.",
        "该附件需要支持私密文件的 Hermes 实时对话。",
        "Gāi fùjiàn xūyào zhīchí sīmì wénjiàn de Hermes shíshí duìhuà."),
    Remove("Remove attachment", "移除附件", "Yíchú fùjiàn"),
    VoiceError("This voice note could not be attached. Please record it again.",
        "无法添加此语音消息，请重新录制。", "Wúfǎ tiānjiā cǐ yǔyīn xiāoxī, qǐng chóngxīn lùzhì.")
}

/** Ephemeral by design. A changed account, generation, chat or capability disposes the draft. */
internal class MessengerPrivateFiles {
    var files by mutableStateOf<List<MessengerReviewedFile>>(emptyList(), referentialEqualityPolicy())
        private set
    private var disposed = false

    fun attach(batch: List<MessengerReviewedFile>, compact: Boolean = false): Boolean {
        if (disposed || files.isNotEmpty() || !MessengerAttachmentBudget.accepts(batch, compact)) {
            batch.forEach { it.close() }
            return false
        }
        files = batch.toList()
        return true
    }

    fun remove(file: MessengerReviewedFile) {
        if (files.none { it === file }) return
        files = files.filterNot { it === file }
        file.close()
    }

    fun handOff(visible: List<MessengerReviewedFile>): List<MessengerReviewedFile>? {
        if (disposed || visible !== files || visible.any { it.closed }) return null
        files = emptyList()
        return visible
    }

    fun dispose() {
        disposed = true
        files.forEach { it.close() }
        files = emptyList()
    }
}

@Composable
internal fun MessengerPrivateComposer(
    owner: CanonicalViewerSelection, chatKey: String, draft: MessengerDraft, editable: Boolean,
    canSend: Boolean, supportsFiles: Boolean, batch: MessengerPrivateFiles, send: (String, List<MessengerReviewedFile>) -> Unit
) {
    val host = LocalOutgoingHost.current
    if (!supportsFiles || host == null) {
        MessengerOutgoingComposer(null, owner.target.apiScope, chatKey, draft, editable, canSend) {
            send(it, emptyList())
        }
        return
    }
    key(owner, chatKey) {
        val destination = OutgoingDestination(owner.target.apiScope, chatKey, owner.target, owner.home, owner)
        val files = batch.files
        val inbox = host.inbox
        val incoming = inbox.pending
        val share = incoming?.takeIf { host.allows(it) && (it.destination == null || it.destination == destination) }
        val tasks = rememberCoroutineScope()
        var converting by remember { mutableStateOf(false) }
        var menu by remember { mutableStateOf(false) }
        var review by remember(share) { mutableStateOf(share?.fromPicker == true || share?.camera != null) }
        fun current() = destination.current(host.vm, host.management)
        val idle = editable && draft.ready && !converting && current() && inbox.selection == null

        LaunchedEffect(incoming, destination) {
            if (incoming != null && inbox.pending === incoming && share == null) {
                inbox.pending = null
                inbox.prompt = Words.ImageContextChanged
            }
        }
        if (converting) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (files.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().heightIn(max = 126.dp).verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp).testTag("messenger-file-draft")) {
                files.forEach { file ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(file.name + " · " + file.size + " B", Modifier.weight(1f), maxLines = 2,
                            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                        IconButton({ batch.remove(file) }, enabled = editable) {
                            Icon(Icons.Outlined.Close, label(OutgoingFileWords.Remove) + " " + file.name)
                        }
                    }
                }
            }
        }
        if (share != null && inbox.prompt == null) {
            val binary = share.files.isNotEmpty()
            val captionFits = share.text.isEmpty() || MessengerOutgoingPolicy.append(draft.text, share.text) != null
            val available = idle && (!binary || (files.isEmpty() && captionFits))
            if (binary && !captionFits) ThreadNotice(label(OutgoingWords.TooLong))
            if (binary && files.isNotEmpty()) ThreadNotice(label(OutgoingWords.Existing))
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton({ review = true }, Modifier.weight(1f).testTag("messenger-share-review"), enabled = available) {
                    Text(label(OutgoingWords.Review))
                }
                TextButton({ inbox.pending = null }, Modifier.testTag("messenger-share-discard")) {
                    Text(label(Words.Cancel))
                }
            }
            if (review && binary && available) {
                MessengerFileReview(owner, available, share, consumeShare = {
                    if (inbox.pending === share) inbox.pending = null
                    review = false
                }) { reviewed, compact ->
                    val caption = if (share.text.isEmpty()) draft.text else MessengerOutgoingPolicy.append(draft.text, share.text)
                    if (!host.allows(share) || !current() || caption == null || !draft.ready) {
                        reviewed.forEach { it.close() }
                        inbox.prompt = Words.ImageContextChanged
                    } else if (batch.attach(reviewed, compact) && caption != draft.text) {
                        draft.edit(caption)
                    }
                }
            } else if (review && !binary) {
                OutgoingShareReview(host, destination, share, draft, false, idle) { review = false }
            }
        }
        fun acceptVoice(file: File, caption: String) {
            val original = draft.text
            menu = false
            converting = true
            tasks.launch(start = CoroutineStart.UNDISPATCHED) {
                var item: MessengerReviewedFile? = null
                try {
                    withContext(Dispatchers.IO) { item = MessengerFilePolicy.reviewVoice(file) }
                    if (current() && inbox.pending == null && draft.ready && draft.text == original &&
                        inbox.selection == null && batch.attach(listOf(checkNotNull(item)))) {
                        item = null
                        if (caption != original) draft.edit(caption)
                    } else inbox.prompt = OutgoingFileWords.VoiceError
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    inbox.prompt = OutgoingFileWords.VoiceError
                } finally {
                    file.delete()
                    item?.close()
                    converting = false
                }
            }
        }
        if (menu && incoming == null) {
            var compact by remember(destination) { mutableStateOf(false) }
            val voiceDestination = remember(destination) { UUID.randomUUID().toString() }
            AlertDialog(onDismissRequest = { menu = false }, title = { Text(label(OutgoingWords.Attachment)) },
                text = {
                    Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(label(OutgoingFileWords.Description))
                        MessengerAttachmentOptions(true, compact) { compact = it }
                        Button({
                            menu = false
                            host.request(OutgoingSource.Files, destination, compact)
                        }, Modifier.fillMaxWidth().testTag("messenger-files"), enabled = idle) {
                            Text(label(OutgoingFileWords.Pick))
                        }
                        OutlinedButton({
                            menu = false
                            host.request(OutgoingSource.Camera, destination, compact)
                        }, Modifier.fillMaxWidth().testTag("messenger-camera"), enabled = idle) {
                            Text(label(OutgoingWords.Capture))
                        }
                        MessengerVoiceNote(idle, voiceDestination, draft.text, ::acceptVoice) { caption ->
                            menu = false
                            if (current() && draft.ready && inbox.pending == null && inbox.selection == null)
                                draft.edit(caption)
                            else inbox.prompt = Words.ImageContextChanged
                        }
                    }
                }, confirmButton = { TextButton({ menu = false }) { Text(label(Words.Close)) } })
        }
        MessageComposer(draft, editable, canSend && idle && incoming == null,
            hasPictures = files.isNotEmpty(), attach = {
                IconButton({ menu = true }, Modifier.testTag("messenger-attach"),
                    enabled = idle && incoming == null && files.isEmpty()) {
                    Icon(Icons.Outlined.AttachFile, label(OutgoingWords.Attachment))
                }
            }) { text ->
            if (current() && canSend && inbox.pending == null && !converting && inbox.selection == null) {
                batch.handOff(files)?.let { send(text, it) }
            }
        }
    }
}
