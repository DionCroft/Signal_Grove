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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.data.ManagementOperation
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.data.SharedPromptSummary
import org.hermesmobile.app.network.SharedChatProtocol
import org.hermesmobile.app.network.SharedPromptReceipt
import org.hermesmobile.app.network.SharedPromptStatus
import org.hermesmobile.app.ui.CanonicalViewerSelection
import org.hermesmobile.app.ui.messengerClaimState
import org.hermesmobile.app.ui.messengerDraftKey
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

    private val owner = ManagementTarget("a".repeat(64), "https://fixture.invalid/", "default", "owner")
    private val selected = CanonicalViewerSelection(owner, "c".repeat(64), 4L, "original-chat")
    private val shared = messengerDraftKey(owner.apiScope, selected.sessionId, selected)
    private val question = "An earlier message with a private model request"
    private val failure = SharedChatProtocol.receipt(
        CanonicalFeedOwner(owner, selected.home, "default", "runtime", selected.sessionId, 1L),
        Json.parseToJsonElement("""{
            "admission_id":"fixture-admission","sequence":3,"authority_epoch":1,"execution_generation":5,
            "ref":{"profile_id":"default","session_id":"original-chat"},
            "status":"terminal","outcome":"failed","result":{"final_response":"Private server diagnostic"}
        }""").jsonObject, expectedId = "fixture-admission"
    )
    private var ledger = ManagementOperation(
        "submission", owner.resourceScope, owner.apiScope, owner.url, owner.profile, owner.actor,
        "SharedChatPrompt", selected.sessionId, "{}", "confirmed", SharedPromptSummary.encode(failure), 1L, selected.home
    )

    private suspend fun TestScope.sharedEditor(source: MessengerDraftStore = store): MessengerDraft {
        val draft = MessengerDraft(shared, source, this, StandardTestDispatcher(testScheduler)) {
            messengerClaimState(shared, it, ledger)
        }
        draft.open().join()
        return draft
    }

    private suspend fun TestScope.submitDraft(): MessengerDraft {
        val draft = sharedEditor()
        draft.edit(question)
        draft.claim(question, "submission")
        return draft
    }

    @Test fun acknowledgedOrLostAdmissionStaysHiddenUntilFailedReceiptAndExplicitRecovery() = runTest {
        submitDraft()
        val durable = MessengerDraftStore(Disk(disk.data.value)) { secret }
        val receipt = ledger
        for (state in listOf("sending", "unknown", "acknowledged")) {
            ledger = receipt.copy(state = state)
            val pending = sharedEditor(durable)
            assertEquals("", pending.text)
            assertNull(pending.failedReview)
        }
        ledger = receipt
        val failed = sharedEditor(durable)
        assertEquals("", failed.text)
        val review = checkNotNull(failed.failedReview)
        assertFalse(ledger.resultSummary.contains(failure.reply))
        assertFalse(ledger.resultSummary.contains(question))
        assertFalse(disk.data.value.toString().contains(question))
        assertEquals("FailedDraftReview(redacted)", review.toString())
        failed.resolveFailure(review, restore = true)
        failed.resolveFailure(review, restore = false)
        val reopened = sharedEditor(durable)
        assertEquals(question, reopened.text)
        assertNull(reopened.failedReview)
    }

    @Test fun staleReviewCannotRestoreIntoAnotherOwnerOrOverwriteNewText() = runTest {
        val draft = submitDraft()
        draft.reconcileClaim().join()
        val previous = checkNotNull(draft.failedReview)
        val current = ledger
        for (foreign in listOf(
            current.copy(actor = "other"), current.copy(url = "https://different.invalid/"),
            current.copy(projectHome = "d".repeat(64)), current.copy(target = "other-chat"),
            current.copy(profile = "test"), current.copy(apiScope = "e".repeat(64)),
            current.copy(key = "other"), current.copy(resourceScope = "other"),
            current.copy(action = "Other")
        )) {
            assertNull(messengerClaimState(shared, "submission", foreign))
        }
        ledger = current.copy(state = "unknown")
        draft.resolveFailure(previous, restore = true)
        val hidden = sharedEditor()
        assertEquals("", hidden.text)
        assertNull(hidden.failedReview)
        ledger = current
        val newer = sharedEditor()
        val stale = checkNotNull(newer.failedReview)
        newer.edit("Keep my new text")
        newer.resolveFailure(stale, restore = true)
        assertEquals("Keep my new text", sharedEditor().text)
    }

    @Test fun preAdmissionRefusalRestoresButTerminalFailureRequiresReviewAndCanBeDiscarded() = runTest {
        val editor = submitDraft()
        val confirmed = ledger
        ledger = confirmed.copy(state = "refused", resultSummary = "")
        editor.reconcileClaim().join()
        assertEquals(question, editor.text)
        assertNull(editor.failedReview)
        ledger = confirmed.copy(key = "second-submission")
        editor.claim(question, "second-submission")
        editor.reconcileClaim().join()
        assertEquals("", editor.text)
        editor.resolveFailure(checkNotNull(editor.failedReview), restore = false)
        val reopened = sharedEditor()
        assertEquals("", reopened.text)
        assertNull(reopened.failedReview)
        assertTrue(disk.data.value.asMap().isEmpty())
    }

    @Test fun onlyAnExplicitTerminalFailureAddsAReviewFlagToTheReceipt() = runTest {
        val editor = submitDraft()
        val outcomes = listOf(
            SharedPromptStatus.Terminal to "completed", SharedPromptStatus.Terminal to "cancelled",
            SharedPromptStatus.Terminal to "unknown", SharedPromptStatus.Terminal to null,
            SharedPromptStatus.Queued to "failed", SharedPromptStatus.Started to "failed",
            SharedPromptStatus.Unknown to "failed"
        )
        for ((status, outcome) in outcomes) {
            val summary = SharedPromptSummary.encode(SharedPromptReceipt("a", 1, status, outcome))
            assertEquals("""{"admission_id":"a","sequence":1}""", summary)
            assertFalse(SharedPromptSummary.failed(summary))
        }
        assertFalse(SharedPromptSummary.failed("""{"terminal_failure":true}"""))
        assertFalse(SharedPromptSummary.failed("""{"admission_id":"a","sequence":-1,"terminal_failure":true}"""))
        assertFalse(SharedPromptSummary.failed("""{"admission_id":"a","sequence":1,"terminal_failure":"true"}"""))
        ledger = ledger.copy(state = "reviewed")
        editor.reconcileClaim().join()
        assertEquals("", editor.text)
        assertNull(editor.failedReview)
        assertTrue(disk.data.value.asMap().isEmpty())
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
