package org.hermesmobile.app.ui

import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.Closeable
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.hermesmobile.app.data.CanonicalCompletionMediaKind
import org.hermesmobile.app.data.CanonicalVerifiedCompletionMedia

/** An explicit export is independent of the vault. Revocation also covers already-open descriptors. */
internal class MessengerMediaGrant(
    val address: String, val mime: String, val name: String, private val bytes: ByteArray,
    private val grantedMs: Long, private val expiresAtSeconds: Long
) : Closeable {
    val size = bytes.size
    private var closed = false
    private var openCount = 0

    @Synchronized
    fun current(uri: String, elapsedMs: Long, nowSeconds: Long): Boolean {
        if (!closed && (elapsedMs < grantedMs || elapsedMs - grantedMs >= LifetimeMs ||
                nowSeconds >= expiresAtSeconds)) close()
        return !closed && uri == address
    }

    @Synchronized fun acquire(): Boolean {
        if (closed || openCount >= 8) return false
        openCount++
        return true
    }

    @Synchronized fun release() { if (openCount > 0) openCount-- }

    @Synchronized
    fun read(uri: String, elapsedMs: Long, nowSeconds: Long, offset: Long, count: Int, target: ByteArray): Int {
        if (!current(uri, elapsedMs, nowSeconds) || offset < 0 || count !in 0..target.size) return -1
        if (offset >= size) return 0
        val length = minOf(count, size - offset.toInt())
        bytes.copyInto(target, 0, offset.toInt(), offset.toInt() + length)
        return length
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        bytes.fill(0)
    }

    override fun toString() = "MessengerMediaGrant(redacted)"

    companion object {
        const val LifetimeMs = 60_000L
    }
}

/** Non-exported. Android must grant read access to the exact random URI for an external process. */
class MessengerMediaShareProvider : ContentProvider() {
    override fun onCreate() = true

    private fun resolve(uri: Uri) = active.get()?.takeIf {
        it.current(uri.toString(), SystemClock.elapsedRealtime(), System.currentTimeMillis() / 1000)
    }

