package org.hermesmobile.app

import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.CanonicalRuntimeBinding
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Test

class MessengerHeldDraftTest {
    private val target = ManagementTarget("a".repeat(64), "https://fixture.invalid/", "default", "owner")
    private val selection = CanonicalViewerSelection(target, "home", 7, "history")
    private val binding = CanonicalRuntimeBinding(target, selection.home, "profile", "runtime", 1)
    private fun row(resolved: String? = "history") = CanonicalStoredSession(
        "history", "history", resolved, "Chat", "cli", null, 10, null, false, "fingerprint"
    )
    private fun inventory(vararg rows: CanonicalStoredSession) = CanonicalSessionInventory(binding, rows.toList())
    private val held = CanonicalViewerState(
        phase = CanonicalViewerPhase.Held, sessionId = selection.sessionId,
        inventory = inventory(row()), error = ChatInUse
    )

    @Test fun draftsRequireAnExplicitDesktopRefusalAndOneMatchingSession() {
        assertTrue(canDraftDuringWriterHold(held, selection))
        assertTrue(canDraftDuringWriterHold(held.copy(inventory = inventory(row(null))), selection))
        for (state in listOf(
            held.copy(phase = CanonicalViewerPhase.Following), held.copy(phase = CanonicalViewerPhase.Opening),
            held.copy(error = Words.ViewerHeld), held.copy(error = Words.ManagementReviewChanged),
            held.copy(inventory = null), held.copy(inventory = inventory()),
            held.copy(inventory = inventory(row(), row())), held.copy(inventory = inventory(row("alias")))
        )) assertFalse(canDraftDuringWriterHold(state, selection))
    }

    @Test fun differentConversationOrAuthorityCannotUseTheOldHold() {
        for (other in listOf(
            selection.copy(sessionId = "other"), selection.copy(home = "different"),
            selection.copy(target = target.copy(actor = "different")), selection.copy(target = target.copy(profile = "other")),
            selection.copy(target = target.copy(apiScope = "b".repeat(64))),
            selection.copy(target = target.copy(url = "https://other.invalid/"))
        )) assertFalse(canDraftDuringWriterHold(held, other))
    }
}
