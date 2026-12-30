package org.hermesmobile.app.data

import kotlinx.serialization.json.*

internal enum class BrowserStep(val wire: String) {
    Received("received"), GatewayStarted("gateway_started"), Catalogue("catalogue"),
    ItemSelected("item_selected"), QuantityEntered("quantity_entered"), PickupSelected("pickup_selected"),
    Review("review"), ReviewChanged("review_changed"), Paused("paused"), Resuming("resuming"), Saving("saving"),
    Stopping("stopping"), Reconciling("reconciling"), Cancelled("cancelled"),
    Saved("saved"), Verified("verified"), Denied("denied");
    val finished get() = this == Verified || this == Denied || this == Cancelled || this == ReviewChanged
}

internal enum class BrowserControl(val wire: String, val pickup: String? = null) {
    Pause("pause"), Resume("resume"), Stop("stop"),
    ResumePickupA("resume_pickup_a", "A"), ResumePickupB("resume_pickup_b", "B");

    fun available(step: BrowserStep?, review: BrowserObservation? = null) = when (this) {
        Pause -> step == BrowserStep.Review
        Resume -> step == BrowserStep.Paused
        ResumePickupA, ResumePickupB -> step == BrowserStep.Paused && review?.step == BrowserStep.Review &&
            (review.revision ?: 0) > 0 && review.order?.pickup == (if (pickup == "A") "B" else "A")
        Stop -> step == BrowserStep.Review || step == BrowserStep.Paused ||
            step == BrowserStep.Resuming || step == BrowserStep.Saving
    }
}

internal data class BrowserOrder(val sku: String, val quantity: Int, val pickup: String, val totalPence: Int) {
    override fun toString() = "BrowserOrder(redacted)"
}

internal enum class BrowserClosureReason(val wire: String) {
    Expired("expired"), WrongProfile("wrong_profile"), Revoked("revoked")
}

internal data class BrowserObservation(
    val sequence: Int, val atMs: Long, val step: BrowserStep, val order: BrowserOrder?,
    val revision: Int?, val gatewaySequence: Long?,
    // Only a requested change. The updated order must come from a later browser observation.
    val pickup: String? = null,
    val reference: String? = null,
    val plan: BrowserPhonePlan? = null,
    val reason: BrowserClosureReason? = null
) {
    override fun toString() = "BrowserObservation($step)"
}

internal enum class BrowserProgress { Active, WaitingForGateway, WorkerStalled, NoNewStep, Disconnected, Finished }

internal data class BrowserTimeline(
    val runId: String, val serverMs: Long, val heartbeatMs: Long?, val events: List<BrowserObservation>,
    val lease: BrowserLease? = null,
    val verifiedReceipt: Boolean = false,
    val phoneSteps: Boolean = false,
    internal val phoneOwner: CanonicalFeedOwner? = null
) {
    val sequence get() = events.lastOrNull()?.sequence ?: 0
    val latest get() = events.lastOrNull()
    val lastReview get() = events.lastOrNull { it.step == BrowserStep.Review }
    val canControl get() = lease == null || lease.status == BrowserLeaseStatus.Held
    fun matchesOwner(owner: CanonicalFeedOwner) = !phoneSteps || phoneOwner == owner
    fun permits(command: BrowserControl) = when {
        lease?.status == BrowserLeaseStatus.StopOnly -> command == BrowserControl.Stop &&
            (latest?.step == BrowserStep.Review || latest?.step == BrowserStep.Saving)
        else -> canControl && command.available(latest?.step, lastReview)
    }

    fun progress(connected: Boolean, sinceReadMs: Long): BrowserProgress {
        val event = latest ?: return BrowserProgress.Active
        if (event.step.finished) return BrowserProgress.Finished
        if (!connected) return BrowserProgress.Disconnected
        val age = ageMs(event.atMs, sinceReadMs)
        if (event.step == BrowserStep.Received) {
            return if (age >= StaleAfterMs) BrowserProgress.WaitingForGateway else BrowserProgress.Active
        }
        if (heartbeatMs == null || ageMs(heartbeatMs, sinceReadMs) >= StaleAfterMs) return BrowserProgress.WorkerStalled
        return if (age >= StaleAfterMs && event.step != BrowserStep.Review && event.step != BrowserStep.Paused) BrowserProgress.NoNewStep
        else BrowserProgress.Active
    }

    fun ageMs(atMs: Long, sinceReadMs: Long): Long = (serverMs - atMs).coerceAtLeast(0) +
        sinceReadMs.coerceIn(0, 24 * 60 * 60 * 1000L)

    override fun toString() = "BrowserTimeline(redacted)"

    companion object { private const val StaleAfterMs = 15_000L }
}

/** Only typed fixture facts can reach the card. Tool output and page text are never interpreted. */
internal object BrowserTimelineProtocol {
    const val Method = "plugin.signal-grove-browser-lab.timeline"
    const val Control = "plugin.signal-grove-browser-lab.control"
    const val HostCapability = "plugin-rpc-v1"
    private val RunId = Regex("[a-f0-9]{32}")
    private val Sku = Regex("[A-Za-z0-9_-]{1,24}")
    private val Reference = Regex("ORDER-[0-9A-F]{12}")
    private const val MaxEvents = 32

