package org.hermesmobile.app.background

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.hermesmobile.app.ui.Words
import java.util.UUID

/** Process-local ownership for a user-started, non-sticky monitor. A cancelled IO
 * callback must never publish into a later run or overwrite its terminal status. */
internal class ApprovalMonitorRuns {
    private val mutable = MutableStateFlow(Words.ApprovalMonitorInactive)
    val status = mutable.asStateFlow()
    private var owner: String? = null

    @Synchronized fun begin(): String? {
        if (owner != null) return null
        val id = UUID.randomUUID().toString()
        owner = id
        mutable.value = Words.ApprovalMonitorChecking
        return id
    }

    @Synchronized fun owns(id: String?) = id != null && owner == id

    @Synchronized fun report(id: String, progress: Words) {
        if (owns(id)) mutable.value = progress
    }

    @Synchronized fun finish(id: String?, outcome: Words): Boolean {
        if (!owns(id)) return false
        owner = null
        mutable.value = outcome
        return true
    }

    @Synchronized fun stop() {
        owner = null
        mutable.value = Words.ApprovalMonitorInactive
    }
}
