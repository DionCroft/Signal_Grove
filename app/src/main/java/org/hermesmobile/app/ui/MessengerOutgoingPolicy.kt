package org.hermesmobile.app.ui

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import org.hermesmobile.app.data.ImageDraft
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.network.SharedChatProtocol

/** No document name or device path is ever included in the remote prompt. */
internal object MessengerOutgoingPolicy {
    const val MaxDocumentBytes = 48 * 1024
    val documentTypes = listOf("text/*", "application/json", "application/xml", "application/markdown")

    private val binaryTypes = setOf(
        "application/pdf",
        "application/octet-stream",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "application/vnd.oasis.opendocument.text",
        "application/vnd.oasis.opendocument.spreadsheet",
        "application/vnd.oasis.opendocument.presentation"
    )

    fun acceptsBinary(type: String) = type.startsWith("audio/") || type.startsWith("video/") || type in binaryTypes

    fun acceptsDocument(type: String?) = type != null &&
        (type.startsWith("text/") || type in documentTypes)

    fun append(current: String, incoming: String): String? {
        if (!SharedChatProtocol.validPrompt(incoming)) return null
        val result = if (current.isEmpty()) incoming else current + "\n" + incoming
        return result.takeIf(SharedChatProtocol::validPrompt)
    }

    /** Buffered input is bounded even for providers with no trustworthy file length. */
    fun document(stream: InputStream): String {
        val bytes = ByteArrayOutputStream()
        val part = ByteArray(4096)
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val count = stream.read(part, 0, minOf(part.size, MaxDocumentBytes - bytes.size() + 1))
            if (count < 0) break
            require(count > 0 && bytes.size() + count <= MaxDocumentBytes)
            bytes.write(part, 0, count)
        }
        val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray()))
            .toString().removePrefix("\uFEFF")
        require(SharedChatProtocol.validPrompt(text))
        return text
    }
}

internal data class OutgoingDestination(
    val scope: String, val thread: String, val owner: ManagementTarget?, val home: String,
    val selection: CanonicalViewerSelection? = null
) {
    fun matches(scope: String, thread: String, owner: ManagementTarget?, home: String) =
        this.scope == scope && this.thread == thread && this.owner == owner && this.home == home

    fun accepts(pictures: ImageDraft?) = owner == null && pictures != null &&
        pictures.scope == scope && pictures.conversation == thread && pictures.refs.isNotEmpty()

    override fun toString() = "OutgoingDestination(redacted)"
}