    fun control(owner: CanonicalFeedOwner, timeline: BrowserTimeline, command: BrowserControl) = buildJsonObject {
        require(RunId.matches(timeline.runId) && timeline.sequence in 1..MaxEvents)
        require(timeline.matchesOwner(owner) && timeline.permits(command))
        if (command.pickup != null) put("revision", checkNotNull(timeline.lastReview?.revision))
        put("session_id", owner.sessionId)
        put("profile", owner.target.profile)
        put("run_id", timeline.runId)
        put("sequence", timeline.sequence)
        put("command", command.wire)
        timeline.lease?.let { put("generation", it.generation) }
    }

    fun request(owner: CanonicalFeedOwner, previous: BrowserTimeline?) = buildJsonObject {
        put("session_id", owner.sessionId)
        put("profile", owner.target.profile)
        put("run_id", previous?.runId?.let(::JsonPrimitive) ?: JsonNull)
        put("after", previous?.sequence ?: 0)
    }

    fun read(result: JsonObject, owner: CanonicalFeedOwner, previous: BrowserTimeline?): BrowserTimeline? =
        read(result, owner, previous) { error("Lease status required") }

    inline fun read(
        result: JsonObject, owner: CanonicalFeedOwner, previous: BrowserTimeline?, resolve: (String) -> BrowserLease
    ): BrowserTimeline? {
        require(result.keys == setOf("version", "session_id", "run"))
        require(result["version"] == JsonPrimitive(1) && result["session_id"] == JsonPrimitive(owner.sessionId))
        val raw = result["run"]
        if (raw == JsonNull) {
            require(previous == null)
            return null
        }
        val run = raw as? JsonObject ?: error("Invalid browser timeline")
        require(run.keys - "controller_lease" - "verified_receipt" - "phone_steps" ==
            setOf("run_id", "profile", "server_ms", "heartbeat_ms", "latest_sequence", "events"))
        val leased = "controller_lease" in run
        val verifiedReceipt = "verified_receipt" in run
        val phoneSteps = "phone_steps" in run
        if (phoneSteps) {
            require(run["phone_steps"] == JsonPrimitive(1) && verifiedReceipt && !leased)
            BrowserPhonePlanProtocol.requireLabOwner(owner)
        }
        if (leased) require(run["controller_lease"] == JsonPrimitive(1))
        if (verifiedReceipt) require(run["verified_receipt"] == JsonPrimitive(1))
        if (previous != null) {
            require(leased == (previous.lease != null))
            require(verifiedReceipt == previous.verifiedReceipt)
            require(phoneSteps == previous.phoneSteps && (!phoneSteps || owner == previous.phoneOwner))
        }
        require(run["profile"] == JsonPrimitive(owner.target.profile))
        val id = CanonicalFeedEvent.text(run, "run_id", 32).also { require(RunId.matches(it)) }
        val checked = previous?.also { require(it.runId == id) }
        val now = number(run, "server_ms", Long.MAX_VALUE)
        val beat = run["heartbeat_ms"].takeUnless { it == JsonNull }?.let { number(run, "heartbeat_ms", now) }
        val end = number(run, "latest_sequence", MaxEvents.toLong()).toInt()
        val after = checked?.sequence ?: 0
        val delta = run["events"] as? JsonArray ?: error("Invalid browser timeline")
        require(end >= after && delta.size == end - after)
        val events = checked?.events.orEmpty().toMutableList()
        for (item in delta) {
            val row = item as? JsonObject ?: error("Invalid browser observation")
            val event = observation(row, now, verifiedReceipt, phoneSteps, id, events)
            require(event.sequence == events.size + 1)
            require(canFollow(events.lastOrNull(), event, phoneSteps))
            // Control events have no gateway cursor. Compare across them, including after reconnect.
            event.gatewaySequence?.let { sequence ->
                require(sequence > (events.lastOrNull { it.gatewaySequence != null }?.gatewaySequence ?: 0L))
            }
            if (event.pickup != null) {
                val prior = events.last { it.step == BrowserStep.Review }
                require(event.revision == prior.revision && event.pickup != prior.order?.pickup)
            }
            if (event.step == BrowserStep.Review || event.step == BrowserStep.ReviewChanged) {
                val prior = events.lastOrNull { it.step == BrowserStep.Review }
                require(checkNotNull(event.revision) > (prior?.revision ?: 0))
                if (phoneSteps && prior == null) require(event.order == requireNotNull(events.last().plan).order)
                // A normal resume must preserve the whole order. Only an explicit correction may change pickup.
                if (event.step == BrowserStep.Review && events.last().step == BrowserStep.Resuming) {
                    val original = checkNotNull(prior?.order)
                    require(event.order == original.copy(pickup = events.last().pickup ?: original.pickup))
                }
            }
            if (event.step == BrowserStep.Verified) {
                require(event.order == events.last { it.step == BrowserStep.Review }.order)
            }
            events.add(event)
        }
        // Resolve only after validating the owner, run and entire delta. A failed status read is never legacy.
        val lease = if (leased) resolve(id) else null
        if (previous?.lease != null) require(checkNotNull(lease).generation >= previous.lease.generation)
        return BrowserTimeline(id, now, beat, events.toList(), lease, verifiedReceipt, phoneSteps,
            if (phoneSteps) owner else null)
    }

