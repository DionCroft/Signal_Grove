package org.hermesmobile.app.ui

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.hermesmobile.app.data.CanonicalFeedEvent
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.data.SharedChatPending

internal enum class ReplyStorageWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Unsaved("Hermes couldn’t save a reply", "Hermes 未能保存回复", "Hermes wèi néng bǎocún huífù"),
    Caution(
        "Hermes reported a save failure. This reply may be missing from history. Check before sending again.",
        "Hermes 报告保存失败。历史记录中可能没有这条回复。请先核对，再决定是否重发。",
        "Hermes bàogào bǎocún shībài. Lìshǐ jìlù zhōng kěnéng méiyǒu zhè tiáo huífù. Qǐng xiān héduì, zài juédìng shìfǒu chóngfā."
    ),
    Temporary("Temporary reply on this phone", "本机上的临时回复", "Běnjī shàng de línshí huífù")
}

/**
 * An explicit storage warning belongs to one admission. It neither settles the request nor
 * identifies a stored row. Retain only the public live preview in this reader's memory.
 */
internal class UnsavedReply private constructor(
    val owner: CanonicalFeedOwner,
    val admissionId: String,
    val text: String,
    val truncated: Boolean
) {
    override fun toString() = "UnsavedReply(redacted)"

    companion object {
        fun read(owner: CanonicalFeedOwner, event: CanonicalFeedEvent): UnsavedReply? {
            val payload = event.payload
            val reason = payload["unsaved"] as? JsonPrimitive ?: return null
            if (!reason.isString || reason.content.isBlank()) return null
            val id = (event.completedAdmission() as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?.takeIf { it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) } ?: return null
            val visible = when {
                payload["display_kind"] == JsonPrimitive("hidden") -> null
                "display_content" in payload -> payload["display_content"]
                payload["response_transformed"] == JsonPrimitive(true) -> null
                else -> payload["text"]
            }
            val body = (visible as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                .filter { it == '\n' || it == '\t' || !it.isISOControl() }
            val preview = body.take(32_768).trimEnd { Character.isHighSurrogate(it) }
            return UnsavedReply(owner, id, preview, preview.length < body.length)
        }
    }
}

/** A completion can arrive during submission, before the receipt RPC identifies the admission. */
internal class ReplyStorageWarnings {
    private val early = linkedMapOf<String, UnsavedReply>()
    private var retained: UnsavedReply? = null

    fun attach(owner: CanonicalFeedOwner, pending: SharedChatPending?): UnsavedReply? {
        early.clear()
        val previous = retained?.takeIf { it.owner == owner && (pending == null || it.admissionId == pending.admissionId) }
        retained = null
        if (previous != null) early[previous.admissionId] = previous
        return previous
    }

    fun hold(reply: UnsavedReply?) {
        early.clear()
        retained = reply
    }

    fun remember(owner: CanonicalFeedOwner, event: CanonicalFeedEvent, state: SharedChatState) {
        if (event.type != "message.complete") return
        val expected = state.pending?.admissionId ?: state.terminalAdmission?.id
        if (expected == null && state.pending == null && state.status != SharedSendWords.AwaitingConfirmation) return
        val reply = UnsavedReply.read(owner, event) ?: return
        if (expected != null && expected != reply.admissionId) return
        val key = (event.payload["persisted_turn"] as? JsonObject)?.get("submission_id")
        if (state.pending != null && key != null && key != JsonNull && key != JsonPrimitive(state.pending.key)) return
        early[reply.admissionId] = reply
        if (early.size > 4) early.remove(early.keys.first())
    }

    fun forAdmission(id: String?): UnsavedReply? = id?.let { early[it] }
}
