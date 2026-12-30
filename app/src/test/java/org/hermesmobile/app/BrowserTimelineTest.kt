package org.hermesmobile.app

import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.junit.Assert.*
import org.junit.Test

class BrowserTimelineTest {
    private val owner = CanonicalFeedOwner(
        ManagementTarget("a".repeat(64), "http://127.0.0.1:8421/", "default", "lab"),
        "b".repeat(64), "lab-home", "lab-instance", "lab-session", 1
    )
    private val runId = "c".repeat(32)
    private val order = """{"sku":"B2","quantity":3,"pickup":"B","currency":"GBP","total_pence":615}"""

    private fun record(sequence: Int, kind: String, fields: String = "") =
        """{"sequence":$sequence,"at_ms":START_AT,"kind":"$kind"$fields}"""
            .replace("START_AT", (1000 + sequence).toString())

    private fun timeline(last: Int, vararg events: String, heartbeat: Long? = 1100): JsonObject =
        Json.parseToJsonElement("""{"version":1,"session_id":"lab-session","run":{
            "run_id":"$runId","profile":"default","server_ms":1200,"heartbeat_ms":$heartbeat,
            "latest_sequence":$last,"events":[EVENTS]}}""".replace("EVENTS", events.joinToString())).jsonObject

    private val received = record(1, "received")
    private val gateway = record(2, "gateway_started")
    private val catalogue = record(3, "catalogue", ""","gateway_sequence":7""")
    private val review = record(4, "review", ""","gateway_sequence":8,"revision":1,"order":$order""")

    @Test
    fun acceptsOnlyOrderedProgressAndAnExactTypedReview() {
        val preview = checkNotNull(BrowserTimelineProtocol.read(timeline(4, received, gateway, catalogue, review), owner, null))
        val item = BrowserOrder("B2", 3, "B", 615)
        assertEquals(item, preview.latest?.order)
        val cursor = BrowserTimelineProtocol.request(owner, preview)
        assertEquals(JsonPrimitive(runId), cursor["run_id"])
        assertEquals(JsonPrimitive(4), cursor["after"])
        val saved = record(5, "saved", ""","gateway_sequence":13""")
        val verified = record(6, "verified", ""","gateway_sequence":16,"order":$order""")
        val end = checkNotNull(BrowserTimelineProtocol.read(timeline(6, saved, verified), owner, preview))
        assertEquals((1..6).toList(), end.events.map { it.sequence })
        assertEquals(item, end.latest?.order)
        assertEquals(BrowserProgress.Finished, end.progress(false, 0))
    }

    @Test
    fun waitingForPickupIsDistinctFromLostWorkerHeartbeat() {
        val queued = checkNotNull(BrowserTimelineProtocol.read(timeline(1, received, heartbeat = null), owner, null))
        assertEquals(BrowserProgress.WaitingForGateway, queued.progress(true, 15_000))
        val active = checkNotNull(BrowserTimelineProtocol.read(timeline(2, gateway), owner, queued))
        assertEquals(BrowserProgress.WorkerStalled, active.progress(true, 15_000))
        assertEquals(BrowserProgress.Disconnected, active.progress(false, 15_000))
        assertEquals(BrowserProgress.Active, active.progress(true, 100))
    }

    private fun reviewed() =
        checkNotNull(BrowserTimelineProtocol.read(timeline(4, received, gateway, catalogue, review), owner, null))

    @Test
    fun controlsBindExactChatRunAndCursorAndOnlyValidCommandsAreAvailable() {
        val current = reviewed()
        val expected = Json.parseToJsonElement(
            """{"session_id":"lab-session","profile":"default","run_id":"$runId","sequence":4,"command":"pause"}"""
        )
        assertEquals(expected, BrowserTimelineProtocol.control(owner, current, BrowserControl.Pause))
        assertThrows(IllegalArgumentException::class.java) {
            BrowserTimelineProtocol.control(owner, current, BrowserControl.Resume)
        }
        assertEquals(listOf(BrowserStep.Review), BrowserStep.entries.filter { BrowserControl.Pause.available(it) })
        assertEquals(listOf(BrowserStep.Paused), BrowserStep.entries.filter { BrowserControl.Resume.available(it) })
        assertEquals(setOf(BrowserStep.Review, BrowserStep.Paused, BrowserStep.Resuming, BrowserStep.Saving),
            BrowserStep.entries.filter { BrowserControl.Stop.available(it) }.toSet())
    }

