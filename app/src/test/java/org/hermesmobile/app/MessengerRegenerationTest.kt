package org.hermesmobile.app

import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Test

class MessengerRegenerationTest {
    private val owner = CanonicalViewerFixtures.owner
    private val session = owner.sessionId
    private fun snapshot(running: Boolean = false) = CanonicalSessionSnapshot(owner, session, session,
        "fixture", CanonicalViewerFixtures.cursor, 1, 2, running, 2, true)
    private val sent = CanonicalTranscriptMessage(TranscriptRole.User, "Question\nsecond line", false)
    private val reply = CanonicalTranscriptMessage(TranscriptRole.Assistant, "First reply", false)
    private val page = CanonicalTranscriptPage(listOf(sent, reply), null, false)
    private val view = CanonicalViewerState(phase = CanonicalViewerPhase.Following, sessionId = session,
        workspaceSnapshot = snapshot(), transcript = CanonicalTranscriptRead(page))
    private val live = SharedChatState(available = true)

    @Test fun onlyCompleteSavedUserTextGetsAnotherAnswer() {
        val (question, answer) = liveBubbles(page)
        val prompt = checkNotNull(question.regenerationText())
        assertTrue(prompt.startsWith("Please give a fresh text answer"))
        assertTrue(prompt.endsWith("> Question\n> second line"))
        assertNull(answer.regenerationText())
        assertNull(MessengerBubble(true, "Pending echo", null).regenerationText())
        assertNull(MessengerBubble(true, "Preview", null, truncated = true, savedText = true).regenerationText())
        for (value in listOf(prompt, "   /reset", "!go", "\u0000", " ", "a".repeat(16000))) {
            assertNull(MessengerBubble(true, value, null, savedText = true).regenerationText())
        }
        assertEquals(listOf(sent, reply), page.messages)
        assertFalse(question.toString().contains("Question"))
    }

    @Test fun apiRequiresTheOriginalChatAndASettledRequest() {
        val c = Conversation("key", "server", "one", status = "completed", pendingKey = "old-key")
        assertTrue(canRegenerateApi(c, "key", "server"))
        assertFalse(canRegenerateApi(c, "different", "server"))
        assertFalse(canRegenerateApi(c, "key", "changed"))
        assertFalse(canRegenerateApi(c.copy(detailsJson = SessionOrigin.retain("", "desktop")), "key", "server"))
        for (state in RunStates.active + RunStates.responseEnded + setOf("unknown", "idle")) {
            assertFalse(canRegenerateApi(c.copy(status = state), "key", "server"))
        }
        val row = ChatMessage("one", "key", "user", "Question")
        fun allowed(message: ChatMessage) = storedBubbles("key", listOf(message)).single().regenerationText() != null
        assertTrue(allowed(row))
        assertFalse(allowed(row.copy(imagesJson = "[{}]")))
        assertFalse(allowed(row.copy(status = "sending")))
        assertFalse(allowed(row.copy(role = "assistant")))
    }

    @Test fun liveChatMustHaveCurrentHistoryAndNoConflictingWork() {
        assertTrue(canRegenerateShared(view, live, session))
        assertTrue(canRegenerateShared(view, live.copy(status = Words.SharedPromptEnded), session))
        assertFalse(canRegenerateShared(view, live, "another"))
        val blocked = listOf(view.copy(phase = CanonicalViewerPhase.Held), view.copy(workspaceChanging = true),
            view.copy(workspaceSnapshot = null), view.copy(workspaceSnapshot = snapshot(true)),
            view.copy(transcript = CanonicalTranscriptRead()), view.copy(transcript = CanonicalTranscriptRead(page, older = true)),
            view.copy(transcript = CanonicalTranscriptRead(page, reading = true)),
            view.copy(transcript = CanonicalTranscriptRead(page, problem = Words.HistoryChanged)),
            view.copy(transcript = CanonicalTranscriptRead(CanonicalTranscriptPage(listOf(sent,
                CanonicalTranscriptMessage(TranscriptRole.Assistant, "[unknown · job fixture]", false)), null, false))))
        blocked.forEach { assertFalse(canRegenerateShared(it, live, session)) }
        val approval = SharedApproval("fixture", 4, "tool", "description", setOf("once", "deny"))
        listOf(live.copy(busy = true), live.copy(available = false), live.copy(checking = true),
            live.copy(pending = SharedChatPending("key", null, null)), live.copy(uploadPercent = 5),
            live.copy(status = Words.SharedPromptUnknown), live.copy(status = Words.SharedReceiptUnavailable),
            live.copy(approvals = listOf(approval))).forEach { assertFalse(canRegenerateShared(view, it, session)) }
        for (status in SharedPromptStatus.entries) {
            val activity = SharedChatActivityView(SharedAdmissionReference("known", 1), false,
                SharedAdmissionActivityVersion.V2, status = status)
            assertEquals(status == SharedPromptStatus.Terminal,
                canRegenerateShared(view, live.copy(activity = activity), session))
        }
    }

    @Test fun dispatcherHintsDistinguishOnlyRecognizedReplies() {
        val failure = "[failed · job fixture]\nDispatch RuntimeError. No automatic replay or cloud fallback."
        val missing = "[needs_input · job fixture]\nRequested model remained unavailable for ten minutes."
        assertEquals(RegenerateWords.Failed, MessengerBubble(false, failure, null).dispatchNotice())
        assertEquals(RegenerateWords.Model, MessengerBubble(false, missing, null).dispatchNotice())
        assertNull(MessengerBubble(true, failure, null).dispatchNotice())
        assertNull(MessengerBubble(false, "A RuntimeError could have many causes", null).dispatchNotice())
    }
}
