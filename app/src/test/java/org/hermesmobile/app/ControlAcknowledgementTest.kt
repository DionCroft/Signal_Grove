package org.hermesmobile.app

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.hermesmobile.app.data.ServerConfig
import org.hermesmobile.app.network.ControlRequest
import org.hermesmobile.app.network.OkHttpHermesApiClient
import org.junit.Assert.*
import org.junit.Test

class ControlAcknowledgementTest {
    private fun checkReplies(kind: String, accepted: Boolean, replies: List<String>, generation: Long? = 3L) = runBlocking {
        val response = if (kind == "approval") "deny" else "Second"
        val control = ControlRequest("r", "p", generation, kind, "Review this sample?", listOf("once", "deny")).stored("chat")
        MockWebServer().use { server ->
            val api = OkHttpHermesApiClient(ServerConfig(server.url("p/test/").toString(), "fixture", true), true)
            replies.forEachIndexed { index, reply ->
                server.enqueue(MockResponse().setBody(reply))
                val failure = runCatching { api.respondControl(control, response) }.exceptionOrNull()
                if (accepted) assertNull("Fixture $index", failure)
                else assertTrue("Fixture $index", failure is IllegalArgumentException)
                assertEquals(index + 1, server.requestCount)
                val sent = server.takeRequest()
                assertEquals("POST", sent.method)
                assertEquals("/p/test/v1/runs/r/$kind", sent.path)
            }
        }
    }

    @Test fun acceptsAuthorityAndLegacyAcknowledgementsWithoutInventingEchoes() {
        checkReplies("approval", true, listOf(
            """{"run_id":"r","prompt_id":"p","status":"resolved"}""",
            """{"run_id":"r","request_id":"p","status":"resolved"}""",
            """{"run_id":"r","prompt_id":"p","request_id":"p","execution_generation":3,"status":"already_resolved"}"""
        ))
        checkReplies("clarify", true, listOf(
            """{"run_id":"r","prompt_id":"p","status":"resolved"}""",
            """{"run_id":"r","prompt_id":"p","status":"resolved","execution_generation":3,"answer":"Second"}"""
        ))
        checkReplies("approval", true, listOf(
            """{"object":"hermes.run.approval_response","run_id":"r","choice":"deny","request_id":"p","resolved":1}""",
            """{"run_id":"r","request_id":"p","resolved":true}"""
        ), generation = null)
    }

    @Test fun rejectedAcknowledgementsNeverTriggerAnotherPost() {
        val conflicts = listOf(
            """{"run_id":"r","prompt_id":"p","request_id":"other","status":"resolved"}""",
            """{"run_id":"r","prompt_id":null,"request_id":"p","status":"resolved"}""",
            """{"run_id":"r","prompt_id":"p","request_id":"","status":"resolved"}""",
            """{"run_id":"other","prompt_id":"p","status":"resolved"}""",
            """{"run_id":"r","status":"resolved"}""",
            """{"run_id":"r","prompt_id":"p","execution_generation":4,"status":"already_resolved"}""",
            """{"run_id":"r","prompt_id":"p","execution_generation":"3","status":"resolved"}""",
            """{"run_id":"r","prompt_id":"p","execution_generation":null,"status":"resolved"}""",
            """{"run_id":"r","prompt_id":"p","status":"failed","resolved":true}""",
            """{"run_id":"r","prompt_id":"p","status":"resolved","resolved":false}"""
        )
        checkReplies("approval", false, conflicts + listOf(
            """{"run_id":"r","request_id":"p","choice":"once","resolved":1}""",
            """{"run_id":"r","request_id":"p","resolved":2}"""
        ))
        checkReplies("clarify", false, conflicts + listOf(
            """{"run_id":"r","prompt_id":"p","kind":"approval","status":"resolved"}""",
            """{"run_id":"r","prompt_id":"p","answer":"First","status":"resolved"}"""
        ))
        checkReplies("approval", false, listOf(
            """{"run_id":"r","request_id":"p","resolved":1,"execution_generation":3}"""
        ), generation = null)
    }
}
