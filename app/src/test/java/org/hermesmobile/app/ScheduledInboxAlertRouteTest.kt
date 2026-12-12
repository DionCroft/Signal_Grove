package org.hermesmobile.app

import org.hermesmobile.app.background.ScheduledInboxAlertKey
import org.hermesmobile.app.data.CanonicalInboxNotice
import org.hermesmobile.app.data.CanonicalReviewChanged
import org.hermesmobile.app.data.CanonicalTranscriptMessage
import org.hermesmobile.app.data.CanonicalTranscriptPage
import org.hermesmobile.app.data.OpenedScheduledInboxAlert
import org.hermesmobile.app.data.TranscriptRole
import org.hermesmobile.app.network.ManagementClient
import org.hermesmobile.app.network.ManagementTokens
import org.hermesmobile.app.ui.CanonicalViewerAccess
import org.hermesmobile.app.ui.ScheduledInboxAlertView
import org.junit.Assert.*
import org.junit.Test

class ScheduledInboxAlertRouteTest {
    private val fixture = CanonicalViewerFixtures
    private val hint = checkNotNull(ScheduledInboxAlertKey.parse("1".repeat(64)))
    private val notice = CanonicalInboxNotice(hint.value, fixture.owner.sessionId,
        "a".repeat(64), 3, 8, posted = true, seen = false)
    private val exactNote = CanonicalTranscriptMessage(TranscriptRole.Activity, "Scheduled fixture", false, notice.deliveryId)
    private val page = CanonicalTranscriptPage(listOf(exactNote), null, true)
    private val api = ManagementClient(fixture.target.url, debugHttp = false)
    private val verified = CanonicalViewerAccess(fixture.target, fixture.home, 2, api, fixture.tokens)

    @Test fun verifiedOpaqueNoticeProvidesOnlyItsExactConversationAndExplicitReviewSelection() {
        val opened = OpenedScheduledInboxAlert(fixture.owner, notice, page)
        val view = ScheduledInboxAlertView.verify(hint, verified, verified, opened)
        assertSame(page, view.opened.page)
        assertSame(exactNote, view.opened.page.messages.single())
        assertTrue(view.current(fixture.target.apiScope, verified))
        val selection = checkNotNull(view.selection(fixture.target.apiScope, verified))
        assertEquals(fixture.owner.sessionId, selection.sessionId)
        assertEquals(fixture.target, selection.target)
        assertEquals(verified.generation, selection.contextGeneration)
        assertNull(selection.approval)
        assertNull(view.selection("c".repeat(64), verified))
    }

    @Test fun mismatchingNoticesOwnersAndChangedVerificationAreRejected() {
        val exact = OpenedScheduledInboxAlert(fixture.owner, notice, page)
        val wrong = listOf(
            OpenedScheduledInboxAlert(fixture.owner.copy(sessionId = "foreign"), notice, page),
            OpenedScheduledInboxAlert(fixture.owner.copy(homeId = "e".repeat(64)), notice, page),
            OpenedScheduledInboxAlert(fixture.owner.copy(target = fixture.target.copy(actor = "other")), notice, page),
            OpenedScheduledInboxAlert(fixture.owner, notice.copy(noticeId = "2".repeat(64)), page)
        )
        wrong.forEach {
            assertTrue(runCatching { ScheduledInboxAlertView.verify(hint, verified, verified, it) }
                .exceptionOrNull() is CanonicalReviewChanged)
        }
        val oldTokens = fixture.tokens
        val renewed = ManagementTokens(oldTokens.access, oldTokens.refresh, oldTokens.provider, oldTokens.userId, oldTokens.expiresAt)
        val changed = listOf(
            null,
            CanonicalViewerAccess(fixture.target, fixture.home, 3, api, oldTokens),
            CanonicalViewerAccess(fixture.target, fixture.home, 2, api, renewed)
        )
        val view = ScheduledInboxAlertView.verify(hint, verified, verified, exact)
        changed.forEach {
            assertNull(view.selection(fixture.target.apiScope, it))
            assertTrue(runCatching { ScheduledInboxAlertView.verify(hint, verified, it, exact) }
                .exceptionOrNull() is CanonicalReviewChanged)
        }
    }
}
