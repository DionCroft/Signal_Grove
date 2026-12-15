package org.hermesmobile.app.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.text.format.Formatter
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.Closeable
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlinx.coroutines.*
import org.hermesmobile.app.data.ImageCodec
import org.hermesmobile.app.network.MessengerFileProtocol

/** The caller owns the bytes only after the last explicit review. Never log a file name or URI. */
internal class MessengerReviewedFile internal constructor(
    val name: String, val mime: String, val bytes: ByteArray
) : Closeable {
    val size: Int get() = bytes.size
    @Volatile var closed: Boolean = false
        private set
    override fun close() { closed = true; bytes.fill(0) }
    override fun toString() = "MessengerReviewedFile(redacted)"
}

/** Local checks for the exact bytes displayed for review. No paths, extracted archives or external viewers. */
internal object MessengerFilePolicy {
    const val MaxFiles = 3
    const val MaxImages = 8 * 1024 * 1024
    const val MaxFile = 16 * 1024 * 1024
    const val MaxBatch = 24 * 1024 * 1024
    private const val Ooxml = "application/vnd.openxmlformats-officedocument."
    private const val Odf = "application/vnd.oasis.opendocument."
    private val office = mapOf(
        "docx" to (Ooxml + "wordprocessingml.document" to "word/document.xml"),
        "xlsx" to (Ooxml + "spreadsheetml.sheet" to "xl/workbook.xml"),
        "pptx" to (Ooxml + "presentationml.presentation" to "ppt/presentation.xml"),
        "odt" to (Odf + "text" to "content.xml"),
        "ods" to (Odf + "spreadsheet" to "content.xml"),
        "odp" to (Odf + "presentation" to "content.xml")
    )
    private val types = mapOf(
        "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "webp" to "image/webp",
        "wav" to "audio/wav", "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "ogg" to "audio/ogg",
        "opus" to "audio/ogg", "mp4" to "video/mp4", "webm" to "video/webm", "pdf" to "application/pdf",
        "md" to "text/markdown", "markdown" to "text/markdown", "csv" to "text/csv", "json" to "application/json"
    ) + office.mapValues { it.value.first }
    private val plain = setOf(
        "txt", "log", "rst", "tsv", "xml", "yml", "yaml", "toml", "ini", "properties", "jsonl",
        "kt", "kts", "java", "py", "rs", "c", "h", "cpp", "hpp", "go", "ino", "sql", "gradle",
        "kicad_pro", "kicad_sch", "kicad_pcb", "kicad_sym", "kicad_mod"
    )
    private val aliases = mapOf(
        "audio/wav" to setOf("audio/wave", "audio/x-wav"), "audio/mp4" to setOf("audio/x-m4a", "audio/m4a"),
        "audio/ogg" to setOf("application/ogg", "audio/opus"), "image/jpeg" to setOf("image/jpg"),
        "text/markdown" to setOf("text/x-markdown", "application/markdown"),
        "text/plain" to setOf("text/xml", "application/xml", "application/yaml", "text/yaml", "text/x-yaml",
            "text/x-c", "text/x-c++", "text/x-java", "text/x-java-source", "text/x-python", "text/x-kotlin",
            "text/x-rust", "text/tab-separated-values", "application/json", "application/toml")
    )

    private fun filename(raw: String): String {
        require(raw.length in 1..512)
        val leaf = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        val suffix = leaf.substringAfterLast('.', "").lowercase(Locale.ROOT)
        require(suffix in types || suffix in plain)
        val sanitized = leaf.substringBeforeLast('.').take(96).map {
            if (it.isLetterOrDigit() || it in "_- .()") it else '_'
        }.joinToString("").trim('.', ' ')
        // Review exactly the name sent to Hermes. Leave room for the extension and
        // count whole sanitized characters, since a single letter can use several bytes.
        val extension = "." + suffix
        var remaining = MessengerFileProtocol.MaxNameBytes - extension.toByteArray(Charsets.UTF_8).size
        val base = sanitized.takeWhile {
            remaining -= it.toString().toByteArray(Charsets.UTF_8).size
            remaining >= 0
        }.trimEnd('.', ' ')
        require(base.isNotBlank())
        return base + extension
    }

