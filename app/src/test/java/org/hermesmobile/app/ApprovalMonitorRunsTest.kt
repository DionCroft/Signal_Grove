package org.hermesmobile.app

import org.hermesmobile.app.background.ApprovalMonitorRuns
import org.hermesmobile.app.ui.Words
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ApprovalMonitorRunsTest {
    private val runs = ApprovalMonitorRuns()

    @Test fun duplicateStartCannotReplaceTheOwnerOrItsProgress() {
        assertFalse(runs.owns(null))
        assertFalse(runs.finish(null, Words.ApprovalMonitorUnavailable))
        val id = checkNotNull(runs.begin())
        assertEquals(Words.ApprovalMonitorChecking, runs.status.value)
        runs.report(id, Words.TodayApprovalPartial)
        assertNull(runs.begin())
        assertTrue(runs.owns(id))
        assertEquals(Words.TodayApprovalPartial, runs.status.value)
    }

    @Test fun stoppedRunCannotReappearAfterLateScanOrTeardown() {
        val id = checkNotNull(runs.begin())
        runs.stop()
        for (late in listOf(Words.ApprovalMonitorRetry, Words.ApprovalMonitorActive, Words.TodayApprovalPartial)) {
            runs.report(id, late)
            assertEquals(Words.ApprovalMonitorInactive, runs.status.value)
        }
        assertFalse(runs.finish(id, Words.ManagementExpired))
        assertEquals(Words.ApprovalMonitorInactive, runs.status.value)
    }

    @Test fun staleNotificationStopAndOldServiceDestroyCannotStopReplacement() {
        val old = checkNotNull(runs.begin())
        runs.stop()
        val current = checkNotNull(runs.begin())
        assertNotEquals(old, current)
        assertFalse(runs.finish(old, Words.ApprovalMonitorInactive))
        assertTrue(runs.owns(current))
        runs.report(current, Words.ApprovalMonitorActive)
        assertFalse(runs.finish(old, Words.ApprovalMonitorInactive))
        assertEquals(Words.ApprovalMonitorActive, runs.status.value)
        assertTrue(runs.finish(current, Words.ApprovalMonitorInactive))
        assertFalse(runs.owns(current))
    }

    @Test fun backgroundResultAfterStopAndRestartCannotHideNewSignInRequired() {
        val old = checkNotNull(runs.begin())
        val entered = CountDownLatch(1)
        val complete = CountDownLatch(1)
        val io = Executors.newSingleThreadExecutor()
        try {
            val late = io.submit<Boolean> {
                check(runs.owns(old))
                entered.countDown()
                check(complete.await(5, TimeUnit.SECONDS))
                runs.report(old, Words.ApprovalMonitorActive)
                runs.finish(old, Words.ApprovalMonitorUnavailable)
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            runs.stop()
            val next = checkNotNull(runs.begin())
            assertTrue(runs.finish(next, Words.ApprovalMonitorSignIn))
            complete.countDown()
            assertFalse(late.get(5, TimeUnit.SECONDS))
            assertFalse(runs.finish(next, Words.ApprovalMonitorInactive))
            assertEquals(Words.ApprovalMonitorSignIn, runs.status.value)
            assertNotNull(runs.begin())
        } finally {
            complete.countDown()
            io.shutdownNow()
        }
    }
}
