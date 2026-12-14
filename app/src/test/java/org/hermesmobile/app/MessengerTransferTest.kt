package org.hermesmobile.app

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.hermesmobile.app.network.*
import org.hermesmobile.app.background.*
import org.hermesmobile.app.ui.*
import org.hermesmobile.app.data.*
import org.junit.Assert.*
import org.junit.Test

class MessengerTransferTest {
    private val protocol = MessengerFileProtocol
    private fun ack(request: JsonObject, next: Int): JsonObject {
        val meta = request.getValue("file").jsonObject
        return buildJsonObject {
            put("file_id", meta.getValue("file_id"))
            put("next", next)
            put("session_id", request.getValue("session_id"))
            put("verified", if (next == meta.getValue("size").jsonPrimitive.int) meta.getValue("sha256") else JsonNull)
        }
    }

    @Test fun verifiedRangeRecoveryAndOneAttachmentOnlyPrompt() = runBlocking {
        val first = PrivateUpload("paper.pdf", "application/pdf", ByteArray(protocol.Chunk * 2 + 9) { 41 })
        val other = PrivateUpload("second.txt", "text/plain", "hello".toByteArray())
        val offsets = mutableListOf<Int>()
        val received = mutableListOf<Int>()
        val manifest = protocol.upload("chat", listOf(first, other), { n, _ -> received.add(n) }) { part ->
            val offset = part.getValue("offset").jsonPrimitive.int
            offsets.add(offset)
            val file = part.getValue("file").jsonObject
            val next = if (file.getValue("index").jsonPrimitive.int == 1) 5
                else if (offset == 0) protocol.Chunk * 2 else first.bytes.size
            ack(part, next)
        }
        assertEquals(listOf(0, protocol.Chunk * 2, 0), offsets)
        assertEquals(listOf(0, protocol.Chunk * 2, first.bytes.size, first.bytes.size + 5), received)
        val prompt = protocol.submit("chat", "submission", "", manifest)
        assertEquals(2, prompt.getValue("files").jsonArray.size)
        assertEquals("", prompt.getValue("text").jsonPrimitive.content)
        assertFalse(prompt.toString().contains("data\""))
        assertFalse(prompt.toString().contains("hello"))
        assertFalse(manifest.toString().contains("paper"))
        first.close()
        assertTrue(first.bytes.all { it == 0.toByte() })
    }

    @Test fun noPromotionOfAnUnverifiedOrCrossSessionReceipt() {
        for (field in listOf("session_id", "file_id", "next", "verified", "surprise")) {
            assertThrows(GatewayProtocolException::class.java) {
                runBlocking {
                    protocol.upload("chat", listOf(PrivateUpload("a.md", "text/markdown", byteArrayOf(8))), { _, _ -> }) {
                        JsonObject(ack(it, 1) + (field to JsonPrimitive("wrong")))
                    }
                }
            }
        }
        assertFalse(protocol.valid(listOf(PrivateUpload("../x", "text/plain", byteArrayOf(8)))))
        assertFalse(protocol.valid(List(4) { PrivateUpload("x", "text/plain", byteArrayOf(8)) }))
        assertFalse(protocol.valid(listOf(PrivateUpload("x", "text/plain", byteArrayOf()))))
    }

    @Test fun quietHoursAndMuteIdentityAreScoped() {
        for (hour in 0..23) {
            assertEquals(hour >= 22 || hour < 7, duringQuietHours(hour, 22, 7))
            assertEquals(hour in 7..10, duringQuietHours(hour, 7, 11))
        }
        val target = ManagementTarget("a".repeat(64), "https://server.invalid", "default", "owner")
        val id = muteKey(target, "home", "chat")
        assertNotEquals(id, muteKey(target.copy(profile="other"), "home", "chat"))
        assertNotEquals(id, muteKey(target.copy(actor="someone"), "home", "chat"))
        assertNotEquals(id, muteKey(target, "other", "chat"))
        assertNotEquals(id, muteKey(target, "home", "other"))
        assertFalse(id.contains("home"))
    }

    @Test fun phoneOrganizationAndQuotesPreserveOriginalRowsAndDrafts() {
        val rows = listOf("a", "b", "c", "d").map { Conversation(it, "owner", it, title = it, status="idle") }
        val labels = PhoneLabels(setOf(messengerLabelKey("owner", "c")), setOf(messengerLabelKey("owner", "b")))
        assertEquals(listOf("c","a","d"), labels.ordered(rows, false).map { it.key })
        assertEquals(listOf("b"), labels.ordered(rows, true).map { it.key })
        assertTrue(labels.ordered(rows.map { it.copy(scope = "other") }, true).isEmpty())
        assertEquals("> line a\n> line b\n\nmy draft", messengerQuote("line a\r\nline b", "my draft"))
        assertNull(messengerQuote(" ", "my draft"))
        assertNull(messengerQuote("a\n".repeat(5000), ""))
    }
}