    fun distinctNames(files: List<MessengerReviewedFile>) =
        files.distinctBy { it.name.lowercase(Locale.ROOT) }.size == files.size

    fun isText(mime: String) = mime.startsWith("text/") || mime == "application/json"

    fun sourceAllowed(scheme: String?, authority: String?, path: String?, fragment: String?, app: String): Boolean =
        scheme == "content" && !authority.isNullOrBlank() && !authority.startsWith(app, ignoreCase = true) &&
            '@' !in authority && !path.isNullOrBlank() && fragment == null

    fun acceptsType(mime: String, value: String): Boolean {
        val reported = value.substringBefore(';').trim().lowercase(Locale.ROOT)
        return reported == mime || reported == "application/octet-stream" || reported in aliases[mime].orEmpty() ||
            (isText(mime) && reported == "text/plain") ||
            ((mime.startsWith(Ooxml) || mime.startsWith(Odf)) && reported == "application/zip")
    }

    fun read(
        rawName: String, rawMime: String, declaredSize: Long?, alreadyRead: Int, open: () -> InputStream
    ): MessengerReviewedFile {
        val name = filename(rawName)
        val ext = name.substringAfterLast('.')
        val mime = types[ext] ?: "text/plain"
        require(acceptsType(mime, rawMime))
        require(alreadyRead in 0 until MaxBatch)
        val limit = minOf(MaxBatch - alreadyRead, if (mime.startsWith("image/")) MaxImages else MaxFile)
        require(declaredSize == null || declaredSize in 1L..limit.toLong())
        val bytes = open().use { boundedRead(it, declaredSize?.toInt(), limit) }
        try {
            when {
                isText(mime) -> scanText(bytes)
                ext in office -> validateOffice(bytes, checkNotNull(office[ext]))
                else -> require(hasSignature(mime, bytes))
            }
            return MessengerReviewedFile(name, mime, bytes)
        } catch (failure: Throwable) {
            bytes.fill(0)
            throw failure
        }
    }

    fun reviewVoice(file: java.io.File): MessengerReviewedFile {
        require(file.extension.equals("m4a", true) && file.isFile && !java.nio.file.Files.isSymbolicLink(file.toPath()))
        val voice = read("voice-note.m4a", "audio/mp4", file.length(), 0, file::inputStream)
        try {
            inspectMedia(voice)
            return voice
        } catch (failure: Throwable) {
            voice.close()
            throw failure
        }
    }