    override fun getType(uri: Uri) = resolve(uri)?.mime

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor? {
        val grant = resolve(uri) ?: return null
        val allowed = listOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val columns = projection?.filter { it in allowed }?.distinct() ?: allowed
        return MatrixCursor(columns.toTypedArray(), 1).apply {
            val row = newRow()
            for (column in columns) {
                if (column == OpenableColumns.DISPLAY_NAME) row.add(grant.name) else row.add(grant.size.toLong())
            }
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException()
        val grant = resolve(uri) ?: throw FileNotFoundException()
        val storage = context?.getSystemService(StorageManager::class.java) ?: throw FileNotFoundException()
        if (!grant.acquire()) throw FileNotFoundException()
        try {
            val callback = object : ProxyFileDescriptorCallback() {
                override fun onGetSize(): Long {
                    if (resolve(uri) !== grant) throw ErrnoException("access", OsConstants.EACCES)
                    return grant.size.toLong()
                }

                override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                    val count = grant.read(uri.toString(), SystemClock.elapsedRealtime(),
                        System.currentTimeMillis() / 1000, offset, size, data)
                    if (count < 0) throw ErrnoException("read", OsConstants.EACCES)
                    return count
                }

                override fun onRelease() = grant.release()
            }
            return storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, reader)
        } catch (_: Exception) {
            grant.release()
            throw FileNotFoundException()
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    internal companion object {
        private val active = AtomicReference<MessengerMediaGrant?>(null)
        private val published = MutableStateFlow(false)
        val sharing = published.asStateFlow()
        private val reader by lazy {
            val thread = HandlerThread("MessengerMediaShare").apply { start() }
            Handler(thread.looper)
        }

        /** Only called on the main thread. A late timeout must not revoke a later, different share. */
        fun revoke(context: Context) {
            val previous = active.getAndSet(null) ?: return
            previous.close()
            published.value = false
            runCatching { context.revokeUriPermission(Uri.parse(previous.address), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }

        fun showChooser(
            context: Context, asset: CanonicalVerifiedCompletionMedia, expiresAtSeconds: Long, current: () -> Boolean
        ): Boolean {
            if (!current() || expiresAtSeconds <= System.currentTimeMillis() / 1000) return false
            val uri = Uri.Builder().scheme("content").authority(context.packageName + ".messenger-share")
                .appendPath("share").appendPath(UUID.randomUUID().toString()).build()
            val extension = when (asset.offer.kind) {
                CanonicalCompletionMediaKind.Audio -> "wav"
                CanonicalCompletionMediaKind.Video -> "mp4"
                CanonicalCompletionMediaKind.Jpeg -> "jpg"
                CanonicalCompletionMediaKind.Png -> "png"
                CanonicalCompletionMediaKind.Webp -> "webp"
                else -> return false // Generated documents are review/save only.
            }
            val bytes = ByteArray(asset.sizeBytes)
            val grant = MessengerMediaGrant(uri.toString(), asset.offer.mimeType, "Signal-Grove." + extension,
                bytes, SystemClock.elapsedRealtime(), expiresAtSeconds)
            val app = context.applicationContext
            return try {
                check(asset.readAt(0, bytes, 0, bytes.size) == bytes.size && current())
                check(grant.current(uri.toString(), SystemClock.elapsedRealtime(), System.currentTimeMillis() / 1000))
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = grant.mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri("Signal Grove", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                revoke(app)
                active.set(grant)
                published.value = true
                Handler(Looper.getMainLooper()).postDelayed({
                    if (active.get() === grant) revoke(app)
                }, MessengerMediaGrant.LifetimeMs)
                context.startActivity(Intent.createChooser(send, null))
                true
            } catch (_: Exception) {
                if (active.get() === grant) revoke(app) else grant.close()
                false
            }
        }
    }
}

private enum class MediaShareWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Review("Review sharing", "确认分享", "Quèrèn fēnxiǎng"),
    Outside("Share outside Signal Grove?", "分享到 Signal Grove 外？", "Fēnxiǎng dào Signal Grove wài?"),
    Notice("The selected app can read the original file for up to one minute. It may keep or forward its own copy, even if you remove yours. No chat text is included.",
        "所选应用最多可读取原文件一分钟。即使你删除了副本，它仍可保存或转发自己的副本。不会分享聊天文字。",
        "Suǒ xuǎn yìngyòng zuìduō kě dúqǔ yuán wénjiàn yī fēnzhōng. Jíshǐ nǐ shānchúle fùběn, tā réng kě bǎocún huò zhuǎnfā zìjǐ de fùběn. Bù huì fēnxiǎng liáotiān wénzì."),
    Choose("Choose app", "选择应用", "Xuǎnzé yìngyòng"),
    Revoke("End temporary file access", "停止临时文件访问", "Tíngzhǐ línshí wénjiàn fǎngwèn"),
    Failed("Unable to share this file.", "无法分享此文件。", "Wúfǎ fēnxiǎng cǐ wénjiàn.")
}

@Composable
internal fun MessengerShareMedia(
    asset: CanonicalVerifiedCompletionMedia, expiresAt: Long, current: () -> Boolean
) {
    val context = LocalContext.current
    var review by remember(asset) { mutableStateOf(false) }
    var failed by remember(asset) { mutableStateOf(false) }
    TextButton({ if (current()) review = true }, Modifier.heightIn(min = 48.dp).testTag("messenger-media-share")) {
        Text(label(MediaShareWords.Review))
    }
    if (failed) Text(label(MediaShareWords.Failed))
    if (review) AlertDialog(
        onDismissRequest = { review = false },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(label(MediaShareWords.Outside)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(asset.offer.mimeType + " · " + Formatter.formatFileSize(context, asset.sizeBytes.toLong()))
                Text(label(MediaShareWords.Notice))
            }
        },
        confirmButton = {
            TextButton({
                if (review) {
                    review = false
                    failed = !MessengerMediaShareProvider.showChooser(context, asset, expiresAt, current)
                }
            }, Modifier.testTag("messenger-media-share-confirm")) { Text(label(MediaShareWords.Choose)) }
        },
        dismissButton = { TextButton({ review = false }) { Text(label(Words.Cancel)) } }
    )
}

@Composable
internal fun MessengerEndShare() {
    val context = LocalContext.current
    val sharing by MessengerMediaShareProvider.sharing.collectAsStateWithLifecycle()
    if (sharing) TextButton(
        { MessengerMediaShareProvider.revoke(context) },
        Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("messenger-media-revoke")
    ) { Text(label(MediaShareWords.Revoke)) }
}
