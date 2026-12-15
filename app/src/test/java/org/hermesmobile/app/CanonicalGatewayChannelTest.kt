package org.hermesmobile.app

import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import okio.ByteString.Companion.encodeUtf8
import org.hermesmobile.app.data.CanonicalApprovalScanCursor
import org.hermesmobile.app.data.CanonicalCompletionMedia
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.data.CanonicalReviewChanged
import org.hermesmobile.app.data.CanonicalReplayCursor
import org.hermesmobile.app.data.CanonicalSessionSnapshot
import org.hermesmobile.app.data.CanonicalTranscriptPage
import org.hermesmobile.app.data.HermesContextStats
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.data.PluginHome
import org.hermesmobile.app.data.TranscriptOrder
import org.hermesmobile.app.data.TranscriptRole
import org.hermesmobile.app.network.*
import org.junit.Assert.*
import org.junit.Test

class CanonicalGatewayChannelTest {
    private companion object {
        val completionWave: ByteArray = java.nio.ByteBuffer.allocate(48).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(40); put("WAVEfmt ".toByteArray()); putInt(16)
            putShort(1); putShort(1); putInt(8000); putInt(16000); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(4); putInt(0)
        }.array()
        val sourceScope = "a".repeat(64)
        val completionId = "e".repeat(64)
        val completionModes = setOf("transcript-completion", "transcript-completion-no-delivery", "transcript-completion-legacy")
        val pictureModes = setOf("transcript-picture", "transcript-picture-no-delivery", "transcript-picture-legacy")
        val pictureBytes: ByteArray = java.util.Base64.getDecoder().decode(CanonicalFixturePng)
        val pictureId = "f".repeat(64)
        fun pictureRow() = JsonObject(completionRow() - "playable_media" + (
            "scheduled_images" to buildJsonArray {
                add(buildJsonObject {
                    put("kind", "image"); put("id", pictureId); put("mime_type", "image/png")
                    put("size_bytes", pictureBytes.size)
                    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(pictureBytes)
                    put("sha256", digest.joinToString("") { "%02x".format(it) })
                })
            }
        ))
        fun completionRow() = buildJsonObject {
            put("row_kind", "message")
            put("role", "user")
            put("row_id", 42)
            put("text", "Scheduled result ready")
            put("display_kind", "internal_notification")
            put("delivery", buildJsonObject { put("kind", "scheduled"); put("id", sourceScope) })
            put("playable_media", buildJsonArray {
                add(buildJsonObject {
                    put("kind", "audio"); put("id", completionId); put("mime_type", "audio/wav")
                    put("size_bytes", completionWave.size)
                    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(completionWave)
                    put("sha256", digest.joinToString("") { "%02x".format(it) })
                })
            })
        }
    }
    private class Fixture(val mode: String = "normal") : Closeable {
        val server = MockWebServer()
        val http = OkHttpClient.Builder().retryOnConnectionFailure(false).followRedirects(false).build()
        val calls = CopyOnWriteArrayList<JsonObject>()
        private var desktopApprovalReads = 0
        val ticket = "c".repeat(43)
        val ready = """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"skin":{},"change_events":true,"replay_epoch":"fixture-replay","heartbeat":true,"session_authority":true}}}"""
        val identity = """{"instance_id":"fixture-instance","profile_id":"/fixture/default","authority_epoch":7,"capabilities":["durable-admission-v1","event-replay-v1"],"session_create":{"sources":["cli"],"parameters":["title"]}}"""
        init {
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    when (mode) {
                        "before-ready" -> ws.send("""{"jsonrpc":"2.0","id":"1","result":{}}""")
                        "no-authority" -> ws.send(ready.replace(",\"session_authority\":true", ""))
                        "false-authority" -> ws.send(ready.replace("\"session_authority\":true", "\"session_authority\":false"))
                        "string-authority" -> ws.send(ready.replace("\"session_authority\":true", "\"session_authority\":\"true\""))
                        "duplicate-ready" -> { ws.send(ready); ws.send(ready) }
                        "duplicate-key" -> ws.send(ready.replace("\"session_authority\":true", "\"session_authority\":false,\"session_\\u0061uthority\":true"))
                        "deep-ready" -> ws.send("{\"nested\":".repeat(5000) + "0" + "}".repeat(5000))
                        "oversize" -> ws.send(" ".repeat(262145))
                        "binary" -> ws.send(ready.encodeUtf8())
                        else -> ws.send(ready)
                    }
                }
                override fun onMessage(ws: WebSocket, text: String) {
                    val request = Json.parseToJsonElement(text).jsonObject
                    calls.add(request)
                    if (mode.startsWith("approval")) {
                        val id = request.getValue("id")
                        when (request["method"]) {
                            JsonPrimitive("session.list") -> {
                                ws.send("""{"jsonrpc":"2.0","id":$id,"result":{"scope":"live","sessions":[
                                    {"id":"desktop","session_id":"desktop","title":"Desktop task","source":"cli","message_count":7,"running":false},
                                    {"id":"other","session_id":"other","title":"Second task","source":"cli","message_count":4,"running":true}
                                ]}}""".trimIndent())
                                return
                            }
                            JsonPrimitive(SharedChatProtocol.PendingApproval),
                            JsonPrimitive(SharedChatProtocol.ActionableApproval) -> {
                                val session = request["params"]?.jsonObject?.get("session_id")
                                val fields = when {
                                    mode == "approval-unsupported" || mode == "approval-filter-missing" ->
                                        """"error":{"code":-32601,"message":"Method not found"}"""
                                    mode == "approval-late" && session == JsonPrimitive("other") ->
                                        """"result":{"approvals":[{"request_id":"later-request","command":"fixture read","description":"Read fixture","choices":["once","deny"],"allow_permanent":false}]}"""
                                    mode == "approval-partial" && session == JsonPrimitive("other") ->
                                        """"error":{"code":4001,"message":"not_found","data":{"reason":"not_found"}}"""
                                    session == JsonPrimitive("desktop") -> {
                                        desktopApprovalReads++
                                        if (mode == "approval-oversized") {
                                            val approvals = buildJsonArray {
                                                repeat(129) { index ->
                                                    add(buildJsonObject {
                                                        put("request_id", if (index == 128) "desktop-request" else "a-$index")
                                                        put("command", "fixture read"); put("description", "Read fixture")
                                                        put("choices", buildJsonArray { add("once"); add("deny") })
                                                        put("allow_permanent", false)
                                                    })
                                                }
                                            }
                                            ws.send("""{"jsonrpc":"2.0","id":$id,"result":{"approvals":$approvals}}""")
                                            return
                                        }
                                        if (mode == "approval-confirm-refused" && desktopApprovalReads > 1) {
                                            ws.send("""{"jsonrpc":"2.0","id":$id,"error":{"code":4001,"message":"permission_denied","data":{"reason":"permission_denied"}}}""")
                                            return
                                        }
                                        if (mode == "approval-filter-revoked" && desktopApprovalReads > 1) {
                                            ws.send("""{"jsonrpc":"2.0","id":$id,"result":{"approvals":[]}}""")
                                            return
                                        }
                                        val command = if (mode == "approval-replay-replaced" && desktopApprovalReads > 1)
                                            "different action" else "fixture read"
                                        """"result":{"approvals":[{"request_id":"desktop-request","command":"$command","description":"Read fixture","choices":["once","always","deny"],"allow_permanent":true}]}"""
                                    }
                                    else -> """"result":{"approvals":[]}"""
                                }
                                ws.send("""{"jsonrpc":"2.0","id":$id,$fields}""")
                                return
                            }
                            JsonPrimitive("session.events.since") -> {
                                val params = request.getValue("params").jsonObject
                                val sequence = params.getValue("last_sequence").jsonPrimitive.long
                                val probe = "replay_epoch" !in params
                                if (mode == "approval-replay-refused") {
                                    ws.send("""{"jsonrpc":"2.0","id":$id,"error":{"code":4001,"message":"not_found","data":{"reason":"not_found"}}}""")
                                    return
                                }
                                val epoch = "desktop-replay"
                                val session = if (mode == "approval-replay-foreign") "other" else "desktop"
                                val gap = probe || mode == "approval-replay-expired"
                                val rows = if (gap) emptyList() else (sequence + 1..2L).map { index ->
                                    val settled = index == 2L && mode == "approval-replay-settled"
                                    buildJsonObject {
                                        put("session_id", session); put("seq", index); put("replay_epoch", epoch)
                                        put("type", if (settled) "approval.settled" else if (index == 1L) "approval.request" else "message.delta")
                                        put("payload", buildJsonObject {
                                            if (index == 1L || settled) {
                                                put("prompt_id", "desktop-request")
                                                put("execution_generation", 9)
                                            }
                                            if (index == 1L) {
                                                put("kind", "approval"); put("command", "fixture read"); put("description", "Read fixture")
                                                put("choices", buildJsonArray { add("once"); add("deny"); add("always") })
                                            }
                                        })
                                    }
                                }
                                val events = JsonArray(rows)
                                val size = rows.size
                                ws.send("""{"jsonrpc":"2.0","id":$id,"result":{"events":$events,"latest_seq":2,"last_sequence":2,"epoch":"$epoch","replay_epoch":"$epoch","snapshot_required":$gap,"truncated":$gap,"count":$size}}""")
                                return
                            }
                            else -> Unit
                        }
                    }
                    if (request["method"] == JsonPrimitive("session.transcript")) {
                        val id = request.getValue("id")
                        val session = if (mode == "transcript-wrong-session") "different" else "desktop"
                        val params = request.getValue("params").jsonObject
                        val older = "cursor" in params
                        val forward = params["order"] == JsonPrimitive("oldest")
                        val cursor = when {
                            !older || mode == "transcript-repeating" -> "\"fixture-page\""
                            forward -> "\"fixture-hidden\""
                            else -> "null"
                        }
                        val fullSizeText = if (mode == "transcript-frame-limit") "x".repeat(2_097_092) else ""
                        val rows = if (fullSizeText.isNotEmpty())
                            """[{"row_kind":"message","role":"assistant","text":"$fullSizeText"}]"""
                        else if (older && forward) "[]"
                        else if (older) """[{"row_kind":"message","role":"user","text":"Earlier question"}]""" else
                            """[{"row_kind":"message","role":"user","text":"Recent question","row_id":40,"display_metadata":{"completion_admission":"marker-alone"}},
                                {"row_kind":"message","role":"assistant","text":"Private display source","display_content":"Recent reply","reasoning":"Never visible"},
                                {"row_kind":"message","role":"user","text":"Scheduled result ready","row_id":42,"display_kind":"internal_notification","display_metadata":{"completion_admission":"adm-fixture"}},
                                {"row_kind":"message","role":"user","text":"Shortened result","row_id":43,"display_kind":"internal_notification","truncated":true},
                                {"row_kind":"message","role":"user","text":"Older server entry","display_kind":"internal_notification"},
                                {"row_kind":"message","role":"assistant","text":"Private alias","display_kind":"hidden"},
                                {"row_kind":"message","role":"assistant","text":"Withheld","display_content":""},
                                {"row_kind":"message","role":"tool","text":"Private tool output"},
                                {"row_kind":"compaction","role":"system","text":"Private handoff"}]"""
                        val projected = if (mode in setOf("transcript-delivery", "transcript-forward") && !older) {
                            val rowsWithDelivery = Json.parseToJsonElement(rows) as JsonArray
                            JsonArray(rowsWithDelivery.map { row ->
                                if (row.jsonObject["row_id"] == JsonPrimitive(42)) JsonObject(row.jsonObject + (
                                    "delivery" to buildJsonObject {
                                        put("kind", "scheduled")
                                        put("id", "a".repeat(64))
                                    }
                                )) else row
                            }).toString()
                        } else if (mode in completionModes && !older) {
                            JsonArray(listOf(completionRow())).toString()
                        } else if (mode in pictureModes) {
                            JsonArray(listOf(pictureRow())).toString()
                        } else if (mode in setOf("transcript-media", "transcript-media-hidden-capability") && !older) {
                            JsonArray(Json.parseToJsonElement(rows).jsonArray.map { element ->
                                val row = element.jsonObject
                                if (row["display_content"] != JsonPrimitive("Recent reply")) row else JsonObject(row + mapOf(
                                    "row_id" to JsonPrimitive(41),
                                    "media" to buildJsonArray {
                                        add(buildJsonObject {
                                            put("kind", "image")
                                            put("id", "c".repeat(64))
                                            put("mime_type", "image/png")
                                            put("size_bytes", java.util.Base64.getDecoder().decode(CanonicalFixturePng).size)
                                            put("content_base64", CanonicalFixturePng)
                                        })
                                    }
                                ))
                            }).toString()
                        } else rows
                        ws.send("""{"jsonrpc":"2.0","id":$id,"result":{"session_id":"$session","rows":$projected,"next_cursor":$cursor,"reset":false}}""")
                        return
                    }
                    if (request["method"]?.jsonPrimitive?.content in CanonicalCompletionMedia.RangeMethods) {
                        val bytes = if (request["method"] == JsonPrimitive(CanonicalCompletionMedia.ReadPicture))
                            pictureBytes else completionWave
                        val params = request.getValue("params").jsonObject
                        val result = buildJsonObject {
                            put("session_id", params.getValue("session_id"))
                            put("delivery_id", params.getValue("delivery_id"))
                            put("attachment_id", params.getValue("attachment_id"))
                            put("offset", params.getValue("offset"))
                            put("next_offset", bytes.size)
                            put("total_bytes", bytes.size)
                            put("content_base64", java.util.Base64.getEncoder().encodeToString(bytes))
                            put("done", true)
                        }
                        ws.send(buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", request.getValue("id"))
                            put("result", result)
                        }.toString())
                        return
                    }
                    if (request["method"] == JsonPrimitive("session.stats")) {
                        val id = request.getValue("id")
                        if (mode == "stats-missing") {
                            ws.send("""{"jsonrpc":"2.0","id":$id,"error":{"code":-32601,"message":"Private fixture refusal"}}""")
                        } else {
                            ws.send("""{"jsonrpc":"2.0","id":$id,"result":{"context_length":16384,"config_context_length":32768,"context_tokens":794,"last_prompt_tokens":820,"compression_count":2,"model":"private fixture text"}}""")
                        }
                        return
                    }
                    when (mode) {
                        "server-request" -> ws.send("""{"jsonrpc":"2.0","id":"1","method":"approval.respond","params":{}}""")
                        "foreign-response" -> ws.send("""{"jsonrpc":"2.0","id":"srq-foreign","result":{}}""")
                        "session-event" -> ws.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"status.update","session_id":"unattached","payload":{}}}""")
                        "flood" -> repeat(65) { ws.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"sessions.changed","payload":{}}}""") }
                        "disconnect" -> ws.close(1000, "fixture")
                        else -> {
                            var result = if (mode.startsWith("transcript-") && mode != "transcript-unsupported")
                                identity.replace("\"event-replay-v1\"", "\"event-replay-v1\",\"session-transcript-v1\"")
                            else identity
                            if (mode.startsWith("approval-filter-")) result = result.replace(
                                "\"event-replay-v1\"", "\"event-replay-v1\",\"approval-actionable-v1\""
                            )
                            result = when (mode) {
                                "transcript-delivery", "transcript-forward" -> result.replace(
                                    "\"session-transcript-v1\"", "\"session-transcript-v1\",\"session-delivery-identity-v1\""
                                )
                                "transcript-completion" -> result.replace(
                                    "\"session-transcript-v1\"",
                                    "\"session-transcript-v1\",\"session-delivery-identity-v1\",\"session-completion-media-v1\""
                                )
                                "transcript-completion-no-delivery" -> result.replace(
                                    "\"session-transcript-v1\"", "\"session-transcript-v1\",\"session-completion-media-v1\""
                                )
                                "transcript-picture" -> result.replace(
                                    "\"session-transcript-v1\"",
                                    "\"session-transcript-v1\",\"session-delivery-identity-v1\",\"session-scheduled-images-v1\""
                                )
                                "transcript-picture-no-delivery" -> result.replace(
                                    "\"session-transcript-v1\"", "\"session-transcript-v1\",\"session-scheduled-images-v1\""
                                )
                                "transcript-media" -> result.replace(
                                    "\"session-transcript-v1\"",
                                    "\"session-transcript-v1\",\"session-delivery-identity-v1\",\"session-inline-media-v1\""
                                )
                                "epoch-string" -> result.replace("\"authority_epoch\":7", "\"authority_epoch\":\"7\"")
                                "epoch-bool" -> result.replace("\"authority_epoch\":7", "\"authority_epoch\":true")
                                "epoch-fraction" -> result.replace("\"authority_epoch\":7", "\"authority_epoch\":7.5")
                                "epoch-negative" -> result.replace("\"authority_epoch\":7", "\"authority_epoch\":-1")
                                "features-missing" -> result.replace("\"event-replay-v1\"", "\"session:operator\"")
                                "features-duplicate" -> result.replace("\"event-replay-v1\"", "\"durable-admission-v1\"")
                                "descriptor-missing" -> result.replace("\"sources\":[\"cli\"]", "\"sources\":null")
                                "invalid-home" -> result.replace("/fixture/default", "not-an-absolute-home")
                                else -> result
                            }
                            if (mode == "host-notification") ws.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"sessions.changed","payload":{}}}""")
                            if(mode.startsWith("host-empty:")) ws.send(buildJsonObject {
                                put("jsonrpc","2.0");put("method","event");put("params",buildJsonObject {
                                    put("type",mode.substringAfter(':'));put("session_id","");put("payload",JsonObject(emptyMap()))
                                })
                            }.toString())
                            if(mode.startsWith("host-invalid:")) ws.send(buildJsonObject {
                                put("jsonrpc","2.0");put("method","event");put("params",buildJsonObject {
                                    val fault = mode.substringAfter(':').substringBefore(':')
                                    put("type",when {
                                        mode=="host-invalid:unknown" -> "unreviewed.changed"
                                        mode.count { it == ':' } == 2 -> mode.substringAfterLast(':')
                                        else -> "projects.changed"
                                    })
                                    put("session_id",if(fault == "session") "unreviewed" else "")
                                    put("payload",if(fault == "payload") JsonArray(emptyList()) else JsonObject(emptyMap()))
                                    if(fault == "sequence") put("seq",1)
                                    if(fault == "authority") put("authority_epoch",7)
                                })
                            }.toString())
                            ws.send("""{"jsonrpc":"2.0","id":"1","result":$result}""")
                        }
                    }
                }
            }).setHeader("Sec-WebSocket-Protocol", if (mode == "wrong-protocol") "unreviewed" else "hermes-gateway-v1"))
        }
        val base get() = server.url("/prefix/")
        val target get() = ManagementTarget("b".repeat(64), base.toString(), "default", "fixture · user")
        override fun close() {
            server.close(); http.dispatcher.executorService.shutdown(); http.connectionPool.evictAll()
        }
    }
    private fun home(path: String = "/fixture/default") = checkNotNull(PluginHome.project(JsonPrimitive(path))).identity()
    private fun refused(mode: String, expected: Class<out Exception>, selectedHome: String = home()) = runBlocking {
        Fixture(mode).use { f ->
            val result = runCatching { withTimeout(4000) { CanonicalGatewayChannel.connect(f.http, f.base, f.ticket, f.target, selectedHome) } }
            result.getOrNull()?.close()
            assertTrue("$mode refused with the expected typed error; got ${result.exceptionOrNull()?.javaClass?.simpleName}", expected.isInstance(result.exceptionOrNull()))
            assertTrue(f.calls.all { it["method"] == JsonPrimitive("runtime.describe") && it["params"] == JsonObject(emptyMap()) })
            assertTrue(f.calls.size <= 1)
        }
    }
    private fun success(mode: String) = runBlocking {
        Fixture(mode).use { f ->
            val channel = withTimeout(4000) { CanonicalGatewayChannel.connect(f.http, f.base, f.ticket, f.target, home()) }
            assertEquals(f.target, channel.binding.target); assertEquals(home(), channel.binding.homeId)
            assertEquals("/fixture/default", channel.binding.profileId)
            assertEquals("fixture-instance", channel.binding.instanceId); assertEquals(7L, channel.binding.authorityEpoch)
            assertEquals("CanonicalRuntimeBinding(redacted)", channel.binding.toString())
            assertEquals("CanonicalGatewayChannel(redacted)", channel.toString())
            channel.close()
            assertTrue(runCatching { channel.binding }.exceptionOrNull() is GatewayUnavailable)
            val upgrade = f.server.takeRequest(3, TimeUnit.SECONDS)!!
            assertEquals("/prefix/api/ws", upgrade.path)
            assertEquals("hermes-gateway-v1, hermes-gateway-ticket.${f.ticket}", upgrade.getHeader("Sec-WebSocket-Protocol"))
            for (header in listOf("Authorization", "Cookie", "Origin")) assertNull(upgrade.getHeader(header))
            assertEquals(1, f.calls.size)
            assertEquals(Json.parseToJsonElement("""{"jsonrpc":"2.0","id":"1","method":"runtime.describe","params":{}}"""), f.calls.single())
        }
    }
    @Test fun approvalLookupFindsAnotherClientWithoutOpeningOrAnsweringItsSession() = runBlocking {
        Fixture("approval-found").use { fixture ->
            withTimeout(4000) {
                CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home()).use { channel ->
                    val inbox = channel.pendingApprovalInbox()
                    assertSame(channel.binding, inbox.binding)
                    assertEquals(2, inbox.listedSessions)
                    assertEquals(2, inbox.checkedSessions)
                    assertFalse(inbox.incomplete)
                    val notice = inbox.notices.single()
                    assertEquals("desktop", notice.session.sessionId)
                    assertEquals("desktop-request", notice.request.id)
                    assertTrue(notice.request.reviewable)
                    assertFalse(notice.session.reportedRunning)
                    assertEquals("CanonicalApprovalNotice(redacted)", notice.toString())
                    assertEquals("SharedApprovalNotice(redacted)", notice.request.toString())

                    val owner = CanonicalFeedOwner(fixture.target, home(), "/fixture/default", "fixture-instance", "desktop", 7)
                    fun snapshot(scope: CanonicalFeedOwner = owner, requested: String = "desktop", generation: Long = 9) =
                        CanonicalSessionSnapshot(scope, requested, "stored-desktop", "sub-1", CanonicalReplayCursor("epoch", 1),
                            revision = 3, executionGeneration = generation, reportedRunning = true, messageCount = 0, messagesOmitted = false)
                    val approval = SharedApproval("desktop-request", 9, "fixture read", "Read fixture", setOf("deny", "once"))
                    assertTrue(notice.matches(snapshot(), approval))
                    for (wrongScope in listOf(
                        owner.copy(sessionId = "other"), owner.copy(homeId = "d".repeat(64)),
                        owner.copy(profileId = "/fixture/other"), owner.copy(instanceId = "different"),
                        owner.copy(authorityEpoch = 8), owner.copy(target = fixture.target.copy(actor = "fixture · other")),
                        owner.copy(target = fixture.target.copy(apiScope = "a".repeat(64)))
                    )) assertFalse(notice.matches(snapshot(scope = wrongScope), approval))
                    assertFalse(notice.matches(snapshot(requested = "other"), approval))
                    assertFalse(notice.matches(snapshot(generation = 10), approval))
                    assertFalse(notice.matches(snapshot(), approval.copy(id = "other-request")))
                    assertFalse(notice.matches(snapshot(), approval.copy(command = "changed")))
                    assertFalse(notice.matches(snapshot(), approval.copy(choices = setOf("once"))))
                }
            }
            assertEquals(listOf("runtime.describe", "session.list", "approval.pending", "approval.pending"),
                fixture.calls.map { it.getValue("method").jsonPrimitive.content })
            assertEquals(buildJsonObject { put("scope", "live"); put("limit", 200) }, fixture.calls[1]["params"])
            assertEquals(buildJsonObject { put("session_id", "desktop") }, fixture.calls[2]["params"])
            assertEquals(buildJsonObject { put("session_id", "other") }, fixture.calls[3]["params"])
            val upgrade = fixture.server.takeRequest(3, TimeUnit.SECONDS)!!
            assertEquals("/prefix/api/ws", upgrade.path)
            for (header in listOf("Authorization", "Cookie", "Origin")) assertNull(upgrade.getHeader(header))
        }
    }

    @Test fun manualApprovalPassRotatesPastADeadlineWithoutCombiningOldEvidence() = runBlocking {
        Fixture("approval-late").use { fixture ->
            withTimeout(4000) {
                CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home()).use { channel ->
                    val cursor = CanonicalApprovalScanCursor()
                    suspend fun oneSession(): org.hermesmobile.app.data.CanonicalApprovalInbox {
                        val initial = fixture.calls.size
                        return channel.pendingApprovalInbox(cursor) {
                            if (fixture.calls.size >= initial + 2) 18_000_000_000L else 0L
                        }
                    }
                    val first = oneSession()
                    assertTrue(first.incomplete && first.hasNextBatch)
                    assertEquals(1, first.checkedSessions)
                    assertEquals("desktop-request", first.notices.single().request.id)
                    assertEquals(3, fixture.calls.size)
                    val next = oneSession()
                    assertTrue(next.incomplete && next.hasNextBatch)
                    assertEquals("later-request", next.notices.single().request.id)
                    assertEquals("other", next.notices.single().session.sessionId)
                    val all = channel.pendingApprovalInbox(cursor)
                    assertFalse(all.incomplete || all.hasNextBatch)
                    assertEquals(2, all.checkedSessions)
                    assertEquals(2, all.notices.size)
                }
            }
            assertEquals(listOf("runtime.describe", "session.list", "approval.pending", "session.list",
                "approval.pending", "session.list", "approval.pending", "approval.pending"),
                fixture.calls.map { it.getValue("method").jsonPrimitive.content })
        }
    }

    @Test fun manualApprovalPassReachesThe129thRequestAndResetsForAnotherOwner() = runBlocking {
        val cursor = CanonicalApprovalScanCursor()
        for (actor in listOf("first", "replacement")) {
            Fixture("approval-oversized").use { fixture ->
                val target = fixture.target.copy(actor = actor)
                withTimeout(4000) {
                    CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, target, home()).use { channel ->
                        val first = channel.pendingApprovalInbox(cursor)
                        assertTrue(first.incomplete && first.hasNextBatch)
                        assertEquals(128, first.notices.size)
                        assertEquals(1, first.checkedSessions)
                        assertTrue(first.notices.none { it.request.id == "desktop-request" })
                        assertEquals(3, fixture.calls.size)
                        val next = channel.pendingApprovalInbox(cursor)
                        assertTrue(next.incomplete && next.hasNextBatch)
                        assertEquals(128, next.notices.map { it.request.id }.distinct().size)
                        assertEquals(2, next.checkedSessions)
                        val exact = next.notices.single { it.request.id == "desktop-request" }
                        assertEquals(target, exact.binding.target)
                        assertEquals("desktop", exact.session.sessionId)
                    }
                }
                assertEquals(listOf("desktop", "other", "desktop"),
                    fixture.calls.filter { it["method"] == JsonPrimitive("approval.pending") }
                        .map { it.getValue("params").jsonObject.getValue("session_id").jsonPrimitive.content })
                assertEquals(6, fixture.calls.size)
            }
        }
    }

    @Test fun unattachedObservationConfirmsTheReplayedGenerationAndFreshPendingRequest() = runBlocking {
        Fixture("approval-replay-open").use { fixture ->
            withTimeout(4000) {
                CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home()).use { channel ->
                    val scan = channel.pendingApprovalObservations()
                    assertFalse(scan.incomplete)
                    val observation = scan.observations.single()
                    assertEquals(fixture.target, observation.owner.target)
                    assertEquals("desktop", observation.owner.sessionId)
                    assertEquals("desktop-request", observation.request.id)
                    assertEquals(9L, observation.request.generation)
                    assertEquals(setOf("once", "deny"), observation.request.choices)
                }
            }
            assertEquals(listOf("runtime.describe", "session.list", "approval.pending",
                "session.events.since", "session.events.since", "approval.pending", "approval.pending"),
                fixture.calls.map { it.getValue("method").jsonPrimitive.content })
            assertEquals(buildJsonObject { put("session_id", "desktop"); put("last_sequence", 0) }, fixture.calls[3]["params"])
            assertEquals(buildJsonObject {
                put("session_id", "desktop"); put("last_sequence", 0); put("replay_epoch", "desktop-replay")
            }, fixture.calls[4]["params"])
            assertEquals(buildJsonObject { put("session_id", "desktop") }, fixture.calls[5]["params"])
            assertEquals(buildJsonObject { put("session_id", "other") }, fixture.calls[6]["params"])
        }
    }

    @Test fun unattachedObservationNeverAlertsFromForeignExpiredSettledOrReplacedRequests() = runBlocking {
        for (suffix in listOf("foreign", "expired", "settled", "replaced", "refused")) {
            Fixture("approval-replay-$suffix").use { fixture ->
                withTimeout(4000) {
                    CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home()).use { channel ->
                        val scan = channel.pendingApprovalObservations()
                        assertTrue(suffix, scan.observations.isEmpty())
                        assertTrue(suffix, scan.incomplete)
                    }
                }
                assertTrue(fixture.calls.none { it["method"] in listOf(
                    JsonPrimitive("session.resume"), JsonPrimitive("approval.respond"), JsonPrimitive("approval.received")) })
            }
        }
    }

    @Test fun advertisedActionableLookupUsesTheSameReadOnlyFilterAfterReplay() = runBlocking {
        for (mode in listOf("approval-filter-active", "approval-filter-revoked")) {
            Fixture(mode).use { fixture ->
                withTimeout(4000) {
                    CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home()).use { channel ->
                        val scan = channel.pendingApprovalObservations()
                        assertFalse(scan.incomplete)
                        val observations = scan.observations
                        if (mode == "approval-filter-active") {
                            assertEquals("desktop-request", observations.single().request.id)
                            assertEquals(9L, observations.single().request.generation)
                        } else assertTrue(observations.isEmpty())
                    }
                }
                assertEquals(listOf("runtime.describe", "session.list", "approval.actionable",
                    "session.events.since", "session.events.since", "approval.actionable", "approval.actionable"),
                    fixture.calls.map { it.getValue("method").jsonPrimitive.content })
                assertEquals(buildJsonObject { put("session_id", "desktop") }, fixture.calls[5]["params"])
                assertEquals(buildJsonObject { put("session_id", "other") }, fixture.calls.last()["params"])
            }
        }
    }

    @Test fun monitorReportsIncompleteCoverageWithoutDiscardingVerifiedRequests() = runBlocking {
        for (mode in listOf("approval-partial", "approval-confirm-refused")) {
            Fixture(mode).use { fixture ->
                withTimeout(4000) {
                    CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home()).use { channel ->
                        val scan = channel.pendingApprovalObservations()
                        assertTrue(scan.incomplete)
                        if (mode == "approval-partial") {
                            assertEquals("desktop-request", scan.observations.single().request.id)
                        } else assertTrue(scan.observations.isEmpty())
                    }
                }
                assertEquals(buildJsonObject { put("session_id", "other") }, fixture.calls.last()["params"])
            }
        }
    }

    @Test fun anOversizedBatchYieldsToTheOtherSessionAndReplaysTheNextRequestWindow() = runBlocking {
        Fixture("approval-oversized").use { fixture ->
            withTimeout(4000) {
                CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home()).use { channel ->
                    val cursor = CanonicalApprovalScanCursor()
                    val first = channel.pendingApprovalObservations(cursor)
                    assertTrue(first.incomplete)
                    assertTrue(first.observations.isEmpty())
                    val next = channel.pendingApprovalObservations(cursor)
                    assertTrue(next.incomplete)
                    assertEquals("desktop-request", next.observations.single().request.id)
                }
            }
            assertEquals(listOf("desktop", "desktop", "other", "desktop", "desktop"),
                fixture.calls.filter { it["method"] == JsonPrimitive("approval.pending") }
                    .map { it.getValue("params").jsonObject.getValue("session_id").jsonPrimitive.content })
        }
    }

    @Test fun aTimeLimitedMonitorContinuesWithTheNextLiveSessionThenRecovers() = runBlocking {
        Fixture("approval-replay-open").use { fixture ->
            withTimeout(4000) {
                CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home()).use { channel ->
                    val cursor = CanonicalApprovalScanCursor()
                    val partial = channel.pendingApprovalObservations(cursor) {
                        if (fixture.calls.size >= 6) 18_000_000_000L else 0L
                    }
                    assertTrue(partial.incomplete)
                    assertEquals("desktop-request", partial.observations.single().request.id)
                    assertEquals(6, fixture.calls.size)
                    val complete = channel.pendingApprovalObservations(cursor)
                    assertFalse(complete.incomplete)
                    assertEquals("desktop-request", complete.observations.single().request.id)
                }
            }
            assertEquals(JsonPrimitive("session.list"), fixture.calls[6]["method"])
            assertEquals(buildJsonObject { put("session_id", "other") }, fixture.calls[7]["params"])
            assertEquals(buildJsonObject { put("session_id", "desktop") }, fixture.calls[8]["params"])
            assertTrue(fixture.calls.none { it["method"] in listOf(
                JsonPrimitive("session.resume"), JsonPrimitive("approval.respond"), JsonPrimitive("approval.received")) })
        }
    }

    @Test fun advertisedFilterFailureCannotFallBackToUnfilteredPrompts() = runBlocking {
        Fixture("approval-filter-missing").use { fixture ->
            withTimeout(4000) {
                CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home()).use { channel ->
                    assertTrue(runCatching { channel.pendingApprovalInbox() }.exceptionOrNull() is CanonicalNotSupported)
                }
            }
            assertEquals(listOf("runtime.describe", "session.list", "approval.actionable"),
                fixture.calls.map { it.getValue("method").jsonPrimitive.content })
        }
    }

    @Test fun approvalLookupDistinguishesAnIncompleteScanAndAnUnsupportedMethod() = runBlocking {
        Fixture("approval-partial").use { fixture ->
            withTimeout(4000) {
                CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home()).use { channel ->
                    val inbox = channel.pendingApprovalInbox()
                    assertTrue(inbox.incomplete)
                    assertFalse(inbox.hasNextBatch)
                    assertEquals(1, inbox.checkedSessions)
                    assertEquals(2, inbox.listedSessions)
                    assertEquals("desktop-request", inbox.notices.single().request.id)
                }
            }
            assertEquals(4, fixture.calls.size)
        }
        Fixture("approval-unsupported").use { fixture ->
            withTimeout(4000) {
                CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home()).use { channel ->
                    assertTrue(runCatching { channel.pendingApprovalInbox() }.exceptionOrNull() is CanonicalNotSupported)
                }
            }
            assertEquals(listOf("runtime.describe", "session.list", "approval.pending"),
                fixture.calls.map { it.getValue("method").jsonPrimitive.content })
        }
    }

    @Test fun pendingApprovalRejectsAmbiguousRequestsAndKeepsUnsupportedChoicesReadOnly() {
        val row = Json.parseToJsonElement("""{"request_id":"id","command":"read fixture","description":"","choices":["always"],"allow_permanent":true}""").jsonObject
        fun decode(vararg rows: JsonElement) = SharedChatProtocol.pendingApprovals(buildJsonObject {
            put("approvals", JsonArray(rows.toList()))
        })
        assertFalse(decode(row).single().reviewable)
        for (ambiguous in listOf(
            JsonObject(row + ("request_id" to JsonPrimitive(5))),
            JsonObject(row + ("command" to JsonPrimitive("a".repeat(16385)))),
            JsonObject(row + ("allow_permanent" to JsonPrimitive(false))),
            JsonObject(row + ("choices" to JsonArray(listOf(JsonPrimitive("always"), JsonPrimitive("always")))))
        )) assertNotNull(runCatching { decode(ambiguous) }.exceptionOrNull())
        assertNotNull(runCatching { decode(row, row) }.exceptionOrNull())
    }

    @Test fun transcriptPagesUseTheExactBoundSessionAndDisplayOnlyReviewedText() = runBlocking {
        Fixture("transcript-present").use { fixture ->
            withTimeout(4000) {
                CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home()).use { channel ->
                    val owner = CanonicalFeedOwner(fixture.target, home(), "/fixture/default", "fixture-instance", "desktop", 7)
                    val latest = channel.readTranscript(owner, null)
                    assertEquals(listOf("Recent question", "Recent reply", "Scheduled result ready",
                        "Shortened result", "Older server entry"), latest.messages.map { it.text })
                    assertEquals(listOf(TranscriptRole.User, TranscriptRole.Assistant, TranscriptRole.Activity,
                        TranscriptRole.Activity, TranscriptRole.User), latest.messages.map { it.role })
                    assertTrue(latest.messages.all { it.deliveryId == null })
                    assertTrue(latest.messages.single { it.text == "Shortened result" }.truncated)
                    val older = channel.readTranscript(owner, latest.nextCursor)
                    assertEquals("Earlier question", older.messages.single().text)
                    assertNull(older.nextCursor)
                    assertTrue(runCatching { channel.readTranscript(owner.copy(instanceId = "wrong"), null) }
                        .exceptionOrNull() is CanonicalReviewChanged)
                }
            }
            assertEquals(listOf("runtime.describe", "session.transcript", "session.transcript"),
                fixture.calls.map { it.getValue("method").jsonPrimitive.content })
            val latest = buildJsonObject {
                put("session_id", "desktop"); put("order", "latest"); put("limit", 20); put("inline_images", false)
            }
            assertEquals(latest, fixture.calls[1]["params"])
            assertEquals(JsonObject(latest + ("cursor" to JsonPrimitive("fixture-page"))), fixture.calls[2]["params"])
        }
    }

    @Test fun transcriptNegotiatesStableDeliveryIdentityForTheExactSession() = runBlocking {
        Fixture("transcript-delivery").use { fixture ->
            withTimeout(4000) {
                CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home()).use { channel ->
                    val owner = CanonicalFeedOwner(fixture.target, home(), "/fixture/default", "fixture-instance", "desktop", 7)
                    val page = channel.readTranscript(owner, null)
                    assertEquals("a".repeat(64), page.messages.single { it.deliveryId != null }.deliveryId)
                    channel.readTranscript(owner, page.nextCursor)
                }
            }
            for (call in fixture.calls.drop(1)) {
                val params = call.getValue("params").jsonObject
                assertEquals(JsonPrimitive("desktop"), params["session_id"])
                assertEquals(JsonPrimitive(true), params["include_delivery_identity"])
                assertEquals(JsonPrimitive(false), params["inline_images"])
            }
        }
    }

    @Test fun scheduledPlaybackNegotiatesBothCapabilitiesAndReadsForTheExactOwnerOnly() = runBlocking {
        for (mode in completionModes) Fixture(mode).use { fixture ->
            val enabled = mode == "transcript-completion"
            withTimeout(4000) {
                CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home()).use { channel ->
                    val owner = CanonicalFeedOwner(fixture.target, home(), "/fixture/default", "fixture-instance", "desktop", 7)
                    val foreground = channel.readTranscript(owner, null, requestPlayableMedia = true)
                    assertEquals(if (enabled) 1 else 0, foreground.messages.sumOf { it.completionMedia.size })
                    assertTrue(channel.readTranscript(owner, null).messages.all { it.completionMedia.isEmpty() })
                    if (enabled) {
                        assertTrue(channel.readScheduledDeliveries(owner, null).messages.all { it.completionMedia.isEmpty() })
                    }
                    val row = completionRow()
                    val offer = if (enabled) foreground.messages.single().completionMedia.single()
                        else CanonicalCompletionMedia.offersForRow(owner, row, sourceScope).single()
                    val foreign = owner.copy(target = owner.target.copy(actor = "different"))
                    val foreignOffer = CanonicalCompletionMedia.offersForRow(foreign, row, sourceScope).single()
                    foreignOffer.startTransfer(foreign).use { invalid ->
                        assertTrue(runCatching {
                            channel.readCompletionMedia(owner, checkNotNull(invalid.nextRequest(foreign)))
                        }.exceptionOrNull() is CanonicalReviewChanged)
                    }
                    offer.startTransfer(owner).use { transfer ->
                        val chunk = checkNotNull(transfer.nextRequest(owner))
                        if (enabled) {
                            transfer.accept(owner, chunk, channel.readCompletionMedia(owner, chunk))
                            checkNotNull(transfer.takeVerified(owner)).use { asset ->
                                val read = ByteArray(asset.sizeBytes)
                                assertEquals(read.size, asset.readAt(0, read, 0, read.size))
                                assertArrayEquals(completionWave, read)
                            }
                        } else {
                            assertTrue(runCatching { channel.readCompletionMedia(owner, chunk) }
                                .exceptionOrNull() is CanonicalNotSupported)
                        }
                    }
                }
            }
            val reads = fixture.calls.filter { it["method"] == JsonPrimitive("session.transcript") }
                .map { it.getValue("params").jsonObject }
            assertEquals(if (enabled) JsonPrimitive(true) else null, reads.first()["include_playable_media"])
            assertTrue(reads.drop(1).none { "include_playable_media" in it })
            assertTrue(reads.none { "include_media" in it })
            val chunks = fixture.calls.filter { it["method"] == JsonPrimitive("session.media.read") }
            assertEquals(if (enabled) 1 else 0, chunks.size)
            if (enabled) assertEquals(buildJsonObject {
                put("session_id", "desktop")
                put("delivery_id", sourceScope)
                put("attachment_id", completionId)
                put("offset", 0)
                put("limit", completionWave.size)
            }, chunks.single().getValue("params"))
        }
    }

    @Test fun scheduledPicturesNegotiateIndependentlyAndWaitForOneExactOwnerRead() = runBlocking {
        for (mode in pictureModes) Fixture(mode).use { fixture ->
            val enabled = mode == "transcript-picture"
            withTimeout(4_000) {
                CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home()).use { channel ->
                    val owner = CanonicalFeedOwner(fixture.target, home(), "/fixture/default", "fixture-instance", "desktop", 7)
                    val page = channel.readTranscript(owner, null, requestPictures = true)
                    assertEquals(if (enabled) 1 else 0, page.messages.single().completionMedia.size)
                    assertTrue(channel.readTranscript(owner, null, requestPlayableMedia = true)
                        .messages.single().completionMedia.isEmpty())
                    assertTrue(channel.readTranscript(owner, null).messages.single().completionMedia.isEmpty())
                    if (enabled) {
                        assertTrue(channel.readScheduledDeliveries(owner, null).messages.single().completionMedia.isEmpty())
                        val next = channel.readTranscript(owner, checkNotNull(page.nextCursor), requestPictures = true)
                        assertEquals(sourceScope, next.messages.single().deliveryId)
                        assertEquals(pictureId, next.messages.single().completionMedia.single().id)
                    }
                    assertTrue(fixture.calls.none { it["method"]?.jsonPrimitive?.content in CanonicalCompletionMedia.RangeMethods })
                    val foreign = owner.copy(sessionId = "another session")
                    val foreignOffer = CanonicalCompletionMedia.offersForRow(
                        foreign, pictureRow(), sourceScope, includePictures = true
                    ).single()
                    foreignOffer.startTransfer(foreign).use { otherTransfer ->
                        assertTrue(runCatching {
                            channel.readCompletionMedia(owner, checkNotNull(otherTransfer.nextRequest(foreign)))
                        }.exceptionOrNull() is CanonicalReviewChanged)
                    }
                    val offer = CanonicalCompletionMedia.offersForRow(owner, pictureRow(), sourceScope, includePictures = true).single()
                    offer.startTransfer(owner).use { transfer ->
                        val next = checkNotNull(transfer.nextRequest(owner))
                        if (enabled) {
                            transfer.accept(owner, next, channel.readCompletionMedia(owner, next))
                            checkNotNull(transfer.takeVerified(owner)).use { asset ->
                                val actual = ByteArray(asset.sizeBytes)
                                assertEquals(actual.size, asset.readAt(0, actual, 0, actual.size))
                                assertArrayEquals(pictureBytes, actual)
                            }
                        } else {
                            assertTrue(runCatching { channel.readCompletionMedia(owner, next) }
                                .exceptionOrNull() is CanonicalNotSupported)
                        }
                    }
                }
            }
            val pages = fixture.calls.filter { it["method"] == JsonPrimitive("session.transcript") }
                .map { it.getValue("params").jsonObject }
            assertEquals(if (enabled) 2 else 0, pages.count { it["include_scheduled_images"] == JsonPrimitive(true) })
            assertTrue(pages.none { "include_playable_media" in it || "include_media" in it })
            val reads = fixture.calls.filter { it["method"] == JsonPrimitive("session.image.read") }
            assertEquals(if (enabled) 1 else 0, reads.size)
            if (enabled) assertEquals(buildJsonObject {
                put("session_id", "desktop"); put("delivery_id", sourceScope); put("attachment_id", pictureId)
                put("offset", 0); put("limit", pictureBytes.size)
            }, reads.single().getValue("params"))
        }
    }

    @Test fun onlyForegroundLatestRequestsImagesWithTheExactAdvertisedCapability() = runBlocking {
        for (mode in listOf("transcript-media", "transcript-media-hidden-capability")) {
            Fixture(mode).use { fixture ->
                withTimeout(4000) {
                    CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home()).use { channel ->
                        val owner = CanonicalFeedOwner(fixture.target, home(), "/fixture/default", "fixture-instance", "desktop", 7)
                        val foreground = channel.readTranscript(owner, null, requestMedia = true)
                        val negotiated = mode == "transcript-media"
                        assertEquals(if (negotiated) 1 else 0, foreground.messages.sumOf { it.images.size })
                        val metadataPreview = channel.readTranscript(owner, null)
                        assertTrue(metadataPreview.messages.all { it.images.isEmpty() })
                        if (negotiated) {
                            val caughtUp = channel.readScheduledDeliveries(owner, null)
                            assertTrue(caughtUp.messages.all { it.images.isEmpty() })
                        }
                    }
                }
                val actual = fixture.calls.filter { it["method"] == JsonPrimitive("session.transcript") }
                    .map { it.getValue("params").jsonObject }
                if (mode == "transcript-media") {
                    assertEquals(JsonPrimitive(true), actual.first()["include_media"])
                    assertEquals(JsonPrimitive("oldest"), actual.last()["order"])
                } else {
                    assertNull(actual.first()["include_media"])
                }
                assertTrue(actual.drop(1).none { "include_media" in it })
                assertTrue(actual.all { it["session_id"] == JsonPrimitive("desktop") &&
                    it["inline_images"] == JsonPrimitive(false) })
            }
        }
    }

    @Test fun transcriptDeliveryRejectsUnreviewedIdsAndIgnoresUnnegotiatedFields() {
        val id = "b".repeat(64)
        val delivery = buildJsonObject { put("kind", "scheduled"); put("id", id) }
        val note = buildJsonObject {
            put("row_kind", "message"); put("role", "user"); put("text", "Scheduled note")
            put("display_kind", "internal_notification"); put("row_id", 42)
            put("delivery", delivery)
        }
        fun decode(vararg rows: JsonObject, negotiated: Boolean = true) = CanonicalTranscriptPage.parse(
            buildJsonObject {
                put("session_id", "desktop"); put("next_cursor", JsonNull); put("reset", false)
                put("rows", JsonArray(rows.toList()))
            }, "desktop", null, negotiated
        )
        assertEquals(id, decode(note).messages.single().deliveryId)
        assertNull(decode(note, negotiated = false).messages.single().deliveryId)
        assertNull(decode(JsonObject(note.filterKeys { it != "delivery" })).messages.single().deliveryId)
        val foreignRows = listOf(
            JsonObject(note + ("role" to JsonPrimitive("assistant"))),
            JsonObject(note.filterKeys { it != "display_kind" }),
            JsonObject(note + ("text" to JsonPrimitive(""))),
            JsonObject(note + ("delivery" to JsonObject(delivery + ("id" to JsonPrimitive(12))))),
            JsonObject(note + ("delivery" to JsonObject(delivery + ("id" to JsonPrimitive("c".repeat(63)))))),
            JsonObject(note + ("delivery" to JsonObject(delivery + ("id" to JsonPrimitive("B".repeat(64)))))),
            JsonObject(note + ("delivery" to JsonObject(delivery + ("producer" to JsonPrimitive("private")))))
        )
        for (row in foreignRows) {
            assertTrue(runCatching { decode(row) }.exceptionOrNull() is GatewayProtocolException)
        }
        assertTrue(runCatching {
            decode(note, JsonObject(note + ("row_id" to JsonPrimitive(47))))
        }.exceptionOrNull() is GatewayProtocolException)
    }

    @Test fun scheduledInboxAcceptsTheForwardCursorFromQuietAndHiddenPages() = runBlocking {
        Fixture("transcript-forward").use { fixture ->
            withTimeout(4000) {
                CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home()).use { channel ->
                    val owner = CanonicalFeedOwner(fixture.target, home(), "/fixture/default", "fixture-instance", "desktop", 7)
                    val initial = channel.readScheduledDeliveries(owner, null)
                    assertEquals("a".repeat(64), initial.messages.single { it.deliveryId != null }.deliveryId)
                    assertTrue(initial.projectedRowCount > 0)
                    val hidden = channel.readScheduledDeliveries(owner, initial.nextCursor)
                    assertEquals(0, hidden.projectedRowCount)
                    assertNotEquals(initial.nextCursor, hidden.nextCursor)
                    val quiet = channel.readScheduledDeliveries(owner, hidden.nextCursor)
                    assertEquals(0, quiet.projectedRowCount)
                    assertEquals(hidden.nextCursor, quiet.nextCursor)
                }
            }
            for (call in fixture.calls.drop(1)) {
                val params = call.getValue("params").jsonObject
                assertEquals(JsonPrimitive("desktop"), params["session_id"])
                assertEquals(JsonPrimitive("oldest"), params["order"])
                assertEquals(JsonPrimitive(true), params["include_delivery_identity"])
            }
        }
        Fixture("transcript-present").use { fixture ->
            withTimeout(4000) {
                CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home()).use { channel ->
                    val owner = CanonicalFeedOwner(fixture.target, home(), "/fixture/default", "fixture-instance", "desktop", 7)
                    assertTrue(runCatching { channel.readScheduledDeliveries(owner, null) }
                        .exceptionOrNull() is CanonicalNotSupported)
                }
            }
            assertEquals(1, fixture.calls.size)
        }
    }

    @Test fun scheduledInboxRejectsMissingAndNonProgressingForwardCursors() {
        val hiddenRow = buildJsonObject {
            put("row_kind", "message"); put("role", "tool"); put("text", "Hidden from the inbox")
        }
        fun parse(next: JsonElement, rows: JsonArray) = CanonicalTranscriptPage.parse(
            buildJsonObject {
                put("session_id", "desktop"); put("next_cursor", next); put("reset", false); put("rows", rows)
            }, "desktop", "prior", withDeliveryIdentity = true, order = TranscriptOrder.Oldest
        )
        assertTrue(runCatching { parse(JsonNull, JsonArray(emptyList())) }.exceptionOrNull() is GatewayProtocolException)
        assertTrue(runCatching { parse(JsonPrimitive("prior"), JsonArray(listOf(hiddenRow))) }
            .exceptionOrNull() is GatewayProtocolException)
        val next = parse(JsonPrimitive("later"), JsonArray(listOf(hiddenRow)))
        assertEquals(1, next.projectedRowCount)
        assertTrue(next.messages.isEmpty())
    }

    @Test fun transcriptAcceptsADocumentedMaximumPageAndClipsItsDisplayText() = runBlocking {
        Fixture("transcript-frame-limit").use { fixture ->
            withTimeout(4000) {
                CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home()).use { channel ->
                    val owner = CanonicalFeedOwner(fixture.target, home(), "/fixture/default", "fixture-instance", "desktop", 7)
                    val message = channel.readTranscript(owner, null).messages.single()
                    assertEquals(32_768, message.text.length)
                    assertTrue(message.truncated)
                }
            }
        }
    }

    @Test fun transcriptRefusesForeignResponsesRepeatedCursorsAndUnadvertisedMethods() = runBlocking {
        for (mode in listOf("transcript-wrong-session", "transcript-repeating", "transcript-unsupported")) {
            Fixture(mode).use { fixture ->
                withTimeout(4000) {
                    CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home()).use { channel ->
                        val owner = CanonicalFeedOwner(fixture.target, home(), "/fixture/default", "fixture-instance", "desktop", 7)
                        val cursor = if (mode == "transcript-repeating") "fixture-page" else null
                        val failure = runCatching { channel.readTranscript(owner, cursor) }.exceptionOrNull()
                        if (mode == "transcript-unsupported") assertTrue(failure is CanonicalNotSupported)
                        else assertTrue(failure is GatewayProtocolException)
                    }
                }
                assertEquals(if (mode == "transcript-unsupported") 1 else 2, fixture.calls.size)
            }
        }
    }

    @Test fun contextReadUsesOnlyTheAlreadyReviewedSessionAndRejectsAnotherRuntime() = runBlocking {
        Fixture().use { fixture ->
            val channel = withTimeout(4000) {
                CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home())
            }
            channel.use {
                val owner = CanonicalFeedOwner(fixture.target, home(), "/fixture/default", "fixture-instance", "history", 7)
                assertTrue(runCatching { channel.readContext(owner.copy(authorityEpoch = 8)) }.exceptionOrNull() is CanonicalReviewChanged)
                assertEquals(1, fixture.calls.size)
                assertEquals(HermesContextStats(16384, 32768, 794, 820, 2), withTimeout(4000) { channel.readContext(owner) })
                assertEquals(listOf(JsonPrimitive("runtime.describe"), JsonPrimitive("session.stats")), fixture.calls.map { it["method"] })
                assertEquals(buildJsonObject { put("session_id", "history") }, fixture.calls.last()["params"])
            }
        }
    }

    @Test fun unsupportedContextMethodKeepsItsTypedRefusalOnTheReadSocket() = runBlocking {
        Fixture("stats-missing").use { fixture ->
            val channel = withTimeout(4000) {
                CanonicalGatewayChannel.connect(fixture.http, fixture.base, fixture.ticket, fixture.target, home())
            }
            channel.use {
                val owner = CanonicalFeedOwner(fixture.target, home(), "/fixture/default", "fixture-instance", "history", 7)
                val failure = runCatching { withTimeout(4000) { channel.readContext(owner) } }.exceptionOrNull()
                assertEquals(-32601, (failure as GatewayRpcException).code)
                assertEquals(listOf("runtime.describe", "session.stats"), fixture.calls.map { it.getValue("method").jsonPrimitive.content })
            }
        }
    }

    @Test fun contextNumericProjectionDistinguishesUnreportedWindowAndRejectsMalformedCounts() {
        val agentless = buildJsonObject { put("context_length", JsonNull); put("context_tokens", 0); put("last_prompt_tokens", 0); put("compression_count", 2) }
        assertEquals(HermesContextStats(null, null, null, null, 2), HermesContextStats.parse(agentless))
        val bounded = buildJsonObject { agentless.forEach { (name, value) -> put(name, value) }; put("context_length", 4096) }
        assertEquals(0L, HermesContextStats.parse(bounded).contextTokens)
        for ((field, value) in listOf(
            "context_tokens" to JsonPrimitive(4097),
            "compression_count" to JsonPrimitive(-1),
            "last_prompt_tokens" to JsonPrimitive("100"),
            "context_length" to JsonPrimitive(1.5),
            "config_context_length" to JsonPrimitive(true)
        )) {
            val malformed = JsonObject(bounded + (field to value))
            assertTrue(runCatching { HermesContextStats.parse(malformed) }.exceptionOrNull() is GatewayProtocolException)
        }
    }

    @Test fun exactHomeIdentityAndPrefixAreBoundWithoutGrantOrSessionRequests() = success("normal")
    @Test fun boundedHostNotificationDoesNotSendOrInferAnApproval() = success("host-notification")
    @Test fun registeredEmptyScopeHostSignalsNeverBecomeReviewedTranscriptEvents() {
        listOf("sessions.changed","skin.changed","pet.changed","cron.changed","platforms.changed",
            "projects.changed","pairing.changed","skills.changed","groups.changed","model_catalog.changed","bot_relay.outbox.pending").forEach {success("host-empty:"+it)}
    }
    @Test fun roomAndCatalogSignalsNeverAuthorizeScopedOrMalformedFrames() {
        for (signal in listOf("groups.changed","model_catalog.changed")) {
            for (fault in listOf("session","sequence","authority","payload")) {
                refused("host-invalid:$fault:$signal", GatewayProtocolException::class.java)
            }
        }
    }
    @Test fun scopedHostNameCannotBypassTheUnattachedTranscriptGuard() = refused("host-invalid:session",GatewayProtocolException::class.java)
    @Test fun sequencedHostNameCannotBypassTheUnattachedTranscriptGuard() = refused("host-invalid:sequence",GatewayProtocolException::class.java)
    @Test fun authorityStampedHostNameCannotBypassTheUnattachedTranscriptGuard() = refused("host-invalid:authority",GatewayProtocolException::class.java)
    @Test fun unregisteredEmptyScopeHostNameIsRefused() = refused("host-invalid:unknown",GatewayProtocolException::class.java)
    @Test fun malformedEmptyScopeHostPayloadIsRefused() = refused("host-invalid:payload",GatewayProtocolException::class.java)
    @Test fun secondaryHomeCannotBorrowThePrimaryInstance() = refused("normal", CanonicalScopeChanged::class.java, home("/fixture/worker"))
    @Test fun invalidRuntimeHomeCannotPassTheAuthenticatedHomeFence() = refused("invalid-home", CanonicalScopeChanged::class.java)
    @Test fun missingAuthorityAdvertisementRefusesBeforeDescribe() = refused("no-authority", CanonicalNotSupported::class.java)
    @Test fun falseAuthorityAdvertisementRefusesBeforeDescribe() = refused("false-authority", CanonicalNotSupported::class.java)
    @Test fun stringAuthorityAdvertisementCannotOptIn() = refused("string-authority", CanonicalNotSupported::class.java)
    @Test fun missingReplayFeatureCannotBeReplacedByAnOperatorLabel() = refused("features-missing", CanonicalNotSupported::class.java)
    @Test fun duplicateFeaturesRefuseAmbiguousDescriptor() = refused("features-duplicate", GatewayProtocolException::class.java)
    @Test fun missingCreateDescriptorRefusesUnsupportedWire() = refused("descriptor-missing", GatewayProtocolException::class.java)
    @Test fun stringAuthorityEpochIsRefused() = refused("epoch-string", GatewayProtocolException::class.java)
    @Test fun booleanAuthorityEpochIsRefused() = refused("epoch-bool", GatewayProtocolException::class.java)
    @Test fun fractionalAuthorityEpochIsRefused() = refused("epoch-fraction", GatewayProtocolException::class.java)
    @Test fun negativeAuthorityEpochIsRefused() = refused("epoch-negative", GatewayProtocolException::class.java)
    @Test fun responseBeforeReadyCannotSettleNegotiation() = refused("before-ready", GatewayProtocolException::class.java)
    @Test fun duplicateReadyCannotReplaceTheOriginalAuthority() = refused("duplicate-ready", GatewayProtocolException::class.java)
    @Test fun escapedDuplicateAuthorityKeyCannotChangeTheReadyFlag() = refused("duplicate-key", GatewayProtocolException::class.java)
    @Test fun deepJsonIsRejectedBeforeRecursiveParsing() = refused("deep-ready", GatewayProtocolException::class.java)
    @Test fun oversizedFrameIsRefused() = refused("oversize", GatewayProtocolException::class.java)
    @Test fun binaryFramesCannotReplaceCanonicalJson() = refused("binary", GatewayProtocolException::class.java)
    @Test fun wrongSelectedSubprotocolRefusesNegotiation() = refused("wrong-protocol", GatewayProtocolException::class.java)
    @Test fun serverRequestCannotAcknowledgeOurDescribeId() = refused("server-request", GatewayProtocolException::class.java)
    @Test fun foreignResponseCannotAcknowledgeOurDescribeId() = refused("foreign-response", GatewayProtocolException::class.java)
    @Test fun unattachedTranscriptEventCannotEnterTheChannel() = refused("session-event", GatewayProtocolException::class.java)
    @Test fun hostNotificationFloodIsBounded() = refused("flood", GatewayProtocolException::class.java)
    @Test fun disconnectNeverEstablishesAnExecutionOutcome() = refused("disconnect", GatewayUnavailable::class.java)
    @Test fun invalidTicketAndUrlAreRefusedBeforeAnyUpgrade() = runBlocking {
        Fixture().use { f ->
            assertTrue(runCatching { CanonicalGatewayChannel.connect(f.http, f.base, "bad", f.target, home()) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { CanonicalGatewayChannel.connect(f.http, f.base, f.ticket, f.target.copy(url = f.server.url("/other/").toString()), home()) }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(0, f.server.requestCount)
        }
    }
}
