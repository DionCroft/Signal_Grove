package org.hermesmobile.app

import org.hermesmobile.app.data.*
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Test

class UnconfirmedMessengerTest {
    private val chat = Conversation("key", "account", "server-id", transport = "runs", status = "unknown",
        pendingKey = "original", detailsJson = SessionOrigin.retain("", SessionOrigin.Api))

    @Test fun onlyUnacknowledgedApiOperationsInTheSelectedAccountCanInspect() {
        fun allowed(row: Conversation) = row.canInspectUnconfirmed("key", "account")
        assertTrue(allowed(chat))
        assertTrue(allowed(chat.copy(status = "submitting")))
        for (other in listOf(chat.copy(key = "other"), chat.copy(scope = "other"), chat.copy(remoteId = ""),
                chat.copy(pendingKey = ""), chat.copy(runId = "later"), chat.copy(status = "completed"),
                chat.copy(transport = "compat"), chat.copy(detailsJson = SessionOrigin.retain("", "cli")))) {
            assertFalse(allowed(other))
        }
    }

    @Test fun reportedHistoryIsExactScopedBoundedTextWithoutToolActivity() {
        val rows = (1..13).map { RemoteMessage("user", "question $it", it.toLong()) } +
            listOf(RemoteMessage("assistant", "x".repeat(5000), 14), RemoteMessage("tool", "private", 15),
                RemoteMessage("system", "private", 16), RemoteMessage("assistant", "  ", 17))
        for (id in listOf("", "another")) {
            assertTrue(runCatching { chat.recentText(MessageHistory(id, rows)) }.isFailure)
        }
        val preview = chat.recentText(MessageHistory(chat.remoteId, rows))
        assertEquals(12, preview.size)
        assertEquals("x".repeat(2000), preview.first().text)
        assertTrue(preview.first().truncated)
        assertEquals("question 3", preview.last().text)
        assertTrue(preview.none { it.savedText || it.incoming != null || it.text == "private" })
    }
}
