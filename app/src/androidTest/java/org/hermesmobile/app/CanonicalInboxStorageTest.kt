package org.hermesmobile.app

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.hermesmobile.app.data.ALL_HERMES_MIGRATIONS
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.data.CanonicalInboxDao
import org.hermesmobile.app.data.CanonicalInboxPage
import org.hermesmobile.app.data.CanonicalSessionInventory
import org.hermesmobile.app.data.CanonicalStoredSession
import org.hermesmobile.app.data.HermesDatabase
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.data.NotificationReceipt
import org.hermesmobile.app.network.CanonicalRuntimeBinding
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.UUID

class CanonicalInboxStorageTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val owner = CanonicalFeedOwner(
        ManagementTarget("a".repeat(64), "https://fixture.test/dashboard/", "default", "fixture · owner"),
        "b".repeat(64), "/fixture/inbox", "runtime-a", "stored-session", 7
    )
    private val first = "1".repeat(64)
    private val second = "2".repeat(64)
    private val third = "3".repeat(64)

    private fun page(cursor: String, vararg ids: String) = CanonicalInboxPage(cursor, ids.size, ids.toList())

    private fun database(name: String? = null): HermesDatabase = if (name == null) {
        Room.inMemoryDatabaseBuilder(context, HermesDatabase::class.java).build()
    } else {
        Room.databaseBuilder(context, HermesDatabase::class.java, name)
            .addMigrations(*ALL_HERMES_MIGRATIONS).build()
    }

    private inline fun <T> HermesDatabase.useDatabase(block: (HermesDatabase) -> T): T = try {
        block(this)
    } finally {
        close()
    }

    @Test fun inventoryUnreadCountsOnlyExactVerifiedRowsAndRuntime() = runBlocking {
        database().useDatabase { db ->
            val inbox = db.canonicalInbox()
            val zero = owner.copy(sessionId = "known-zero")
            val staleInstance = owner.copy(sessionId = "stale-instance", instanceId = "runtime-old")
            val staleEpoch = owner.copy(sessionId = "stale-epoch", authorityEpoch = owner.authorityEpoch - 1)
            val unlisted = owner.copy(sessionId = "unlisted")
            val unknown = owner.copy(sessionId = "unknown")
            checkNotNull(inbox.applyPage(owner, null, null, page("target", first)))
            checkNotNull(inbox.applyPage(zero, null, null, page("zero")))
            for (different in listOf(staleInstance, staleEpoch, unlisted, owner.copy(profileId = "/fixture/foreign"),
                owner.copy(target = owner.target.copy(apiScope = "d".repeat(64))))) {
                checkNotNull(inbox.applyPage(different, null, null, page("excluded", first, second)))
            }
            val binding = CanonicalRuntimeBinding(owner.target, owner.homeId, owner.profileId,
                owner.instanceId, owner.authorityEpoch)
            val inventory = CanonicalSessionInventory(binding, listOf(owner, zero, staleInstance, staleEpoch, unknown)
                .map { row -> CanonicalStoredSession("foreign-alias", row.sessionId, unlisted.sessionId, "Fixture",
                    null, null, 0, null, false, "fixture") })
            val counts = inbox.observeInventoryUnread(inventory)
            assertEquals(mapOf(owner.sessionId to 1, zero.sessionId to 0), counts.first())

            val delivery = checkNotNull(inbox.find(owner, first))
            assertTrue(checkNotNull(inbox.markSeen(owner, delivery)).changed)
            assertEquals(mapOf(owner.sessionId to 0, zero.sessionId to 0), counts.first())

            val current = inbox.checkpoint(owner)
            val restarted = owner.copy(instanceId = "runtime-new")
            checkNotNull(inbox.applyPage(restarted, current, null, page("restarted", first, second)))
            assertEquals(mapOf(zero.sessionId to 0), counts.first())
        }
    }

    @Test fun replayKeepsFirstArrivalAndSeenStatusAfterDatabaseReopens() = runBlocking {
        val name = "canonical-inbox-${UUID.randomUUID()}"
        try {
            database(name).useDatabase { db ->
                val inbox = db.canonicalInbox()
                val checkpoint = checkNotNull(inbox.applyPage(owner, null, null, page("initial", first, second)))
                val firstRow = checkNotNull(inbox.find(owner, first))
                val read = checkNotNull(inbox.markSeen(owner, firstRow))
                assertTrue(read.changed)
                assertNull(read.noticeId)
                assertFalse(checkNotNull(inbox.markSeen(owner, firstRow)).changed)
                assertNull(inbox.markSeen(owner, firstRow.copy(deliveryId = second)))
                val reset = checkNotNull(inbox.applyPage(owner, checkpoint, "initial", page("reset", first, third)))
                assertEquals(firstRow.arrival, checkNotNull(inbox.find(owner, first)).arrival)
                val caughtUp = checkNotNull(inbox.applyPage(owner, reset, "reset", page("reset")))
                assertTrue(caughtUp.caughtUp)
                assertEquals(reset.revision + 1, caughtUp.revision)
                assertEquals(caughtUp, inbox.applyPage(owner, caughtUp, "reset", page("reset")))
            }
            database(name).useDatabase { db ->
                val inbox = db.canonicalInbox()
                val rows = inbox.recent(owner, limit = 2).first()
                assertEquals(listOf(third, second), rows.map { it.deliveryId })
                val earlier = inbox.recent(owner, beforeArrival = rows.last().arrival).first().single()
                assertEquals(first, earlier.deliveryId)
                assertTrue(earlier.seen)
                assertEquals(2, inbox.unreadCount(owner).first())
                assertEquals("reset", inbox.checkpoint(owner)?.cursor)
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun racingPagesUseExactCheckpointAndLeaveNoRowsForTheLoser() = runBlocking {
        database().useDatabase { db ->
            val inbox = db.canonicalInbox()
            val start = checkNotNull(inbox.applyPage(owner, null, null, page("start", first)))
            val a = async { inbox.applyPage(owner, start, "start", page("a", second)) }
            val b = async { inbox.applyPage(owner, start, "start", page("b", third)) }
            val accepted = listOfNotNull(a.await(), b.await()).single()
            val winner = if (accepted.cursor == "a") second else third
            val loser = if (winner == second) third else second
            assertEquals(listOf(winner, first), inbox.recent(owner).first().map { it.deliveryId })
            assertNull(inbox.find(owner, loser))
            assertEquals(accepted, inbox.checkpoint(owner))
            try {
                inbox.applyPage(owner, accepted, accepted.cursor, page(accepted.cursor, loser))
                fail("A nonempty page cannot reuse its request cursor")
            } catch (_: IllegalArgumentException) {
                assertNull(inbox.find(owner, loser))
                assertEquals(accepted, inbox.checkpoint(owner))
            }
            val hiddenTail = checkNotNull(inbox.applyPage(owner, accepted, accepted.cursor, page("hidden-tail")))
            assertEquals("hidden-tail", hiddenTail.cursor)
            assertEquals(2, inbox.unreadCount(owner).first())
        }
    }

    @Test fun failedCheckpointWriteRollsBackAllNewDeliveries() = runBlocking {
        database().useDatabase { db ->
            val inbox = db.canonicalInbox()
            val start = checkNotNull(inbox.applyPage(owner, null, null, page("start", first)))
            val caughtUp = checkNotNull(inbox.applyPage(owner, start, "start", page("start")))
            val consent = checkNotNull(inbox.subscribe(owner, caughtUp, null))
            db.openHelper.writableDatabase.execSQL("""
                CREATE TRIGGER reject_inbox_advance BEFORE UPDATE ON canonical_inbox_checkpoints
                BEGIN SELECT RAISE(ABORT, 'fixture rollback'); END
            """.trimIndent())
            try {
                inbox.applyPage(owner, caughtUp, "start", page("blocked", second, third), consent)
                fail("The checkpoint trigger must abort the whole transaction")
            } catch (_: SQLiteException) {
                assertEquals(caughtUp, inbox.checkpoint(owner))
                assertEquals(listOf(first), inbox.recent(owner).first().map { it.deliveryId })
                assertTrue(inbox.pendingAlerts(owner).isEmpty())
            }
        }
    }

    @Test fun authorityChangesFenceStaleWritersAndKeepExactOwnerRows() = runBlocking {
        database().useDatabase { db ->
            val inbox = db.canonicalInbox()
            val original = checkNotNull(inbox.applyPage(owner, null, null, page("original", first)))
            val row = checkNotNull(inbox.find(owner, first))
            val otherOwners = listOf(
                owner.copy(target = owner.target.copy(apiScope = "d".repeat(64))),
                owner.copy(target = owner.target.copy(url = "https://fixture.test/another/dashboard/")),
                owner.copy(target = owner.target.copy(profile = "other")),
                owner.copy(target = owner.target.copy(actor = "fixture · other")),
                owner.copy(homeId = "c".repeat(64)),
                owner.copy(profileId = "/fixture/other"),
                owner.copy(sessionId = "another-session")
            )
            for (different in otherOwners) {
                assertNull(inbox.checkpoint(different))
                assertNull(inbox.find(different, first))
                assertEquals(0, inbox.unreadCount(different).first())
                assertNull(inbox.markSeen(different, row))
                assertNull(inbox.applyPage(different, original, null, page("foreign", second)))
            }

            val newAuthority = owner.copy(authorityEpoch = owner.authorityEpoch + 1)
            assertEquals("original", CanonicalInboxDao.cursorFor(owner, original))
            assertNull(CanonicalInboxDao.cursorFor(newAuthority, original))
            val reset = checkNotNull(inbox.applyPage(newAuthority, original, null, page("original", first, second)))
            assertEquals(original.revision + 1, reset.revision)
            assertNull(inbox.applyPage(owner, original, "original", page("stale", third)))
            assertNull(inbox.applyPage(owner, reset, null, page("older-epoch", third)))
            assertEquals(reset, inbox.checkpoint(newAuthority))
            assertEquals(listOf(second, first), inbox.recent(newAuthority).first().map { it.deliveryId })
            assertEquals(row.arrival, checkNotNull(inbox.find(newAuthority, first)).arrival)

            val restarted = newAuthority.copy(instanceId = "runtime-b", authorityEpoch = 1)
            assertNull(CanonicalInboxDao.cursorFor(restarted, reset))
            val latest = checkNotNull(inbox.applyPage(restarted, reset, null, page("restart", third)))
            assertNull(inbox.applyPage(newAuthority, reset, "original", page("old-instance")))
            assertEquals(latest, inbox.checkpoint(restarted))
            assertEquals(3, inbox.unreadCount(restarted).first())
        }
    }

    @Test fun optInRequiresVerifiedQuietBaselineAndNeverAlertsEarlierDeliveries() = runBlocking {
        database().useDatabase { db ->
            val inbox = db.canonicalInbox()
            val start = checkNotNull(inbox.applyPage(owner, null, null, page("start", first)))
            assertNull(inbox.subscribe(owner, start, null))
            val quiet = checkNotNull(inbox.applyPage(owner, start, "start", page("start")))
            assertTrue(quiet.caughtUp)
            val reset = checkNotNull(inbox.applyPage(owner, quiet, "start", CanonicalInboxPage("start", 0, emptyList(), reset = true)))
            assertFalse(reset.caughtUp)
            assertNull(inbox.subscribe(owner, quiet, null))
            assertNull(inbox.subscribe(owner, reset, null))
            val baseline = checkNotNull(inbox.applyPage(owner, reset, "start", page("start")))
            val subscribed = checkNotNull(inbox.subscribe(owner, baseline, null))
            assertEquals(owner.sessionId, subscribed.sessionRef)
            assertEquals(listOf(subscribed), inbox.activeSubscriptions(owner.target, owner.homeId, owner.profileId))
            assertTrue(inbox.activeSubscriptions(owner.target, owner.homeId, owner.profileId, subscribed.sessionKey).isEmpty())
            assertTrue(inbox.activeSubscriptions(owner.target.copy(actor = "other"), owner.homeId, owner.profileId).isEmpty())
            assertTrue(inbox.pendingAlerts(owner).isEmpty())
            val later = checkNotNull(inbox.applyPage(owner, baseline, "start", page("later", first, second), subscribed))
            assertFalse(later.caughtUp)
            assertEquals(2, inbox.unreadCount(owner).first())
            assertFalse(checkNotNull(inbox.find(owner, first)).seen)
            assertEquals(second, inbox.pendingAlerts(owner).single().deliveryId)
        }
    }

    @Test fun pendingNoticeSurvivesReopenUntilPostedOrAcknowledged() = runBlocking {
        val name = "canonical-inbox-notice-${UUID.randomUUID()}"
        try {
            val persisted = database(name).useDatabase { db ->
                val inbox = db.canonicalInbox()
                val start = checkNotNull(inbox.applyPage(owner, null, null, page("start")))
                val quiet = checkNotNull(inbox.applyPage(owner, start, "start", page("start")))
                val consent = checkNotNull(inbox.subscribe(owner, quiet, null))
                checkNotNull(inbox.applyPage(owner, quiet, "start", page("arrival", first, second), consent))
                inbox.pendingAlerts(owner)
            }
            database(name).useDatabase { db ->
                val inbox = db.canonicalInbox()
                val (post, acknowledge) = persisted
                assertEquals(persisted, inbox.pendingAlerts(owner))
                assertTrue(inbox.isCurrentAlert(owner, post))
                assertNull(inbox.findAlert(owner.target, "f".repeat(64), owner.profileId, post.noticeId))
                assertFalse(inbox.isCurrentAlert(owner.copy(sessionId = "different"), post))
                assertFalse(inbox.acknowledgeAlert(owner.copy(sessionId = "different"), acknowledge))
                assertTrue(inbox.markAlertPosted(owner, post))
                assertTrue(inbox.markAlertPosted(owner, post))
                assertFalse(inbox.isCurrentAlert(owner, post))
                assertEquals(listOf(acknowledge), inbox.pendingAlerts(owner))
                val route = checkNotNull(inbox.findAlert(owner.target, owner.homeId, owner.profileId, post.noticeId))
                assertEquals(post.sessionRef, route.sessionRef)
                assertTrue(route.posted)
                assertFalse(route.seen)
                assertTrue(inbox.acknowledgeAlert(owner, acknowledge))
                assertTrue(inbox.pendingAlerts(owner).isEmpty())
                assertEquals(1, inbox.unreadCount(owner).first())
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun revokedConsentFencesInFlightPageAndDoesNotResurrectItsAlertsOnReenable() = runBlocking {
        database().useDatabase { db ->
            val inbox = db.canonicalInbox()
            val start = checkNotNull(inbox.applyPage(owner, null, null, page("start")))
            val quiet = checkNotNull(inbox.applyPage(owner, start, "start", page("start")))
            val oldConsent = checkNotNull(inbox.subscribe(owner, quiet, null))
            val prior = checkNotNull(inbox.applyPage(owner, quiet, "start", page("old", first), oldConsent))
            val oldNotice = inbox.pendingAlerts(owner).single()
            val revocation = checkNotNull(inbox.revoke(owner, oldConsent))
            val revoked = revocation.subscription
            assertFalse(revoked.enabled)
            assertEquals(listOf(oldNotice.noticeId), revocation.noticeIds)
            assertEquals(revocation.noticeIds, inbox.revoke(owner, revoked)?.noticeIds)
            assertTrue(inbox.pendingAlerts(owner).isEmpty())
            assertNull(inbox.findAlert(owner.target, owner.homeId, owner.profileId, oldNotice.noticeId))
            assertNull(inbox.applyPage(owner, prior, "old", page("stale", second), oldConsent))
            assertEquals(prior, inbox.checkpoint(owner))
            val manual = checkNotNull(inbox.applyPage(owner, prior, "old", page("manual", second)))
            val baseline = checkNotNull(inbox.applyPage(owner, manual, "manual", page("manual")))
            val renewed = checkNotNull(inbox.subscribe(owner, baseline, revoked))
            assertTrue(renewed.consentRevision > oldConsent.consentRevision)
            assertNull(inbox.revoke(owner, oldConsent))
            assertFalse(inbox.markAlertPosted(owner, oldNotice))
            assertFalse(inbox.acknowledgeAlert(owner, oldNotice))
            assertNull(inbox.applyPage(owner, baseline, "manual", page("stale", third), oldConsent))
            checkNotNull(inbox.applyPage(owner, baseline, "manual", page("continued", first, second, third), renewed))
            val renewedNotice = inbox.pendingAlerts(owner).single()
            assertEquals(third, renewedNotice.deliveryId)
            assertNull(inbox.findAlert(owner.target, owner.homeId, owner.profileId, oldNotice.noticeId))
            assertEquals(setOf(oldNotice.noticeId, renewedNotice.noticeId),
                checkNotNull(inbox.revoke(owner, renewed)).noticeIds.toSet())
            assertEquals(3, inbox.unreadCount(owner).first())
        }
    }

    @Test fun upgradesVersion15KeepingExistingNotificationReceipts() = runBlocking {
        val name = "canonical-inbox-migration-${UUID.randomUUID()}"
        try {
            createLegacyFixture(name, 15) {
                execSQL("INSERT INTO notification_receipts VALUES ('fixture-alert', 1)")
            }
            database(name).useDatabase { db ->
                assertEquals(-1L, db.dao().claimNotification(NotificationReceipt("fixture-alert", 2L)))
                val inbox = db.canonicalInbox()
                assertNull(inbox.checkpoint(owner))
                assertEquals(0, inbox.unreadCount(owner).first())
                checkNotNull(inbox.applyPage(owner, null, null, page("first-page", first)))
                assertEquals(1, inbox.unreadCount(owner).first())
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun upgradesVersion16WithoutMarkingHistoryCaughtUpOrEnablingAlerts() = runBlocking {
        val name = "canonical-inbox-v16-${UUID.randomUUID()}"
        try {
            createLegacyFixture(name, 16) {
                execSQL("INSERT INTO canonical_inbox_checkpoints(profileKey,sessionKey,instanceKey,authorityEpoch,cursor,revision) VALUES ('profile','session','instance',7,'opaque',3)")
                execSQL("INSERT INTO canonical_inbox_deliveries(profileKey,sessionKey,deliveryId,seen,arrival) VALUES ('profile','session','earlier',1,4)")
            }
            database(name).useDatabase { db ->
                val sql = db.openHelper.readableDatabase
                sql.query("SELECT cursor, revision, caughtUp FROM canonical_inbox_checkpoints").use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals("opaque", rows.getString(0))
                    assertEquals(3L, rows.getLong(1))
                    assertEquals(0, rows.getInt(2))
                    assertFalse(rows.moveToNext())
                }
                sql.query("SELECT deliveryId, seen, arrival FROM canonical_inbox_deliveries").use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals("earlier", rows.getString(0))
                    assertEquals(1, rows.getInt(1))
                    assertEquals(4L, rows.getLong(2))
                    assertFalse(rows.moveToNext())
                }
                sql.query("SELECT (SELECT COUNT(*) FROM canonical_inbox_alerts) + (SELECT COUNT(*) FROM canonical_inbox_subscriptions)").use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals(0, rows.getInt(0))
                }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private fun createLegacyFixture(name: String, version: Int, seed: SQLiteDatabase.() -> Unit) {
        val schema = instrumentation.context.assets
            .open("org.hermesmobile.app.data.HermesDatabase/$version.json").bufferedReader()
            .use { JSONObject(it.readText()).getJSONObject("database") }
        context.openOrCreateDatabase(name, 0, null).use { sql ->
            val entities = schema.getJSONArray("entities")
            for (position in 0 until entities.length()) {
                val entity = entities.getJSONObject(position)
                sql.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", entity.getString("tableName")))
                val indices = entity.optJSONArray("indices") ?: continue
                for (index in 0 until indices.length()) {
                    val createIndex = indices.getJSONObject(index).getString("createSql")
                    sql.execSQL(createIndex.replace("\${TABLE_NAME}", entity.getString("tableName")))
                }
            }
            val setup = schema.getJSONArray("setupQueries")
            for (index in 0 until setup.length()) sql.execSQL(setup.getString(index))
            sql.seed()
            sql.version = version
        }
    }
}
