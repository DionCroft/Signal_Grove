package org.hermesmobile.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.hermesmobile.app.background.ApprovalNetworkChanges
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.data.CanonicalInboxNotice
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.data.ScheduledInboxMonitorCheck
import org.hermesmobile.app.data.ScheduledInboxMonitorPolling
import org.hermesmobile.app.data.ScopedScheduledInboxNotice
import org.hermesmobile.app.network.CanonicalScopeChanged
import org.hermesmobile.app.network.GatewayRpcException
import org.hermesmobile.app.network.GatewayUnavailable
import org.hermesmobile.app.network.HermesHttpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScheduledInboxMonitorCheckTest {
    private val firstKey = "a".repeat(64)
    private val secondKey = "b".repeat(64)
    private val readyNotice = ScopedScheduledInboxNotice(
        CanonicalFeedOwner(
            ManagementTarget("c".repeat(64), "https://fixture.test/", "default", "fixture · owner"),
            "d".repeat(64), "/fixture/profile", "runtime", "healthy", 1
        ),
        CanonicalInboxNotice("e".repeat(64), "healthy", "f".repeat(64), 1, 1, posted = false, seen = false)
    )

    @Test fun verifiedNoticeBacklogDrainsFourInOrderAndRechecksAfterPosting() {
        val pending = (1L..5).map { arrival ->
            readyNotice.notice.copy(noticeId = arrival.toString().repeat(64), arrival = arrival)
        }
        val full = ScheduledInboxMonitorCheck.forSubscription(null, readyNotice.owner, pending, catchingUp = false)
        assertEquals(pending.take(4), full.notices.map { it.notice })
        assertTrue(full.notices.all { it.owner == readyNotice.owner })
        assertTrue(full.morePendingNotices)
        assertTrue(ScheduledInboxMonitorPolling().after(full, postedNotice = true))

        val tail = ScheduledInboxMonitorCheck.forSubscription(null, readyNotice.owner, pending.drop(4), catchingUp = false)
        assertEquals(pending.drop(4), tail.notices.map { it.notice })
        assertFalse(tail.morePendingNotices)
        assertFalse(ScheduledInboxMonitorPolling().after(tail, postedNotice = true))
    }

    @Test fun blockedNoticeBacklogKeepsIdleDelayWithoutBreakingConversationRotation() {
        val pending = (1L..5).map { arrival -> readyNotice.notice.copy(arrival = arrival) }
        val batch = ScheduledInboxMonitorCheck.forSubscription(null, readyNotice.owner, pending, catchingUp = false)
        assertTrue(batch.morePendingNotices)
        val polling = ScheduledInboxMonitorPolling()
        assertFalse(polling.after(batch, postedNotice = false))
        assertTrue(polling.after(batch.copy(nextSessionKey = firstKey), postedNotice = false))
        assertTrue(polling.after(batch.copy(catchingUp = true), postedNotice = false))
    }

    @Test fun earlierBacklogProgressSurvivesOneWrapWithoutBypassingErrorBackoff() {
        val pending = (1L..5).map { arrival -> readyNotice.notice.copy(arrival = arrival) }
        val earlier = ScheduledInboxMonitorCheck.forSubscription(firstKey, readyNotice.owner, pending, catchingUp = false)
        val last = ScheduledInboxMonitorCheck(null, true, emptyList())
        val polling = ScheduledInboxMonitorPolling()
        assertTrue(polling.after(earlier, postedNotice = true))
        assertTrue(polling.after(last, postedNotice = false))

        assertTrue(polling.after(earlier, postedNotice = false))
        assertFalse(polling.after(last, postedNotice = false))

        assertTrue(polling.after(earlier, postedNotice = true))
        assertFalse(polling.after(last.copy(retry = true), postedNotice = false))
        assertFalse(polling.after(last, postedNotice = false))

        assertTrue(polling.after(earlier, postedNotice = true))
        polling.reset()
        assertFalse(polling.after(last, postedNotice = false))
    }

    @Test fun fullChannelTimeoutAfterSelectionKeepsProgressOnTheCurrentRoute() = runTest {
        val routes = ApprovalNetworkChanges()
        val revision = routes.current
        val result = routes.observe(revision) {
            ScheduledInboxMonitorCheck.scan { attempting ->
                withTimeoutOrNull<ScheduledInboxMonitorCheck>(25_000) {
                    attempting(firstKey)
                    awaitCancellation()
                } ?: throw GatewayUnavailable()
            }
        }
        assertEquals(25_000L, currentTime)
        assertEquals(ScheduledInboxMonitorCheck(firstKey, true, emptyList(), retry = true), result)

        val next = routes.observe(revision) {
            ScheduledInboxMonitorCheck.scan { attempting ->
                assertEquals(firstKey, result?.nextSessionKey)
                attempting(secondKey)
                ScheduledInboxMonitorCheck(secondKey, true, listOf(readyNotice))
            }
        }
        assertEquals(listOf(readyNotice), next?.notices)
        assertEquals(secondKey, next?.nextSessionKey)
    }

    @Test fun refusalDiscardsTheSelectedConversationContentAndStillRotates() = runTest {
        val result = ScheduledInboxMonitorCheck.scan { attempting ->
            attempting(firstKey)
            throw GatewayRpcException(4001)
        }
        assertTrue(result.subscribed)
        assertFalse(result.retry)
        assertEquals(firstKey, result.nextSessionKey)
        assertTrue(result.notices.isEmpty())
    }

    @Test fun aFailedLastConversationWrapsToStartAndRemainsRetryable() = runTest {
        val result = ScheduledInboxMonitorCheck.scan { attempting ->
            attempting(null)
            throw GatewayUnavailable()
        }
        assertEquals(ScheduledInboxMonitorCheck(null, true, emptyList(), retry = true), result)
        assertFalse(ScheduledInboxMonitorPolling().after(result, postedNotice = false))
    }

    @Test fun failuresBeforeChoosingAnAuthenticatedConversationDoNotAdvance() = runTest {
        val unavailable = GatewayUnavailable()
        val failure = runCatching {
            ScheduledInboxMonitorCheck.scan { throw unavailable }
        }.exceptionOrNull()
        assertSame(unavailable, failure)
    }

    @Test fun accountAndRouteFailuresDoNotBecomeConversationResults() = runTest {
        val failures = listOf(HermesHttpException(401), HermesHttpException(403), CanonicalScopeChanged(),
            GatewayRpcException(-32601), IllegalArgumentException("Fixture identity changed"),
            CancellationException("Fixture route closed"))
        for (failure in failures) {
            val actual = runCatching {
                ScheduledInboxMonitorCheck.scan { attempting ->
                    attempting(firstKey)
                    throw failure
                }
            }.exceptionOrNull()
            assertSame(failure, actual)
        }
    }
}