    @Test
    fun deliberatePauseWaitsForResumeAndStillDetectsStaleHeartbeat() {
        val paused = checkNotNull(BrowserTimelineProtocol.read(timeline(5, record(5, "paused")), owner, reviewed()))
        val waiting = paused.copy(serverMs = 50_000, heartbeatMs = 49_950)
        assertEquals(BrowserProgress.Active, waiting.progress(true, 0))
        assertEquals(BrowserProgress.WorkerStalled, waiting.progress(true, 15_000))
        assertEquals(BrowserProgress.Disconnected, waiting.progress(false, 0))
        val resumed = BrowserTimelineProtocol.control(owner, waiting, BrowserControl.Resume)
        assertEquals(JsonPrimitive(5), resumed["sequence"])
        assertEquals(JsonPrimitive("resume"), resumed["command"])
        val stopped = checkNotNull(BrowserTimelineProtocol.read(
            timeline(7, record(6, "stopping"), record(7, "cancelled")), owner, paused
        ))
        assertEquals(BrowserProgress.Finished, stopped.progress(false, 0))
        assertThrows(IllegalArgumentException::class.java) {
            BrowserTimelineProtocol.read(timeline(8, record(8, "resuming")), owner, stopped)
        }
    }

    @Test
    fun resumeRequiresFreshRevisionAndVerificationUsesTheLastReview() {
        val resumed = checkNotNull(BrowserTimelineProtocol.read(
            timeline(6, record(5, "paused"), record(6, "resuming")), owner, reviewed()
        ))
        val updated = order.replace("615", "620")
        val refreshed = record(7, "review", ""","gateway_sequence":10,"revision":2,"order":$updated""")
        for (bad in listOf(refreshed.replace(":2,", ":1,"),
            refreshed.replace(":10,", ":8,"), record(7, "saving"))) {
            assertThrows(IllegalArgumentException::class.java) {
                BrowserTimelineProtocol.read(timeline(7, bad), owner, resumed)
            }
        }
        val dispatch = checkNotNull(BrowserTimelineProtocol.read(
            timeline(8, refreshed, record(8, "saving")), owner, resumed
        ))
        val saving = record(9, "reconciling")
        val saved = record(10, "saved", ""","gateway_sequence":11""")
        val verified = record(11, "verified", ""","gateway_sequence":12,"order":$updated""")
        assertThrows(IllegalArgumentException::class.java) {
            BrowserTimelineProtocol.read(timeline(9, record(9, "cancelled")), owner, dispatch)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BrowserTimelineProtocol.read(timeline(10, saving, saved.replace(":11", ":10")), owner, dispatch)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BrowserTimelineProtocol.read(timeline(11, saving, saved, verified.replace(updated, order)), owner, dispatch)
        }
        val end = checkNotNull(BrowserTimelineProtocol.read(timeline(11, saving, saved, verified), owner, dispatch))
        assertEquals(BrowserStep.Verified, end.latest?.step)
        assertEquals(620, end.latest?.order?.totalPence)
    }

    private fun pausedReview() =
        checkNotNull(BrowserTimelineProtocol.read(timeline(5, record(5, "paused")), owner, reviewed()))

    private val changeToA = record(6, "resuming", ""","pickup":"A","revision":1""")
    private val corrected = order.replace("\"pickup\":\"B\"", "\"pickup\":\"A\"")
    private val refreshedA = record(7, "review", ""","gateway_sequence":10,"revision":2,"order":$corrected""")

    @Test
    fun correctionBindsTheLastWitnessedRevisionAndOnlyTheOtherPickup() {
        val paused = pausedReview()
        val expected = Json.parseToJsonElement(
            """{"session_id":"lab-session","profile":"default","run_id":"$runId","sequence":5,"command":"resume_pickup_a","revision":1}"""
        )
        assertEquals(expected, BrowserTimelineProtocol.control(owner, paused, BrowserControl.ResumePickupA))
        for (ordinary in listOf(BrowserControl.Resume, BrowserControl.Stop)) {
            val request = BrowserTimelineProtocol.control(owner, paused, ordinary)
            assertEquals(setOf("session_id", "profile", "run_id", "sequence", "command"), request.keys)
            assertEquals(JsonPrimitive(ordinary.wire), request["command"])
        }
        assertThrows(IllegalArgumentException::class.java) {
            BrowserTimelineProtocol.control(owner, reviewed(), BrowserControl.ResumePickupA)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BrowserTimelineProtocol.control(owner, paused, BrowserControl.ResumePickupB)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BrowserTimelineProtocol.control(owner, paused.copy(events = listOf(paused.events.last())), BrowserControl.ResumePickupA)
        }
    }

