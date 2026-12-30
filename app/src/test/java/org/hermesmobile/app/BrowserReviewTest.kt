package org.hermesmobile.app

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.junit.Assert.*
import org.junit.Test

class BrowserReviewTest {
    private val owner = CanonicalFeedOwner(
        ManagementTarget("a".repeat(64), "http://127.0.0.1:8421/", "default", "lab"),
        "b".repeat(64), "lab-home", "lab-instance", "lab-session", 1
    )
    private val run = "c".repeat(32)
    private val order = BrowserOrder("B2", 3, "B", 615)
    private val timeline = BrowserTimeline(run, 1000, 1000,
        listOf(BrowserObservation(4, 1000, BrowserStep.Review, order, 2, 10)))
    private val review = buildJsonObject {
        put("id", "d".repeat(32))
        put("session_id", owner.sessionId)
        put("profile", owner.target.profile)
        put("run_id", run)
        put("revision", 2)
        put("operation", "save_order")
        put("destination", "http://127.0.0.1:8422/lab/$run/save")
        put("expires_ms", 35_000)
        put("order", buildJsonObject {
            put("sku", order.sku)
            put("quantity", order.quantity)
            put("pickup", order.pickup)
            put("currency", "GBP")
            put("total_pence", order.totalPence)
        })
    }

    private fun reply(review: JsonObject, now: Long = 1000) = buildJsonObject {
        put("version", 1)
        put("server_ms", now)
        put("review", review)
    }

    @Test
    fun decisionEchoesEveryPartOfTheExactWitnessedReview() {
        val parsed = checkNotNull(BrowserReviewProtocol.read(reply(review), owner, timeline, 500))
        assertEquals(order, parsed.order)
        assertTrue(parsed.fresh(34_499))
        assertFalse(parsed.fresh(34_500))
        val submission = BrowserReviewProtocol.decide(parsed, BrowserReviewChoice.AllowOnce)
        assertEquals(review, submission["review"])
        assertEquals(JsonPrimitive("allow_once"), submission["choice"])
        assertEquals(JsonPrimitive(owner.sessionId), submission["session_id"])
        assertNull(BrowserReviewProtocol.read(reply(review, 35_000), owner, timeline, 500))
    }

    @Test
    fun leasedReviewPinsTheExactConnectionAndGenerationUntilSealed() {
        val lease = BrowserLease(BrowserLeaseStatus.Held, 3, Any())
        val held = timeline.copy(lease = lease)
        val parsed = checkNotNull(BrowserReviewProtocol.read(reply(review), owner, held, 500))
        assertTrue(parsed.matches(owner, held))
        assertFalse(parsed.matches(owner, timeline))
        for (changed in listOf(lease.copy(generation = 5), lease.copy(connection = Any()))) {
            val other = held.copy(lease = changed)
            assertFalse(parsed.matches(owner, other))
            assertFalse(parsed.same(BrowserReviewProtocol.read(reply(review), owner, other, 500)))
        }
        for (choice in BrowserReviewChoice.entries) {
            val decision = BrowserReviewProtocol.decide(parsed, choice)
            assertEquals(review, decision["review"])
            assertEquals(JsonPrimitive(3), decision["generation"])
        }
        val seal = BrowserLeaseProtocol.seal(parsed)
        assertEquals(JsonObject(BrowserLeaseProtocol.status(owner, run) + mapOf(
            "operation" to JsonPrimitive("seal"), "sequence" to JsonPrimitive(4),
            "review_id" to review.getValue("id"), "generation" to JsonPrimitive(3))), seal)
        val confirmed = buildJsonObject { put("version", 1); put("status", "sealed"); put("generation", 3) }
        assertTrue(BrowserLeaseProtocol.sealed(confirmed, lease))
        assertFalse(BrowserLeaseProtocol.sealed(confirmed, lease.copy(generation = 5)))
        val unsealed = JsonObject(confirmed + ("status" to JsonPrimitive("recorded")))
        assertFalse(BrowserLeaseProtocol.sealed(unsealed, lease))
        assertThrows(IllegalArgumentException::class.java) {
            BrowserReviewProtocol.read(reply(review), owner, held.copy(lease = lease.copy(status = BrowserLeaseStatus.Busy)), 500)
        }
    }

    @Test
    fun theSameOrderNeedsANewOfferWhenTheReviewChanges() {
        val parsed = checkNotNull(BrowserReviewProtocol.read(reply(review), owner, timeline, 500))
        assertTrue(parsed.matches(owner, timeline))
        assertFalse(parsed.matches(owner.copy(sessionId = "other"), timeline))
        assertFalse(parsed.matches(owner, timeline.copy(runId = "f".repeat(32))))
        val refreshed = timeline.copy(events = listOf(timeline.events.single().copy(revision = 3)))
        assertFalse(parsed.matches(owner, refreshed))
    }

