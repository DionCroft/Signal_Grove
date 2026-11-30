package org.hermesmobile.app

import org.hermesmobile.app.background.ApprovalAlertKey
import org.hermesmobile.app.data.CanonicalApprovalNotice
import org.hermesmobile.app.data.CanonicalSessionSnapshot
import org.hermesmobile.app.network.CanonicalRuntimeBinding
import org.hermesmobile.app.network.SharedApproval
import org.hermesmobile.app.network.SharedApprovalNotice
import org.hermesmobile.app.network.SharedChatProtocol
import org.junit.Assert.*
import org.junit.Test

class ApprovalAlertTest {
    private val fixtures = CanonicalViewerFixtures
    private val session = fixtures.inventory().rows.single()
    private val owner = fixtures.owner.copy(sessionId = session.sessionId)
    private val request = SharedApproval("fixture-approval", 3, "read fixture", "Review the request", setOf("once", "deny"))

    private fun notice(binding: CanonicalRuntimeBinding = fixtures.binding): CanonicalApprovalNotice {
        val id = SharedChatProtocol.approvalFingerprint(request.id, request.command, request.description, request.choices)
        return CanonicalApprovalNotice(binding, session, SharedApprovalNotice(request.id, true, id))
    }

    @Test fun opaqueRouteRoundTripsOnlyInCanonicalForm() {
        val key = ApprovalAlertKey.from(owner, request)
        assertEquals(key, ApprovalAlertKey.parse(key.value))
        assertFalse(key.value.contains(request.id))
        assertNull(ApprovalAlertKey.parse(key.value + "/review"))
        assertNull(ApprovalAlertKey.parse(key.value.substringBefore('.') + ".03"))
        assertNull(ApprovalAlertKey.parse(key.value.substringBefore('.') + ".9223372036854775808"))
    }

    @Test fun alertCannotSelectAnotherRequestOrAuthority() {
        val notice = notice()
        assertTrue(ApprovalAlertKey.from(owner, request).matches(notice))
        assertFalse(ApprovalAlertKey.from(owner, request.copy(id = "another-approval")).matches(notice))
        assertFalse(ApprovalAlertKey.from(owner, request.copy(description = "Changed details")).matches(notice))
        assertFalse(ApprovalAlertKey.from(owner.copy(sessionId = "other"), request).matches(notice))
        assertFalse(ApprovalAlertKey.from(owner.copy(authorityEpoch = 8), request).matches(notice))
        assertFalse(ApprovalAlertKey.from(owner.copy(target = owner.target.copy(actor = "another actor")), request).matches(notice))
    }

    @Test fun notificationRequiresTheOriginalExecutionGenerationAfterReattaching() {
        val key = ApprovalAlertKey.from(owner, request)
        val notice = notice().forAlert(key.generation)
        fun snapshot(generation: Long) = CanonicalSessionSnapshot(owner, session.sessionId, "reported",
            "subscription", fixtures.cursor, 2, generation, true, 2, true)
        assertTrue(notice.matches(snapshot(3), request))
        assertFalse(notice.matches(snapshot(4), request.copy(generation = 4)))
        assertFalse(notice.matches(snapshot(3), request.copy(id = "adjacent-request")))
    }
}
