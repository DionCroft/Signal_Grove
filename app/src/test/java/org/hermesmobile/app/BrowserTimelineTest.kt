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
