package org.hermesmobile.app

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.FakeHermesApiClient
import org.junit.Assert.*
import org.junit.Test

/** Two bearer identities at one synthetic URL with identical remote session and message IDs. */
class MessengerCacheIsolationTest {
    @Test fun sameRemoteIdsStaySeparateAndSingleConversationDeletionLeavesTheOtherScopeIntact() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, HermesDatabase::class.java).build()
        try {
            val dao = database.dao()
            val repository = HermesSessionRepository(dao)
            val remote = "same-session"
            val first = ServerConfig("https://fixture.invalid/", "first")
            val second = first.copy(token = "second")
            suspend fun cache(config: ServerConfig, value: String): Conversation {
                dao.mergeRemoteSession(config.scope, RemoteSession(remote, value), 1)
                val chat = checkNotNull(dao.byRemoteId(config.scope, remote))
                val fixture = object : FakeHermesApiClient() {
                    override suspend fun history(id: String) =
                        MessageHistory(id, listOf(RemoteMessage("assistant", value, 1, "same-message")))
                }
                repository.importMessages(fixture, chat, exactSession = true)
                dao.save(ToolEvent("event-" + chat.key, chat.key, "run", "fixture", "preview", value, null, 1))
                dao.saveReport(RunReport("report-" + chat.key, chat.key, "run", "key", "runs", value, "completed", 1))
                return checkNotNull(dao.conversation(chat.key))
            }
            val a = cache(first, "private one")
            val b = cache(second, "private two")
            assertNotEquals(a.key, b.key)
            assertEquals(a, dao.conversations(first.scope).first().single())
            val before = dao.history(b.key).single()
            assertEquals("private one", dao.history(a.key).single().content)
            assertEquals("private two", before.content)
            assertEquals("ChatMessage(redacted)", before.toString())
            dao.deleteConversation(a.key)
            assertNull(dao.byRemoteId(first.scope, remote))
            assertTrue(dao.history(a.key).isEmpty())
            assertTrue(dao.events(a.key).first().isEmpty())
            assertNull(dao.report("report-" + a.key))
            assertEquals(b, dao.conversations(second.scope).first().single())
            assertEquals(before, dao.history(b.key).single())
            assertEquals("private two", dao.events(b.key).first().single().preview)
            assertEquals("private two", checkNotNull(dao.report("report-" + b.key)).telemetryJson)
        } finally { database.close() }
    }
}
