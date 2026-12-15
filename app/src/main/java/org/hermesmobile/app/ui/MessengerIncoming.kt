package org.hermesmobile.app.ui

import android.net.ConnectivityManager
import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.commonmark.node.Image as MarkdownImage
import org.commonmark.node.Link as MarkdownLink
import org.commonmark.node.Node
import org.commonmark.node.Text as MarkdownText
import org.commonmark.parser.Parser
import org.hermesmobile.app.HermesApplication
import org.hermesmobile.app.background.ApprovalNetworkChanges
import org.hermesmobile.app.data.*
import java.net.URI
import java.net.URISyntaxException
import java.util.ArrayDeque

private enum class IncomingWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Link("Review link", "检查链接", "Jiǎnchá liànjiē"),
    Destination("Open this address outside Signal Grove?", "在 Signal Grove 外打开此地址？", "Zài Signal Grove wài dǎkāi cǐ dìzhǐ?"),
    Disclosure("The browser or another app will receive this full address. The site may learn your IP address.",
        "浏览器或其他应用会收到完整地址。网站可能会获取你的 IP 地址。",
        "Liúlǎnqì huò qítā yìngyòng huì shōudào wánzhěng dìzhǐ. Wǎngzhàn kěnéng huì huòqǔ nǐ de IP dìzhǐ."),
    Open("Open link", "打开链接", "Dǎkāi liànjiē"),
    Unavailable("Could not open this link.", "无法打开此链接。", "Wúfǎ dǎkāi cǐ liànjiē."),
    MediaBusy("Wait for the conversation to finish refreshing.", "请等待对话刷新完成。", "Qǐng děngdài duìhuà shuāxīn wánchéng.")
}

/** Metadata stays with the exact stored chat or verified foreground transcript page. */
internal sealed class MessengerIncoming {
    class Stored(
        val thread: String, val local: String?, val remote: List<MessengerDestination>, val unavailableImage: Boolean
    ) : MessengerIncoming()
    class Live(val message: CanonicalTranscriptMessage) : MessengerIncoming()
    final override fun toString() = "MessengerIncoming(redacted)"
}

internal fun messengerStoredIncoming(message: ChatMessage): MessengerIncoming.Stored? {
    if (message.imagesJson.isBlank() || message.imagesJson == "[]" ||
        message.sessionKey.substringBefore(':').isBlank() || message.sessionKey.substringAfter(':', "").isBlank() ||
        message.role !in setOf("assistant", "user", HermesActivityChatRole)) return null
    val refs = runCatching { ImageContent.refs(message.imagesJson) }.getOrNull() ?: return null
    // Never pass a remote reference to an image loader, or treat ambiguous mixed references as local.
    val available = refs.filter { !it.unavailable }
    val local = available.filter { it.hash.isNotBlank() && it.url.isBlank() }
    val remote = available.filter { it.hash.isBlank() }.mapNotNull { MessengerDestination.parse(it.url) }
        .distinctBy { it.address }
    // Only the empty marker written by ImageMedia may stand in for a missing image.
    // The legacy reader accepts omitted/coerced fields, so require the locally encoded shape.
    val unavailable = ImageRef(unavailable = true) in refs &&
        runCatching { ImageContent.encode(refs) }.getOrNull() == message.imagesJson
    if (local.isEmpty() && remote.isEmpty() && !unavailable) return null
    return MessengerIncoming.Stored(
        message.sessionKey, local.takeIf { it.isNotEmpty() }?.let(ImageContent::encode), remote, unavailable
    )
}

internal fun messengerLiveIncoming(message: CanonicalTranscriptMessage): MessengerIncoming.Live? =
    if (message.images.isEmpty() && message.completionMedia.isEmpty() && !message.attachmentsUnavailable) null
    else MessengerIncoming.Live(message)

/** The link target, including its actual host, is shown for review before an external app sees it. */
internal class MessengerDestination private constructor(val host: String, val address: String) {
    override fun toString() = "MessengerDestination(redacted)"
    companion object {
        fun parse(raw: String): MessengerDestination? {
            if (raw.length !in 1..2048 || raw.any { it !in '!'..'~' || it == '\\' }) return null
            val uri = try { URI(raw) } catch (_: URISyntaxException) { return null }
            val host = uri.host ?: return null
            if (!uri.scheme.equals("https", ignoreCase = true) || uri.rawUserInfo != null ||
                uri.port !in -1..65535 || uri.port == 0 || uri.rawAuthority.endsWith(':')) return null
            return MessengerDestination(host, uri.toASCIIString())
        }
    }
}

private val linkParser = Parser.builder().build()
private val bareHttps = Regex("""(?i)(?:^|[\s(])((?:https://)[^\s<>"']+)""")

