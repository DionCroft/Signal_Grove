package org.hermesmobile.app.data

import org.hermesmobile.app.network.CanonicalRuntimeBinding
import org.hermesmobile.app.network.SharedApprovalNotice

/** Only positive, generation-verified observations can be posted, even on an incomplete scan. */
internal class CanonicalApprovalScan(
    val observations: List<CanonicalApprovalObservation>,
    val incomplete: Boolean
) {
    override fun toString() = "CanonicalApprovalScan(redacted)"
}

/**
 * Owned by one running monitor. Never persist, replay, or use a cursor as authorization.
 * Sort each fresh live listing by stable ID. A server-side reorder or removed row cannot
 * keep the first slow session at the front. Live inventories have no continuation token.
 */
internal class CanonicalApprovalScanCursor {
    private var owner: CanonicalRuntimeBinding? = null
    private var lastSession: String? = null
    private val lastRequests = mutableMapOf<String, String>()

    fun sessions(inventory: CanonicalSessionInventory): List<String> {
        require(inventory.scope == CanonicalSessionScope.Live)
        if (owner?.sameAuthority(inventory.binding) != true) {
            lastSession = null
            lastRequests.clear()
        }
        owner = inventory.binding
        val ids = inventory.rows.map { it.sessionId }
        lastRequests.keys.retainAll(ids.toSet())
        return ids.rotatedAfter(lastSession) { it }
    }

    fun attempt(session: String) {
        lastSession = session
    }

    fun requests(session: String, pending: List<SharedApprovalNotice>, limit: Int): List<SharedApprovalNotice> {
        require(limit > 0)
        if (pending.size <= limit) {
            lastRequests.remove(session)
            return pending
        }
        val batch = pending.rotatedAfter(lastRequests[session]) { it.id }.take(limit)
        lastRequests[session] = batch.last().id
        return batch
    }

    private fun <T> List<T>.rotatedAfter(last: String?, id: (T) -> String): List<T> {
        val ordered = sortedBy(id)
        if (last == null) return ordered
        val index = ordered.indexOfFirst { id(it) > last }
        return if (index <= 0) ordered else ordered.drop(index) + ordered.take(index)
    }

    override fun toString() = "CanonicalApprovalScanCursor(redacted)"
}