    @Test
    fun resumingDoesNotClaimChangedFieldsUntilTheRefreshedReviewArrives() {
        val resuming = checkNotNull(BrowserTimelineProtocol.read(timeline(6, changeToA), owner, pausedReview()))
        assertEquals("A", resuming.latest?.pickup)
        assertEquals(1, resuming.latest?.revision)
        assertNull(resuming.latest?.order)
        assertEquals("B", resuming.lastReview?.order?.pickup)
        assertFalse(resuming.permits(BrowserControl.ResumePickupA))
        val pausedAgain = checkNotNull(BrowserTimelineProtocol.read(
            timeline(8, refreshedA, record(8, "paused")), owner, resuming
        ))
        assertEquals("A", pausedAgain.lastReview?.order?.pickup)
        assertFalse(pausedAgain.permits(BrowserControl.ResumePickupA))
        val back = BrowserTimelineProtocol.control(owner, pausedAgain, BrowserControl.ResumePickupB)
        assertEquals(JsonPrimitive("resume_pickup_b"), back["command"])
        assertEquals(JsonPrimitive(2), back["revision"])
        assertEquals(JsonPrimitive(8), back["sequence"])
        val validB = record(9, "resuming", ""","pickup":"B","revision":2""")
        val refreshedB = record(10, "review", ""","gateway_sequence":12,"revision":3,"order":$order""")
        val result = checkNotNull(BrowserTimelineProtocol.read(timeline(10, validB, refreshedB), owner, pausedAgain))
        assertEquals("B", result.latest?.order?.pickup)
    }

    @Test
    fun rejectsMalformedSamePickupOrUnboundResumption() {
        val paused = pausedReview()
        for (extra in listOf(
            ",\"pickup\":\"A\"", ""","revision":1""", ""","pickup":"B","revision":1""",
            ""","pickup":"C","revision":1""", ""","pickup":"A","revision":2""",
            ""","pickup":"A","revision":1,"quantity":5"""
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                BrowserTimelineProtocol.read(timeline(6, record(6, "resuming", extra)), owner, paused)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            BrowserTimelineProtocol.read(timeline(6, changeToA.replace("resuming", "stopping")), owner, paused)
        }
    }

    @Test
    fun rejectsAnyUnrequestedChangeOnTheCorrectedReviewBeforeAndAfterReconnect() {
        val paused = pausedReview()
        val resumed = checkNotNull(BrowserTimelineProtocol.read(timeline(6, changeToA), owner, paused))
        for (changed in listOf(order, corrected.replace("615", "614"), corrected.replace("B2", "B3"),
            corrected.replace(":3,", ":4,"))) {
            val invalid = refreshedA.replace(corrected, changed)
            assertThrows(IllegalArgumentException::class.java) {
                BrowserTimelineProtocol.read(timeline(7, changeToA, invalid), owner, paused)
            }
            assertThrows(IllegalArgumentException::class.java) {
                BrowserTimelineProtocol.read(timeline(7, invalid), owner, resumed)
            }
        }
    }

    @Test
    fun rejectsWrongSessionDuplicateAndUnreviewedFields() {
        assertThrows(IllegalArgumentException::class.java) {
            BrowserTimelineProtocol.read(timeline(1, received), owner.copy(sessionId = "other"), null)
        }
        val preview = checkNotNull(BrowserTimelineProtocol.read(timeline(4, received, gateway, catalogue, review), owner, null))
        assertThrows(IllegalArgumentException::class.java) {
            BrowserTimelineProtocol.read(timeline(5, review), owner, preview)
        }
        assertThrows(IllegalArgumentException::class.java) {
            val unsafe = review.replace("615}", """615,"path":"arbitrary"}""")
            BrowserTimelineProtocol.read(timeline(4, received, gateway, catalogue, unsafe), owner, null)
        }
    }
}
