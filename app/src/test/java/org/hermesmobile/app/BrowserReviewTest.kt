package org.hermesmobile.app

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
    fun theSameOrderNeedsANewOfferWhenTheReviewChanges() {
        val parsed = checkNotNull(BrowserReviewProtocol.read(reply(review), owner, timeline, 500))
        assertTrue(parsed.matches(owner, timeline))
        assertFalse(parsed.matches(owner.copy(sessionId = "other"), timeline))
        assertFalse(parsed.matches(owner, timeline.copy(runId = "f".repeat(32))))
        val refreshed = timeline.copy(events = listOf(timeline.events.single().copy(revision = 3)))
        assertFalse(parsed.matches(owner, refreshed))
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
