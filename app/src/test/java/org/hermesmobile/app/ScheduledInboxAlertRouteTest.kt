package org.hermesmobile.app

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.hermesmobile.app.background.ScheduledInboxAlertKey
import org.hermesmobile.app.data.CanonicalCompletionMedia
import org.hermesmobile.app.data.CanonicalFeedOwner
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

    @Test fun savedAlertExposesOnlyTheMatchingCurrentPageOfferForItsExactOwnerAndDelivery() {
        val current = picture(fixture.owner, notice.deliveryId)
        val sameWireNewPage = picture(fixture.owner, notice.deliveryId)
        val neighboringId = "d".repeat(64)
        val neighboringOffer = picture(fixture.owner, neighboringId)
        val wrongOwner = picture(fixture.owner.copy(sessionId = "other-session"), notice.deliveryId)
        val newest = CanonicalTranscriptPage(
            listOf(CanonicalTranscriptMessage(TranscriptRole.Activity, "Newer activity", false, neighboringId,
                completionMedia = listOf(neighboringOffer))), "older-page", true
        )
        val exactPage = CanonicalTranscriptPage(
            newest.messages + CanonicalTranscriptMessage(TranscriptRole.Activity, "Exact scheduled note", false,
                notice.deliveryId, completionMedia = listOf(current, wrongOwner)), null, false
        )
        val openedNewest = OpenedScheduledInboxAlert(fixture.owner, notice, newest)
        assertFalse(openedNewest.exposes(current))
        assertFalse(openedNewest.exposes(neighboringOffer))

        val opened = OpenedScheduledInboxAlert(fixture.owner, notice, exactPage)
        assertTrue(opened.exposes(current))
        assertFalse(opened.exposes(neighboringOffer))
        assertFalse(opened.exposes(sameWireNewPage))
        assertFalse(opened.exposes(wrongOwner))
    }

    private fun picture(owner: CanonicalFeedOwner, deliveryId: String): CanonicalCompletionMedia =
        CanonicalCompletionMedia.offersForRow(owner, buildJsonObject {
            put("row_kind", "message")
            put("role", "user")
            put("row_id", 1)
            put("display_kind", "internal_notification")
            put("delivery", buildJsonObject { put("kind", "scheduled"); put("id", deliveryId) })
            put("scheduled_images", buildJsonArray {
                add(buildJsonObject {
                    put("kind", "image")
                    put("mime_type", "image/png")
                    put("id", "f".repeat(64))
                    put("size_bytes", 1024)
                    put("sha256", "3".repeat(64))
                })
            })
        }, deliveryId, includePictures = true).single()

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
