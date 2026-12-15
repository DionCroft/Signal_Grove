package org.hermesmobile.app

import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Test

/** The owner retains chunks only. A second review is required even when its first ACK was lost. */
class MessengerTransferRecoveryTest {
    private val chunk = MessengerFileProtocol.Chunk
    private val bytes = ByteArray(chunk * 2 + 19) { (it % 97 + 32).toByte() }
    private fun reviewed() = PrivateUpload("report.txt", "text/plain", bytes.copyOf())

    private inner class Transfer : CanonicalViewerLink {
        private val owner = CanonicalFeedOwner(
            ManagementTarget("a".repeat(64), "https://fixture.invalid/", "default", "owner"),
            "b".repeat(64), "/fixture/default", "runtime", "chat", 7
        )
        private val cursor = CanonicalReplayCursor("ring", 0)
        override val attachment = CanonicalGatewayChannel.Attachment(
            CanonicalSessionSnapshot(owner, "chat", "chat", "subscription", cursor, 1, 3, false, 0, true),
            CanonicalFeedDelivery(CanonicalFeedStatus(CanonicalFeedPhase.Following, cursor, null, 0), emptyList())
        )
        override val receipt: ManagementOperation get() = error("Unexpected management action")
        override val sharedChatAvailable = true
        override val privateFilesAvailable = true
        override fun observations() = emptyFlow<CanonicalFeedDelivery>()
        override suspend fun heartbeat() = Unit
        override fun close() = Unit
        val stopped = CompletableDeferred<Unit>()
        val offsets = mutableListOf<Int>()
        val ids = mutableSetOf<String>()
        var submissions = 0
        var corrupt = false
        var onStaged: () -> Unit = {}
        private var saved = 0
        override suspend fun stageFiles(files: List<PrivateUpload>, progress: (Int, Int) -> Unit): UploadedBatch {
            val batch = MessengerFileProtocol.upload(owner.sessionId, files, progress) { request ->
                val offset = request.getValue("offset").jsonPrimitive.int
                val meta = request.getValue("file").jsonObject
                val id = meta.getValue("file_id").jsonPrimitive.content
                ids.add(id)
                offsets.add(offset)
                val part = Base64.getDecoder().decode(request.getValue("data").jsonPrimitive.content)
                assertTrue(offset <= saved)
                assertArrayEquals(bytes.copyOfRange(offset, offset + part.size), part)
                saved = maxOf(saved, offset + part.size)
                if (offsets.size == 2) {
                    stopped.complete(Unit)
                    awaitCancellation()
                }
                buildJsonObject {
                    put("session_id", owner.sessionId)
                    put("file_id", id)
                    put("next", saved)
                    put("verified", when {
                        saved < bytes.size -> JsonNull
                        corrupt -> JsonPrimitive("0".repeat(64))
                        else -> JsonPrimitive(MessengerFileProtocol.hash(bytes))
                    })
                }
            }
            onStaged()
            return batch
        }

        override suspend fun sendFiles(text: String, batch: UploadedBatch, onClaimed: suspend () -> Unit): SharedPromptReceipt {
            onClaimed()
            val wire = MessengerFileProtocol.submit(owner.sessionId, "fixture-submission", text, batch)
            assertEquals("Report", wire.getValue("text").jsonPrimitive.content)
            assertEquals(ids.single(), wire.getValue("files").jsonArray.single().jsonObject.getValue("file_id").jsonPrimitive.content)
            submissions++
            return SharedPromptReceipt("a".repeat(32), 1, SharedPromptStatus.Terminal, "completed", "Received")
        }

        fun hold() = CanonicalFeedEvent.parse(buildJsonObject {
            put("type", "session.info")
            put("session_id", owner.sessionId)
            put("seq", 1)
            put("replay_epoch", cursor.epoch)
            put("payload", buildJsonObject {
                put("stored_session_id", owner.sessionId)
                put("authority_epoch", owner.authorityEpoch)
                put("queue_held", true)
            })
        }, owner, cursor, 65_536)
    }

    @Test fun cancelThenExplicitReselectionVerifiesRangesAndSubmitsOneManifest() = exercise("resume")
    @Test fun invalidFinalDigestAfterReselectionNeverClaimsAPrompt() = exercise("corrupt")
    @Test fun pausedQueueDuringTransferNeverSubmitsEvenVerifiedBytes() = exercise("hold")

    private fun exercise(mode: String) = runBlocking<Unit> {
        withTimeout(20_000) {
            val transfer = Transfer()
            val chat = SharedChatController(this, { _, _ -> })
            try {
                chat.attach(transfer) { true }
                chat.start()
                chat.edit("Report")
                val first = reviewed()
                chat.sendWithFiles(listOf(first), null)
                transfer.stopped.await()
                assertTrue(chat.state.value.busy)
                chat.cancelUpload()
                chat.state.first { !it.busy }
                assertEquals(TransferWords.Stopped, chat.state.value.status)
                assertTrue(first.bytes.all { it == 0.toByte() })
                assertEquals("Report", chat.state.value.draft)
                assertEquals(0, transfer.submissions)
                assertEquals(listOf(0, chunk), transfer.offsets)
                transfer.corrupt = mode == "corrupt"
                if (mode == "hold") transfer.onStaged = { chat.apply(listOf(transfer.hold())) }
                val second = reviewed()
                val duplicate = reviewed()
                chat.sendWithFiles(listOf(second), null)
                chat.sendWithFiles(listOf(duplicate), null)
                chat.state.first { !it.busy }
                assertEquals(listOf(0, chunk, 0, chunk * 2), transfer.offsets)
                assertEquals(1, transfer.ids.size)
                assertTrue(second.bytes.all { it == 0.toByte() } && duplicate.bytes.all { it == 0.toByte() })
                assertNull(chat.state.value.pending)
                assertEquals(mode == "hold", chat.state.value.queueHeld)
                if (mode == "resume") {
                    assertEquals(1, transfer.submissions)
                    assertEquals(Words.SharedPromptCompleted, chat.state.value.status)
                    assertTrue(chat.state.value.draft.isEmpty())
                } else {
                    assertEquals(0, transfer.submissions)
                    assertNull(chat.state.value.terminalAdmission)
                    assertNotEquals(Words.SharedPromptCompleted, chat.state.value.status)
                    assertEquals("Report", chat.state.value.draft)
                }
            } finally { chat.close() }
        }
    }
}
