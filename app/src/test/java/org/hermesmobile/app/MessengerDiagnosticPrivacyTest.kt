package org.hermesmobile.app

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.ManagementTokens
import org.junit.Assert.*
import org.junit.Test

class MessengerDiagnosticPrivacyTest {
    private val url = "https://fixture.invalid/private/"
    private val key = "synthetic-api-key"
    private val note = "synthetic confidential message"
    private val config = ServerConfig(url, key)
    private val body = buildJsonObject { put("input", note) }

    private fun assertPrivate(name: String, value: Any) {
        assertEquals("$name(redacted)", value.toString())
        assertEquals("[$name(redacted)]", listOf(value).toString())
    }

    @Test fun implicitLoginFormattingOmitsTokensAndPrivateRoutesButIdentityStillTracksTheLogin() {
        val tokens = ManagementTokens("synthetic-access", "synthetic-refresh", "password", "fixture-owner", 4000000000L)
        fun login(id: String) = StoredManagementLogin(config.scope, 1, buildJsonObject {
            put("profile", "fixture-profile")
            put("url", url)
            put("native_login_id", id)
            put("tokens", tokens.json())
        })
        val current = login("first")
        assertPrivate("ServerConfig", config)
        assertPrivate("SavedConnection", SavedConnection(config.scope, "Private account", url, false, true))
        assertPrivate("StoredManagementLogin", current)
        assertPrivate("HermesCapabilities", HermesCapabilities(note, body, body))
        assertEquals(key, config.token)
        assertEquals(tokens.refresh, current.tokens.refresh)
        assertEquals(config, config.copy())
        assertNotEquals(config.scope, config.copy(token = "different-key").scope)
        assertTrue(current.sameSelection(login("first")))
        assertFalse(current.sameSelection(login("second")))
    }

    @Test fun messagesAndRecoveryRequestsKeepExactFieldsButRenderWithoutPayloads() {
        val remote = RemoteSession("fixture-session", note)
        val row = RemoteMessage("assistant", note, 4, "m1", listOf(url))
        val conversation = Conversation("fixture-key", config.scope, remote.id, note, pendingInput = note, detailsJson = body.toString())
        val chat = ChatMessage("m1", conversation.key, row.role, note, telemetryJson = note, imagesJson = url)
        val turn = TurnRequest("runs", "v1/runs", body, "private-channel")
        assertPrivate("RemoteSession", remote)
        assertPrivate("SessionPage", SessionPage(listOf(remote), 1, false))
        assertPrivate("RemoteMessage", row)
        assertPrivate("MessageHistory", MessageHistory(remote.id, listOf(row)))
        assertPrivate("Conversation", conversation)
        assertPrivate("ChatMessage", chat)
        assertPrivate("TurnRequest", turn)
        assertPrivate("ToolEvent", ToolEvent("event", chat.sessionKey, "run", "fixture", "result", note, null, 1))
        assertPrivate("RunReport", RunReport("summary", chat.sessionKey, "run", "pending", "runs", note, "completed", 1))
        assertPrivate("ServerOperation", ServerOperation("op", config.scope, chat.sessionKey, "rename", note, note, note, note, 1))
        assertEquals(body, turn.body)
        assertEquals(note, conversation.pendingInput)
        assertEquals(note, chat.content)
        assertNotEquals(chat, chat.copy(content = "other"))
    }
}
