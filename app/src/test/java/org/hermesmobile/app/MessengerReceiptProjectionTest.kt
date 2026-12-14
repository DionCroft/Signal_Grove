package org.hermesmobile.app

import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.SharedAdmissionReference
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Test

class MessengerReceiptProjectionTest {
    private val live = SharedChatState(
        available = true, reply = "Answer", status = Words.SharedPromptCompleted,
        terminalAdmission = SharedAdmissionReference("receipt", 7)
    )
    private val owner = CanonicalFeedOwner(
        ManagementTarget("a".repeat(64), "https://fixture.invalid/", "fixture", "fixture · owner"),
        "b".repeat(64), "fixture-profile", "runtime", "test", 7
    )

    private fun row(role: String, text: String, display: String? = null) = buildJsonObject {
        put("row_kind", "message")
        put("role", role)
        put("text", text)
        if (display != null) put("display_content", display)
    }

    private fun read(vararg rows: JsonObject) = CanonicalTranscriptRead(page = CanonicalTranscriptPage.parse(
        buildJsonObject {
            put("session_id", owner.sessionId)
            put("rows", JsonArray(rows.toList()))
            put("next_cursor", JsonNull)
            put("reset", false)
        }, owner.sessionId, null, withDeliveryIdentity = true, playableMediaOwner = owner, privateNoteOwner = owner
    ))

    private val question = row("user", "Question")
    private val answer = row("assistant", "Answer")

    @Test fun incomingDeliveryAfterReplyNeverProjectsTheReceiptAgain() {
        val alert = buildJsonObject {
            put("row_kind", "message")
            put("role", "user")
            put("display_kind", "internal_notification")
            put("row_id", 3)
            put("text", "Voice note")
            put("delivery", buildJsonObject { put("kind", "scheduled"); put("id", "c".repeat(64)) })
            put("playable_media", buildJsonArray {
                add(buildJsonObject {
                    put("kind", "audio")
                    put("mime_type", "audio/wav")
                    put("size_bytes", 100)
                    put("id", "d".repeat(64))
                    put("sha256", "e".repeat(64))
                })
            })
        }
        val prior = messengerReplyRows(emptyList(), read(question, answer), live, following = true)
        assertEquals(listOf("Question", "Answer"), prior.map { it.text })
        repeat(2) {
            val rows = messengerReplyRows(prior, read(question, answer, alert), live, following = true)
            assertEquals(listOf("Question", "Answer", "Voice note"), rows.map { it.text })
            assertEquals("c".repeat(64), rows.last().delivery?.deliveryId)
            assertTrue(rows.last().incoming is MessengerIncoming.Live)
        }
    }

    @Test fun identicalRepliesKeepBothPositionsWhenAnotherMessageArrives() {
        val read = read(question, answer, row("user", "Again"), answer, row("user", "Next"))
        assertEquals(listOf("Question", "Answer", "Again", "Answer", "Next"),
            messengerReplyRows(emptyList(), read, live, following = true).map { it.text })
    }

    @Test fun receiptCannotOverrideDisplayRedactionOrReviveHiddenReplies() {
        val hidden = row("assistant", "Answer", "")
        val scrubbed = row("assistant", "Answer", "Public summary")
        val fallback = listOf(MessengerBubble(false, "Cached answer", null))
        assertTrue(messengerReplyRows(fallback, read(hidden), live, true).isEmpty())
        assertEquals(listOf("Question", "Public summary"),
            messengerReplyRows(fallback, read(question, scrubbed), live, true).map { it.text })
        assertEquals(listOf("Question"),
            messengerReplyRows(fallback, read(question, hidden), live, true).map { it.text })
    }

    @Test fun rawTextFallbackRequiresAnExplicitlyUnsupportedTranscriptAndCurrentCompletedReceipt() {
        val unsupported = CanonicalTranscriptRead(problem = Words.ViewerTranscriptUnsupported)
        assertEquals("Answer", messengerReplyRows(emptyList(), unsupported, live, true).single().text)
        assertTrue(messengerReplyRows(emptyList(), unsupported, live, false).isEmpty())
        for (other in listOf(
            live.copy(busy = true), live.copy(available = false), live.copy(terminalAdmission = null),
            live.copy(status = Words.SharedPromptEnded)
        )) assertTrue(messengerReplyRows(emptyList(), unsupported, other, true).isEmpty())
        for (read in listOf(
            CanonicalTranscriptRead(), unsupported.copy(older = true), unsupported.copy(reading = true),
            unsupported.copy(problem = Words.ViewerTranscriptUnavailable), unsupported.copy(problem = Words.ManagementExpired)
        )) assertTrue(messengerReplyRows(emptyList(), read, live, true).isEmpty())
    }
}
