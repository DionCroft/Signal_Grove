package org.hermesmobile.app

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.CanonicalRuntimeBinding
import org.hermesmobile.app.network.MessengerFileProtocol
import org.hermesmobile.app.ui.canContinueShared
import org.hermesmobile.app.ui.canSendMessengerApi
import org.junit.Assert.*
import org.junit.Test

class NativeFileChatStorageTest {
    private val target = ManagementTarget("a".repeat(64), "https://fixture.invalid/", "default", "fixture · owner")
    private val home = "b".repeat(64)
    private val binding = CanonicalRuntimeBinding(target, home, "/fixture", "instance", 2,
        setOf("local-cli-create-v1", "durable-admission-v1", "event-replay-v1",
            "session-transcript-v1", MessengerFileProtocol.Capability),
        setOf("gui"), setOf("source", "request_id"))
    private val id = "local-" + "d".repeat(64)
    private val row = RemoteSession(id, "Synthetic chat", source = "local")

    private fun checkDatabase(block: suspend (HermesDao) -> Unit) = runBlocking<Unit> {
        val db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext, HermesDatabase::class.java
        ).build()
        try { block(db.dao()) } finally { db.close() }
    }

    @Test fun uncertainCreationBlocksAnotherRequestAndNeverClaimsAPrompt() = checkDatabase { dao ->
        val sent = NativeFileChatReview.prepare(binding, 1).receipt()
        dao.claimManagementOperation(sent)
        dao.recoverManagementOperations()
        assertEquals("unknown", dao.managementOperation(sent.key)?.state)
        val retry = NativeFileChatReview.prepare(binding, 1).receipt()
        assertTrue(runCatching { dao.claimManagementOperation(retry) }.exceptionOrNull() is ManagementOutcomePending)
        assertNull(dao.managementOperation(retry.key))
        assertNull(dao.byRemoteId(target.apiScope, id))
        assertTrue(dao.pendingSharedPrompts(home, id).isEmpty())
        dao.reviewManagementOperation(sent.key, target.resourceScope, target.url, home)
        assertEquals("reviewed", dao.managementOperation(sent.key)?.state)
        assertNull(dao.managementOperation(retry.key))
    }

    @Test fun nativeReadbackOpensOnlyTheSharedRouteAndPreservesApiSessions() = checkDatabase { dao ->
        val scope = target.apiScope
        val other = row.copy(id = "local-" + "e".repeat(64), source = SessionOrigin.Api)
        dao.mergeRemoteSession(scope, other, 1)
        assertNull(dao.rememberCreatedFileChat(scope, other.copy(source = "local")))
        assertEquals(SessionOrigin.Api, SessionOrigin.source(checkNotNull(dao.byRemoteId(scope, other.id))))
        val key = checkNotNull(dao.rememberCreatedFileChat(scope, row))
        val created = checkNotNull(dao.conversation(key))
        assertEquals(id, created.remoteId)
        assertTrue(canContinueShared(created))
        assertFalse(canSendMessengerApi(created, key, scope))
        assertTrue(dao.messages(key).first().isEmpty())
        assertTrue(dao.pendingSharedPrompts(home, id).isEmpty())
        assertEquals(key, dao.rememberCreatedFileChat(scope, row))
        assertEquals(2, dao.conversations(scope).first().size)
        assertNull(dao.byRemoteId("f".repeat(64), id))
    }
}
