package org.hermesmobile.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UnsavedReplyTest {
    private val owner = CanonicalViewerFixtures.owner
    private fun complete(
        stamp: String? = "turn-a", body: String? = null, cause: JsonElement = JsonPrimitive("disk"),
        text: String = "Visible reply", display: String? = null, seq: Long = 5
    ) = CanonicalFeedEvent.parse(buildJsonObject {
        put("type", "message.complete")
        put("seq", seq)
        put("session_id", owner.sessionId)
        put("authority_epoch", owner.authorityEpoch)
        put("replay_epoch", "ring")
        if (stamp != null) put("admission_id", stamp)
        put("payload", buildJsonObject {
            if (body != null) put("admission_id", body)
            put("text", text)
            put("unsaved", cause)
            put("reasoning", "Never show this")
            put("warning", "Private storage diagnostic")
            if (display != null) put("display_content", display)
            put("persisted_turn", buildJsonObject { put("submission_id", "send-id") })
        })
    }, owner, CanonicalViewerFixtures.cursor, 262_144)

    private class Link(owner: CanonicalFeedOwner, val beforeAck: () -> Unit = {}) : CanonicalViewerLink {
        override val attachment = CanonicalGatewayChannel.Attachment(
            CanonicalSessionSnapshot(owner, owner.sessionId, owner.sessionId, "subscription",
                CanonicalViewerFixtures.cursor, 2, 3, false, 2, true),
            CanonicalViewerFixtures.delivery()
        )
        override val receipt = CanonicalViewerFixtures.receipt()
        override val sharedChatAvailable = true
        override fun observations() = emptyFlow<CanonicalFeedDelivery>()
        override suspend fun heartbeat() = Unit
        override fun close() = Unit
        var sends = 0
        var reads = 0
        var pending: SharedChatPending? = null
        val release = CompletableDeferred<Unit>()
        override suspend fun pendingPrompt() = pending
        override suspend fun sendPrompt(text: String, onClaimed: suspend () -> Unit): SharedPromptReceipt {
            onClaimed()
            sends++
            beforeAck()
            pending = SharedChatPending("send-id", "turn-a", 9)
            return SharedPromptReceipt("turn-a", 9, SharedPromptStatus.Started, null)
        }
        override suspend fun checkPrompt(pending: SharedChatPending): SharedPromptReceipt {
            reads++
            release.await()
            this.pending = null
            return SharedPromptReceipt("turn-a", 9, SharedPromptStatus.Terminal, "completed", "Raw receipt")
        }
    }

    @Test fun storageWarningSurvivesSameOwnerReconnectWithoutInventingAHistoryRowOrResending() = runTest {
        val controller = SharedChatController(this, { _, _ -> })
        val first = Link(owner) { controller.apply(listOf(complete())) }
        val next = Link(owner)
        try {
            controller.attach(first) { true }
            controller.start()
            controller.edit("One request")
            controller.send()
            runCurrent()
            val inFlight = controller.state.value
            assertNotNull(inFlight.pending)
            assertNull(inFlight.terminalAdmission)
            assertEquals(Words.SharedPromptStarted, inFlight.status)
            assertEquals("Visible reply", inFlight.unsavedReply?.text)
            first.release.complete(Unit)
            runCurrent()
            val done = controller.state.value
            assertNull(done.pending)
            assertEquals(SharedAdmissionReference("turn-a", 9), done.terminalAdmission)
            assertEquals("Visible reply", done.unsavedReply?.text)
            val transcript = CanonicalTranscriptRead(CanonicalTranscriptPage(emptyList(), null, false))
            val view = CanonicalViewerState(phase = CanonicalViewerPhase.Following, sessionId = owner.sessionId,
                workspaceSnapshot = first.attachment.snapshot, transcript = transcript)
            assertTrue(canRegenerateShared(view, done.copy(unsavedReply = null), owner.sessionId))
            assertFalse(canRegenerateShared(view, done, owner.sessionId))
            for (read in listOf(transcript, CanonicalTranscriptRead(problem = Words.ViewerTranscriptUnsupported),
                CanonicalTranscriptRead(problem = Words.ViewerTranscriptUnavailable))) {
                assertTrue(messengerReplyRows(emptyList(), read, done, true).isEmpty())
            }
            controller.close(retainActivity = true)
            controller.attach(next) { true }
            controller.start()
            runCurrent()
            assertEquals("Visible reply", controller.state.value.unsavedReply?.text)
            assertEquals(1, first.sends + next.sends)
            assertEquals(1, first.reads + next.reads)
            controller.close(retainActivity = true)
            controller.attach(Link(owner.copy(authorityEpoch = owner.authorityEpoch + 1))) { true }
            assertNull(controller.state.value.unsavedReply)
        } finally { controller.close() }
    }

    @Test fun lateFailureMatchesOnlyThisTurnAndOrdinaryCloseDropsTheTemporaryCopy() = runTest {
        val controller = SharedChatController(this, { _, _ -> })
        val link = Link(owner)
        try {
            controller.attach(link) { true }
            controller.start()
            controller.edit("One request")
            link.release.complete(Unit)
            controller.send()
            runCurrent()
            controller.apply(listOf(complete("other"), complete("turn-a", "other", seq = 6)))
            assertNull(controller.state.value.unsavedReply)
            controller.apply(listOf(complete(seq = 7, display = "Safe preview")))
            assertEquals("Safe preview", controller.state.value.unsavedReply?.text)
            assertNull(controller.state.value.pending)
            controller.close()
            controller.attach(link) { true }
            assertNull(controller.state.value.unsavedReply)
            assertEquals(1, link.sends)
        } finally { controller.close() }
    }

    @Test fun onlyExplicitStorageFailureExposesBoundedPublicText() {
        for (invalid in listOf(JsonNull, JsonPrimitive(""), JsonPrimitive(true), JsonPrimitive(1))) {
            assertNull(UnsavedReply.read(owner, complete(cause = invalid)))
        }
        assertNull(UnsavedReply.read(owner, complete(null)))
        assertNull(UnsavedReply.read(owner, complete("one", "two")))
        assertEquals("", UnsavedReply.read(owner, complete(display = ""))?.text)
        val result = checkNotNull(UnsavedReply.read(owner, complete(text = "x\u0000" + "a".repeat(32_766) + "\uD83D\uDE03")))
        assertEquals("x" + "a".repeat(32_766), result.text)
        assertTrue(result.truncated)
        assertEquals("UnsavedReply(redacted)", result.toString())
    }

    @Test fun recoveryAcceptsMatchingEnvelopeOrPayloadAndRefusesAmbiguity() {
        fun lookup(event: CanonicalFeedEvent) =
            SharedChatProtocol.recoveryReference(owner, "send-id", replay = listOf(event))
        for (event in listOf(complete(), complete(null, "turn-a"), complete(body = "turn-a"))) {
            assertEquals("turn-a", lookup(event)?.admissionId)
        }
        assertTrue(runCatching { lookup(complete("one", "two")) }.exceptionOrNull() is GatewayProtocolException)
        assertNull(SharedChatProtocol.recoveryReference(owner, "other-send", replay = listOf(complete())))
    }
}
