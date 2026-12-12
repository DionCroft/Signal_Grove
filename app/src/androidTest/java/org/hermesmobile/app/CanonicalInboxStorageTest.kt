package org.hermesmobile.app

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
import org.hermesmobile.app.data.HermesDatabase
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.data.NotificationReceipt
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

    @Test fun replayKeepsFirstArrivalAndSeenStatusAfterDatabaseReopens() = runBlocking {
        val name = "canonical-inbox-${UUID.randomUUID()}"
        try {
            database(name).useDatabase { db ->
                val inbox = db.canonicalInbox()
                val checkpoint = checkNotNull(inbox.applyPage(owner, null, null, page("initial", first, second)))
                val firstRow = checkNotNull(inbox.find(owner, first))
                assertTrue(inbox.markSeen(owner, firstRow))
                assertFalse(inbox.markSeen(owner, firstRow))
                val reset = checkNotNull(inbox.applyPage(owner, checkpoint, "initial", page("reset", first, third)))
                assertEquals(firstRow.arrival, checkNotNull(inbox.find(owner, first)).arrival)
                assertEquals(reset, inbox.applyPage(owner, reset, "reset", page("reset")))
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
            db.openHelper.writableDatabase.execSQL("""
                CREATE TRIGGER reject_inbox_advance BEFORE UPDATE ON canonical_inbox_checkpoints
                BEGIN SELECT RAISE(ABORT, 'fixture rollback'); END
            """.trimIndent())
            try {
                inbox.applyPage(owner, start, "start", page("blocked", second, third))
                fail("The checkpoint trigger must abort the whole transaction")
            } catch (_: SQLiteException) {
                assertEquals(start, inbox.checkpoint(owner))
                assertEquals(listOf(first), inbox.recent(owner).first().map { it.deliveryId })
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
                assertFalse(inbox.markSeen(different, row))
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

    @Test fun upgradesVersion15KeepingExistingNotificationReceipts() = runBlocking {
        val name = "canonical-inbox-migration-${UUID.randomUUID()}"
        try {
            val schema = instrumentation.context.assets
                .open("org.hermesmobile.app.data.HermesDatabase/15.json").bufferedReader()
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
                sql.execSQL("INSERT INTO notification_receipts VALUES ('fixture-alert', 1)")
                sql.version = 15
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
}
