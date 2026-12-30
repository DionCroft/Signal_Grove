package org.hermesmobile.app.data

import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** A fixed, single-page proposal for the disposable notebook task. There is no Save operation here. */
internal data class BrowserPhonePlan(
    val runId: String,
    val step: BrowserStep,
    val revision: String,
    val order: BrowserOrder,
    private val element: String
) {
    val action: JsonObject get() = buildJsonObject {
        val operation = when (step) {
            BrowserStep.Catalogue, BrowserStep.QuantityEntered -> "choose"
            BrowserStep.ItemSelected -> "fill"
            BrowserStep.PickupSelected -> "request_review"
            else -> throw IllegalArgumentException("No form action at this step")
        }
        put("revision", revision)
        put("op", operation)
        put("element", element)
        if (step == BrowserStep.ItemSelected) put("value", 3)
    }

    override fun toString() = "BrowserPhonePlan(redacted)"
}

internal object BrowserPhonePlanProtocol {
    const val Method = "plugin.signal-grove-browser-lab.propose"
    val Steps = listOf(BrowserStep.Catalogue, BrowserStep.ItemSelected,
        BrowserStep.QuantityEntered, BrowserStep.PickupSelected)
    private val Revision = Regex("r[0-9a-f]{12}")
    private val Element = Regex("e[0-9a-f]{6}")
    private val Sku = Regex("B[1-3]|G1|N[0-9]{3}")

    fun requireLabOwner(owner: CanonicalFeedOwner) {
        val url = requireNotNull(owner.target.url.toHttpUrlOrNull())
        require(owner.target.profile == "default" && url.scheme == "http" && url.host == "127.0.0.1")
    }

    fun request(owner: CanonicalFeedOwner, timeline: BrowserTimeline): JsonObject {
        requireLabOwner(owner)
        require(timeline.phoneSteps && timeline.verifiedReceipt && timeline.lease == null && owner == timeline.phoneOwner)
        val event = requireNotNull(timeline.latest)
        val plan = requireNotNull(event.plan)
        require(event.step == plan.step && timeline.runId == plan.runId && event.sequence == timeline.events.size)
        require(event.sequence in 3..6 && Steps[event.sequence - 3] == event.step)
        require(timeline.serverMs - event.atMs in 0 until 25_000L)
        return buildJsonObject {
            put("session_id", owner.sessionId)
            put("profile", owner.target.profile)
            put("run_id", timeline.runId)
            put("sequence", event.sequence)
            put("proposal", plan.action)
        }
    }

    fun read(
        runId: String, step: BrowserStep, raw: JsonElement?, prior: List<BrowserObservation>
    ): BrowserPhonePlan {
        val page = requireNotNull(raw as? JsonObject)
        val revision = CanonicalFeedEvent.text(page, "revision", 13)
        require(Revision.matches(revision) && prior.none { it.plan?.revision == revision })
        if (step == BrowserStep.Catalogue) {
            require(page.keys == setOf("revision", "rows"))
            return select(runId, revision, requireNotNull(page["rows"] as? JsonArray))
        }

        val order = requireNotNull(prior.lastOrNull()?.plan).order
        require(page.keys == setOf("revision", "sku", "controls", "quantity", "pickup"))
        require(page["sku"] == JsonPrimitive(order.sku))
        val controls = requireNotNull(page["controls"] as? JsonArray)
        require(controls.size == 3 && controls.distinct().size == 3)
        val elements = controls.map(::element)
        // The first form is blank. Do not overwrite an unexpected or stale value.
        val quantity = if (step == BrowserStep.ItemSelected) JsonNull else JsonPrimitive(order.quantity)
        val pickup = if (step == BrowserStep.PickupSelected) JsonPrimitive(order.pickup) else JsonNull
        require(page["quantity"] == quantity && page["pickup"] == pickup)
        val target = when (step) {
            BrowserStep.ItemSelected -> elements[0]
            BrowserStep.QuantityEntered -> elements[1]
            BrowserStep.PickupSelected -> elements[2]
            else -> throw IllegalArgumentException("Unexpected form step")
        }
        return BrowserPhonePlan(runId, step, revision, order, target)
    }

    private fun select(runId: String, revision: String, rows: JsonArray): BrowserPhonePlan {
        require(rows.size == 4)
        val ids = mutableSetOf<String>()
        val skus = mutableSetOf<String>()
        val eligible = rows.mapNotNull { raw ->
            val row = requireNotNull(raw as? JsonObject)
            require(row.keys == setOf("id", "sku", "description", "stock", "unit_pence", "shipping_pence"))
            val id = element(row["id"])
            val sku = CanonicalFeedEvent.text(row, "sku", 4)
            require(Sku.matches(sku) && ids.add(id) && skus.add(sku))
            val description = CanonicalFeedEvent.text(row, "description", 14)
            require(description == "Blue notebook" || description == "Green notebook")
            val stock = number(row, "stock", 99)
            val total = 3 * number(row, "unit_pence", 999_999) + number(row, "shipping_pence", 999_999)
            if (description == "Blue notebook" && stock >= 3) {
                BrowserPhonePlan(runId, BrowserStep.Catalogue, revision, BrowserOrder(sku, 3, "B", total), id)
            } else null
        }
        val lowest = requireNotNull(eligible.minOfOrNull { it.order.totalPence })
        require(lowest <= 1_000_000) // The review protocol has the same upper bound.
        return requireNotNull(eligible.singleOrNull { it.order.totalPence == lowest })
    }

    private fun element(raw: JsonElement?): String {
        val id = requireNotNull(raw as? JsonPrimitive)
        require(id.isString && Element.matches(id.content))
        return id.content
    }

    private fun number(row: JsonObject, key: String, max: Long): Int =
        CanonicalFeedEvent.number(row, key).also { require(it <= max && row[key] == JsonPrimitive(it)) }.toInt()
}
