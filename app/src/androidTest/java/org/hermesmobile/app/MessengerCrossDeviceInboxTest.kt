package org.hermesmobile.app

import android.os.Build
import android.os.Bundle
import android.os.Process
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.CanonicalRuntimeBinding
import org.hermesmobile.app.network.GatewayProtocolException
import org.junit.Assert.*
import org.junit.Test

/** Normal CI runs the local regression. The optional paired phases require scripts/paired_inbox.py. */
class MessengerCrossDeviceInboxTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val owner = CanonicalFeedOwner(
        ManagementTarget("a".repeat(64), "https://fixture.invalid/", "default", "fixture"),
        "b".repeat(64), "/fixture/default", "runtime", "chat", 7
    )
    private val other = owner.copy(target = owner.target.copy(profile = "other"), profileId = "/fixture/other")
    private val ids = (1..3).map { it.toString().repeat(64) }

    @Test fun overlappingReadDoesNotMoveTheDeliveryOrRestoreItsAlert() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        if (args.containsKey("pairedInboxFixture") || args.containsKey("inboxFrame")) {
            check(args.getString("pairedInboxFixture") == "true")
            check(context.packageName == "org.hermesmobile.app.debug")
            check(Build.VERSION.SDK_INT in setOf(26, 37) && Build.HARDWARE in setOf("ranchu", "goldfish"))
            val encoded = checkNotNull(args.getString("inboxFrame"))
            require(encoded.length in 1..8192)
            paired(Json.parseToJsonElement(String(Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8)).jsonObject)
            return@runBlocking
        }

        val db = Room.inMemoryDatabaseBuilder(context, HermesDatabase::class.java).build()
        try {
            val dao = db.canonicalInbox()
            val quiet = CanonicalInboxPage("start", 0, emptyList())
            val initial = checkNotNull(dao.applyPage(owner, null, null, quiet))
            val baseline = checkNotNull(dao.applyPage(owner, initial, "start", quiet))
            val consent = checkNotNull(dao.subscribe(owner, baseline, null))
            val prefix = CanonicalInboxPage("middle", 2, ids.take(2))
            val checkpoint = checkNotNull(dao.applyPage(owner, baseline, "start", prefix, consent))
            val prior = checkNotNull(dao.find(owner, ids[1]))
            val read = setOf(ids[1])
            val withdrawn = dao.acknowledgeConfirmedReads(owner, checkpoint, consent, read)
            assertEquals(1, checkNotNull(withdrawn).size)
            val overlap = CanonicalInboxPage("tail", 2, ids.drop(1), readIds = read)
            checkNotNull(dao.applyPage(owner, checkpoint, "middle", overlap, consent))
            assertEquals(prior.arrival, checkNotNull(dao.find(owner, ids[1])).arrival)
            inspect(dao, 3, true)
        } finally {
            db.close()
        }
    }

    private suspend fun inspect(dao: CanonicalInboxDao, count: Int, secondRead: Boolean): JsonObject {
        val rows = dao.recent(owner).first().asReversed()
        val unread = dao.unreadCount(owner).first()
        val pending = dao.pendingAlerts(owner).map { it.deliveryId }
        assertEquals(ids.take(count), rows.map { it.deliveryId })
        assertEquals(ids.take(count).map { secondRead && it == ids[1] }, rows.map { it.seen })
        assertEquals(count - (if (secondRead) 1 else 0), unread)
        assertEquals(ids.take(count).filterNot { secondRead && it == ids[1] }, pending)
        assertNull(dao.subscription(other))
        assertNull(CanonicalInboxDao.cursorFor(other, dao.checkpoint(owner)))
        assertTrue(dao.recent(other).first().isEmpty())
        assertEquals(0, dao.unreadCount(other).first())
        assertTrue(dao.pendingAlerts(other).isEmpty())
        for (row in rows) {
            assertNull(dao.find(other, row.deliveryId))
            assertNull(dao.markSeen(other, row))
        }
        return buildJsonObject {
            put("order", JsonArray(rows.map { JsonPrimitive(it.deliveryId) }))
            put("read", JsonArray(rows.filter { it.seen }.map { JsonPrimitive(it.deliveryId) }))
            put("unread", unread)
            put("pending", JsonArray(pending.map { JsonPrimitive(it) }))
        }
    }

    private suspend fun consume(dao: CanonicalInboxDao, who: CanonicalFeedOwner, frame: JsonObject): CanonicalTranscriptPage {
        val previous = dao.checkpoint(who)
        val cursor = CanonicalInboxDao.cursorFor(who, previous)
        assertEquals(JsonPrimitive(cursor), frame["requested"])
        val transcript = CanonicalTranscriptPage.parse(
            frame.getValue("result").jsonObject, who.sessionId, cursor,
            withDeliveryIdentity = true, order = TranscriptOrder.Oldest, privateNoteOwner = who
        )
        val page = CanonicalInboxPage(
            checkNotNull(transcript.nextCursor), transcript.projectedRowCount,
            transcript.messages.mapNotNull { it.deliveryId }, transcript.reset, transcript.readIds
        )
        val consent = dao.subscription(who)
        if (page.readIds.isNotEmpty()) {
            checkNotNull(dao.acknowledgeConfirmedReads(who, previous, consent, page.readIds))
        }
        checkNotNull(dao.applyPage(who, previous, cursor, page, consent))
        return transcript
    }

    private suspend fun paired(input: JsonObject) {
        val run = input.getValue("run").jsonPrimitive.content
        require(run.matches(Regex("[0-9a-f]{32}")))
        val stage = input.getValue("stage").jsonPrimitive.content
        val name = "paired-inbox-$run.db"
        check(context.getDatabasePath(name).exists() == (stage != "prime"))
        val db = Room.databaseBuilder(context, HermesDatabase::class.java, name).build()
        try {
            val dao = db.canonicalInbox()
            if (stage != "prime") check(checkNotNull(dao.subscription(owner)).enabled)
            var request: JsonObject? = null
            if (stage == "catchup") {
                inspect(dao, 2, true)
                assertFalse(checkNotNull(dao.checkpoint(owner)).caughtUp)
            }
            val middle = dao.find(owner, ids[1])
            if (stage == "confirm") {
                inspect(dao, 3, false)
                val receipt = input.getValue("receipt").jsonObject
                val expected = CanonicalDeliveryRead(owner, ids[1], 2, false)
                val wrong = JsonObject(receipt + ("row_id" to JsonPrimitive(1)))
                check(runCatching { expected.requireAcknowledgement(wrong) }.exceptionOrNull() is GatewayProtocolException)
                expected.requireAcknowledgement(receipt)
                val withdrawn = mutableListOf<String>()
                val repository = CanonicalSessionsRepository(db.dao(), CompletableDeferred(Unit), dao) {
                    withdrawn.addAll(it)
                }
                val notice = dao.pendingAlerts(owner).single { it.deliveryId == ids[1] }
                assertEquals(2, repository.markScheduledDeliverySeen(owner, expected.id))
                assertEquals(listOf(notice.noticeId), withdrawn)
            }
            val pages = input.getValue("pages").jsonArray.map { consume(dao, owner, it.jsonObject) }
            val otherPage = consume(dao, other, input.getValue("other").jsonObject)
            check(otherPage.messages.isEmpty() && otherPage.readIds.isEmpty())
            if (middle != null) assertEquals(middle.arrival, checkNotNull(dao.find(owner, ids[1])).arrival)
            val checkpoint = checkNotNull(dao.checkpoint(owner))
            assertEquals(stage != "interrupt", checkpoint.caughtUp)
            val state = when (stage) {
                "prime" -> {
                    checkNotNull(dao.subscribe(owner, checkpoint, null))
                    inspect(dao, 0, false)
                }
                "read" -> {
                    val binding = CanonicalRuntimeBinding(owner.target, owner.homeId, owner.profileId,
                        owner.instanceId, owner.authorityEpoch, setOf("session-transcript-v1",
                            CanonicalTranscriptPage.DeliveryCapability, CanonicalTranscriptPage.PrivateNotesCapability))
                    val offered = pages.flatMap { it.messages }.filter { it.deliveryId == ids[1] }
                    assertEquals(2, offered.size)
                    val read = checkNotNull(offered.first().deliveryRead)
                    check(!read.seen && read.availableOn(binding, owner) && !read.availableOn(binding, other))
                    request = read.request()
                    inspect(dao, 3, false)
                }
                "interrupt" -> inspect(dao, 2, true)
                "confirm", "catchup", "verify" -> inspect(dao, 3, true)
                else -> error("Unexpected inbox stage")
            }
            val result = buildJsonObject {
                put("run", run)
                put("stage", stage)
                put("pid", Process.myPid())
                put("cursor", checkpoint.cursor)
                put("state", state)
                request?.let { put("request", it) }
            }
            instrumentation.sendStatus(2, Bundle().apply {
                putString("pairedInbox", Base64.getUrlEncoder().withoutPadding().encodeToString(
                    result.toString().toByteArray(Charsets.UTF_8)))
            })
            if (stage == "interrupt") {
                // Driver must stop this exact process while the checkpoint is durable and Room is open.
                Thread.sleep(45_000)
                error("Driver did not interrupt catch-up")
            }
        } finally {
            db.close()
        }
        if (stage == "verify") check(context.deleteDatabase(name))
    }
}