/** Parse actual links and plain HTTPS prose, skipping image destinations, code and HTML nodes. */
internal fun messengerLinks(text: String): List<MessengerDestination> {
    if (text.length > 32_768 || !text.contains("https://", ignoreCase = true)) return emptyList()
    val found = linkedMapOf<String, MessengerDestination>()
    fun append(raw: String) {
        MessengerDestination.parse(raw)?.let { found.putIfAbsent(it.address, it) }
    }
    val pending = ArrayDeque<Node>().apply { add(linkParser.parse(text)) }
    while (pending.isNotEmpty() && found.size < 8) {
        val node = pending.removeLast()
        when (node) {
            is MarkdownImage -> continue
            is MarkdownLink -> { append(node.destination); continue }
            is MarkdownText -> for (match in bareHttps.findAll(node.literal)) {
                var address = match.groupValues[1].trimEnd('.', ',', ';', '!', '?')
                if (address.endsWith(')') && address.count { it == ')' } > address.count { it == '(' })
                    address = address.dropLast(1)
                append(address)
                if (found.size == 8) break
            }
        }
        var child = node.lastChild
        while (child != null) {
            pending.add(child)
            child = child.previous
        }
    }
    return found.values.toList()
}

@Composable
private fun ReviewedLink(link: MessengerDestination, remoteImage: Boolean = false) {
    var reviewing by remember(link.address) { mutableStateOf(false) }
    var failed by remember(link.address) { mutableStateOf(false) }
    val browser = LocalUriHandler.current
    TextButton({ reviewing = true }, Modifier.heightIn(min = 48.dp).testTag("messenger-link")) {
        Text(label(if (remoteImage) Words.RemoteImage else IncomingWords.Link) + " · " + link.host,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    if (failed) Text(label(IncomingWords.Unavailable), style = MaterialTheme.typography.bodySmall)
    if (reviewing) AlertDialog(
        onDismissRequest = { reviewing = false },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(label(IncomingWords.Destination)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(label(IncomingWords.Disclosure))
                Text(link.host, style = MaterialTheme.typography.titleSmall)
                Text(link.address, Modifier.testTag("messenger-link-target"))
            }
        },
        confirmButton = {
            TextButton({
                reviewing = false
                failed = runCatching { browser.openUri(link.address) }.isFailure
            }, Modifier.testTag("messenger-link-confirm")) { Text(label(IncomingWords.Open)) }
        },
        dismissButton = { TextButton({ reviewing = false }) { Text(label(Words.Cancel)) } }
    )
}

private class MediaHost(val controller: CanonicalViewerController, val selection: CanonicalViewerSelection) {
    var playback by mutableStateOf<CanonicalCompletionPlaybackRequest?>(null)
    var exporting by mutableStateOf<MessengerDocumentReview?>(null)
    var revision = 0L
    val routes = ApprovalNetworkChanges()

    fun contains(thread: String, message: CanonicalTranscriptMessage): Boolean {
        val viewer = controller.state.value
        return thread == selection.target.apiScope + ":" + selection.sessionId &&
            viewer.phase == CanonicalViewerPhase.Following && viewer.sessionId == selection.sessionId &&
            viewer.transcript.page?.messages?.any { it === message } == true
    }
}

private val LocalMediaHost = compositionLocalOf<MediaHost?> { null }

@Composable
private fun WatchRoute(routes: ApprovalNetworkChanges) {
    val context = LocalContext.current.applicationContext
    DisposableEffect(context, routes) {
        val monitor = routes.listen(context.getSystemService(ConnectivityManager::class.java))
        onDispose { monitor.close() }
    }
}

@Composable
internal fun MessengerMediaHost(
    controller: CanonicalViewerController, selection: CanonicalViewerSelection, content: @Composable () -> Unit
) {
    val host = remember(controller, selection) { MediaHost(controller, selection) }
    WatchRoute(host.routes)
    CompositionLocalProvider(LocalMediaHost provides host, content = content)
    MessengerEndShare()
    host.playback?.let { request ->
        CanonicalCompletionMediaDialog(controller, request, host.routes, host.revision, export = {
            if (request.offer.kind.isDocument && request.access.tokens.userId.isNotBlank() &&
                host.playback === request && host.exporting == null &&
                host.routes.current == host.revision && controller.completionPlaybackCurrent(request)) {
                // Only the reviewed identity survives the picker. Dispose the preview and wipe its bytes.
                host.exporting = MessengerDocumentReview(request.offer, request.access.tokens.userId,
                    request.access.generation, request.access.tokens.expiresAt, request.transcriptCursor,
                    host.revision, android.os.SystemClock.elapsedRealtime())
                host.playback = null
            }
        }) { host.playback = null }
    }
    host.exporting?.let { review ->
        key(review) {
            MessengerDocumentExport(controller, review, host.routes) {
                if (host.exporting === review) host.exporting = null
            }
        }
    }
}

internal enum class VoiceProgressWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Requested("Awaiting confirmation", "等待确认", "Děngdài quèrèn"),
    Generating("Generating at last check", "上次检查时正在生成语音", "Shàng cì jiǎnchá shí zhèngzài shēngchéng yǔyīn"),
    Ready("Ready at last check", "上次检查时已就绪", "Shàng cì jiǎnchá shí yǐ jiùxù"),
    Unavailable("Unavailable at last check", "上次检查时不可用", "Shàng cì jiǎnchá shí bù kě yòng"),
    Unknown("Status unconfirmed", "状态未确认", "Zhuàngtài wèi quèrèn")
}

