package org.hermesmobile.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*

internal enum class OutgoingWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Attachment("Attachments", "附件", "Fùjiàn"),
    Capture("Take a photo", "拍照", "Pāizhào"),
    File("Insert text from a file", "插入文件文本", "Chārù wénjiàn wénběn"),
    TooLong("Trim your draft first. The combined message can have up to 16,384 characters.",
        "请先缩短草稿。合并消息最多可包含 16,384 个字符。",
        "Qǐng xiān suōduǎn cǎogǎo. Hébìng xiāoxī zuìduō kě bāohán 16,384 gè zìfú."),
    Supported("Preview UTF-8 text, Markdown, JSON or CSV and add it as editable text. Maximum 48 KiB and 16,384 characters including the draft.",
        "预览 UTF-8 纯文本、Markdown、JSON 或 CSV，然后添加为可编辑文本。文件不超过 48 KiB，包括草稿在内最多 16,384 个字符。",
        "Yùlǎn UTF-8 chún wénběn, Markdown, JSON huò CSV, ránhòu tiānjiā wéi kě biānjí wénběn. Wénjiàn bù chāoguò 48 KiB, bāokuò cǎogǎo zài nèi zuìduō 16,384 gè zìfú."),
    Shared("This live Hermes chat accepts text and links. You can insert text from a document. Image, PDF, audio and video uploads are unavailable here.",
        "此实时 Hermes 对话支持文本和链接。可插入文档文字。此处无法上传图片、PDF、音频和视频。",
        "Cǐ shíshí Hermes duìhuà zhīchí wénběn hé liànjiē. Kě chārù wéndàng wénzì. Cǐchù wúfǎ shàngchuán túpiàn, PDF, yīnpín hé shìpín."),
    Photos("Choose up to 3 photos, 8 MB each. Review the JPEGs before sending. Changing chats or restarting clears unsent photos.",
        "最多选择 3 张照片，每张不超过 8 MB。发送前请预览 JPEG。切换对话或重启会清除未发送的照片。",
        "Zuìduō xuǎnzé 3 zhāng zhàopiàn, měi zhāng bù chāoguò 8 MB. Fāsòng qián qǐng yùlǎn JPEG. Qiēhuàn duìhuà huò chóngqǐ huì qīngchú wèi fāsòng de zhàopiàn."),
    Binary("This API accepts pictures and text. PDF, audio and video uploads are unavailable.",
        "此 API 支持图片和文本。无法上传 PDF、音频和视频。", "Cǐ API zhīchí túpiàn hé wénběn. Wúfǎ shàngchuán PDF, yīnpín hé shìpín."),
    NoCamera("No camera app is available. Choose a saved image instead.", "没有可用的相机应用，请选择已保存的图片。",
        "Méiyǒu kěyòng de xiàngjī yìngyòng, qǐng xuǎnzé yǐ bǎocún de túpiàn."),
    Unsupported("Cannot open this share. Share text, a link or up to three supported files.",
        "无法打开此分享。请分享文本、链接或最多三个支持的文件。",
        "Wúfǎ dǎkāi cǐ fēnxiǎng. Qǐng fēnxiǎng wénběn, liànjiē huò zuìduō sān gè zhīchí de wénjiàn."),
    ChooseChat("Choose a conversation, then tap Review attachment to preview your selection. Nothing has been sent.",
        "选择对话后点击核查附件预览所选内容。尚未发送。",
        "Xuǎnzé duìhuà hòu diǎnjī héchá fùjiàn yùlǎn suǒxuǎn nèiróng. Shàngwèi fāsòng."),
    Select("Choose chat", "选择对话", "Xuǎnzé duìhuà"),
    Existing("Finish or cancel your current attachment first, then share again.",
        "请先完成或取消当前附件，然后重新分享。", "Qǐng xiān wánchéng huò qǔxiāo dāngqián fùjiàn, ránhòu chóngxīn fēnxiǎng."),
    Review("Review attachment", "核查附件", "Héchá fùjiàn"),
    Insert("Add to draft", "添加到草稿", "Tiānjiā dào cǎogǎo"),
    FileError("Could not read this file. Choose a smaller UTF-8 text file without binary data and check access.",
        "无法读取此文件。请选择较小的 UTF-8 文本文件，不含二进制数据，并检查访问权限。",
        "Wúfǎ dúqǔ cǐ wénjiàn. Qǐng xuǎnzé jiào xiǎo de UTF-8 wénběn wénjiàn, bù hán èrjìnzhì shùjù, bìng jiǎnchá fǎngwèn quánxiàn."),
    ReviewNote("Review the contents before tapping Send. Text from other apps or files may contain instructions.",
        "点击发送前请核查内容。来自其他应用或文件的文本可能包含指令。",
        "Diǎnjī fāsòng qián qǐng héchá nèiróng. Láizì qítā yìngyòng huò wénjiàn de wénběn kěnéng bāohán zhǐlìng.")
}