    private fun boundedRead(stream: InputStream, size: Int?, limit: Int): ByteArray {
        var buffer = ByteArray(size ?: minOf(limit, 65536))
        var used = 0
        var returned = false
        try {
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                if (used == buffer.size) {
                    if (size != null || used == limit) {
                        require(stream.read() == -1)
                        break
                    }
                    val old = buffer
                    buffer = old.copyOf(minOf(limit, old.size * 2))
                    old.fill(0)
                }
                val read = stream.read(buffer, used, minOf(65_536, buffer.size - used))
                if (read < 0) break
                require(read > 0)
                used += read
            }
            require(used > 0 && (size == null || size == used))
            returned = used == buffer.size
            return if (returned) buffer else buffer.copyOf(used)
        } finally {
            if (!returned) buffer.fill(0)
        }
    }

    /** Decode incrementally with malformed UTF-8 rejected. Text is shown literally, never as HTML or Markdown. */
    fun scanText(bytes: ByteArray): String {
        val reader = java.io.InputStreamReader(bytes.inputStream(), Charsets.UTF_8.newDecoder())
        val sample = StringBuilder()
        val chars = CharArray(4096)
        try {
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                val count = reader.read(chars)
                if (count < 0) break
                for (i in 0 until count) {
                    val c = chars[i]
                    require(!c.isISOControl() || c in "\n\t\r")
                    if (sample.length < 512 && c != '\uFEFF') sample.append(c)
                }
            }
            return sample.toString().trimEnd(Char::isHighSurrogate)
        } finally {
            chars.fill('\u0000')
            reader.close()
        }
    }

    private fun hasSignature(mime: String, bytes: ByteArray): Boolean {
        fun at(offset: Int, magic: String) = offset >= 0 && offset + magic.length <= bytes.size &&
            magic.indices.all { (bytes[offset + it].toInt() and 255) == magic[it].code }
        return when (mime) {
            "image/png" -> at(0, "\u0089PNG\r\n\u001a\n") && at(12, "IHDR")
            "image/jpeg" -> at(0, "\u00ff\u00d8\u00ff")
            "image/webp" -> at(0, "RIFF") && at(8, "WEBP")
            "audio/wav" -> at(0, "RIFF") && at(8, "WAVE")
            "audio/ogg" -> at(0, "OggS")
            "audio/mpeg" -> at(0, "ID3") ||
                (bytes.size > 2 && bytes[0].toInt() == -1 && (bytes[1].toInt() and 224) == 224)
            "audio/mp4", "video/mp4" -> at(4, "ftyp")
            "video/webm" -> at(0, "\u001a\u0045\u00df\u00a3")
            "application/pdf" -> (at(0, "%PDF-1.") || at(0, "%PDF-2.")) &&
                (maxOf(8, bytes.size - 1024)..bytes.size - 5).any { at(it, "%%EOF") }
            else -> false
        }
    }

    /** Inspect structure in memory without executing XML, resolving links or extracting entries. */
    private fun validateOffice(bytes: ByteArray, spec: Pair<String, String>) {
        val (mime, main) = spec
        val odf = mime.startsWith(Odf)
        val manifest = if (odf) "mimetype" else "[Content_Types].xml"
        var hasBody = false
        var hasManifest = false
        var total = 0
        val seen = mutableSetOf<String>()
        val scratch = ByteArray(16 * 1024)
        val metadata = ByteArray(256 * 1024)
        try {
            ZipInputStream(bytes.inputStream()).use { input ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    val name = entry.name
                    require(name.length in 1..512 && !name.startsWith('/') && '\\' !in name &&
                        ".." !in name.split('/') && seen.size < 1024 && seen.add(name.lowercase(Locale.ROOT)))
                    require(!name.contains("vbaProject", true) && !name.contains("activeX/", true) &&
                        !name.contains("embeddings/", true) && !name.startsWith("Basic/", true) &&
                        !name.startsWith("Scripts/", true))
                    var count = 0
                    while (true) {
                        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                        val read = input.read(scratch)
                        if (read < 0) break
                        total += read
                        require(read > 0 && total <= 48 * 1024 * 1024)
                        if (name == manifest) {
                            require(count + read <= metadata.size)
                            scratch.copyInto(metadata, count, 0, read)
                        }
                        count += read
                    }
                    if (name == main && count > 0) hasBody = true
                    if (name == manifest) {
                        val text = String(metadata, 0, count, Charsets.UTF_8)
                        hasManifest = if (odf) text == mime
                        else text.contains(mime + ".main+xml") && !text.contains("macroEnabled", true)
                    }
                }
            }
            require(hasBody && hasManifest)
        } finally {
            metadata.fill(0)
            scratch.fill(0)
        }
    }
}

private class ReviewedSource(private val file: MessengerReviewedFile) : MediaDataSource() {
    @Volatile private var disposed = false
    override fun getSize() = file.size.toLong()
    override fun close() { disposed = true }
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (disposed || file.closed || position < 0 || position >= file.size) return -1
        val count = minOf(size, file.size - position.toInt())
        file.bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
        return count
    }
}

private class FilePreview(val bitmap: Bitmap? = null, val info: String = "")