    /** A real static RGB PNG with synthetic empty scanlines, generated entirely in memory. */
    private fun png(width: Int = 480, height: Int = 192): ByteArray {
        val output = ByteArrayOutputStream()
        val file = DataOutputStream(output)
        fun chunk(tag: String, data: ByteArray) {
            val body = tag.toByteArray(Charsets.US_ASCII) + data
            file.writeInt(data.size)
            file.write(body)
            file.writeInt(CRC32().apply { update(body) }.value.toInt())
        }
        file.write(byteArrayOf(0x89.toByte(), 80, 78, 71, 13, 10, 26, 10))
        val header = java.nio.ByteBuffer.allocate(13).putInt(width).putInt(height).put(8).put(2).array()
        chunk("IHDR", header)
        chunk("sRGB", byteArrayOf(0))
        val compressed = ByteArrayOutputStream()
        DeflaterOutputStream(compressed).use { it.write(ByteArray((1 + 3 * width) * height)) }
        chunk("IDAT", compressed.toByteArray())
        chunk("IEND", byteArrayOf())
        return output.toByteArray()
    }

    private fun preview(bytes: ByteArray = png()) = buildJsonObject {
        put("version", 1)
        put("review_id", review.getValue("id"))
        for (field in listOf("run_id", "session_id", "profile", "revision")) put(field, review.getValue(field))
        put("sequence", 4)
        put("mime", "image/png")
        put("width", 480)
        put("height", 192)
        put("sha256", MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
        put("data", Base64.getEncoder().encodeToString(bytes))
    }

    private fun readWith(value: JsonElement): BrowserReview =
        checkNotNull(BrowserReviewProtocol.read(JsonObject(reply(review) + ("preview" to value)), owner, timeline, 500))

    @Test
    fun previewIsOptedInAndExcludedFromDecisionsAndStringOutput() {
        val query = BrowserReviewProtocol.query(owner, timeline)
        assertEquals(JsonPrimitive(true), query["preview"])
        assertEquals(setOf("session_id", "profile", "run_id", "revision", "preview"), query.keys)
        val raw = preview()
        val parsed = readWith(raw)
        val image = checkNotNull(parsed.preview)
        assertEquals(480, image.width)
        assertEquals(192, image.height)
        assertEquals(4, image.sequence)
        assertEquals(parsed.id, image.reviewId)
        assertEquals(raw["sha256"], JsonPrimitive(image.sha256))
        assertEquals("BrowserReviewPreview(redacted)", image.toString())
        assertEquals("BrowserReview(redacted)", parsed.toString())
        val legacy = checkNotNull(BrowserReviewProtocol.read(reply(review), owner, timeline, 500))
        assertNull(legacy.preview)
        assertTrue(parsed.same(legacy))
        for (choice in BrowserReviewChoice.entries) {
            assertEquals(BrowserReviewProtocol.decide(legacy, choice), BrowserReviewProtocol.decide(parsed, choice))
        }
        val newer = timeline.copy(events = listOf(timeline.events.single().copy(sequence = 7)))
        assertFalse(parsed.matches(owner, newer))
        val expired = JsonObject(reply(review, 35_000) + ("preview" to raw))
        assertNull(BrowserReviewProtocol.read(expired, owner, timeline, 500))
    }

    @Test
    fun mismatchedPreviewCannotChangeOrHideTypedReview() {
        val raw = preview()
        val replacements = mapOf(
            "version" to JsonPrimitive(2), "review_id" to JsonPrimitive("e".repeat(32)),
            "run_id" to JsonPrimitive("f".repeat(32)), "session_id" to JsonPrimitive("another"),
            "profile" to JsonPrimitive("other"), "revision" to JsonPrimitive(3),
            "sequence" to JsonPrimitive(5), "mime" to JsonPrimitive("image/jpeg"),
            "width" to JsonPrimitive(481), "height" to JsonPrimitive("192"),
            "sha256" to JsonPrimitive("a".repeat(64)), "data" to JsonPrimitive("%%%="),
            "other" to JsonPrimitive("unknown")
        )
        for ((field, invalid) in replacements) {
            val parsed = readWith(JsonObject(raw + (field to invalid)))
            assertNull(field, parsed.preview)
            assertEquals(order, parsed.order)
            assertEquals(review, parsed.body)
        }
        assertNull(readWith(JsonObject(raw - "sequence")).preview)
        assertNull(readWith(JsonNull).preview)
        assertNull(readWith(JsonPrimitive("invalid")).preview)
    }

    @Test
    fun rejectsWrongActualDimensionsInvalidContainerAndOversizeEvenWithMatchingDigest() {
        val bytes = png()
        for (invalid in listOf(png(479), png(height = 193), bytes.copyOf(12), bytes + byteArrayOf(1),
            bytes.copyOf().apply { this[30] = (this[30].toInt() xor 1).toByte() }, ByteArray(24_577))) {
            val parsed = readWith(preview(invalid))
            assertNull(parsed.preview)
            assertEquals(order, parsed.order)
        }
    }

    @Test
    fun refusesChangedRevisionOrderProfileAndDestination() {
        val incorrect = listOf(
            "revision" to JsonPrimitive(1), "profile" to JsonPrimitive("other"),
            "order" to JsonObject(review.getValue("order").jsonObject + ("total_pence" to JsonPrimitive(616))),
            "destination" to JsonPrimitive("http://127.0.0.1:8422/lab/" + "e".repeat(32) + "/save")
        )
        for ((key, value) in incorrect) {
            assertThrows(IllegalArgumentException::class.java) {
                BrowserReviewProtocol.read(reply(JsonObject(review + (key to value))), owner, timeline, 500)
            }
        }
    }
}
