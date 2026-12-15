package org.hermesmobile.app

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.GatewayProtocolException
import org.hermesmobile.app.ui.MessengerDocumentReview
import org.hermesmobile.app.ui.writeVerifiedDocument
import org.junit.Assert.*
import org.junit.Test

class MessengerIncomingDocumentsTest {
    private val owner = CanonicalFeedOwner(
        ManagementTarget("a".repeat(64), "https://fixture.invalid/", "fixture", "fixture · owner"),
        "b".repeat(64), "fixture-home", "runtime", "test", 7
    )
    private val delivery = "c".repeat(64)
    private val pdf = "%PDF-1.7\n1 0 obj\n<<>>\nendobj\nstartxref\n0\n%%EOF".toByteArray()

    private fun descriptor(bytes: ByteArray, mime: String = "application/pdf", id: String = "a") = buildJsonObject {
        put("kind", "document")
        put("mime_type", mime)
        put("id", id.repeat(64))
        put("size_bytes", bytes.size)
        put("sha256", MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
    }

    private fun row(vararg docs: JsonObject, kind: String = "scheduled") = buildJsonObject {
        put("row_kind", "message")
        put("role", "user")
        put("display_kind", "internal_notification")
        put("row_id", 1)
        put("text", "Your project files")
        put("delivery", buildJsonObject { put("kind", kind); put("id", delivery) })
        put("scheduled_documents", JsonArray(docs.toList()))
    }

    private fun page(row: JsonObject, documents: Boolean = true) = CanonicalTranscriptPage.parse(
        buildJsonObject {
            put("session_id", owner.sessionId)
            put("rows", JsonArray(listOf(row)))
            put("next_cursor", JsonNull)
            put("reset", false)
        }, owner.sessionId, null, withDeliveryIdentity = true,
        privateNoteOwner = owner, documentOwner = owner.takeIf { documents }
    ).messages.single()

    @Test fun metadataRequiresExplicitNegotiationAndNeverMovesAcrossMediaClasses() {
        val pdfOffer = descriptor(pdf)
        val notes = descriptor("completion".toByteArray(), "text/markdown", "b")
        val batch = row(pdfOffer, notes)
        assertTrue(page(batch, false).completionMedia.isEmpty())
        assertEquals(listOf("application/pdf", "text/markdown"), page(batch).completionMedia.map { it.mimeType })
        val disguised = JsonObject((batch - "scheduled_documents") + ("playable_media" to JsonArray(listOf(pdfOffer))))
        assertTrue(CanonicalCompletionMedia.offersForRow(owner, disguised, delivery).isEmpty())
        assertTrue(page(row(pdfOffer, pdfOffer)).completionMedia.isEmpty())
        assertTrue(page(row(descriptor(pdf, "text/html"))).completionMedia.isEmpty())
        assertTrue(page(row(JsonObject(pdfOffer + ("url" to JsonPrimitive("https://foreign.invalid/"))))).completionMedia.isEmpty())
        assertThrows(GatewayProtocolException::class.java) { page(row(pdfOffer, kind = "private")) }
    }

    private fun receive(bytes: ByteArray, mime: String): CanonicalVerifiedCompletionMedia {
        val offer = page(row(descriptor(bytes, mime))).completionMedia.single()
        offer.startTransfer(owner).use { transfer ->
            while (true) {
                val request = transfer.nextRequest(owner) ?: break
                assertEquals("session.document.read", request.method)
                assertEquals("session-scheduled-documents-v1", request.capability)
                val end = request.offset + request.limit
                transfer.accept(owner, request, buildJsonObject {
                    put("session_id", owner.sessionId)
                    put("delivery_id", delivery)
                    put("attachment_id", offer.id)
                    put("offset", request.offset)
                    put("next_offset", end)
                    put("total_bytes", bytes.size)
                    put("content_base64", Base64.getEncoder().encodeToString(bytes.copyOfRange(request.offset, end)))
                    put("done", end == bytes.size)
                })
            }
            return checkNotNull(transfer.takeVerified(owner))
        }
    }

    private fun review(offer: CanonicalCompletionMedia) =
        MessengerDocumentReview(offer, "user", 4L, 1_000L, null, 2L, 500L)

    @Test fun exportReviewAllowsFreshExactChatOnlyWithinTheOriginalGrantAndRoute() {
        val note = row(descriptor(pdf))
        val offer = page(note).completionMedia.single()
        val review = review(offer)
        assertEquals("Signal-Grove.pdf", review.filename)
        assertEquals("MessengerDocumentReview(redacted)", review.toString())
        assertTrue(review.valid(2, 500, 999))
        assertFalse(review.valid(2, 499, 999))
        assertFalse(review.valid(2, 300_500, 999))
        assertFalse(review.valid(2, 501, 1_000))
        assertFalse(review.valid(3, 501, 999))
        assertTrue(review.matches(page(note).completionMedia.single(), "user", 4, 1_000, null))
        assertFalse(review.matches(offer, "other", 4, 1_000, null))
        assertFalse(review.matches(offer, "user", 5, 1_000, null))
        assertFalse(review.matches(offer, "user", 4, 1_001, null))
        assertFalse(review.matches(offer, "user", 4, 1_000, "older"))
        val changed = page(row(descriptor(pdf, id = "b"))).completionMedia.single()
        assertFalse(review.matches(changed, "user", 4, 1_000, null))
        val edited = page(row(descriptor(pdf.reversedArray()))).completionMedia.single()
        assertFalse(review.matches(edited, "user", 4, 1_000, null))
        for (different in listOf(owner.copy(profileId = "alt"), owner.copy(sessionId = "other"),
            owner.copy(instanceId = "elsewhere"), owner.copy(authorityEpoch = 8))) {
            val foreign = CanonicalCompletionMedia.offersForRow(different, note, delivery, includeDocuments = true).single()
            assertFalse(review.matches(foreign, "user", 4, 1_000, null))
        }
    }

    @Test fun exportReauthorizesBeforeAndAfterTransferClosesBytesAndCannotBeReplayed() {
        val media = receive(pdf, "application/pdf")
        val review = review(media.offer)
        val output = ByteArrayOutputStream()
        val steps = mutableListOf<String>()
        fun submit() = runBlocking {
            review.export({ true }, { steps += "authorize" }, { steps += "fetch"; media }) {
                steps += "write"
                writeVerifiedDocument(it, output) { true }
            }
        }
        submit()
        assertThrows(CanonicalReviewChanged::class.java) { submit() }
        assertEquals(listOf("authorize", "fetch", "authorize", "write"), steps)
        assertArrayEquals(pdf, output.toByteArray())
        assertEquals(-1, media.readAt(0, ByteArray(1), 0, 1))
    }

    @Test fun withdrawnGrantAndMismatchedTransferPreventExportAndWipeTheBuffer() {
        for (mismatch in listOf(false, true)) {
            val media = receive(pdf, "application/pdf")
            // A different transfer object is invalid even if it advertises the same digest.
            val review = review(if (mismatch) page(row(descriptor(pdf))).completionMedia.single() else media.offer)
            var grants = 0
            assertThrows(CanonicalReviewChanged::class.java) {
                runBlocking {
                    review.export({ true }, { if (++grants == 2) throw CanonicalReviewChanged() }, { media }) {
                        fail("No access to the destination")
                    }
                }
            }
            assertEquals(if (mismatch) 1 else 2, grants)
            assertEquals(-1, media.readAt(0, ByteArray(1), 0, 1))
        }
    }

    @Test fun exportStopsBetweenChunksAndNeverContinuesAFileAfterInterruption() {
        val media = receive(ByteArray(70_000) { 65 }, "text/plain")
        val review = review(media.offer)
        val output = ByteArrayOutputStream()
        var reads = 0
        fun submit() = runBlocking {
            review.export({ true }, {}, { reads++; media }) {
                writeVerifiedDocument(it, output) { output.size() == 0 }
            }
        }
        assertThrows(CanonicalReviewChanged::class.java) { submit() }
        assertThrows(CanonicalReviewChanged::class.java) { submit() }
        assertEquals(1, reads)
        assertEquals(32 * 1024, output.size())
        assertEquals(-1, media.readAt(0, ByteArray(1), 0, 1))
    }

    @Test fun verifiedDocumentsReachTheVaultOnlyAfterExactRangeAndContentChecks() {
        receive(pdf, "application/pdf").use { assertEquals(pdf.size, it.sizeBytes) }
        val report = "x".repeat(CanonicalCompletionMedia.MaxChunkBytes + 50).toByteArray()
        receive(report, "text/plain").use { assertEquals(report.size, it.sizeBytes) }
        assertThrows(GatewayProtocolException::class.java) { receive(report, "application/pdf") }
        assertThrows(GatewayProtocolException::class.java) { receive(byteArrayOf(0), "text/plain") }
        assertThrows(GatewayProtocolException::class.java) { receive(report, "application/zip") }
    }
}