private fun imageBounds(file: MessengerReviewedFile): BitmapFactory.Options {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(file.bytes, 0, file.size, options)
    val w = options.outWidth
    val h = options.outHeight
    require(options.outMimeType == file.mime && w in 1..8192 && h in 1..8192 && w.toLong() * h <= 32_000_000)
    return options
}

/** Convert the already validated bytes once, keeping the provider out of the preview-to-send path. */
internal fun compactMessengerPhoto(original: MessengerReviewedFile): MessengerReviewedFile {
    require(!original.closed && original.mime.startsWith("image/"))
    imageBounds(original)
    val name = original.name.substringBeforeLast('.') + ".jpg"
    val jpeg = ImageCodec.normalize(original.bytes, compact = true).bytes
    return try {
        MessengerFilePolicy.read(name, "image/jpeg", jpeg.size.toLong(), 0) { jpeg.inputStream() }
    } finally { jpeg.fill(0) }
}

private fun inspectMedia(file: MessengerReviewedFile): FilePreview {
    if (file.mime.startsWith("image/")) {
        val options = imageBounds(file)
        val w = options.outWidth
        val h = options.outHeight
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (maxOf(w, h) / options.inSampleSize > 512) options.inSampleSize *= 2
        val bitmap = requireNotNull(BitmapFactory.decodeByteArray(file.bytes, 0, file.size, options))
        return FilePreview(bitmap, w.toString() + " × " + h)
    }
    require(file.mime.startsWith("audio/") || file.mime.startsWith("video/"))
    val video = file.mime.startsWith("video/")
    val source = ReviewedSource(file)
    val metadata = MediaMetadataRetriever()
    try {
        metadata.setDataSource(source)
        val hasVideo = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
        val hasAudio = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
        require(if (video) hasVideo else hasAudio && !hasVideo)
        val ms = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        require(ms > 0)
        val time = (ms / 60000).toString() + ":" + ((ms / 1000) % 60).toString().padStart(2, '0')
        if (!video) return FilePreview(info = time)
        val w = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
        val h = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
        require(w in 1..8192 && h in 1..8192 && w.toLong() * h <= 32_000_000)
        val still = if (Build.VERSION.SDK_INT >= 27) runCatching {
            metadata.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 480)
        }.getOrNull() else null
        return FilePreview(still, time + " · " + w + " × " + h)
    } finally {
        try { metadata.release() } finally { source.close() }
    }
}

private class PendingFile(val file: MessengerReviewedFile, val preview: FilePreview)

