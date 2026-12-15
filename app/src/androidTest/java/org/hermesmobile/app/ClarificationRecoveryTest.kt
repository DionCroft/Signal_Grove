package org.hermesmobile.app

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import org.junit.Assert.*
import org.junit.Test

class ClarificationRecoveryTest {
    @Test fun lostClarificationReplyReconcilesWithoutAnotherAnswerAfterDatabaseReopen() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "clarify-" + UUID.randomUUID() + ".db"
        fun open() = Room.databaseBuilder(context, HermesDatabase::class.java, name).build()
        val chat = Conversation("c", "scope", "s", runId = "r", status = "running", executionGeneration = 7L)
        val live = buildJsonObject {
            put("run_id", "r")
            put("session_id", "s")
            put("execution_generation", 7)
            put("status", "running")
            put("pending_controls", buildJsonArray {
                add(buildJsonObject {
                    put("prompt_id", "p")
                    put("kind", "clarify")
                    put("execution_generation", 7)
                    put("question", "Which image?")
                })
            })
        }
        val stale = JsonObject(live + ("execution_generation" to JsonPrimitive(8)))
        val settled = JsonObject(live + ("pending_controls" to JsonArray(emptyList())))
        val original = ControlProtocol.snapshot(live, chat.runId).single().stored(chat.key)
        var server = stale
        var answers = 0
        val api = object : FakeHermesApiClient() {
            override suspend fun run(id: String) = server
            override suspend fun respondControl(control: PendingControl, response: String) {
                answers++
                assertEquals("clarify", control.kind)
                assertEquals("p", control.requestId)
                assertEquals(7L, control.generation)
                assertEquals("Image two", response)
                throw IOException("Acknowledgement lost")
            }
        }
        var db = open()
        try {
            val repo = InteractionRepository(db.dao())
            db.dao().save(chat)
            db.dao().save(original)
            val wrong = runCatching { repo.respond(api, chat, original, "Image two") }.exceptionOrNull()
            assertTrue(wrong is IllegalArgumentException)
            assertEquals(0, answers)
            assertEquals(original, db.dao().control(original.key))

            server = live
            val lost = runCatching { repo.respond(api, chat, original, "Image two") }.exceptionOrNull()
            assertTrue(lost is IOException)
            assertEquals("unknown", db.dao().control(original.key)!!.state)
            db.close()
            db = open()
            db.dao().recoverControls()
            val reopened = InteractionRepository(db.dao())
            reopened.synchronize(chat, live)
            assertEquals(original.copy(state = "unknown"), db.dao().control(original.key))
            assertTrue(runCatching { reopened.respond(api, chat, original, "Image two") }.exceptionOrNull()
                is IllegalArgumentException)
            // The refreshed pending list settles the prompt. A late frame cannot revive it.
            reopened.synchronize(chat, settled)
            reopened.synchronize(chat, live)
            assertEquals(original.copy(state = "resolved"), db.dao().control(original.key))
            assertEquals(1, answers)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
