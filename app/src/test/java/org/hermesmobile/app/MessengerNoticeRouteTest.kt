package org.hermesmobile.app

import org.hermesmobile.app.data.Conversation
import org.hermesmobile.app.data.SessionOrigin
import org.hermesmobile.app.ui.CanonicalViewerSelection
import org.hermesmobile.app.ui.MessengerNoticeRoute
import org.junit.Assert.*
import org.junit.Test

class MessengerNoticeRouteTest {
    private val owner = CanonicalViewerFixtures.owner
    private val scope = owner.target.apiScope
    private val selected = CanonicalViewerSelection(owner.target, owner.homeId, 99, owner.sessionId)
    private val chat = Conversation("exact-local-key", scope, owner.sessionId, "Same title",
        detailsJson = SessionOrigin.retain("", "cli"))
    private val other = chat.copy(key = "other-key", remoteId = "other-session")
    private val rows = listOf(other, chat)
    private fun prepare(items: List<Conversation>) = MessengerNoticeRoute.prepare(selected, scope, 7, other.key, items)

    @Test fun exactVerifiedChatIgnoresOrderingAndDistinguishesRowsWithIdenticalTitles() {
        val route = checkNotNull(prepare(rows))
        assertEquals(chat.key, route.key)
        assertTrue(route.current(scope, 7, selected, other.key, rows.reversed()))
        assertFalse(route.toString().contains(chat.key))
        assertFalse(route.toString().contains(owner.sessionId))
        assertTrue(route.current(scope, 7, selected, other.key, listOf(chat.copy(title = "Renamed"))))
        assertFalse(route.current(scope, 7, selected, other.key, listOf(chat.copy(key = "replacement"))))
    }

    @Test fun aliasesOtherScopesConflictsAndUnsettledActionsCannotSelectAPhoneRow() {
        for (changed in listOf(chat.copy(hidden = true), chat.copy(scope = "other"), chat.copy(transport = "compat"),
            chat.copy(key = ""), chat.copy(detailsJson = ""), chat.copy(detailsJson = SessionOrigin.retain("", "api_server")),
            chat.copy(status = "submitting"), chat.copy(status = "unknown"), other)) assertNull(prepare(listOf(changed)))
        assertNull(prepare(rows + chat.copy(key = "duplicate")))
        assertNull(prepare(emptyList()))
        assertNull(MessengerNoticeRoute.prepare(selected.copy(target = selected.target.copy(url = "http://fixture/")),
            scope, 7, other.key, rows))
    }

    @Test fun navigationRechecksTheLoginConnectionAndInterveningSelection() {
        val route = checkNotNull(prepare(rows))
        for (changed in listOf(null, selected.copy(contextGeneration = 100), selected.copy(home = "changed"),
            selected.copy(target = selected.target.copy(profile = "other")),
            selected.copy(target = selected.target.copy(actor = "other")), selected.copy(sessionId = other.remoteId)))
            assertFalse(route.current(scope, 7, changed, other.key, rows))
        assertFalse(route.current(scope, 8, selected, other.key, rows))
        assertFalse(route.current("other", 7, selected, other.key, rows))
        assertFalse(route.current(scope, 7, selected, "third-chat", rows))
    }
}
