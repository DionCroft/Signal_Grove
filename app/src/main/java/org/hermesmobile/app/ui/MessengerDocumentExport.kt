package org.hermesmobile.app.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.provider.DocumentsContract
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import org.hermesmobile.app.HermesApplication
import org.hermesmobile.app.background.ApprovalNetworkChanges
import org.hermesmobile.app.data.CanonicalVerifiedCompletionMedia

internal enum class DocumentExportWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Review("Review document export", "检查文档导出", "Jiǎnchá wéndàng dǎochū"),
    Warning("This creates an unencrypted copy outside Signal Grove. The destination may sync it online. Use a new, empty file. Only export files you trust. Verification cannot prove they are safe. Canceling may leave an empty file.",
        "这会在应用外创建未加密的副本。目标位置可能会在线同步。请使用新的空文件，仅导出可信的文件。验证无法保证文件安全。取消后可能会留下空文件。",
        "Zhè huì zài yìngyòng wài chuàngjiàn wèi jiāmì de fùběn. Mùbiāo wèizhì kěnéng huì zàixiàn tóngbù. Qǐng shǐyòng xīn de kōng wénjiàn, jǐn dǎochū kěxìn de wénjiàn. Yànzhèng wúfǎ bǎozhèng wénjiàn ānquán. Qǔxiāo hòu kěnéng huì liúxià kōng wénjiàn."),
    Choose("Choose where to save", "选择保存位置", "Xuǎnzé bǎocún wèizhì"),
    Wait("Reconnect this chat and return to the same message to export, or cancel.",
        "请重新连接此对话并返回同一条消息以导出，或取消。", "Qǐng chóngxīn liánjiē cǐ duìhuà bìng fǎnhuí tóng yī tiáo xiāoxī yǐ dǎochū, huò qǔxiāo."),
    Confirm("Verify again and export", "再次验证并导出", "Zàicì yànzhèng bìng dǎochū"),
    Saving("Checking access and exporting…", "正在检查权限并导出…", "Zhèngzài jiǎnchá quánxiàn bìng dǎochū…"),
    Saved("Document exported.", "文档已导出。", "Wéndàng yǐ dǎochū."),
    Failed("Export could not be confirmed. Check the destination for an empty or partial file. No automatic retry.",
        "无法确认导出。请检查目标位置是否有空文件或不完整的文件。不会自动重试。",
        "Wúfǎ quèrèn dǎochū. Qǐng jiǎnchá mùbiāo wèizhì shìfǒu yǒu kōng wénjiàn huò bù wánzhěng de wénjiàn. Bú huì zìdòng chóngshì.")
}