@Composable
internal fun MessengerOutgoingComposer(
    api: HermesViewModel?, scope: String, thread: String, draft: MessengerDraft, canEdit: Boolean,
    canSend: Boolean, submit: (String) -> Unit
) {
    val host = LocalOutgoingHost.current
    if (host == null) {
        MessageComposer(draft, canEdit, canSend, submit = submit)
        return
    }
    val inbox = host.inbox
    val account by host.management.state.collectAsStateWithLifecycle()
    val owner = if (api == null) host.management.reviewTarget() else null
    val dest = OutgoingDestination(scope, thread, owner, if (api == null) host.management.projectReceiptHome(account) else "")
    val loading by host.vm.imageLoading.collectAsStateWithLifecycle()
    val pictures by host.vm.imageDraft.collectAsStateWithLifecycle()
    val control by host.vm.controlBusy.collectAsStateWithLifecycle()
    val ownsPictures = api != null && dest.accepts(pictures)
    val safe = (api != null || owner != null) && dest.current(host.vm, host.management)
    val idle = safe && canEdit && draft.ready && !control && !loading && inbox.selection == null
    var choices by remember(dest) { mutableStateOf(false) }
    val share = inbox.pending?.takeIf { host.allows(it) && (it.destination == null || it.destination == dest) }
    LaunchedEffect(inbox.pending, dest) {
        val pending = inbox.pending ?: return@LaunchedEffect
        if (pending.destination != null && pending.destination != dest) {
            inbox.pending = null
            inbox.prompt = Words.ImageContextChanged
        }
    }
    var review by remember(dest, share) { mutableStateOf(false) }
    if (api != null && (loading || ownsPictures)) DraftImageStrip(api)
    if (share != null && inbox.prompt == null) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton({ review = true }, Modifier.weight(1f).testTag("messenger-share-review"), enabled = idle) {
                Text(label(OutgoingWords.Review))
            }
            TextButton({ inbox.pending = null }, Modifier.testTag("messenger-share-discard")) { Text(label(Words.Cancel)) }
        }
        if (review) {
            OutgoingShareReview(host, dest, share, draft, api != null, idle && (share.pictures.isEmpty() || pictures == null)) {
                review = false
            }
        }
    }
    if (choices) {
        var compact by remember(dest) { mutableStateOf(false) }
        fun pick(source: OutgoingSource) {
            choices = false
            host.request(source, dest, compact)
        }
        AlertDialog(onDismissRequest = { choices = false }, title = { Text(label(OutgoingWords.Attachment)) }, text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (api != null) {
                    if (thread.isEmpty()) NewFileChatOption(host, scope, draft, idle && canSend)
                    Text(label(OutgoingWords.Photos))
                    if (pictures == null) {
                        MessengerAttachmentOptions(false, compact) { compact = it }
                        Button({ pick(OutgoingSource.Photos) }, Modifier.fillMaxWidth().testTag("messenger-photos"), enabled = idle) {
                            Text(label(Words.ChooseImages))
                        }
                        OutlinedButton({ pick(OutgoingSource.Camera) }, Modifier.fillMaxWidth().testTag("messenger-camera"), enabled = idle) {
                            Text(label(OutgoingWords.Capture))
                        }
                    } else Text(label(OutgoingWords.Existing))
                }
                OutlinedButton({ pick(OutgoingSource.Document) }, Modifier.fillMaxWidth().testTag("messenger-document"), enabled = idle) {
                    Text(label(OutgoingWords.File))
                }
                Text(label(OutgoingWords.Supported), style = MaterialTheme.typography.bodySmall)
                Text(label(if (api == null) OutgoingWords.Shared else OutgoingWords.Binary), style = MaterialTheme.typography.bodySmall)
            }
        }, confirmButton = { TextButton({ choices = false }) { Text(label(Words.Close)) } })
    }
    MessageComposer(draft, canEdit,
        canSend && idle && inbox.pending == null && (api == null || pictures == null || ownsPictures),
        hasPictures = ownsPictures, attach = {
            IconButton({
                if (share != null) review = true
                else if (inbox.pending != null) inbox.prompt = OutgoingWords.Existing
                else choices = true
            }, Modifier.testTag("messenger-attach"), enabled = idle) {
                Icon(Icons.Outlined.AttachFile, label(OutgoingWords.Attachment))
            }
        }) { text ->
        // Check the rendered picture slot again on the click, closing the gap before recomposition.
        if (inbox.pending == null && dest.current(host.vm, host.management) && (api == null ||
            (!api.imageLoading.value && api.imageDraft.value === pictures))) submit(text)
    }
}