private fun hasReadGrant(context: Context, uri: Uri): Boolean =
    try {
        MessengerFilePolicy.sourceAllowed(uri.scheme, uri.authority, uri.path, uri.fragment, context.packageName) &&
            context.checkUriPermission(uri, android.os.Process.myPid(), android.os.Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED
    } catch (_: RuntimeException) {
        false
    }

private fun loadPending(
    context: Context, uri: Uri, share: MessengerShare, used: Int, compact: Boolean
): PendingFile {
    // Only the object created for our own camera request can read that exact private file.
    // Incoming ACTION_SEND and document picker URIs still pass through the external grant checks.
    share.camera?.let { capture ->
        require(used == 0 && share.files == listOf(uri) && uri == capture.uri && share.destination?.selection != null)
        val photo = capture.review(context, compact)
        return try {
            PendingFile(photo, inspectMedia(photo))
        } catch (failure: Throwable) {
            photo.close()
            throw failure
        }
    }
    // A grant can be revoked between the batch review and this individual read.
    require(hasReadGrant(context, uri))
    if (share.fromPicker) require(DocumentsContract.isDocumentUri(context, uri))
    val resolver = context.contentResolver
    val mime = requireNotNull(resolver.getType(uri))
    val (name, size) = requireNotNull(resolver.query(
        uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null
    )).use { cursor ->
        require(cursor.moveToFirst())
        val name = requireNotNull(cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
        val index = cursor.getColumnIndex(OpenableColumns.SIZE)
        val size = if (index < 0 || cursor.isNull(index)) null else cursor.getLong(index)
        name to size
    }
    var file = MessengerFilePolicy.read(name, mime, size, used) { requireNotNull(resolver.openInputStream(uri)) }
    try {
        val envelope = share.type.substringBefore(';').trim().lowercase(Locale.ROOT)
        require(envelope == "*/*" || envelope == file.mime.substringBefore('/') + "/*" ||
            MessengerFilePolicy.acceptsType(file.mime, envelope))
        if (compact && file.mime.startsWith("image/")) {
            val source = file
            file = try { compactMessengerPhoto(source) } finally { source.close() }
        }
        val preview = when {
            MessengerFilePolicy.isText(file.mime) -> FilePreview(info = MessengerFilePolicy.scanText(file.bytes))
            file.mime.startsWith("application/") -> FilePreview()
            else -> inspectMedia(file)
        }
        return PendingFile(file, preview)
    } catch (failure: Throwable) {
        file.close()
        throw failure
    }
}

private enum class FileWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Review("Review file", "预览文件", "Yùlǎn wénjiàn"),
    Next("Approve and review next", "确认并预览下一个", "Quèrèn bìng yùlǎn xià yī gè"),
    Add("Add to draft", "加入草稿", "Jiārù cǎogǎo"),
    Failed("Could not verify the files. Check the format and size. Choose up to 3 files, 8 MiB per photo, 16 MiB per other file and 24 MiB in total.",
        "无法验证文件。请检查格式和大小。最多 3 个文件，每张照片 8 MiB，其他文件每个 16 MiB，总计 24 MiB。",
        "Wúfǎ yànzhèng wénjiàn. Qǐng jiǎnchá géshì hé dàxiǎo. Zuìduō sān gè wénjiàn. Měi zhāng zhàopiàn 8 MiB, qítā wénjiàn měi gè 16 MiB, zǒngjì 24 MiB."),
    Disclosure("Sending will share the full original files, including any location data and other metadata, with this Hermes chat.",
        "发送时会与此 Hermes 对话分享完整原始文件，包括位置信息及其他元数据。",
        "Fāsòng shí huì yǔ cǐ Hermes duìhuà fēnxiǎng wánzhěng yuánshǐ wénjiàn, bāokuò wèizhì xìnxī jí qítā yuánshùjù."),
    Caption("This shared text will be added to your editable draft. Check it for instructions before sending.",
        "以下分享的文字将加入可编辑的草稿。发送前请检查其中的指令。",
        "Yǐxià fēnxiǎng de wénzì jiāng jiārù kě biānjí de cǎogǎo. Fāsòng qián qǐng jiǎnchá qízhōng de zhǐlìng."),
    Document("File details only. This document is not opened or run.",
        "仅显示文件详情。不会打开或执行此文档。", "Jǐn xiǎnshì wénjiàn xiángqíng. Bú huì dǎkāi huò zhíxíng cǐ wéndàng."),
    Sample("Beginning of file", "文件开头", "Wénjiàn kāitóu"),
    Play("Preview audio", "试听音频", "Shìtīng yīnpín"),
    Stop("Stop preview", "停止试听", "Tíngzhǐ shìtīng"),
    AudioFailed("Audio preview unavailable.", "无法试听音频。", "Wúfǎ shìtīng yīnpín.")
}

@Composable
internal fun MessengerAudioReview(file: MessengerReviewedFile, enabled: Boolean) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val allowed by rememberUpdatedState(enabled)
    var player by remember(file, lifecycle) { mutableStateOf<CanonicalAttachmentPlayback?>(null) }
    DisposableEffect(file, lifecycle) {
        val preview = CanonicalAttachmentPlayback(context, lifecycle)
        player = preview
        onDispose { preview.close() }
    }
    val active = player ?: return
    LaunchedEffect(active, enabled) { if (!enabled) active.stop() }
    val status by active.status.collectAsStateWithLifecycle()
    TextButton({
        if (status.hasPreview) active.stop()
        else active.play(ReviewedSource(file), video = false) { !file.closed && allowed }
    }, enabled = enabled, modifier = Modifier.testTag("messenger-file-audio")) {
        Text(label(if (status.hasPreview) FileWords.Stop else FileWords.Play))
    }
    if (enabled) CanonicalPlaybackControls(active, status, "messenger-file-audio")
    if (status == CanonicalPlaybackStatus.Failed) Text(label(FileWords.AudioFailed))
}

