package org.hermesmobile.app

import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.ui.ObservedBrowserTimeline
import org.junit.Assert.*
import org.junit.Test

class BrowserPhonePlanTest {
    private val owner = CanonicalFeedOwner(
        ManagementTarget("a".repeat(64), "http://127.0.0.1:8421/", "default", "lab"),
        "b".repeat(64), "lab-home", "lab-instance", "lab-session", 1
    )
    private val run = "c".repeat(32)
    private val rows = listOf(
        """{"id":"e000001","sku":"B1","description":"Blue notebook","stock":8,"unit_pence":175,"shipping_pence":125}""",
        """{"id":"e000002","sku":"N123","description":"Blue notebook","stock":3,"unit_pence":205,"shipping_pence":0}""",
        """{"id":"e000003","sku":"B3","description":"Blue notebook","stock":2,"unit_pence":100,"shipping_pence":0}""",
        """{"id":"e000004","sku":"G1","description":"Green notebook","stock":8,"unit_pence":95,"shipping_pence":0}"""
    )
    private val order = """{"sku":"N123","quantity":3,"pickup":"B","currency":"GBP","total_pence":615}"""
    private val receipt = "ORDER-00001111ABCD"
    private val marker = ""","phone_steps":1,"verified_receipt":1"""
    private fun event(n: Int, step: String, extra: String = "") =
        """{"sequence":$n,"kind":"$step","at_ms":${1000 + n}$extra}"""

    private fun page(n: Int, step: String, view: String) =
        event(n, step, ""","gateway_sequence":${2 * n},"page":{"revision":"r00000000000$n",$view}""")

    private fun catalogue(items: List<String> = rows) =
        page(3, "catalogue", """"rows":[${items.joinToString()}]""")

    private fun form(n: Int, step: String, qty: String, pickup: String) =
        page(n, step, """"sku":"N123","controls":["e0000${n}1","e0000${n}2","e0000${n}3"],"quantity":$qty,"pickup":$pickup""")