    private fun observation(
        row: JsonObject, now: Long, verifiedReceipt: Boolean, phoneSteps: Boolean,
        runId: String, prior: List<BrowserObservation>
    ): BrowserObservation {
        val step = BrowserStep.entries.single { row["kind"] == JsonPrimitive(it.wire) }
        val review = step == BrowserStep.Review || step == BrowserStep.ReviewChanged
        val order = review || step == BrowserStep.Verified
        val receipt = verifiedReceipt && step == BrowserStep.Verified
        val corrected = step == BrowserStep.Resuming && "pickup" in row
        val revision = review || corrected
        val planned = phoneSteps && step in BrowserPhonePlanProtocol.Steps
        val reason = if (phoneSteps && step == BrowserStep.Denied && "reason" in row) {
            requireNotNull(BrowserClosureReason.entries.singleOrNull { row["reason"] == JsonPrimitive(it.wire) })
        } else null
        val canonical = order || planned || step == BrowserStep.Catalogue || step == BrowserStep.Saved
        val expected = buildSet {
            addAll(listOf("sequence", "at_ms", "kind"))
            if (order) add("order")
            if (receipt) add("reference")
            if (planned) add("page")
            if (reason != null) add("reason")
            if (revision) add("revision")
            if (corrected) add("pickup")
            if (canonical) add("gateway_sequence")
        }
        require(row.keys == expected)
        return BrowserObservation(
            number(row, "sequence", MaxEvents.toLong()).toInt(), number(row, "at_ms", now), step,
            if (order) fields(row["order"] as? JsonObject ?: error("Invalid browser review")) else null,
            if (revision) number(row, "revision", Int.MAX_VALUE.toLong()).toInt().also { require(it > 0) } else null,
            if (canonical) number(row, "gateway_sequence", Long.MAX_VALUE).also { require(it > 0) } else null,
            if (corrected) pickup(row) else null,
            if (receipt) CanonicalFeedEvent.text(row, "reference", 18).also { require(Reference.matches(it)) } else null,
            if (planned) BrowserPhonePlanProtocol.read(runId, step, row["page"], prior) else null,
            reason
        )
    }

    private fun canFollow(last: BrowserObservation?, next: BrowserObservation, phoneSteps: Boolean): Boolean =
        (last == null || next.atMs >= last.atMs) && when (last?.step) {
            null -> next.step == BrowserStep.Received
            BrowserStep.Received -> next.step == BrowserStep.GatewayStarted
            BrowserStep.GatewayStarted -> next.step == BrowserStep.Catalogue
            BrowserStep.Catalogue -> next.step == (if (phoneSteps) BrowserStep.ItemSelected else BrowserStep.Review)
            BrowserStep.ItemSelected -> phoneSteps && next.step == BrowserStep.QuantityEntered
            BrowserStep.QuantityEntered -> phoneSteps && next.step == BrowserStep.PickupSelected
            BrowserStep.PickupSelected -> phoneSteps && next.step == BrowserStep.Review
            BrowserStep.Review -> next.step in setOf(BrowserStep.ReviewChanged, BrowserStep.Paused,
                BrowserStep.Stopping, BrowserStep.Saving, BrowserStep.Saved, BrowserStep.Denied)
            BrowserStep.Paused -> next.step == BrowserStep.Resuming || next.step == BrowserStep.Stopping
            BrowserStep.Resuming -> next.step == BrowserStep.Review || next.step == BrowserStep.Stopping
            BrowserStep.Stopping -> next.step == BrowserStep.Cancelled
            BrowserStep.Saving -> next.step == BrowserStep.Saved || next.step == BrowserStep.Reconciling
            BrowserStep.Reconciling -> next.step == BrowserStep.Saved
            BrowserStep.Saved -> next.step == BrowserStep.Verified
            BrowserStep.Verified, BrowserStep.Denied, BrowserStep.Cancelled, BrowserStep.ReviewChanged -> false
        }

    internal fun fields(row: JsonObject): BrowserOrder {
        require(row.keys == setOf("sku", "quantity", "pickup", "currency", "total_pence"))
        require(row["currency"] == JsonPrimitive("GBP"))
        val sku = CanonicalFeedEvent.text(row, "sku", 24).also { require(Sku.matches(it)) }
        val pickup = pickup(row)
        val quantity = number(row, "quantity", 99).toInt().also { require(it > 0) }
        return BrowserOrder(sku, quantity, pickup, number(row, "total_pence", 1_000_000).toInt())
    }

    private fun pickup(row: JsonObject) =
        CanonicalFeedEvent.text(row, "pickup", 1).also { require(it == "A" || it == "B") }

    private fun number(row: JsonObject, name: String, max: Long): Long =
        CanonicalFeedEvent.number(row, name).also { require(it <= max && row[name] == JsonPrimitive(it)) }
}
