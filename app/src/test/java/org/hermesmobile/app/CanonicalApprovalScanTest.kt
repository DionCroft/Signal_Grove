package org.hermesmobile.app

import org.hermesmobile.app.background.ApprovalMonitorService
import org.hermesmobile.app.data.CanonicalApprovalScan
import org.hermesmobile.app.data.CanonicalApprovalScanCursor
import org.hermesmobile.app.data.CanonicalSessionInventory
import org.hermesmobile.app.data.CanonicalSessionScope
import org.hermesmobile.app.data.CanonicalStoredSession
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.network.CanonicalRuntimeBinding
import org.hermesmobile.app.network.SharedApprovalNotice
import org.hermesmobile.app.ui.Words
import org.junit.Assert.*
import org.junit.Test

class CanonicalApprovalScanTest {
    private fun inventory(
        ids: List<String> = listOf("c", "b", "a"),
        actor: String = "first", epoch: Long = 1, home: String = "home",
        instance: String = "instance", profile: String = "profile"
    ): CanonicalSessionInventory {
        val target = ManagementTarget("a".repeat(64), "https://fixture.invalid/", "default", actor)
        val owner = CanonicalRuntimeBinding(target, home, profile, instance, epoch)
        return CanonicalSessionInventory(owner, ids.map {
            CanonicalStoredSession(it, it, null, "", null, null, 0, null, false, "fixture")
        }, CanonicalSessionScope.Live)
    }

    @Test fun partialCoverageIsVisibleAndTheRunningServiceCanStillBeStopped() {
        val partial = ApprovalMonitorService.health(CanonicalApprovalScan(emptyList(), incomplete = true))
        val active = ApprovalMonitorService.health(CanonicalApprovalScan(emptyList(), incomplete = false))
        assertEquals(Words.TodayApprovalPartial, partial)
        assertEquals(Words.ApprovalMonitorActive, active)
        assertTrue(ApprovalMonitorService.running(partial))
        assertTrue(ApprovalMonitorService.running(active))
        assertFalse(ApprovalMonitorService.running(Words.ApprovalMonitorInactive))
    }

    @Test fun interruptedPollAdvancesAcrossReorderedOrRemovedRows() {
        val cursor = CanonicalApprovalScanCursor()
        assertEquals("a", cursor.sessions(inventory()).first())
        // Simulate the socket timing out while this first read is still pending.
        cursor.attempt("a")
        assertEquals(listOf("b", "c", "a"), cursor.sessions(inventory(listOf("c", "a", "b"))))
        cursor.attempt("b")
        assertEquals(listOf("c", "a"), cursor.sessions(inventory(listOf("a", "c"))))
        cursor.attempt("c")
        assertEquals("a", cursor.sessions(inventory()).first())
    }

    @Test fun oversizedSessionRotatesItsRequestsWithoutRememberingPreviousEvidence() {
        val cursor = CanonicalApprovalScanCursor()
        val requests = (0..255).map { SharedApprovalNotice("fixture-${it.toString().padStart(3, '0')}", true, "old") }
        cursor.sessions(inventory())
        val first = cursor.requests("a", requests, 128)
        val changed = requests.reversed().map { SharedApprovalNotice(it.id, true, "fresh") }
        val next = cursor.requests("a", changed, 128)
        assertEquals(128, first.size)
        assertEquals(128, next.size)
        assertEquals(requests.map { it.id }, (first + next).map { it.id })
        assertTrue(next.all { it.alertFingerprint == "fresh" })
        assertFalse(cursor.toString().contains("fixture"))
        assertFalse(cursor.toString().contains("first"))
    }

    @Test fun changingAuthorityResetsBothSessionAndRequestOffsets() {
        val notices = listOf(SharedApprovalNotice("first", true, "1"), SharedApprovalNotice("next", true, "2"))
        for (changed in listOf(inventory(actor = "other"), inventory(epoch = 2), inventory(home = "another"),
            inventory(instance = "replacement"), inventory(profile = "different"))) {
            val cursor = CanonicalApprovalScanCursor()
            cursor.sessions(inventory())
            cursor.attempt("a")
            assertEquals("first", cursor.requests("a", notices, 1).single().id)
            assertEquals("a", cursor.sessions(changed).first())
            assertEquals("first", cursor.requests("a", notices, 1).single().id)
        }
    }
}
