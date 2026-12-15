package org.hermesmobile.app

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.CanonicalScopeChanged
import org.junit.Assert.*
import org.junit.Test

/** No service, Android notification, session attachment or remote mutation is used here. */
class ForegroundInboxRecoveryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val target = ManagementTarget("a".repeat(64), "https://fixture.test/", "default", "fixture · owner")
    private val owner = CanonicalFeedOwner(target, "b".repeat(64), "/fixture/home", "instance", "chat", 7)
    private val key = CanonicalInboxDao.profileKey(target, owner.homeId, owner.profileId)
    private val delivery = "d".repeat(64)

    private fun page(next: String, vararg ids: String) = CanonicalInboxPage(next, ids.size, ids.toList())

    private suspend fun enroll(inbox: CanonicalInboxDao): CanonicalInboxSubscription {
        val first = checkNotNull(inbox.applyPage(owner, null, null, page("before")))
        val quiet = checkNotNull(inbox.applyPage(owner, first, first.cursor, page(first.cursor)))
        return checkNotNull(inbox.subscribe(owner, quiet, null))
    }

    @Test fun newlyArrivedDeliveryAfterColdReopenIsUnreadOnceAcrossReconnect() = runBlocking {
        val name = "foreground-inbox-${UUID.randomUUID()}"
        fun open() = Room.databaseBuilder(context, HermesDatabase::class.java, name).build()
        try {
            val original = open()
            try {
                assertFalse(original.canonicalInbox().hasActiveSubscriptions(key).first())
                enroll(original.canonicalInbox())
            } finally { original.close() }
            // Only the consent and earlier quiet checkpoint existed before the process stopped.
            val restored = open()
            try {
                val inbox = restored.canonicalInbox()
                assertTrue(inbox.hasActiveSubscriptions(key).first())
                val other = CanonicalInboxDao.profileKey(target.copy(actor = "fixture · other"), owner.homeId, owner.profileId)
                assertFalse(inbox.hasActiveSubscriptions(other).first())
                assertTrue(inbox.activeSubscriptions(other, null, 7).isEmpty())
                val subscribed = inbox.activeSubscriptions(key, null, 7).single()
                val reads = mutableListOf<String?>()
                suspend fun scan() = inbox.syncVerifiedInboxPages(owner, subscribed, 2, {}, { fail("Unexpected withdrawal") }) {
                    reads += it
                    if (it == "before") page("after", delivery) else page("after")
                }
                assertTrue(checkNotNull(scan()).caughtUp)
                val notice = inbox.pendingAlerts(owner).single()
                assertFalse(notice.posted)
                assertFalse(notice.seen)
                assertEquals(delivery, notice.deliveryId)
                assertEquals(1, checkNotNull(scan()).unread)
                assertEquals(listOf("before", "after", "after"), reads)
                assertEquals(listOf(notice), inbox.pendingAlerts(owner))
                assertEquals(subscribed, inbox.subscription(owner))
            } finally { restored.close() }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun wrongOwnerRevokedAndReplacedGrantsCannotReadOrCommit() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, HermesDatabase::class.java).build()
        try {
            val inbox = db.canonicalInbox()
            val consent = enroll(inbox)
            val before = checkNotNull(inbox.checkpoint(owner))
            val other = owner.copy(target = target.copy(profile = "other"))
            assertNull(inbox.syncVerifiedInboxPages(other, consent, 2, {}, {}) { error("Wrong owner read") })
            var reads = 0
            assertNull(inbox.syncVerifiedInboxPages(owner, consent, 2, {}, {}) {
                reads++
                val revoked = checkNotNull(inbox.revoke(owner, consent))
                assertFalse(inbox.hasActiveSubscriptions(key).first())
                checkNotNull(inbox.subscribe(owner, before, revoked.subscription))
                page("after", delivery)
            })
            assertEquals(1, reads)
            assertNull(inbox.syncVerifiedInboxPages(owner, consent, 2, {}, {}) { error("Stale consent read") })
            assertEquals(before, inbox.checkpoint(owner))
            assertNull(inbox.find(owner, delivery))
            assertTrue(inbox.pendingAlerts(owner).isEmpty())
        } finally { db.close() }
    }

    @Test fun loginLossBeforeCommitRejectsPageAndNextScanResumesVerifiedCheckpoint() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, HermesDatabase::class.java).build()
        try {
            val inbox = db.canonicalInbox()
            val consent = enroll(inbox)
            var allowed = true
            try {
                inbox.syncVerifiedInboxPages(owner, consent, 2, { if (!allowed) throw CanonicalScopeChanged() }, {}) {
                    allowed = false
                    page("lost", delivery)
                }
                fail("A lost login committed a new page")
            } catch (_: CanonicalScopeChanged) {
                assertEquals("before", inbox.checkpoint(owner)?.cursor)
                assertTrue(inbox.pendingAlerts(owner).isEmpty())
            }
            val partial = inbox.syncVerifiedInboxPages(owner, consent, 2, {}, {}) {
                if (it == "before") page("first", delivery) else page("second", delivery)
            }
            assertFalse(checkNotNull(partial).caughtUp)
            assertEquals(1, inbox.pendingAlerts(owner).size)
            val next = inbox.syncVerifiedInboxPages(owner, consent, 2, {}, {}) {
                assertEquals("second", it)
                page("second")
            }
            assertTrue(checkNotNull(next).caughtUp)
            assertEquals(1, inbox.pendingAlerts(owner).size)
        } finally { db.close() }
    }
}
