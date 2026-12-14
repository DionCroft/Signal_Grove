package org.hermesmobile.app

import java.io.ByteArrayInputStream
import org.hermesmobile.app.data.ImageDraft
import org.hermesmobile.app.data.ImageRef
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.network.SharedChatProtocol
import org.hermesmobile.app.ui.MessengerOutgoingPolicy
import org.hermesmobile.app.ui.OutgoingDestination
import org.junit.Assert.*
import org.junit.Test

class MessengerOutgoingPolicyTest {
    private val scope = "a".repeat(64)
    private val other = "b".repeat(64)
    private val owner = ManagementTarget(scope, "https://example.invalid/", "default", "owner")
    private fun decode(input: ByteArray) = MessengerOutgoingPolicy.document(ByteArrayInputStream(input))

    @Test fun textDocumentsAreDecodedWithoutPathsOrSilentTruncation() {
        val contents = "# Title\n\n中 👋\tline 2\r\n"
        assertEquals(contents, decode(("\uFEFF" + contents).encodeToByteArray()))
        val maximum = "中".repeat(SharedChatProtocol.MaxPrompt)
        assertEquals(MessengerOutgoingPolicy.MaxDocumentBytes, maximum.encodeToByteArray().size)
        assertEquals(maximum, decode(maximum.encodeToByteArray()))
        val bytes = ByteArrayInputStream((maximum + "abcd").encodeToByteArray())
        assertTrue(runCatching { MessengerOutgoingPolicy.document(bytes) }.isFailure)
        assertEquals(3, bytes.available())
    }

    @Test fun unreadableTextAndBinaryFilesAreRejected() {
        val bad = listOf(byteArrayOf(), byteArrayOf(0xc3.toByte(), 0x28), "abc\u0000".encodeToByteArray(),
            "\uFEFF \t\n".encodeToByteArray(), "x".repeat(SharedChatProtocol.MaxPrompt + 1).encodeToByteArray())
        bad.forEach { assertTrue(runCatching { decode(it) }.isFailure) }
        listOf("text/plain", "text/markdown", "text/csv", "application/json").forEach {
            assertTrue(MessengerOutgoingPolicy.acceptsDocument(it))
        }
        listOf(null, "application/pdf", "image/png", "audio/mp4", "video/mp4", "*/*").forEach {
            assertFalse(MessengerOutgoingPolicy.acceptsDocument(it))
        }
    }

    @Test fun draftAndIncomingTextMustFitTogetherWithoutModifyingEither() {
        val link = "https://example.invalid/a?b=c%20d#part"
        assertEquals(link, MessengerOutgoingPolicy.append("", link))
        assertEquals("Check this\n$link", MessengerOutgoingPolicy.append("Check this", link))
        val existing = "x".repeat(SharedChatProtocol.MaxPrompt - link.length - 1)
        assertEquals(existing + "\n" + link, MessengerOutgoingPolicy.append(existing, link))
        assertNull(MessengerOutgoingPolicy.append(existing + "x", link))
        assertNull(MessengerOutgoingPolicy.append("ordinary", "\u0000"))
        assertNull(MessengerOutgoingPolicy.append("ordinary", " "))
    }

    @Test fun sharedDraftDestinationsRequireAnExactServerActorProfileChatAndHome() {
        val dest = OutgoingDestination(scope, "chat", owner, "home")
        assertTrue(dest.matches(scope, "chat", owner, "home"))
        assertFalse(dest.matches(other, "chat", owner, "home"))
        assertFalse(dest.matches(scope, "another", owner, "home"))
        assertFalse(dest.matches(scope, "chat", owner, "elsewhere"))
        assertFalse(dest.matches(scope, "chat", null, "home"))
        assertFalse(dest.matches(scope, "chat", owner.copy(actor = "other"), "home"))
        assertFalse(dest.matches(scope, "chat", owner.copy(profile = "other"), "home"))
        assertFalse(dest.matches(scope, "chat", owner.copy(url = "https://other.invalid/"), "home"))
        assertEquals("OutgoingDestination(redacted)", dest.toString())
    }

    @Test fun onlyAnExactApiDestinationCanSendTheVisiblePictureDraft() {
        val dest = OutgoingDestination(scope, "chat", null, "")
        val images = ImageDraft(scope, "chat", "ns", listOf(ImageRef(hash = other)))
        assertTrue(dest.accepts(images))
        assertFalse(dest.accepts(null))
        assertFalse(dest.accepts(images.copy(refs = emptyList())))
        assertFalse(dest.accepts(images.copy(scope = other)))
        assertFalse(dest.accepts(images.copy(conversation = "other")))
        assertFalse(dest.copy(owner = owner).accepts(images))
        assertFalse(dest.copy(thread = "").accepts(images))
        assertTrue(dest.copy(thread = "").accepts(images.copy(conversation = "")))
    }
}