/** The picker can stop the activity and detach the viewer. Returning a URI alone never starts a transfer. */
@Composable
internal fun MessengerDocumentExport(
    controller: CanonicalViewerController, review: MessengerDocumentReview, routes: ApprovalNetworkChanges, close: () -> Unit
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val app = context.applicationContext as HermesApplication
    val scope = rememberCoroutineScope()
    val viewer by controller.state.collectAsStateWithLifecycle()
    val permitted = remember { AtomicBoolean(true) }
    val signal = remember { CancellationSignal() }
    var resumed by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var destination by remember { mutableStateOf<Uri?>(null) }
    var running by remember { mutableStateOf<Job?>(null) }
    var result by remember { mutableStateOf<DocumentExportWords?>(null) }
    fun valid() = permitted.get() &&
        review.valid(routes.current, SystemClock.elapsedRealtime(), System.currentTimeMillis() / 1000)
    fun request(): CanonicalCompletionPlaybackRequest? {
        if (!valid() || !resumed || lifecycle.currentState != Lifecycle.State.RESUMED ||
            viewer.transcript.reading || viewer.transcript.problem != null) return null
        return controller.reviewCompletionPlayback(review.offer)?.takeIf {
            review.matches(it.offer, it.access.tokens.userId, it.access.generation,
                it.access.tokens.expiresAt, it.transcriptCursor)
        }
    }
    fun stop() {
        permitted.set(false)
        picking = false
        destination = null
        running?.cancel()
        signal.cancel()
        if (result == null) result = DocumentExportWords.Failed
    }
    LifecycleResumeEffect(review) {
        resumed = true
        onPauseOrDispose {
            resumed = false
            if (running != null) stop()
        }
    }
    DisposableEffect(review) { onDispose { permitted.set(false) } }
    LaunchedEffect(review) {
        while (valid() && result == null) delay(1_000)
        if (result == null) stop()
    }

    val create = remember(review) { ActivityResultContracts.CreateDocument(review.offer.mimeType) }
    val picker = rememberLauncherForActivityResult(create) { uri ->
        if (picking && destination == null && result == null) {
            picking = false
            when {
                uri == null -> close()
                valid() && isDocumentTarget(uri) -> destination = uri
                else -> stop()
            }
        }
    }

    fun save(uri: Uri) {
        if (running != null || result != null || destination !== uri) return
        val fresh = request() ?: return stop()
        destination = null
        fun readable() = controller.state.value.transcript.let { !it.reading && it.problem == null }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            app.updateWorkGuard.set(review, true)
            try {
                review.export(
                    current = { valid() && resumed && lifecycle.currentState == Lifecycle.State.RESUMED &&
                        readable() && controller.completionPlaybackCurrent(fresh) },
                    authorize = { controller.verifyRetainedCompletion(fresh) },
                    load = { controller.loadCompletionPlayback(fresh) }
                ) { media ->
                    withContext(Dispatchers.IO) {
                        val task = currentCoroutineContext()
                        saveNewDocument(context, uri, media, signal) {
                            task.isActive && valid() && readable() && controller.completionStorageCurrent(fresh)
                        }
                    }
                }
                result = DocumentExportWords.Saved
            } catch (error: CancellationException) {
                result = DocumentExportWords.Failed
                throw error
            } catch (_: Exception) {
                result = DocumentExportWords.Failed
            } finally {
                app.updateWorkGuard.set(review, false)
                running = null
            }
        }
        running = job
        job.start()
    }

    if (picking || !resumed) return
    val uri = destination
    if (result == null && running == null && request() == null) {
        // Leave the live-chat review and reconnect controls accessible after Android has stopped the activity.
        Text(label(DocumentExportWords.Wait))
        TextButton(close) { Text(label(Words.Cancel)) }
        return
    }
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = { if (running == null) close() },
        title = { Text(label(DocumentExportWords.Review)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val outcome = result
                when {
                    running != null -> Text(label(DocumentExportWords.Saving))
                    outcome != null -> Text(label(outcome), Modifier.testTag("messenger-document-export-result"))
                    else -> {
                        Text(review.offer.mimeType + " · " + Formatter.formatFileSize(context, review.offer.sizeBytes.toLong()))
                        Text("SHA-256 · " + review.offer.sha256)
                        Text(label(DocumentExportWords.Warning))
                        if (uri != null) Text(uri.authority.orEmpty())
                    }
                }
            }
        },
        confirmButton = {
            when {
                running != null -> TextButton(::stop) { Text(label(Words.Stop)) }
                result != null -> TextButton(close) { Text(label(Words.Close)) }
                uri == null -> TextButton({
                    if (!picking && destination == null && running == null && result == null && request() != null) {
                        picking = true
                        try { picker.launch(review.filename) } catch (_: RuntimeException) {
                            picking = false
                            stop()
                        }
                    }
                }, Modifier.heightIn(min = 48.dp).testTag("messenger-document-choose")) {
                    Text(label(DocumentExportWords.Choose))
                }
                else -> TextButton({ save(uri) },
                    Modifier.heightIn(min = 48.dp).testTag("messenger-document-confirm")) {
                    Text(label(DocumentExportWords.Confirm))
                }
            }
        },
        dismissButton = {
            if (running == null && result == null) TextButton(close) { Text(label(Words.Cancel)) }
        }
    )
}

private fun isDocumentTarget(uri: Uri): Boolean {
    val authority = uri.authority ?: return false
    return uri.scheme == "content" && uri.userInfo == null && uri.query == null && uri.fragment == null &&
        authority.length in 1..255 && authority == uri.encodedAuthority &&
        authority.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "._-" } &&
        !DocumentsContract.isTreeUri(uri)
}

/** No persistent grants, paths, overwrites, archive extraction, VIEW/SEND intents or background retry. */
private fun saveNewDocument(
    context: Context, uri: Uri, media: CanonicalVerifiedCompletionMedia, signal: CancellationSignal, current: () -> Boolean
) {
    check(current() && isDocumentTarget(uri) && DocumentsContract.isDocumentUri(context, uri))
    val authority = checkNotNull(uri.authority)
    val provider = checkNotNull(context.packageManager.resolveContentProvider(authority, 0))
    check(checkNotNull(provider.applicationInfo).uid != Process.myUid())
    val flags = Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION
    check(context.checkUriPermission(uri, Process.myPid(), Process.myUid(), flags) == PackageManager.PERMISSION_GRANTED)
    check(current())
    val descriptor = checkNotNull(context.contentResolver.openFileDescriptor(uri, "rw", signal))
    ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
        // Decline providers that cannot report an empty file. Opening "rw" avoids requesting truncation.
        check(current() && descriptor.statSize == 0L)
        writeVerifiedDocument(media, output, current)
        check(current() && descriptor.statSize == media.sizeBytes.toLong())
    }
}
