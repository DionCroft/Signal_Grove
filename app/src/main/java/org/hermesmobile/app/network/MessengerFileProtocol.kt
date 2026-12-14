package org.hermesmobile.app.network

import java.io.Closeable
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** Bytes are owned by the foreground send, never the prompt receipt or Android saved state. */
internal class PrivateUpload(val name: String, val mime: String, val bytes: ByteArray) : Closeable {
    override fun close() = bytes.fill(0)
    override fun toString() = "PrivateUpload(redacted)"
}

internal class UploadedBatch internal constructor(val manifest: JsonArray) {
    override fun toString() = "UploadedBatch(redacted)"
}

internal object MessengerFileProtocol {
    const val Capability = "session-private-files-v1"
    const val Write = "prompt.files.write"
    const val Submit = "prompt.files.submit"
    val methods = setOf(Write, Submit)
    const val Chunk = 96 * 1024
    const val MaxNameBytes = 180
    private const val MiB = 1024 * 1024
    private const val Hex = "0123456789abcdef"

    internal fun hash(bytes: ByteArray): String = buildString {
        for (b in MessageDigest.getInstance("SHA-256").digest(bytes)) {
            append(Hex[(b.toInt() and 255) shr 4])
            append(Hex[b.toInt() and 15])
        }
    }

    fun valid(files: List<PrivateUpload>) = files.size in 1..3 &&
        files.sumOf { it.bytes.size.toLong() } <= 24L * MiB && files.all { file ->
            file.bytes.size in 1..(if (file.mime.startsWith("image/")) 8 else 16) * MiB &&
                file.name.isNotBlank() && file.name.toByteArray(Charsets.UTF_8).size <= MaxNameBytes &&
                file.name !in setOf(".", "..") && file.name.none { it.isISOControl() || it in "/\\:" } &&
                file.mime.matches(Regex("[a-z0-9.+-]+/[a-z0-9.+-]{1,100}"))
        }

    // Re-reviewing the same bytes resumes an uncommitted transfer. A transfer id is
    // never a capability. The gateway independently binds it to actor/profile/session.
    suspend fun upload(session: String, files: List<PrivateUpload>, progress: (Int, Int) -> Unit,
                       write: suspend (JsonObject) -> JsonObject): UploadedBatch {
        require(valid(files))
        val total = files.sumOf { it.bytes.size }
        val manifest = mutableListOf<JsonObject>()
        var done = 0
        progress(done, total)
        for ((index, file) in files.withIndex()) {
            val digest = withContext(Dispatchers.Default) { hash(file.bytes) }
            val id = hash(listOf(index, file.name, file.mime, digest).joinToString("\u0000").toByteArray(StandardCharsets.UTF_8))
            val metadata = buildJsonObject {
                put("file_id", id); put("name", file.name); put("mime", file.mime)
                put("sha256", digest); put("size", file.bytes.size); put("index", index)
            }
            var offset = 0
            while (offset < file.bytes.size) {
                currentCoroutineContext().ensureActive()
                val end = minOf(file.bytes.size, offset + Chunk)
                val encoded = withContext(Dispatchers.Default) {
                    val part = file.bytes.copyOfRange(offset, end)
                    try { Base64.getEncoder().encodeToString(part) } finally { part.fill(0) }
                }
                val ack = write(buildJsonObject {
                    put("session_id", session); put("file", metadata); put("offset", offset); put("data", encoded)
                })
                val next = (ack["next"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                if (ack.keys != setOf("session_id","file_id","next","verified") ||
                    ack["session_id"] != JsonPrimitive(session) || ack["file_id"] != JsonPrimitive(id) ||
                    next == null || next !in end..file.bytes.size ||
                    (next != file.bytes.size && next % Chunk != 0) ||
                    ack["verified"] != (if (next == file.bytes.size) JsonPrimitive(digest) else JsonNull))
                    throw GatewayProtocolException()
                offset = next
                progress(done + offset, total)
            }
            manifest.add(metadata)
            done += file.bytes.size
        }
        return UploadedBatch(JsonArray(manifest))
    }

    fun submit(session: String, id: String, text: String, batch: UploadedBatch): JsonObject {
        require(batch.manifest.size in 1..3 && (text.isEmpty() || SharedChatProtocol.validPrompt(text)))
        return buildJsonObject {
            put("session_id", session); put("submission_id", id); put("text", text); put("files", batch.manifest)
        }
    }
}