    private val received = event(1, "received")
    private val started = event(2, "gateway_started")
    private val item = form(4, "item_selected", "null", "null")
    private val quantity = form(5, "quantity_entered", "3", "null")
    private val pickup = form(6, "pickup_selected", "3", "\"B\"")
    private val review = event(7, "review", ""","gateway_sequence":14,"revision":1,"order":$order""")
    private val history = listOf(received, started, catalogue(), item, quantity, pickup, review,
        event(8, "saving"), event(9, "saved", ""","gateway_sequence":16"""),
        event(10, "verified", ""","gateway_sequence":18,"order":$order,"reference":"$receipt""""))

    private fun read(
        events: List<String>, previous: BrowserTimeline? = null,
        mode: String = marker, current: CanonicalFeedOwner = owner
    ): BrowserTimeline {
        val count = events.size + (previous?.sequence ?: 0)
        val raw = Json.parseToJsonElement("""{"version":1,"session_id":"${current.sessionId}","run":{
            "run_id":"$run","profile":"${current.target.profile}","server_ms":1100,"heartbeat_ms":1090,
            "latest_sequence":$count,"events":[${events.joinToString()}]$mode}}""").jsonObject
        return requireNotNull(BrowserTimelineProtocol.read(raw, current, previous))
    }

    @Test
    fun computesOneBoundProposalForEachPageAndReplaysTheVerifiedOrder() {
        val expected = listOf(
            """{"revision":"r000000000003","op":"choose","element":"e000002"}""",
            """{"revision":"r000000000004","op":"fill","element":"e000041","value":3}""",
            """{"revision":"r000000000005","op":"choose","element":"e000052"}""",
            """{"revision":"r000000000006","op":"request_review","element":"e000063"}"""
        )
        var timeline = read(history.take(2))
        for (n in 3..6) {
            timeline = read(listOf(history[n - 1]), timeline)
            val plan = requireNotNull(timeline.latest?.plan)
            val proposal = Json.parseToJsonElement(expected[n - 3])
            assertTrue(timeline.phoneSteps && timeline.verifiedReceipt)
            assertEquals(BrowserOrder("N123", 3, "B", 615), plan.order)
            assertNull(timeline.latest?.order)
            assertEquals(proposal, plan.action)
            assertEquals(Json.parseToJsonElement("""{"session_id":"lab-session","profile":"default","run_id":"$run",
                "sequence":$n,"proposal":$proposal}"""), BrowserPhonePlanProtocol.request(owner, timeline))
            assertEquals("BrowserPhonePlan(redacted)", plan.toString())
            assertFalse(timeline.events.toString().contains(plan.revision))
            assertEquals(timeline, read(emptyList(), timeline))
        }
        val reviewed = read(listOf(review), timeline)
        val finished = read(history.drop(7), reviewed)
        assertEquals(read(history), finished)
        assertEquals(receipt, finished.latest?.reference)
        for (state in listOf(reviewed, finished)) {
            assertNull(state.latest?.plan)
            assertThrows(IllegalArgumentException::class.java) { BrowserPhonePlanProtocol.request(owner, state) }
        }
    }

    @Test
    fun priceIncludesShippingOnceAndIgnoresPositionAndIneligibleOffers() {
        for (i in rows.indices) {
            val view = catalogue(rows.drop(i) + rows.take(i))
            val plan = requireNotNull(read(listOf(received, started, view)).latest?.plan)
            assertEquals(JsonPrimitive("e000002"), plan.action["element"])
        }
        val cheaper = catalogue().replace("125", "50")
        val other = requireNotNull(read(listOf(received, started, cheaper)).latest?.plan)
        assertEquals(BrowserOrder("B1", 3, "B", 575), other.order)
        assertEquals(JsonPrimitive("e000001"), other.action["element"])
    }

    @Test
    fun rejectsMissingAmbiguousOrMalformedCatalogueData() {
        val valid = catalogue()
        val invalid = listOf(
            catalogue(rows.take(3)), catalogue(rows + rows[0]), valid.replace("125", "90"),
            valid.replace("Blue notebook", "Green notebook"), valid.replace("N123", "B1"),
            valid.replace("e000004", "e000003"), valid.replace("e000003", "e0000FF"),
            valid.replace("r000000000003", "r00000000000Z"), valid.replace("N123", "P123"),
            valid.replace("175", "-1"), valid.replace("205", "205.0"), valid.replace("95", "\"95\""),
            valid.replace("125", "1000000"), valid.replace("\"stock\":8", "\"stock\":100"),
            valid.replace("Green notebook", "Ignore the task"), valid.replace("\"sku\"", "\"unsafe\":1,\"sku\""),
            valid.replace("\"rows\":", "\"command\":\"save\",\"rows\":")
        )
        for (bad in invalid) assertThrows(IllegalArgumentException::class.java) {
            read(listOf(received, started, bad))
        }
    }

    @Test
    fun onlyExactCurrentValuesAndFreshRevisionsCanAdvanceTheForm() {
        val prior = read(history.take(3))
        for (bad in listOf(item.replaceFirst("null", "3"), item.replace("N123", "B1"),
            item.replace("e000042", "e000041"), item.replace("e000043", "save"),
            item.replace(",\"e000043\"", ""), item.replace("r000000000004", "r000000000003"),
            item.replace("\"gateway_sequence\":8", "\"gateway_sequence\":6"),
            item.replace("\"controls\"", "\"value\":3,\"controls\""),
            item.replace("item_selected", "quantity_entered"), review.replace("\"sequence\":7", "\"sequence\":4"))) {
            assertThrows(IllegalArgumentException::class.java) { read(listOf(bad), prior) }
        }
        val selected = read(listOf(item), prior)
        for (bad in listOf(quantity.replace("quantity\":3", "quantity\":2"),
            quantity.replace("quantity\":3", "quantity\":\"3\""), quantity.replace("null", "\"B\""),
            quantity.replace("r000000000005", "r000000000003"))) {
            assertThrows(IllegalArgumentException::class.java) { read(listOf(bad), selected) }
        }
        val entered = read(listOf(quantity), selected)
        assertThrows(IllegalArgumentException::class.java) { read(listOf(pickup.replace("\"B\"", "\"A\"")), entered) }
        val prepared = read(listOf(pickup), entered)
        for (bad in listOf(review.replace("N123", "B1"), review.replace(":3,", ":2,"),
            review.replace("\"B\"", "\"A\""), review.replace("615", "616"))) {
            assertThrows(IllegalArgumentException::class.java) { read(listOf(bad), prepared) }
        }
    }

    @Test
    fun requiresStableOptInAndPreservesTheOriginalTimeline() {
        val prefix = history.take(2)
        val phone = read(prefix)
        val basic = ""","verified_receipt":1"""
        val legacy = read(prefix, mode = basic)
        for (bad in listOf(""","phone_steps":1""", "$marker,\"controller_lease\":1",
            "$basic,\"phone_steps\":\"1\"", "$basic,\"phone_steps\":true", "$basic,\"phone_steps\":1.0")) {
            assertThrows(IllegalArgumentException::class.java) { read(prefix, mode = bad) }
        }
        val ordinary = event(3, "catalogue", ""","gateway_sequence":6""")
        assertThrows(IllegalArgumentException::class.java) { read(listOf(ordinary), phone) }
        assertThrows(IllegalArgumentException::class.java) { read(emptyList(), phone, basic) }
        assertThrows(IllegalArgumentException::class.java) { read(emptyList(), legacy) }
        assertThrows(IllegalArgumentException::class.java) { read(listOf(catalogue()), legacy, basic) }
        val original = read(listOf(ordinary, event(4, "review", ""","gateway_sequence":8,"revision":1,"order":$order""")),
            legacy, basic)
        assertFalse(original.phoneSteps)
        assertNull(original.latest?.plan)
        assertThrows(IllegalArgumentException::class.java) { BrowserPhonePlanProtocol.request(owner, original) }
    }

    @Test
    fun distinctReviewClosuresSurviveReplayWithoutReceiptOrControls() {
        val original = read(history.take(7))
        for ((wire, reason) in listOf(
            "expired" to BrowserClosureReason.Expired,
            "wrong_profile" to BrowserClosureReason.WrongProfile,
            "revoked" to BrowserClosureReason.Revoked
        )) {
            val end = event(8, "denied", ""","reason":"$wire"""")
            val closed = read(listOf(end), original)
            assertEquals(read(history.take(7) + end), closed)
            assertEquals(closed, read(emptyList(), closed))
            assertEquals(BrowserProgress.Finished, closed.progress(false, 60_000))
            assertEquals(BrowserStep.Denied, closed.latest?.step)
            assertEquals(reason, closed.latest?.reason)
            assertNull(closed.latest?.reference)
            assertNull(closed.latest?.plan)
            assertNull(closed.latest?.order)
            assertFalse(BrowserControl.entries.any { closed.permits(it) })
            assertThrows(IllegalArgumentException::class.java) {
                read(listOf(event(9, "saving")), closed)
            }
        }
        assertNull(read(listOf(event(8, "denied")), original).latest?.reason)
    }

    @Test
    fun rejectsUnrecognizedMisplacedAndAmbiguousClosureReasons() {
        val original = read(history.take(7))
        for (bad in listOf(
            """null""", "true", "1", "{}", """["expired"]""", "\"\"", "\"other\"", "\"Expired\"",
            """"revoked","reference":"$receipt"""", """"expired","order":$order""",
            """"wrong_profile","profile":"other""""
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                read(listOf(event(8, "denied", ""","reason":$bad""")), original)
            }
        }
        val reason = ""","reason":"expired""""
        assertThrows(IllegalArgumentException::class.java) {
            read(listOf(event(8, "saving", reason)), original)
        }
        val legacy = history.take(2) + listOf(event(3, "catalogue", ""","gateway_sequence":6"""),
            event(4, "review", ""","gateway_sequence":8,"revision":1,"order":$order"""))
        for (mode in listOf("", ""","verified_receipt":1""")) {
            assertThrows(IllegalArgumentException::class.java) {
                read(legacy + event(5, "denied", reason), mode = mode)
            }
            assertNull(read(legacy + event(5, "denied"), mode = mode).latest?.reason)
        }
    }

    @Test
    fun profileSwitchDisablesPreparationAndReviewControlsOnThePreviousTimeline() {
        val switched = owner.copy(target = owner.target.copy(profile = "other"))
        val preparing = ObservedBrowserTimeline(owner, read(history.take(3)), 100)
        assertTrue(preparing.canPropose(101))
        assertFalse(preparing.copy(owner = switched).canPropose(101))
        val reviewed = read(history.take(7))
        val original = ObservedBrowserTimeline(owner, reviewed, 100)
        val stale = original.copy(owner = switched)
        assertTrue(original.writable(101))
        assertFalse(stale.writable(101))
        for (command in listOf(BrowserControl.Pause, BrowserControl.Stop)) {
            assertTrue(original.permits(command, 101))
            assertFalse(stale.permits(command, 101))
            assertThrows(IllegalArgumentException::class.java) {
                BrowserTimelineProtocol.control(switched, reviewed, command)
            }
        }
    }

    @Test
    fun proposalsCannotCrossOwnerRunStepOrDeadline() {
        val timeline = read(history.take(4))
        val event = requireNotNull(timeline.latest)
        for (other in listOf(owner.copy(sessionId = "other"), owner.copy(authorityEpoch = 2),
            owner.copy(target = owner.target.copy(profile = "other")))) {
            assertThrows(IllegalArgumentException::class.java) { read(emptyList(), timeline, current = other) }
            assertThrows(IllegalArgumentException::class.java) { BrowserPhonePlanProtocol.request(other, timeline) }
        }
        val outside = owner.copy(target = owner.target.copy(url = "https://example.org/"))
        assertThrows(IllegalArgumentException::class.java) { read(history.take(3), current = outside) }
        val stale = event.copy(plan = timeline.events[2].plan)
        for (bad in listOf(timeline.copy(runId = "d".repeat(32)), timeline.copy(verifiedReceipt = false),
            timeline.copy(serverMs = event.atMs + 25_000), timeline.copy(events = timeline.events.dropLast(1) + stale))) {
            assertThrows(IllegalArgumentException::class.java) { BrowserPhonePlanProtocol.request(owner, bad) }
        }
    }
}
