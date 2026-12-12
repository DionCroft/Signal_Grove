package org.hermesmobile.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.hermesmobile.app.ui.CanonicalPlaybackStatus
import org.hermesmobile.app.ui.awaitCompletionGrantExpiry
import org.hermesmobile.app.ui.completionPreparationFinished
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CanonicalCompletionGuardTest {
    @Test fun expiredGrantCancelsWithoutWaitingForAnotherViewerObservation() = runTest {
        val wallClock = 1_700_000_001_750L
        var expired = false
        launch {
            awaitCompletionGrantExpiry(1_700_000_003L) { wallClock + currentTime }
            expired = true
        }
        runCurrent()
        advanceTimeBy(1249L)
        runCurrent()
        assertFalse(expired)
        advanceTimeBy(1L)
        runCurrent()
        assertTrue(expired)
    }

    @Test fun stalledAndroidPreparationIsBounded() = runTest {
        val status = MutableStateFlow(CanonicalPlaybackStatus.Preparing)
        assertFalse(completionPreparationFinished(status))
        assertEquals(10_000L, currentTime)
    }

    @Test fun androidCallbackCompletesPreparationWithoutWaitingForDeadline() = runTest {
        val status = MutableStateFlow(CanonicalPlaybackStatus.Preparing)
        launch {
            delay(200L)
            status.value = CanonicalPlaybackStatus.Playing
        }
        assertTrue(completionPreparationFinished(status))
        assertEquals(200L, currentTime)
    }
}