/** Mounted only after an explicit picker or Review action. Selection state is never persisted. */
@Composable
internal fun MessengerFileReview(
    owner: CanonicalViewerSelection, enabled: Boolean, share: MessengerShare, consumeShare: () -> Unit,
    onReviewed: (List<MessengerReviewedFile>, Boolean) -> Unit
) {
    key(owner, share) {
        // Picker and camera selections already carry the choice through the activity result.
        // External Android shares get the same options before any provider content is read.
        var compact by remember { mutableStateOf(share.compact) }
        var ready by remember { mutableStateOf(share.destination != null) }
        if (ready) {
            FileReviewDialog(owner, enabled, share, compact, consumeShare, onReviewed)
        } else {
            AlertDialog(onDismissRequest = consumeShare,
                properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                title = { Text(label(OutgoingWords.Attachment)) },
                text = {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(owner.target.url, style = MaterialTheme.typography.bodySmall)
                        Text(owner.target.profile + " · " + owner.sessionId, style = MaterialTheme.typography.bodySmall)
                        MessengerAttachmentOptions(true, compact) { compact = it }
                    }
                },
                confirmButton = {
                    TextButton({ ready = true }, Modifier.testTag("messenger-file-preview"), enabled = enabled) {
                        Text(label(AttachmentWords.Preview))
                    }
                },
                dismissButton = { TextButton(consumeShare) { Text(label(Words.Cancel)) } })
        }
    }
}

