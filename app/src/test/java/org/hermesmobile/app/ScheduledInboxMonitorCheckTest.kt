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
