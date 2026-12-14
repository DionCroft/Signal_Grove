package org.hermesmobile.app

import org.hermesmobile.app.data.Conversation
import org.hermesmobile.app.data.SessionOrigin
import org.hermesmobile.app.network.HistoryReadChanged
import org.hermesmobile.app.ui.MessengerHistoryIdentity
import org.hermesmobile.app.ui.canRegenerateApi
import org.hermesmobile.app.ui.checkTargetedEcho
import org.junit.Assert.*
import org.junit.Test

class IntegratedMessengerIdentityTest {
    private val chat = Conversation("key", "scope", "server-thread", transport = "runs",
        detailsJson = SessionOrigin.retain("", SessionOrigin.Api))

    @Test fun bothAppsRequireTheVerifiedRemoteIdAndProfileForTheSelectedRow() {
        val history = MessengerHistoryIdentity()
        assertFalse(history.accepts(chat, chat.key, chat.scope))
        history.confirm(chat)
        assertEquals(chat.key, history.key.value)
        assertTrue(history.accepts(chat, chat.key, chat.scope))
        assertFalse(history.accepts(chat.copy(remoteId = "another"), chat.key, chat.scope))
        assertFalse(history.accepts(chat.copy(scope = "other"), chat.key, "other"))
        assertFalse(history.accepts(chat, "other", chat.scope))
        assertFalse(history.accepts(null, chat.key, chat.scope))
        assertTrue(history.accepts(chat.copy(status = "completed", runId = "receipt"), chat.key, chat.scope))
        history.clear()
        assertTrue(history.key.value.isEmpty())
        assertFalse(history.accepts(chat, chat.key, chat.scope))
    }

    @Test fun activeUnknownAndSharedConversationsCannotBecomeWritableApiHistory() {
        val history = MessengerHistoryIdentity()
        for (row in listOf(chat.copy(status = "running"), chat.copy(status = "unknown"),
            chat.copy(status = "waiting_for_approval"), chat.copy(remoteId = ""),
            chat.copy(detailsJson = SessionOrigin.retain("", "desktop")))) {
            history.confirm(chat)
            assertFalse(history.accepts(row, row.key, row.scope))
            history.confirm(row)
            assertTrue(history.key.value.isEmpty())
        }
    }

    @Test fun newConversationNeedsARealConnectionAndNoStoredSelection() {
        val history = MessengerHistoryIdentity()
        assertTrue(history.accepts(null, "", chat.scope))
        assertFalse(history.accepts(chat, "", chat.scope))
        for (partition in listOf("", "unconfigured", "demo")) {
            assertFalse(history.accepts(null, "", partition))
            history.confirm(chat.copy(scope = partition))
            assertTrue(history.key.value.isEmpty())
        }
    }

    @Test fun targetedStreamsAndRunReceiptsRefuseWrongSessionBeforeSaving() {
        for (transport in listOf("session", "runs", "")) {
            val row = chat.copy(transport = transport)
            row.checkTargetedEcho("")
            row.checkTargetedEcho(chat.remoteId)
            assertThrows(HistoryReadChanged::class.java) { row.checkTargetedEcho("other-session") }
        }
    }

    @Test fun demoAndStatelessCompatibilityDontRequireRemoteEcho() {
        val compatibility = chat.copy(transport = "compat")
        compatibility.checkTargetedEcho("ephemeral")
        chat.copy(scope = "demo", transport = "demo").checkTargetedEcho("simulated")
        assertEquals("server-thread", compatibility.remoteId)
    }

    @Test fun regenerationNeedsBothCurrentIdentityAndSettledWork() {
        val history = MessengerHistoryIdentity()
        history.confirm(chat)
        fun mayRegenerate(candidate: Conversation) =
            history.accepts(candidate, chat.key, chat.scope) && canRegenerateApi(candidate, chat.key, chat.scope)
        assertTrue(mayRegenerate(chat.copy(status = "completed")))
        assertFalse(mayRegenerate(chat.copy(remoteId = "wrong")))
        assertFalse(mayRegenerate(chat.copy(status = "response_finished")))
        assertFalse(mayRegenerate(chat.copy(status = "idle", pendingKey = "pending")))
        history.clear()
        assertFalse(mayRegenerate(chat))
    }
}
