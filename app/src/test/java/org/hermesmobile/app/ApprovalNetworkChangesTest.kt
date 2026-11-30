package org.hermesmobile.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.hermesmobile.app.background.ApprovalNetworkChanges
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ApprovalNetworkChangesTest {
    @Test fun handoverCancelsOnlyTheStaleReadAndAllowsTheNextObservation() = runTest {
        val routes = ApprovalNetworkChanges()
        val previous = routes.current
        var readStarted = false
        var readCancelled = false
        val old = async {
            routes.observe<String>(previous) {
                readStarted = true
                try {
                    awaitCancellation()
                } finally {
                    readCancelled = true
                }
            }
        }
        runCurrent()
        assertTrue(readStarted)
        routes.changed()
        runCurrent()
        assertNull(old.await())
        assertTrue(readCancelled)
        assertEquals("new approval", routes.observe(routes.current) { "new approval" })
    }

    @Test fun aHandoverWakesBackoffAndAnUnchangedRouteStillUsesTheTimer() = runTest {
        val routes = ApprovalNetworkChanges()
        val throttled = async { routes.waitForNextCheck(routes.current, 60_000) }
        runCurrent()
        advanceTimeBy(1_000)
        assertFalse(throttled.isCompleted)
        routes.changed()
        runCurrent()
        assertTrue(throttled.isCompleted)
        assertEquals(1_000L, currentTime)

        val periodic = async { routes.waitForNextCheck(routes.current, 12_000) }
        runCurrent()
        advanceTimeBy(12_000)
        runCurrent()
        assertTrue(periodic.isCompleted)
        assertEquals(13_000L, currentTime)
    }

    @Test fun errorsFromAReadOnThePreviousRouteAreIgnored() = runTest {
        val routes = ApprovalNetworkChanges()
        val previous = routes.current
        val observed = routes.observe<String>(previous) {
            routes.changed()
            throw IOException("stale route failed")
        }
        assertNull(observed)
    }

    @Test fun failuresFromTheCurrentRouteReachTheMonitor() = runTest {
        val routes = ApprovalNetworkChanges()
        val failure = IOException("fixture read failed")
        val observed = runCatching {
            routes.observe<String>(routes.current) { throw failure }
        }.exceptionOrNull()
        assertEquals(IOException::class.java, observed?.javaClass)
        assertEquals(failure.message, observed?.message)
    }
}
