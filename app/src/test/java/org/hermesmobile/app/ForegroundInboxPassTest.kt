package org.hermesmobile.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.hermesmobile.app.data.CanonicalInboxDao
import org.hermesmobile.app.data.CanonicalInboxSubscription
import org.hermesmobile.app.data.ForegroundInboxPass
import org.hermesmobile.app.data.ManagementTarget
import org.junit.Assert.*
import org.junit.Test

class ForegroundInboxPassTest {
    private val batch = List(ForegroundInboxPass.Limit + 1) { index ->
        CanonicalInboxSubscription("a".repeat(64), index.toString().padStart(64, '0'), "chat-$index", 1L, true)
    }

    @Test fun boundedVisitSkipsLookaheadAndKeepsPartialUntilAFullPassSucceeds() = runBlocking {
        val visited = mutableListOf<String>()
        val next = ForegroundInboxPass().advance(batch) { row ->
            visited += row.sessionRef
            row != batch.first()
        }
        assertEquals(batch.dropLast(1).map { it.sessionRef }, visited)
        assertEquals(batch[batch.lastIndex - 1].sessionKey, next.after)
        assertFalse(next.complete)
        assertFalse(next.toString().contains(checkNotNull(next.after)))
        val end = next.advance(batch.takeLast(1)) { true }
        assertNull(end.after)
        assertFalse(end.complete)
        val full = end.advance(batch) { true }
        assertFalse(full.complete)
        assertTrue(full.advance(batch.takeLast(1)) { true }.complete)
    }

    @Test fun cancellationCannotVisitTheNextConversation() = runBlocking {
        var reads = 0
        try {
            ForegroundInboxPass().advance(batch) {
                reads++
                throw CancellationException()
            }
            fail("Cancelled scan appeared successful")
        } catch (_: CancellationException) {
            assertEquals(1, reads)
        }
    }

    @Test fun preflightKeyIncludesExactActorProfileDashboardScopeAndHome() {
        val scope = "a".repeat(64)
        val owner = ManagementTarget(scope, "https://fixture.test/private/", "default", "fixture · first")
        fun key(target: ManagementTarget, home: String = scope, root: String = "/fixture/first") =
            CanonicalInboxDao.profileKey(target, home, root)
        val keys = setOf(
            key(owner), key(owner.copy(actor = "fixture · second")), key(owner.copy(profile = "second")),
            key(owner.copy(url = "https://fixture.test/second/")), key(owner.copy(apiScope = "b".repeat(64))),
            key(owner, home = "b".repeat(64)), key(owner, root = "/fixture/second")
        )
        assertEquals(7, keys.size)
        assertTrue(keys.all { it.matches(Regex("[a-f0-9]{64}")) })
    }
}
