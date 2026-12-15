package org.hermesmobile.app.ui

import org.hermesmobile.app.data.*

internal fun messengerSearch(rows: List<Conversation>, input: String): List<Conversation> {
    val query = input.trim()
    return rows.filter { !it.hidden && (query.isEmpty() || it.title.contains(query, ignoreCase = true) ||
        it.remoteId.contains(query, ignoreCase = true) || SessionOrigin.source(it).contains(query, ignoreCase = true)) }
}

internal fun canContinueShared(chat: Conversation) = SessionOrigin.readOnly(chat) &&
    chat.remoteId.isNotBlank() && chat.transport != "compat" && SessionOrigin.source(chat) != SessionOrigin.Unknown

// Opening a session can block other chats on that profile. Only the exact signed-in owner
// may inspect an unknown opening here. Prompt delivery has its own receipt workflow.
internal fun messengerOpeningToReview(
    selection: CanonicalViewerSelection, receipts: List<ManagementOperation>
): ManagementOperation? {
    val owner = selection.target
    return receipts.firstOrNull { row ->
        row.action == CanonicalResumeAction.Id && row.state == "unknown" && row.target.isNotBlank() &&
            selection.home.isNotBlank() && row.projectHome == selection.home &&
            row.resourceScope == owner.resourceScope && row.apiScope == owner.apiScope &&
            row.url == owner.url && row.profile == owner.profile && row.actor == owner.actor
    }
}

internal fun messengerDraftKey(scope: String, chat: String, selection: CanonicalViewerSelection? = null): String {
    val pieces = if (selection == null) listOf("api", scope, chat)
    else {
        require(selection.target.apiScope == scope && selection.sessionId == chat)
        listOf("shared", scope, selection.target.url, selection.target.actor, selection.target.profile, selection.home, chat)
    }
    return pieces.joinToString("") { "${it.length}:$it" }
}

/**
 * Only remember a user's explicit reconnect choice for the lifetime of this open thread.
 * Each attach still gets a new inventory review and server-side fingerprint check.
 * Changes in message count and running status are expected between connections.
 */
internal class MessengerResume(private val previous: CanonicalResumeReview) {
    fun matches(next: CanonicalResumeReview): Boolean {
        val prior = previous.row
        val row = next.row
        // Stock hosts can still be opened explicitly. Do not silently invoke opening hooks
        // when an alias or lineage change races the reattachment.
        return CanonicalSessionProtocol.ExactReconnectCapability in next.expected.binding.capabilities &&
            previous.expected.binding.sameAuthority(next.expected.binding) &&
            previous.expected.scope == next.expected.scope &&
            prior.sessionId == row.sessionId && prior.id == row.id && prior.resolvedId == row.resolvedId &&
            (row.resolvedId == null || row.resolvedId == row.sessionId) &&
            prior.startedAt == row.startedAt && prior.source == row.source && prior.model == row.model && prior.title == row.title
    }

    override fun toString() = "MessengerResume(redacted)"
}

internal fun canSendMessengerApi(chat: Conversation?, selected: String, scope: String): Boolean =
    if (selected.isBlank()) chat == null
    else chat != null && chat.key == selected && chat.scope == scope && !SessionOrigin.readOnly(chat) &&
        (chat.status == "idle" || chat.status in RunStates.terminal)

/** Missing legacy echoes are allowed only for an already targeted request. Never switch sessions. */
internal fun requireMessengerEcho(expectedSession: String, returnedSession: String) {
    if (returnedSession.isNotBlank() && returnedSession != expectedSession)
        throw org.hermesmobile.app.network.HistoryReadChanged()
}

internal class MessengerBubble(val fromPhone: Boolean, val text: String, val time: Long?, val truncated: Boolean = false, val incoming: MessengerIncoming? = null,
    val delivery: org.hermesmobile.app.data.CanonicalTranscriptMessage? = null,
    val savedText: Boolean = false) {
    override fun toString() = "MessengerBubble(redacted)"
}

internal fun storedBubbles(selected: String, messages: List<ChatMessage>) = messages.mapNotNull { message ->
    if (selected.isBlank() || message.sessionKey != selected ||
        message.role !in setOf("user", "assistant", HermesActivityChatRole)) return@mapNotNull null
    val incoming = messengerStoredIncoming(message)
    if (message.content.isBlank() && incoming == null) return@mapNotNull null
    MessengerBubble(message.role == "user", message.content, message.timestamp.takeIf { it >= 1_000_000_000_000L }, incoming = incoming,
        savedText = message.role == "user" && message.status == "completed" &&
            (message.imagesJson.isBlank() || message.imagesJson == "[]"))
}

/**
 * The receipt's final_response has no row ID or display override. A transcript, including an
 * intentionally empty page, is authoritative. Never append old receipt text after a newer
 * delivery, or compare text to decide whether two distinct replies are the same message.
 */
internal fun messengerReplyRows(
    stored: List<MessengerBubble>, read: CanonicalTranscriptRead, live: SharedChatState, following: Boolean
): List<MessengerBubble> {
    if (!following) return stored
    read.page?.let { return liveBubbles(it) }
    if (live.unsavedReply != null || read.problem != Words.ViewerTranscriptUnsupported || read.reading || read.older ||
        !live.available || live.busy || live.pending != null || live.terminalAdmission == null ||
        live.status != Words.SharedPromptCompleted || live.reply.isBlank()) return stored
    return stored + MessengerBubble(false, live.reply, live.timing?.endedAt, live.replyTruncated)
}

internal fun liveBubbles(page: CanonicalTranscriptPage) = page.messages.map { message ->
    MessengerBubble(message.role == TranscriptRole.User, message.text, message.timestampMillis, message.truncated, messengerLiveIncoming(message),
        message.takeIf { it.role == TranscriptRole.Activity && it.deliveryId != null },
        savedText = message.role == TranscriptRole.User && message.images.isEmpty() && message.completionMedia.isEmpty())
}