@Composable
private fun FileReviewDialog(
    owner: CanonicalViewerSelection, enabled: Boolean, share: MessengerShare, compact: Boolean,
    consumeShare: () -> Unit, onReviewed: (List<MessengerReviewedFile>, Boolean) -> Unit
) {
    val context = LocalContext.current
    // Validate the whole batch before showing progress or opening any provider.
    // The private camera handle has its own exact URI check in loadPending.
    fun lostAccess() = share.camera == null && share.files.size in 1..MessengerFilePolicy.MaxFiles &&
        share.files.any { !hasReadGrant(context, it) }
    var missingGrant by remember(share) { mutableStateOf(lostAccess()) }
    var pending by remember { mutableStateOf<List<PendingFile>>(emptyList()) }
    var failed by remember { mutableStateOf(false) }
    var index by remember { mutableIntStateOf(0) }
    var done by remember { mutableStateOf(false) }
    // A share may be revoked after preview, including a file on a previous page.
    // Check permissions only. Never reopen or replace the exact bytes under review.
    fun stillReadable(): Boolean {
        if (done || missingGrant) return false
        if (!lostAccess()) return true
        missingGrant = true
        pending.forEach { it.file.close() }
        pending = emptyList()
        return false
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (pending.isNotEmpty()) stillReadable()
    }
    DisposableEffect(Unit) {
        onDispose { pending.forEach { it.file.close() } }
    }
    LaunchedEffect(Unit) {
        if (missingGrant) return@LaunchedEffect
        val staged = mutableListOf<PendingFile>()
        var retained = false
        try {
            share.destination?.let { destination ->
                require(destination.selection == owner && destination.owner == owner.target &&
                    destination.home == owner.home && destination.scope == owner.target.apiScope)
            }
            val uris = share.files
            require(uris.size in 1..MessengerFilePolicy.MaxFiles && uris.distinct().size == uris.size)
            runInterruptible(Dispatchers.IO) {
                for (uri in uris) {
                    staged += loadPending(context, uri, share, staged.sumOf { it.file.size }, compact)
                    val batch = staged.map { it.file }
                    require(MessengerFilePolicy.distinctNames(batch) && MessengerAttachmentBudget.accepts(batch, compact))
                }
            }
            ensureActive()
            if (stillReadable()) {
                pending = staged
                retained = true
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            if (stillReadable()) failed = true
        } finally {
            if (!retained) staged.forEach { it.file.close() }
        }
    }
    fun cancel() {
        if (done) return
        done = true
        pending.forEach { it.file.close() }
        pending = emptyList()
        consumeShare()
    }
    if (done) return
    val problem = when {
        missingGrant -> AttachmentWords.AccessLost
        failed -> if (compact) AttachmentWords.CompactFailed else FileWords.Failed
        else -> null
    }
    val selected = pending.getOrNull(index)
    val last = index == pending.lastIndex
    val reviewingIndex = index
    AlertDialog(
        onDismissRequest = ::cancel,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = {
            Text(label(FileWords.Review) + if (selected == null) "" else " · " + (index + 1) + "/" + pending.size)
        },
        text = {
            key(index) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).testTag("messenger-file-review"),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    when {
                        problem != null -> Text(label(problem), Modifier.testTag("messenger-file-problem"),
                            color = MaterialTheme.colorScheme.error)
                        selected == null -> QuietProgress()
                        else -> {
                            val file = selected.file
                            val preview = selected.preview
                            Text(owner.target.url, style = MaterialTheme.typography.bodySmall)
                            Text(owner.target.profile + " · " + owner.sessionId,
                                Modifier.testTag("messenger-file-destination"), style = MaterialTheme.typography.bodySmall)
                            Text(file.name, style = MaterialTheme.typography.titleMedium)
                            Text(file.mime + " · " + Formatter.formatFileSize(context, file.size.toLong()))
                            Text(label(file.modelGuidance()), Modifier.testTag("messenger-file-model"),
                                style = MaterialTheme.typography.bodySmall)
                            preview.bitmap?.let { bitmap ->
                                Image(bitmap.asImageBitmap(), label(Words.ImagePreview),
                                    Modifier.fillMaxWidth().heightIn(max = 220.dp), contentScale = ContentScale.Fit)
                            }
                            if (MessengerFilePolicy.isText(file.mime)) Text(label(FileWords.Sample))
                            else if (file.mime.startsWith("application/")) Text(label(FileWords.Document))
                            if (preview.info.isNotEmpty()) Text(preview.info)
                            if (file.mime.startsWith("audio/")) MessengerAudioReview(file, enabled)
                            val converted = file.mime.startsWith("image/") && (compact || share.camera != null)
                            Text(label(if (converted) AttachmentWords.Converted else FileWords.Disclosure))
                            if (index == 0) {
                                Text(label(AttachmentWords.Prepared), Modifier.testTag("messenger-file-prepared"),
                                    style = MaterialTheme.typography.bodySmall)
                                Text(label(TransferWords.Files) + " · " + Formatter.formatFileSize(context,
                                    pending.sumOf { it.file.size.toLong() }), Modifier.testTag("messenger-file-total"))
                            }
                            if (index == 0 && share.text.isNotBlank()) {
                                Text(label(FileWords.Caption))
                                Text(share.text, Modifier.testTag("messenger-file-caption"))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (selected != null) TextButton({
                if (enabled && reviewingIndex == index && pending.getOrNull(index) === selected && stillReadable()) {
                    if (!last) index++
                    else {
                        val batch = pending.map { it.file }
                        done = true
                        pending = emptyList()
                        onReviewed(batch, compact)
                        consumeShare()
                    }
                }
            }, Modifier.testTag("messenger-file-accept"), enabled = enabled) {
                Text(label(if (last) FileWords.Add else FileWords.Next))
            }
        },
        dismissButton = { TextButton(::cancel) { Text(label(Words.Cancel)) } }
    )
}