@Composable
internal fun MessengerVoiceAction(signals: ReplyVoiceSignals?, open: () -> Unit) {
    val line = when (signals?.feedback) {
        ReplyVoiceWords.Checking -> ReplyVoiceWords.Checking
        ReplyVoiceWords.Requesting -> VoiceProgressWords.Requested
        ReplyVoiceWords.Generating -> VoiceProgressWords.Generating
        ReplyVoiceWords.Ready -> VoiceProgressWords.Ready
        ReplyVoiceWords.Unavailable -> VoiceProgressWords.Unavailable
        ReplyVoiceWords.Unconfirmed -> VoiceProgressWords.Unknown
        else -> null
    }
    TextButton(open, Modifier.heightIn(min = 48.dp).testTag("messenger-reply-voice")) {
        Column {
            Text(label(ReplyVoiceWords.Title))
            if (line != null) Text(label(line), Modifier.testTag("messenger-reply-voice-status")
                .semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
internal fun MessengerReplyVoice(controller: CanonicalViewerController) {
    val candidate = controller.reviewReplyVoice() ?: return
    key(controller, candidate.owner, candidate.admission, candidate.viewerGeneration) {
        val routes = remember { ApprovalNetworkChanges() }
        WatchRoute(routes)
        var request by remember { mutableStateOf<CanonicalReplyVoiceReview?>(null) }
        var revision by remember { mutableLongStateOf(0L) }
        val active = request
        if (active != null) {
            CanonicalReplyVoiceDialog(controller, active, routes, revision, keepProgress = true) { request = null }
        } else {
            MessengerVoiceAction(null) {
                controller.reviewReplyVoice()?.takeIf {
                    it.admission == candidate.admission && it.owner == candidate.owner &&
                        it.viewerGeneration == candidate.viewerGeneration
                }?.let {
                    revision = routes.current
                    request = it
                }
            }
        }
    }
}

@Composable
internal fun MessengerIncomingContent(bubble: MessengerBubble, thread: String) {
    val context = LocalContext.current
    val incoming = bubble.incoming
    val host = LocalMediaHost.current
    key(thread, bubble.text) {
        val links = remember(bubble.truncated) {
            if (bubble.truncated) emptyList() else messengerLinks(bubble.text)
        }
        links.forEach { link -> key(link.address) { ReviewedLink(link) } }
    }
    when (incoming) {
        is MessengerIncoming.Stored -> if (thread == incoming.thread) {
            incoming.local?.let {
                val app = context.applicationContext as HermesApplication
                key(thread, it) { ImageAttachments(app.images, thread.substringBefore(':'), thread, it, privateZoom = true) }
            }
            incoming.remote.forEach { link -> key(thread, link.address) { ReviewedLink(link, remoteImage = true) } }
            if (incoming.unavailableImage) {
                Text(label(Words.ImageUnavailable), Modifier.testTag("messenger-image-unavailable"),
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        is MessengerIncoming.Live -> if (host != null && host.contains(thread, incoming.message)) {
            val message = incoming.message
            UnavailableAttachments(message)
            if (message.role == TranscriptRole.Assistant) message.images.forEachIndexed { index, image ->
                key(image) { MessengerInlineImage(image, index) { host.contains(thread, message) } }
            }
            message.completionMedia.forEach { offer ->
                key(offer.id) {
                    val viewer by host.controller.state.collectAsStateWithLifecycle()
                    val canReview = host.playback == null && host.exporting == null && !viewer.transcript.reading &&
                        host.controller.reviewCompletionPlayback(offer) != null
                    Text(offer.mimeType + " · " + Formatter.formatFileSize(context, offer.sizeBytes.toLong()),
                        style = MaterialTheme.typography.bodySmall)
                    CanonicalCompletionMediaButton(offer, enabled = canReview) {
                        if (host.playback == null && host.exporting == null && !host.controller.state.value.transcript.reading &&
                            host.contains(thread, message)
                        ) {
                            host.controller.reviewCompletionPlayback(offer)?.let {
                                host.revision = host.routes.current
                                host.playback = it
                            }
                        }
                    }
                    if (!canReview && host.playback == null) Text(label(IncomingWords.MediaBusy))
                }
            }
        }
        null -> Unit
    }
}

private class InlinePreview(val bitmap: android.graphics.Bitmap?)

@Composable
private fun MessengerInlineImage(image: CanonicalTranscriptImage, index: Int, current: () -> Boolean) {
    val result by produceState<InlinePreview?>(null, image) {
        value = withContext(Dispatchers.Default) { InlinePreview(decodeCanonicalTranscriptImage(image)) }
    }
    val title = label(Words.ImagePreview) + " " + (index + 1)
    if (result == null) {
        QuietProgress()
        return
    }
    val preview = result?.bitmap
    if (preview == null) {
        Text(label(Words.ImageUnavailable), style = MaterialTheme.typography.bodySmall)
        return
    }
    MessengerPicture(preview, title,
        Modifier.fillMaxWidth().heightIn(max = 220.dp).testTag("messenger-inline-image"), current)
}
