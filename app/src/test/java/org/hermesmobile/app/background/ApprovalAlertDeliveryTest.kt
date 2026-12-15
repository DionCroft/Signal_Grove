package org.hermesmobile.app.background

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.data.StoredManagementLogin
import org.hermesmobile.app.network.ManagementTokens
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

    private val target = ManagementTarget("a".repeat(64), "https://fixture.invalid/dashboard/", "default", "password · owner")

    private fun login(
        scope: String = target.apiScope, url: String = target.url.trimEnd('/'), profile: String = target.profile,
        user: String = "owner", grant: String = "first", revision: Long = 4, expiry: Long = 300
    ) = StoredManagementLogin(scope, revision, buildJsonObject {
        put("url", url)
        put("profile", profile)
        put("native_login_id", grant)
        put("tokens", ManagementTokens("fixture", "fixture-refresh", "password", user, expiry).json())
    })

    @Test fun alertRequiresTheExactActiveSelectionAndAllowsItsTokenRotation() {
        val origin = login()
        fun current(active: StoredManagementLogin?, expected: ManagementTarget = target) =
            approvalSignInCurrent(expected, origin, active, nowSeconds = 100, debugBuild = false)
        assertTrue(current(origin))
        assertFalse(current(null))
        assertFalse(current(login(grant = "reauthenticated")))
        assertFalse(current(login(revision = 5)))
        assertFalse(current(login(user = "other")))
        assertFalse(current(login(profile = "other")))
        assertFalse(current(login(expiry = 100)))
        assertFalse(current(origin, target.copy(apiScope = "b".repeat(64))))
        assertFalse(current(origin, target.copy(url = "https://fixture.invalid/other/")))
        assertFalse(current(origin, target.copy(profile = "other")))
        assertFalse(current(origin, target.copy(actor = "password · other")))
        val renewing = origin.copy(row = origin.reserveRenewal())
        assertFalse(current(renewing))
        val rotated = ManagementTokens("rotated", "new-refresh", "password", "owner", 400)
        assertTrue(current(renewing.copy(row = renewing.refreshed(rotated))))
    }

    @Test fun sameServerSignInChangeAtPostWithdrawsWithoutClaimingTheApproval() = runBlocking {
        val monitor = Monitor()
        val origin = login()
        var selected = origin
        monitor.additionalGuard = { approvalSignInCurrent(target, origin, selected, 100, false) }
        monitor.afterNotify = { selected = login(grant = "another-login") }
        monitor.post()
        assertEquals(1, monitor.withdrawn)
        assertFalse(monitor.receipt)
        monitor.post()
        assertEquals(1, monitor.attempts)
        selected = origin
        monitor.afterNotify = {}
        monitor.post()
        monitor.post()
        assertEquals(2, monitor.attempts)
        assertTrue(monitor.receipt)
    }

    @Test fun failureToVerifyAfterPostingWithdrawsWithoutClaimingTheApproval() = runBlocking {
        val monitor = Monitor()
        monitor.afterNotify = { monitor.additionalGuard = { error("selection unavailable") } }
        val failure = runCatching { monitor.post() }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(1, monitor.withdrawn)
        assertFalse(monitor.receipt)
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
