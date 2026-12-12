package org.hermesmobile.app.background

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalAlertDeliveryTest {
    private class Monitor {
        val delivery = ApprovalAlertDelivery()
        var enabled = true
        var accept = true
        var receipt = false
        var attempts = 0
        var withdrawn = 0
        var afterNotify: () -> Unit = {}
        var additionalGuard: suspend () -> Boolean = { true }

        suspend fun post(save: suspend () -> Unit = { receipt = true }) = delivery.post(
            allowed = { enabled && additionalGuard() },
            alreadyPosted = { receipt },
            notify = {
                attempts++
                afterNotify()
                accept
            },
            recordPosted = save,
            withdraw = { withdrawn++ }
        )
    }

    @Test fun blockedChannelAndRejectedPostRetryWithoutDuplicate() = runBlocking {
        val monitor = Monitor().apply { enabled = false }
        monitor.post()
        assertEquals(0, monitor.attempts)
        assertFalse(monitor.receipt)

        monitor.enabled = true
        monitor.accept = false
        monitor.post()
        assertEquals(1, monitor.attempts)
        assertFalse(monitor.receipt)

        monitor.accept = true
        monitor.post()
        monitor.post()
        assertEquals(2, monitor.attempts)
        assertTrue(monitor.receipt)
    }

    @Test fun changedRouteBeforeReceiptWithdrawsAndKeepsExactRequestRetryable() = runBlocking {
        val monitor = Monitor()
        monitor.afterNotify = { monitor.enabled = false }
        monitor.post()
        assertFalse(monitor.receipt)
        assertEquals(1, monitor.withdrawn)

        monitor.enabled = true
        monitor.afterNotify = {}
        monitor.post()
        monitor.post()
        assertEquals(2, monitor.attempts)
        assertTrue(monitor.receipt)
    }

    @Test fun simultaneousMonitorAndForegroundPostsUseOneAndroidNotification() = runBlocking {
        val monitor = Monitor()
        val writingReceipt = CompletableDeferred<Unit>()
        val finishWrite = CompletableDeferred<Unit>()
        val background = async {
            monitor.post {
                writingReceipt.complete(Unit)
                finishWrite.await()
                monitor.receipt = true
            }
        }
        writingReceipt.await()
        val foreground = async { monitor.post() }
        finishWrite.complete(Unit)
        background.await()
        foreground.await()
        assertEquals(1, monitor.attempts)
        assertTrue(monitor.receipt)
    }

    @Test fun cancellationDuringFinalGuardWithdrawsAndCanRetry() = runBlocking {
        val monitor = Monitor()
        val checking = CompletableDeferred<Unit>()
        val wait = CompletableDeferred<Unit>()
        var posted = false
        monitor.afterNotify = { posted = true }
        monitor.additionalGuard = {
            if (posted) {
                checking.complete(Unit)
                wait.await()
            }
            true
        }
        val background = launch { monitor.post() }
        checking.await()
        background.cancelAndJoin()
        assertEquals(1, monitor.withdrawn)
        assertFalse(monitor.receipt)

        monitor.additionalGuard = { true }
        monitor.post()
        assertEquals(2, monitor.attempts)
        assertTrue(monitor.receipt)
    }

    @Test fun cancellationDuringReceiptWriteKeepsAcceptedAlertAndReceiptTogether() = runBlocking {
        val monitor = Monitor()
        val writingReceipt = CompletableDeferred<Unit>()
        val finishWrite = CompletableDeferred<Unit>()
        val background = launch {
            monitor.post {
                writingReceipt.complete(Unit)
                finishWrite.await()
                monitor.receipt = true
            }
        }
        writingReceipt.await()
        background.cancel()
        finishWrite.complete(Unit)
        background.join()
        assertEquals(0, monitor.withdrawn)
        assertTrue(monitor.receipt)

        monitor.post()
        assertEquals(1, monitor.attempts)
    }
}
