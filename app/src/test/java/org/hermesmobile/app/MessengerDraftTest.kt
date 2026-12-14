package org.hermesmobile.app

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.IOException
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.hermesmobile.app.network.SharedChatProtocol
import org.hermesmobile.app.ui.MessengerDraft
import org.hermesmobile.app.ui.MessengerDraftStore
import org.junit.Assert.*
import org.junit.Test

class MessengerDraftTest {
    private class Disk(snapshot: Preferences = emptyPreferences()) : DataStore<Preferences> {
        override val data = MutableStateFlow(snapshot)
        var denyWrites = false
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            if (denyWrites) throw IOException()
            return transform(data.value).also { data.value = it }
        }
    }

    private val disk = Disk()
    private val secret = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    private val store = MessengerDraftStore(disk) { secret }
    private val chat = "account-1/profile-A/chat-1"

    private suspend fun TestScope.reopen(id: String = chat): MessengerDraft {
        val draft = MessengerDraft(id, store, this, StandardTestDispatcher(testScheduler))
        draft.open().join()
        return draft
    }

    @Test fun lostAcknowledgementCannotBecomeAnotherDraftAfterProcessDeath() = runTest {
        val message = "Just once"
        val draft = reopen()
        draft.edit(message)
        draft.claim(message, "original-id")
        assertEquals("", draft.text)
        val fresh = MessengerDraftStore(Disk(disk.data.value)) { secret }
        for (outcome in listOf(null, "sending", "unknown", "confirmed")) {
            assertEquals("", fresh.resume(chat) { assertEquals("original-id", it); outcome })
        }
        assertTrue(fresh.read(chat).isEmpty())
        assertFalse(disk.data.value.toString().contains("original-id"))
    }

    @Test fun refusalRestoresExactEditButAcceptanceCannotEraseNewIdenticalDraft() = runTest {
        val draft = reopen()
        draft.edit("test")
        draft.claim("test", "first")
        assertEquals("test", store.resume(chat) { "refused" })
        val reopened = reopen()
        reopened.claim("test", "second")
        reopened.edit("test")
        assertEquals("test", reopen().text)
        assertEquals("test", store.resume(chat) { "acknowledged" })
        assertEquals("test", store.read(chat))
    }

    @Test fun burstOfEditsSurvivesReopeningByOriginalIdentityOnly() = runTest {
        val editor = reopen()
        assertTrue(editor.ready)
        val message = "My private 草稿 🔒"
        editor.edit("M")
        editor.edit("My private")
        editor.edit(message)
        // Reopen before the queued IO gets a chance to run.
        assertEquals(message, reopen().text)
        assertEquals("", reopen("account-2/profile-A/chat-1").text)
        assertEquals("", reopen("account-1/profile-B/chat-1").text)
        assertEquals("", reopen("account-1/profile-A/chat-2").text)

        val snapshot = disk.data.value
        val row = snapshot.asMap().entries.single()
        assertFalse(row.key.name.contains("chat-1"))
        assertFalse(row.value.toString().contains(message))
        assertFalse(editor.toString().contains(message))
        assertEquals(message, MessengerDraftStore(Disk(snapshot)) { secret }.read(chat))
    }

    @Test fun acknowledgementDoesNotDiscardLaterEditsOrAnotherChat() = runTest {
        val editor = reopen()
        val other = reopen("other")
        other.edit("keep")
        editor.edit("first")
        editor.edit("message already accepted")
        editor.clearIfMatches("message already accepted")
        editor.edit("follow-up")
        editor.clearIfMatches("message already accepted")
        assertEquals("follow-up", reopen().text)
        editor.clearIfMatches("follow-up")
        assertEquals("", reopen().text)
        assertEquals("keep", reopen("other").text)
    }

    @Test fun assigningNewSessionMovesOnlyTheIntendedDraftAndNeverOverwrites() = runTest {
        val editor = reopen("new")
        editor.edit("unsent")
        editor.moveTo(chat)
        assertEquals("unsent", reopen().text)
        assertEquals("", reopen("new").text)
        val next = reopen("new")
        next.edit("second")
        next.moveTo(chat)
        assertEquals("unsent", reopen().text)
        assertEquals("second", reopen("new").text)
        assertTrue(next.error)
        assertTrue(next.ready)
    }

    @Test fun ciphertextCannotBeTransplantedIntoAnotherConversation() = runTest {
        store.save(chat, "first")
        val original = disk.data.value.asMap().entries.single()
        store.save("other", "second")
        val target = disk.data.value.asMap().keys.single { it != original.key }
        disk.edit { it[stringPreferencesKey(target.name)] = original.value as String }
        val wrong = reopen("other")
        assertTrue(wrong.error)
        assertFalse(wrong.ready)
        assertEquals("", wrong.text)
        assertEquals("first", reopen().text)
    }

    @Test fun failedSaveIsVisibleAndDoesNotEraseTheLastGoodValue() = runTest {
        store.save(chat, "saved")
        val editor = reopen()
        disk.denyWrites = true
        editor.edit("unsaved")
        assertEquals("saved", reopen().text)
        assertTrue(editor.error)
        assertEquals("unsaved", editor.text)
        disk.denyWrites = false
        val limit = "密".repeat(SharedChatProtocol.MaxPrompt)
        editor.edit(limit)
        editor.edit(limit + "x")
        assertEquals(limit, reopen().text)
        assertFalse(editor.error)
    }
}
