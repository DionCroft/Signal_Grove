package org.hermesmobile.app

import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.CanonicalRuntimeBinding
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Test

class MessengerPolicyTest {
    private val scope = "a".repeat(64)
    private val target = ManagementTarget(scope, "https://server.invalid/", "default", "owner")
    private fun chat(id: String, source: String = "api_server", status: String = "idle") =
        Conversation("$scope:$id", scope, id, title = "Test $id", status = status,
            detailsJson = SessionOrigin.retain("", source))

    @Test fun oneWritablePathAndNoPendingReplay() {
        val api = chat("one")
        assertTrue(canSendMessengerApi(null, "", scope))
        assertTrue(canSendMessengerApi(api, api.key, scope))
        assertFalse(canSendMessengerApi(null, api.key, scope))
        assertFalse(canSendMessengerApi(api, "other", scope))
        assertFalse(canSendMessengerApi(api, api.key, "b".repeat(64)))
        for (status in listOf("submitting", "running", "unknown", "waiting_for_approval", "queued")) {
            assertFalse(canSendMessengerApi(api.copy(status = status), api.key, scope))
        }
        assertFalse(canContinueShared(api))
        val shared = chat("two", "cli")
        assertFalse(canSendMessengerApi(shared, shared.key, scope))
        assertTrue(canContinueShared(shared))
        assertFalse(canContinueShared(shared.copy(transport = "compat")))
        assertFalse(canContinueShared(chat("unknown", "unknown")))
    }

    @Test fun sessionEchoCannotRedirectAnExistingConversation() {
        requireMessengerEcho("first", "first")
        requireMessengerEcho("first", "")
        assertThrows(org.hermesmobile.app.network.HistoryReadChanged::class.java) {
            requireMessengerEcho("first", "second")
        }
    }

    @Test fun draftBindingsAreUnambiguousAndSeparatedByAuthority() {
        val a = CanonicalViewerSelection(target, "home", 1, "chat")
        fun key(s: CanonicalViewerSelection) = messengerDraftKey(s.target.apiScope, s.sessionId, s)
        assertEquals(key(a), key(a.copy(contextGeneration = 3)))
        assertNotEquals(key(a), messengerDraftKey(scope, a.sessionId))
        assertNotEquals(key(a), key(a.copy(sessionId = "chat2")))
        assertNotEquals(key(a), key(a.copy(home = "home2")))
        assertNotEquals(key(a), key(a.copy(target = target.copy(profile = "other"))))
        assertNotEquals(key(a), key(a.copy(target = target.copy(actor = "another person"))))
        assertNotEquals(key(a), key(a.copy(target = target.copy(url = "https://elsewhere.invalid/"))))
        assertNotEquals(messengerDraftKey("a:b", "c"), messengerDraftKey("a", "b:c"))
    }

    private fun review(epoch: Long = 1, title: String = "test", model: String = "model", id: String = "session",
        count: Long = 1, resolved: String = id, who: ManagementTarget = target, started: Double? = null,
        exact: Boolean = true) : CanonicalResumeReview {
        val capabilities = if (exact) setOf("session-reconnect-exact-v1") else emptySet()
        val binding = CanonicalRuntimeBinding(who, "home", "profileId", "instance", epoch, capabilities)
        val row = CanonicalStoredSession(id, id, resolved, title, "cli", model, count, started,
            reportedRunning = count > 1, fingerprint = "proof-$count")
        return CanonicalSessionInventory(binding, listOf(row)).review(id)
    }

    @Test fun unknownOpeningCanBlockAnotherChatButOnlyForTheExactOwnerAndHome() {
        val selection = CanonicalViewerSelection(target, "b".repeat(64), 1, "current-chat")
        val previous = ManagementOperation("first", target.resourceScope, scope, target.url, target.profile,
            target.actor, CanonicalResumeAction.Id, "previous-chat", "", "unknown", "", 1L, selection.home)
        val current = previous.copy(key = "second", target = selection.sessionId)
        val ignored = listOf(
            previous.copy(resourceScope = "other"),
            previous.copy(apiScope = "c".repeat(64)),
            previous.copy(url = "https://other.invalid/"),
            previous.copy(profile = "other"),
            previous.copy(actor = "other"),
            previous.copy(projectHome = "d".repeat(64)),
            previous.copy(projectHome = ""),
            previous.copy(target = "  "),
            previous.copy(action = "CanonicalWorkspace"),
            previous.copy(action = "Toggle")
        ) + listOf("sending", "acknowledged", "confirmed", "refused", "reviewed").map {
            previous.copy(state = it)
        }
        assertNull(messengerOpeningToReview(selection, ignored))
        assertNull(messengerOpeningToReview(selection.copy(home = " "), listOf(previous.copy(projectHome = " "))))
        assertEquals(previous, messengerOpeningToReview(selection, ignored + previous + current))
        assertEquals(current, messengerOpeningToReview(selection, listOf(current, previous)))
    }

    @Test fun automaticReattachmentRequiresSameReviewedConversation() {
        val grant = MessengerResume(review())
        assertFalse(MessengerResume(review(exact = false)).matches(review()))
        assertFalse(review(id = "local-0123456789abcdef").exactReconnectAvailable)
        assertFalse(review(id = "x".repeat(513)).exactReconnectAvailable)
        assertFalse(review(epoch = 0).exactReconnectAvailable)
        assertFalse(grant.matches(review(exact = false)))
        assertTrue(grant.matches(review(count = 12)))
        assertFalse(grant.matches(review(epoch = 2)))
        assertFalse(grant.matches(review(started = 10.0)))
        assertFalse(grant.matches(review(who = target.copy(actor = "other"))))
        assertFalse(grant.matches(review(who = target.copy(profile = "other"))))
        assertFalse(grant.matches(review(id = "different")))
        assertFalse(grant.matches(review(resolved = "alias")))
        assertFalse(grant.matches(review(title = "changed")))
        assertFalse(grant.matches(review(model = "other")))
    }

    @Test fun navigationCannotDisplayTheLastThreadsMessages() {
        val old = ChatMessage("id", "old", "user", "old private message")
        val current = ChatMessage("current", "new", "assistant", "new reply")
        assertEquals(listOf("new reply"), storedBubbles("new", listOf(old, current)).map { it.text })
        assertTrue(storedBubbles("", listOf(old)).isEmpty())
        assertFalse(storedBubbles("new", listOf(current)).toString().contains(current.content))
        val shown = chat("visible", "cli")
        val rows = listOf(shown, chat("hidden").copy(hidden = true), chat("another"))
        assertEquals(listOf(shown), messengerSearch(rows,"  CLI "))
        assertEquals(2, messengerSearch(rows, "test").size)
        assertTrue(messengerSearch(rows,"hidden").isEmpty())
    }

    @Test fun transcriptUsesOnlyValidServerTimesAndHonorsRedaction() {
        val session = "original"
        val response = buildJsonObject {
            put("session_id", session)
            put("reset", false)
            put("next_cursor", JsonNull)
            putJsonArray("rows") {
                listOf(JsonPrimitive(1_800_000_000.125), JsonPrimitive("untrusted"), JsonNull).forEachIndexed { i, time ->
                    addJsonObject {
                        put("row_kind", "message"); put("role", "assistant"); put("text", "reply")
                        put("timestamp", time)
                        if (i == 2) put("display_content", "")
                    }
                }
            }
        }
        val bubbles = liveBubbles(CanonicalTranscriptPage.parse(response, session, null))
        assertEquals(listOf(1_800_000_000_125L, null), bubbles.map { it.time })
    }
}