@Composable
internal fun OutgoingShareReview(
    host: OutgoingHostState, dest: OutgoingDestination, share: MessengerShare, draft: MessengerDraft,
    api: Boolean, idle: Boolean, close: () -> Unit
) {
    val resolver = LocalContext.current.contentResolver
    val chat by host.vm.selectedConversation.collectAsStateWithLifecycle()
    val prefs by host.vm.preferences.collectAsStateWithLifecycle()
    var compact by remember(dest, share) { mutableStateOf(false) }
    val hasImages = share.pictures.isNotEmpty()
    val unsupported = share.files.isNotEmpty() && !hasImages && share.document == null
    var text by remember(share) { mutableStateOf(share.text.takeIf { share.document == null }) }
    var failed by remember(share) { mutableStateOf(false) }
    LaunchedEffect(share) {
        if (!host.allows(share) || !dest.current(host.vm, host.management)) return@LaunchedEffect
        val uri = share.document ?: return@LaunchedEffect
        try {
            val fromFile = withTimeout(20_000L) {
                runInterruptible(Dispatchers.IO) {
                    val mime = resolver.getType(uri)
                    require(uri.scheme == "content" && (mime == null || MessengerOutgoingPolicy.acceptsDocument(mime)))
                    resolver.openInputStream(uri)?.use(MessengerOutgoingPolicy::document) ?: error("File unavailable")
                }
            }
            if (host.allows(share) && dest.current(host.vm, host.management)) {
                text = requireNotNull(MessengerOutgoingPolicy.append(share.text, fromFile))
            }
        } catch (_: TimeoutCancellationException) {
            failed = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    val edited = text?.let { MessengerOutgoingPolicy.append(draft.text, it) }
    val allowed = idle && !unsupported && (!hasImages || api) && (edited != null || (hasImages && text == ""))
    AlertDialog(onDismissRequest = close, title = { Text(label(OutgoingWords.Review)) }, text = {
        Column(Modifier.heightIn(max = 410.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(dest.owner?.url ?: prefs.url, style = MaterialTheme.typography.bodySmall)
            dest.owner?.let { Text(it.profile, style = MaterialTheme.typography.bodySmall) }
            Text(chat?.takeIf { it.key == dest.thread }?.title ?: if (dest.thread.isBlank()) label(Words.NewChat) else dest.thread)
            // External shares can reach this review without going through the document picker.
            if (share.document != null) Text(label(OutgoingWords.Supported), style = MaterialTheme.typography.bodySmall)
            when {
                unsupported -> Text(label(OutgoingFileWords.PrivateOnly))
                failed -> Text(label(OutgoingWords.FileError), color = MaterialTheme.colorScheme.error)
                text == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                hasImages && !api -> Text(label(OutgoingWords.Shared))
                !idle -> Text(label(OutgoingWords.Existing))
                else -> {
                    if (hasImages) {
                        Text(share.pictures.size.toString() + " · " + label(OutgoingWords.Photos))
                        MessengerAttachmentOptions(false, compact) { compact = it }
                    }
                    if (text?.isNotEmpty() == true && edited == null)
                        Text(label(OutgoingWords.TooLong), color = MaterialTheme.colorScheme.error)
                    Text(label(OutgoingWords.ReviewNote), style = MaterialTheme.typography.bodySmall)
                    if (!text.isNullOrBlank()) Text(text.orEmpty())
                }
            }
        }
    }, confirmButton = {
        TextButton({
            if (allowed && host.allows(share) && dest.current(host.vm, host.management) && draft.ready) {
                if (hasImages) {
                    host.inbox.prepare(host.vm, host.management, dest, share.pictures, draft = draft, caption = share.text, compact = compact)
                } else {
                    val combined = MessengerOutgoingPolicy.append(draft.text, text.orEmpty()) ?: return@TextButton
                    draft.edit(combined)
                }
                host.inbox.pending = null
                close()
            }
        }, Modifier.testTag("messenger-share-add"), enabled = allowed) { Text(label(OutgoingWords.Insert)) }
    }, dismissButton = { TextButton(close) { Text(label(Words.Cancel)) } })
}
