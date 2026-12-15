package org.hermesmobile.app

import org.hermesmobile.app.data.ImageCodec
import org.hermesmobile.app.network.MessengerFileProtocol
import org.hermesmobile.app.network.PrivateUpload
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Test

class MessengerAttachmentBudgetTest {
    private fun file(name: String, mime: String, size: Int) = MessengerReviewedFile(name, mime, ByteArray(size))

    @Test fun guidanceFollowsReviewedMimeEvenWithMisleadingNamesOrContainerSuffixes() {
        for ((mime, expected) in listOf(
            "image/jpeg" to AttachmentWords.Vision,
            "image/webp" to AttachmentWords.Vision,
            "audio/mp4" to AttachmentWords.Audio,
            "audio/wav" to AttachmentWords.Audio,
            "video/mp4" to AttachmentWords.Video,
            "video/webm" to AttachmentWords.Video,
            "text/plain" to AttachmentWords.TextFile,
            "text/markdown" to AttachmentWords.TextFile,
            "application/json" to AttachmentWords.TextFile,
            "application/pdf" to AttachmentWords.Document,
            "application/vnd.oasis.opendocument.text" to AttachmentWords.Document
        )) {
            file("vision-enabled.mp4", mime, 1).use { reviewed ->
                assertEquals(mime, expected, reviewed.modelGuidance())
            }
        }
    }

    @Test fun standardBudgetNeverWidensProtocolLimits() {
        val max = listOf(file("paper.pdf", "application/pdf", MessengerFilePolicy.MaxFile),
            file("pic.png", "image/png", MessengerFilePolicy.MaxImages))
        val more = max + file("notes.txt", "text/plain", 1)
        val oversized = listOf(file("x.png", "image/png", MessengerFilePolicy.MaxImages + 1))
        for (batch in listOf(max, more, oversized)) {
            val allowed = MessengerAttachmentBudget.accepts(batch, compact = false)
            assertEquals(batch === max, allowed)
            assertEquals(allowed, MessengerFileProtocol.valid(batch.map { PrivateUpload(it.name, it.mime, it.bytes) }))
            assertFalse(MessengerAttachmentBudget.accepts(batch, compact = true))
        }
    }

    @Test fun compactBatchCapIncludesAllFilesAfterPhotoConversion() {
        val image = file("one.jpg", "image/jpeg", ImageCodec.COMPACT_IMAGE_BYTES)
        val other = file("clip.mp4", "video/mp4", MessengerAttachmentBudget.CompactBatch - image.size)
        val batch = listOf(image, other)
        assertTrue(MessengerAttachmentBudget.accepts(batch, compact = true))
        assertTrue(MessengerAttachmentBudget.accepts(batch, compact = false))
        val overflow = batch + file("notes.txt", "text/plain", 1)
        assertTrue(MessengerAttachmentBudget.accepts(overflow, compact = false))
        assertFalse(MessengerAttachmentBudget.accepts(overflow, compact = true))
        assertFalse(MessengerPrivateFiles().attach(overflow, compact = true))
        assertTrue(overflow.all { it.closed })
        assertFalse(MessengerAttachmentBudget.accepts(batch, compact = true))
    }

    @Test fun compactModeFailsClosedOnUnconvertedImagesAndOversizeCopies() {
        for (image in listOf(file("img.png", "image/png", 2), file("img.webp", "image/webp", 2),
            file("img.jpg", "image/jpeg", ImageCodec.COMPACT_IMAGE_BYTES + 1))) {
            assertTrue(MessengerAttachmentBudget.accepts(listOf(image), compact = false))
            assertFalse(MessengerAttachmentBudget.accepts(listOf(image), compact = true))
        }
        for (compact in listOf(true, false)) {
            for (count in 0..4) {
                val files = List(count) { file("$it.csv", "text/csv", 8) }
                assertEquals(count in 1..3, MessengerAttachmentBudget.accepts(files, compact))
            }
        }
    }
}
