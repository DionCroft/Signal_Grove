package org.hermesmobile.app

import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import org.junit.Assert.*
import org.junit.Test

class CanonicalAttachmentWireTest {
    private companion object {
        fun exactRefusal(attached: Boolean) = buildJsonObject {
            put("code", 4001)
            put("message", "exact_reconnect_refused")
            put("data", buildJsonObject { put("reason", "exact_reconnect_refused"); put("attached", attached) })
        }
    }

    private class Fixture(val mode: String = "normal", private val submitError: JsonObject? = null) : Closeable {
        val server=MockWebServer()
        val http=OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false).build()
        val calls=CopyOnWriteArrayList<JsonObject>()
        @Volatile var peer:WebSocket?=null
        private var catalogs=0
        private var pagingAttempts = 0
        private val worker = "11111111-2222-4333-8444-555555555555"
        val target get()=ManagementTarget("b".repeat(64),server.url("/prefix/").toString(),"default","fixture · owner")
        val home=checkNotNull(PluginHome.project(JsonPrimitive("/fixture/home"))).identity()
        private fun pendingPrompt(admissionId: String = "admission-1", session: String = "history") = buildJsonObject {
            put("input_id", "lost-submission")
            put("admission_id", admissionId)
            put("ref", buildJsonObject { put("profile_id", "/fixture/home"); put("session_id", session) })
            if (mode != "recover-snapshot-no-sequence") put("sequence", if (mode == "recover-bad-sequence") 99 else 1)
            put("text", "Fixture prompt body")
        }
        private fun event(seq:Long,session:String="history",text:String="event-"+seq)=buildJsonObject {
            put("jsonrpc","2.0");put("method","event");put("params",buildJsonObject {
                val type = when {
                    seq == 2L && mode in setOf("recover-pending-event", "recover-conflict") -> "session.info"
                    seq == 3L && mode in setOf("recover-completion", "recover-conflict") -> "message.complete"
                    else -> "status.update"
                }
                put("type",type);put("session_id",session);put("replay_epoch","ring");put("seq",seq)
                put("authority_epoch",7);put("payload",buildJsonObject {
                    when (type) {
                        "session.info" -> put("pending", JsonArray(listOf(
                            pendingPrompt(if (mode == "recover-conflict") "different-admission" else "admission-1"))))
                        "message.complete" -> {
                            put("admission_id", "admission-1")
                            put("persisted_turn", buildJsonObject { put("submission_id", "lost-submission") })
                        }
                        else -> put("text",text)
                    }
                })
            })
        }
        fun send(seq:Long)=checkNotNull(peer).send(event(seq).toString())

        private fun pagedInventory(params: JsonObject): JsonObject {
            assertEquals(JsonPrimitive("stored"), params["scope"])
            assertEquals(JsonPrimitive(200), params["limit"])
            val cursor = params["cursor"]?.jsonPrimitive?.content
            if (cursor == null) pagingAttempts++
            val (exact, next) = when (mode) {
                "paged-move", "paged-changed" -> {
                    if (pagingAttempts == 1) when (cursor) {
                        null -> false to JsonPrimitive("first-review-page")
                        "first-review-page" -> true to JsonNull
                        else -> error("Unexpected initial review cursor")
                    } else when (cursor) {
                        null -> false to JsonPrimitive("fresh-review-page")
                        "fresh-review-page" -> false to JsonPrimitive("fresh-review-deeper")
                        "fresh-review-deeper" -> true to JsonNull
                        else -> error("Used an old review cursor in the fresh attempt")
                    }
                }
                "paged-cycle" -> false to JsonPrimitive(if (cursor == "cycle-a") "cycle-b" else "cycle-a")
                "paged-malformed" -> false to JsonPrimitive(123)
                "paged-stale" -> false to JsonPrimitive("older-page")
                "paged-bounded" -> {
                    val count = cursor?.removePrefix("offset-")?.toInt() ?: 0
                    (count == 4) to JsonPrimitive("offset-" + (count + 1))
                }
                "legacy-cursor" -> false to JsonPrimitive("not-negotiated")
                else -> error("Unexpected cursor fixture")
            }
            val session = if (exact) "history" else "neighbor-$catalogs"
            return buildJsonObject {
                put("scope", "stored")
                put("next_cursor", next)
                put("sessions", buildJsonArray { add(buildJsonObject {
                    put("id", session)
                    put("session_id", session)
                    put("resolved_id", "history") // A neighbor's alias is not the selected session.
                    put("title", "Fixture history")
                    put("source", "cli")
                    put("started_at", 1.0)
                    put("message_count", 2)
                    put("running", false)
                    put("model", if (mode == "paged-changed" && pagingAttempts > 1) "changed" else "fixture-model")
                }) })
            }
        }

        init {
            server.enqueue(MockResponse().withWebSocketUpgrade(object:WebSocketListener() {
                override fun onOpen(ws:WebSocket,response:Response) {
                    peer=ws
                    ws.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"skin":{},"change_events":true,"replay_epoch":"ring","session_authority":true}}}""")
                }
                override fun onMessage(ws:WebSocket,text:String) {
                    val q=Json.parseToJsonElement(text).jsonObject;calls+=q
                    fun reply(result:JsonElement)=ws.send(buildJsonObject {put("jsonrpc","2.0");put("id",q["id"]!!);put("result",result)}.toString())
                    when(q["method"]!!.jsonPrimitive.content) {
                        "runtime.describe" -> {
                            val description = Json.parseToJsonElement("""{"instance_id":"instance","profile_id":"/fixture/home","authority_epoch":7,"capabilities":["durable-admission-v1","event-replay-v1"],"session_create":{"sources":["cli"],"parameters":["title"]}}""").jsonObject
                            val features = description.getValue("capabilities").jsonArray
                            val extra = when {
                                mode.startsWith("reattach-") && mode != "reattach-stock" ->
                                    listOf("session-reconnect-exact-v1")
                                mode.startsWith("paged-") -> listOf("session-list-cursor-v1")
                                mode == "admission-journal" -> listOf("admission-activity-v1")
                                mode == "admission-journal-v2" -> listOf("admission-activity-v1", "admission-activity-v2")
                                mode == "admission-latest" -> listOf("admission-activity-v2", "admission-activity-latest-v1")
                                mode == "admission-waiting" || mode == "admission-waiting-empty" ->
                                    listOf("admission-activity-v2", "admission-activity-waiting-v1")
                                mode == "admission-waiting-without-journal" -> listOf("admission-activity-waiting-v1")
                                mode == "admission-health" -> listOf("admission-activity-v2", "admission-activity-health-v1")
                                mode in setOf("admission-health-delegated", "admission-health-delegated-local",
                                    "admission-health-delegated-empty") -> listOf("admission-activity-v2",
                                    "admission-activity-health-v1", "admission-activity-health-delegated-v1")
                                mode == "admission-health-delegated-no-base" -> listOf("admission-activity-v2",
                                    "admission-activity-health-delegated-v1")
                                mode == "admission-health-v1-only" -> listOf("admission-activity-v1", "admission-activity-health-v1")
                                mode == "reply-voice-cleartext" -> listOf(CanonicalReplyVoiceProtocol.Capability)
                                else -> emptyList()
                            }
                            reply(if (extra.isEmpty()) description else JsonObject(description + (
                                "capabilities" to JsonArray(features + extra.map(::JsonPrimitive))
                            )))
                        }
                        "session.list"->{
                            catalogs++
                            if (mode.startsWith("paged-") || mode == "legacy-cursor") {
                                val params = q.getValue("params").jsonObject
                                if (mode == "paged-stale" && "cursor" in params) {
                                    ws.send("""{"jsonrpc":"2.0","id":${q.getValue("id")},"error":{"code":4001,"message":"invalid_params","data":{"field":"cursor"}}}""")
                                } else reply(pagedInventory(params))
                                return
                            }
                            val changed=mode=="stale-row" && catalogs>1
                            reply(buildJsonObject {put("scope",q["params"]!!.jsonObject["scope"]!!);put("sessions",buildJsonArray {add(buildJsonObject {
                                put("id","history");put("session_id","history");put("resolved_id","history");put("title","Fixture history")
                                put("source","cli");put("started_at",1.0);put("message_count",if(mode=="activity-changed" && catalogs>1) 3 else 2)
                                put("running",mode=="activity-changed" && catalogs>1);put("model",if(changed) "changed-model" else "fixture-model")
                            })})})
                        }
                        "session.resume", "session.reconnect_exact"->{
                            if (mode == "reattach-declined" || mode == "reattach-ambiguous") {
                                val error = exactRefusal(attached = mode == "reattach-ambiguous")
                                ws.send(buildJsonObject {
                                    put("jsonrpc", "2.0"); put("id", q.getValue("id")); put("error", error)
                                }.toString())
                                return
                            }
                            if (mode == "resume-lease" && submitError != null) {
                                ws.send(buildJsonObject {
                                    put("jsonrpc", "2.0"); put("id", q.getValue("id")); put("error", submitError)
                                }.toString())
                                return
                            }
                            if(mode=="resume-drop") {ws.close(1000,"fixture-drop");return}
                            if(mode=="host-empty") ws.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"sessions.changed","session_id":"","payload":{}}}""")
                            if(mode=="foreign") ws.send(event(2,"foreign").toString())
                            else if(mode=="covered-conflict") {ws.send(event(1).toString());ws.send(event(1,text="conflict").toString())}
                            else {ws.send(event(1).toString());ws.send(event(2).toString())}
                            reply(buildJsonObject {
                                put("session_id","history");put("stored_session_id","reported-history");put("messages",JsonArray(emptyList()));put("messages_omitted",true)
                                put("message_count",2);put("running",false);put("authority_epoch",7);put("replay_epoch","ring")
                                put("last_sequence",if(mode=="checkpoint" ||
                                    mode.startsWith("reattach-") && mode != "reattach-regression") 3 else 1);put("subscription_id","subscription");put("revision",2);put("execution_generation",0)
                                val pending = when (mode) {
                                    "recover-snapshot", "recover-snapshot-no-sequence", "recover-receipt-missing",
                                    "recover-bad-sequence" -> listOf(pendingPrompt())
                                    "recover-foreign-snapshot" -> listOf(pendingPrompt(session = "other-chat"))
                                    else -> emptyList()
                                }
                                put("pending",JsonArray(pending));put("prompts",JsonArray(emptyList()))
                                put("info",buildJsonObject {put("desktop_protocol","hermes-gateway-v1")})
                            })
                        }
                        "session.events.since", "session.reconnect_probe"->{
                            if (mode == "host-empty") {
                                for (kind in listOf("groups.changed","model_catalog.changed")) {
                                    ws.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"$kind","session_id":"","payload":{}}}""")
                                }
                            }
                            if (q["method"] == JsonPrimitive("session.reconnect_probe")) {
                                if (mode == "reattach-refused") {
                                    ws.send("""{"jsonrpc":"2.0","id":${q.getValue("id")},"error":{"code":4001,"message":"not_found"}}""")
                                    return
                                }
                                val events = when (mode) {
                                    "reattach-idle" -> emptyList()
                                    "reattach-foreign" -> listOf(event(2, "other").getValue("params"))
                                    "reattach-conflict" -> listOf(event(2, text = "different").getValue("params"))
                                    "reattach-gap" -> listOf(event(3).getValue("params"))
                                    else -> listOf(event(2).getValue("params"))
                                }
                                val epoch = if (mode == "reattach-rotated") "changed" else "ring"
                                val last = if (mode == "reattach-gap") 3 else 1 + events.size
                                reply(buildJsonObject {
                                    put("events", JsonArray(events))
                                    put("latest_seq", last); put("last_sequence", last)
                                    put("epoch", epoch); put("replay_epoch", epoch)
                                    put("truncated", mode == "reattach-truncated")
                                    put("snapshot_required", mode == "reattach-truncated")
                                    put("count", events.size)
                                })
                                return
                            }
                            if(mode=="replay-drop") {ws.close(1000,"fixture-drop");return}
                            if(mode=="invalid-reply") {reply(JsonArray(emptyList()));return}
                            val params = q.getValue("params").jsonObject
                            val recovery = mode.startsWith("recover-")
                            val gap = recovery && params["replay_epoch"] == null
                            if (gap && mode == "recover-replay-unavailable") {
                                ws.send("""{"jsonrpc":"2.0","id":${q.getValue("id")},"error":{"code":-32601,"message":"unknown_method"}}""")
                                return
                            }
                            if (!recovery || (!gap && params["last_sequence"] == JsonPrimitive(1))) ws.send(event(3).toString())
                            if(mode=="covered-late") ws.send(event(1).toString())
                            val events = when {
                                gap -> emptyList()
                                recovery -> (params.getValue("last_sequence").jsonPrimitive.long + 1..3L).map { event(it)["params"]!! }
                                else -> listOf(event(2)["params"]!!, event(3)["params"]!!)
                            }
                            reply(buildJsonObject {
                                put("events",JsonArray(events))
                                put("latest_seq",3);put("last_sequence",3);put("epoch","ring");put("replay_epoch","ring")
                                put("truncated",gap || mode=="truncated");put("snapshot_required",gap || mode=="truncated");put("count",events.size)
                            })
                        }
                        SharedChatProtocol.LatestActivity -> reply(buildJsonObject {
                            put("receipt", buildJsonObject {
                                put("admission_id", "admission-1")
                                put("ref", buildJsonObject { put("profile_id", "/fixture/home"); put("session_id", "history") })
                                put("authority_epoch", 6)
                                put("sequence", 1)
                                put("status", "terminal")
                                put("execution_generation", 2)
                                put("outcome", "completed")
                            })
                        })
                        SharedChatProtocol.ActivityHealth -> reply(buildJsonObject {
                            put("sample", if (mode == "admission-health-delegated-empty") JsonNull else buildJsonObject {
                                put("admission_id", "admission-1")
                                put("sequence", 1)
                                put("ref", buildJsonObject { put("profile_id", "/fixture/home"); put("session_id", "history") })
                                put("authority_epoch", 7)
                                put("execution_generation", 1)
                                if (mode == "admission-health-delegated") {
                                    put("source", "external_worker_control")
                                    put("device", "WORKER-LAB")
                                } else put("source", "worker_control")
                                put("observation", 4)
                                put("observed_at_ms", 1_700_000_000_000L)
                                put("age_ms", 12_000)
                                put("recovered_at_ms", JsonNull)
                            })
                        })
                        SharedChatProtocol.WaitingActivity -> reply(buildJsonObject {
                            put("receipt", if (mode == "admission-waiting-empty") JsonNull else buildJsonObject {
                                put("admission_id", "admission-1")
                                put("ref", buildJsonObject { put("profile_id", "/fixture/home"); put("session_id", "history") })
                                put("authority_epoch", 7)
                                put("sequence", 1)
                                put("status", "queued")
                                put("execution_generation", JsonNull)
                                put("outcome", JsonNull)
                            })
                        })
                        SharedChatProtocol.Submit, SharedChatProtocol.Receipt -> {
                            val lookup = q["method"] == JsonPrimitive(SharedChatProtocol.Receipt)
                            if (!lookup && submitError != null) {
                                ws.send(buildJsonObject {
                                    put("jsonrpc", "2.0"); put("id", q.getValue("id")); put("error", submitError)
                                }.toString())
                                return
                            }
                            if (lookup && mode == "recover-receipt-missing") {
                                ws.send("""{"jsonrpc":"2.0","id":${q.getValue("id")},"error":{"code":4001,"message":"not_found","data":{"reason":"not_found"}}}""")
                                return
                            }
                            val ref = if (mode == "foreign-prompt") "other-chat" else "history"
                            reply(buildJsonObject {
                                put("admission_id", "admission-1")
                                put("ref", buildJsonObject { put("profile_id", "/fixture/home"); put("session_id", ref) })
                                put("authority_epoch", 7)
                                put("sequence", 1)
                                val terminal = lookup && mode != "admission-waiting"
                                put("status", if (terminal) "terminal" else "queued")
                                put("execution_generation", if (terminal) JsonPrimitive(2) else JsonNull)
                                put("outcome", if (terminal) JsonPrimitive("completed") else JsonNull)
                                val after = q.getValue("params").jsonObject["activity_after"]?.jsonPrimitive?.long
                                if (lookup && after != null && mode == "admission-journal") {
                                    put("activity", buildJsonArray {
                                        if (after == 0L) add(buildJsonObject {
                                            put("event_id", "admission-1:1")
                                            put("sequence", 1)
                                            put("kind", "admitted")
                                            put("authority_epoch", 7)
                                            put("execution_generation", JsonNull)
                                            put("recorded_at_ms", 1_700_000_000_000L)
                                        })
                                    })
                                } else if (lookup && mode == "admission-waiting" &&
                                    q.getValue("params").jsonObject["activity_v2_after"]?.jsonPrimitive?.long == 0L) {
                                    put("activity_v2", buildJsonArray { add(buildJsonObject {
                                        put("event_id", "admission-1:1")
                                        put("sequence", 128)
                                        put("kind", "admitted")
                                        put("authority_epoch", 7)
                                        put("execution_generation", JsonNull)
                                        put("recorded_at_ms", 1_700_000_000_000L)
                                    }) })
                                } else if (lookup && mode in setOf("admission-journal-v2", "admission-latest") &&
                                    q.getValue("params").jsonObject["activity_v2_after"]?.jsonPrimitive?.long == 128L) {
                                    put("activity_v2", buildJsonArray { add(buildJsonObject {
                                        put("event_id", "admission-1:2")
                                        put("sequence", 256)
                                        put("kind", "claimed")
                                        put("authority_epoch", 7)
                                        put("execution_generation", 2)
                                        put("recorded_at_ms", 1_700_000_000_000L)
                                    }) })
                                } else if (lookup) put("result", buildJsonObject {
                                    put("final_response", "Fixture reply")
                                    put("reasoning", "private")
                                })
                            })
                        }
                        SharedChatProtocol.Respond -> {
                            val params = q.getValue("params").jsonObject
                            reply(buildJsonObject {
                                put("prompt_id", params.getValue("prompt_id"))
                                put("status", if (mode == "approval-already") "already_resolved" else "resolved")
                            })
                        }
                        AttachedWorkerProtocol.Describe -> {
                            if (mode == "worker-unsupported") {
                                ws.send(buildJsonObject {
                                    put("jsonrpc", "2.0")
                                    put("id", q.getValue("id"))
                                    put("error", buildJsonObject { put("code", -32601); put("message", "unknown_method") })
                                }.toString())
                            } else {
                                reply(Json.parseToJsonElement("""{"schema":1,"state":"ok","payload":{"schema":1,"device":"FIXTURE-WORKER","state":"ready","worker_instance":"$worker","failure_code":null,"project_ids":["fixture-project"],"operations":["prepare","list","preview"],"root":"E:\\work\\fixture"}}"""))
                            }
                        }
                        AttachedWorkerProtocol.Read -> {
                            val req = q.getValue("params").jsonObject.getValue("request").jsonObject
                            val operation = req.getValue("operation").jsonPrimitive.content
                            val result = when (operation) {
                                "prepare" -> Json.parseToJsonElement("""{"schema":1,"project_id":"fixture-project","worker":{"device":"FIXTURE-WORKER","instance_id":"$worker"},"root":"E:\\work\\${if (mode == "foreign-root") "wrong" else "fixture"}","binding_token":"${"b".repeat(64)}","expires_in_seconds":297}""")
                                "list" -> Json.parseToJsonElement("""{"schema":1,"worker_instance":"$worker","project_id":"fixture-project","relative_path":"","truncated":false,"excluded_entries":0,"entries":[{"name":"note.txt","relative_path":"${if (mode == "foreign-listing") "elsewhere/" else ""}note.txt","kind":"file","byte_size":6,"entry_token":"${"c".repeat(64)}"}]}""")
                                "preview" -> Json.parseToJsonElement("""{"schema":1,"worker_instance":"$worker","project_id":"fixture-project","relative_path":"note.txt","byte_size":6,"preview_bytes":6,"preview_sha256":"${"d".repeat(64)}","binary":false,"text":"hello\n","truncated":false}""")
                                else -> error("Unexpected worker RPC")
                            }
                            reply(buildJsonObject {
                                put("schema", 1)
                                put("state", "ok")
                                put("payload", buildJsonObject {
                                    put("schema", 1)
                                    put("request_id", req.getValue("request_id"))
                                    put("worker_instance", worker)
                                    put("status", "ok")
                                    put("result", result)
                                })
                            })
                        }
                        else->ws.close(1011,"unreviewed-fixture-rpc")
                    }
                }
            }).setHeader("Sec-WebSocket-Protocol","hermes-gateway-v1"))
        }
        suspend fun connect()=CanonicalGatewayChannel.connect(http,server.url("/prefix/"),"t".repeat(43),target,home)
        override fun close() {server.close();http.dispatcher.executorService.shutdown();http.connectionPool.evictAll()}
    }

    private fun Fixture.listCursors(): List<String?> =
        calls.filter { it["method"] == JsonPrimitive("session.list") }
            .map { it.getValue("params").jsonObject["cursor"]?.jsonPrimitive?.content }

    @Test fun replyVoiceDoesNotUseCleartextEvenWhenTheAttachedRuntimeAdvertisesIt() = runBlocking {
        Fixture("reply-voice-cleartext").use { fixture ->
            fixture.connect().use { channel ->
                val snapshot = channel.resumeReviewed(channel.sessionInventory().review("history"),
                    beforeSend = {}, acknowledged = {}).snapshot
                assertFalse(channel.replyVoiceAvailable)
                val admission = SharedAdmissionReference("a".repeat(32), 7)
                assertTrue(runCatching { channel.readReplyVoice(snapshot, admission) }.exceptionOrNull() is CanonicalNotSupported)
                assertTrue(runCatching { channel.requestReplyVoice(snapshot, admission) }.exceptionOrNull() is CanonicalNotSupported)
                assertTrue(fixture.calls.none { it["method"]?.jsonPrimitive?.content in CanonicalReplyVoiceProtocol.methods })
            }
        }
    }

    @Test fun attachedLatestActivitySendsOnlyTheConversationAndKeepsRecoveryReadOnly() = runBlocking {
        Fixture("admission-latest").use { fixture ->
            fixture.connect().use { channel ->
                assertTrue(channel.latestAdmissionActivityAvailable)
                val snapshot = channel.resumeReviewed(channel.sessionInventory().review("history"),
                    beforeSend = {}, acknowledged = {}).snapshot
                val reference = channel.readLatestAdmissionActivity(snapshot)
                assertEquals(SharedAdmissionReference("admission-1", 1), reference)
                val page = channel.readAdmissionActivity(snapshot, checkNotNull(reference), 128)
                assertEquals(SharedAdmissionActivityVersion.V2, page.version)
                assertEquals(SharedPromptStatus.Terminal, page.status)
                val latest = fixture.calls.single { it["method"] == JsonPrimitive(SharedChatProtocol.LatestActivity) }
                assertEquals(buildJsonObject { put("session_id", "history") }, latest["params"])
                val read = fixture.calls.single { it["method"] == JsonPrimitive(SharedChatProtocol.Receipt) }
                assertEquals(buildJsonObject {
                    put("session_id", "history")
                    put("admission_id", "admission-1")
                    put("activity_v2_after", 128L)
                }, read["params"])
                assertTrue(fixture.calls.none { it["method"] == JsonPrimitive(SharedChatProtocol.Submit) })
            }
        }
        Fixture("admission-journal-v2").use { fixture ->
            fixture.connect().use { channel ->
                assertFalse(channel.latestAdmissionActivityAvailable)
                val snapshot = channel.resumeReviewed(channel.sessionInventory().review("history"),
                    beforeSend = {}, acknowledged = {}).snapshot
                assertTrue(runCatching { channel.readLatestAdmissionActivity(snapshot) }.exceptionOrNull() is CanonicalNotSupported)
                assertTrue(fixture.calls.none { it["method"] == JsonPrimitive(SharedChatProtocol.LatestActivity) })
            }
        }
    }

    @Test fun attachedWaitingActivityFindsAnAdmittedRequestBeforeAnyClaimOrSend() = runBlocking {
        Fixture("admission-waiting").use { fixture ->
            fixture.connect().use { channel ->
                assertTrue(channel.latestWaitingActivityAvailable)
                val snapshot = channel.resumeReviewed(channel.sessionInventory().review("history"),
                    beforeSend = {}, acknowledged = {}).snapshot
                val reference = channel.readLatestWaitingActivity(snapshot)
                assertEquals(SharedAdmissionReference("admission-1", 1), reference)
                val page = channel.readAdmissionActivity(snapshot, checkNotNull(reference), 0)
                assertEquals(SharedPromptStatus.Queued, page.status)
                assertEquals(listOf(SharedAdmissionEvent(128, SharedAdmissionEventKind.Admitted,
                    1_700_000_000_000L, SharedAdmissionExecution(7, null))), page.events)
                val waiting = fixture.calls.single { it["method"] == JsonPrimitive(SharedChatProtocol.WaitingActivity) }
                assertEquals(buildJsonObject { put("session_id", "history") }, waiting["params"])
                val read = fixture.calls.single { it["method"] == JsonPrimitive(SharedChatProtocol.Receipt) }
                assertEquals(buildJsonObject {
                    put("session_id", "history")
                    put("admission_id", "admission-1")
                    put("activity_v2_after", 0L)
                }, read["params"])
                assertTrue(fixture.calls.none { it["method"] == JsonPrimitive(SharedChatProtocol.Submit) })
            }
        }
        Fixture("admission-waiting-empty").use { fixture ->
            fixture.connect().use { channel ->
                val snapshot = channel.resumeReviewed(channel.sessionInventory().review("history"),
                    beforeSend = {}, acknowledged = {}).snapshot
                assertTrue(channel.latestWaitingActivityAvailable)
                assertNull(channel.readLatestWaitingActivity(snapshot))
            }
        }
    }

    @Test fun waitingDiscoveryRequiresBothGatewayCapabilities() = runBlocking {
        for (mode in listOf("admission-journal-v2", "admission-waiting-without-journal")) {
            Fixture(mode).use { fixture ->
                fixture.connect().use { channel ->
                    assertFalse(channel.latestWaitingActivityAvailable)
                    val snapshot = channel.resumeReviewed(channel.sessionInventory().review("history"),
                        beforeSend = {}, acknowledged = {}).snapshot
                    assertTrue(runCatching { channel.readLatestWaitingActivity(snapshot) }.exceptionOrNull() is
                        CanonicalNotSupported)
                    assertTrue(fixture.calls.none { it["method"] == JsonPrimitive(SharedChatProtocol.WaitingActivity) })
                }
            }
        }
    }

    @Test fun attachedHealthOnlyReadsTheExactAdmissionOnTheOptedInV2Gateway() = runBlocking {
        val admission = SharedAdmissionReference("admission-1", 1)
        val claim = SharedAdmissionExecution(7, 1)
        val delegatedModes = listOf("admission-health-delegated", "admission-health-delegated-local",
            "admission-health-delegated-empty")
        for (mode in delegatedModes + listOf("admission-health", "admission-journal-v2", "admission-health-v1-only",
            "admission-health-delegated-no-base")) {
            Fixture(mode).use { fixture ->
                fixture.connect().use { channel ->
                    val snapshot = channel.resumeReviewed(channel.sessionInventory().review("history"),
                        beforeSend = {}, acknowledged = {}).snapshot
                    val hasHealth = mode == "admission-health" || mode in delegatedModes
                    assertEquals(hasHealth, channel.admissionHealthAvailable)
                    if (hasHealth) {
                        val sample = channel.readAdmissionHealth(snapshot, admission, claim)
                        val expected = SharedAdmissionHealth(SharedAdmissionHealthSource.WorkerControl, 4,
                            1_700_000_000_000L, 12_000, null)
                        when (mode) {
                            "admission-health-delegated" -> assertEquals(expected.copy(
                                source = SharedAdmissionHealthSource.ExternalWorkerControl, device = "WORKER-LAB"), sample)
                            "admission-health-delegated-empty" -> assertNull(sample)
                            else -> assertEquals(expected, sample)
                        }
                        val read = fixture.calls.single { it["method"] == JsonPrimitive(SharedChatProtocol.ActivityHealth) }
                        assertEquals(buildJsonObject {
                            put("session_id", "history")
                            put("admission_id", admission.id)
                            if (mode in delegatedModes) put("include_delegated", true)
                        }, read["params"])
                    } else {
                        assertTrue(runCatching { channel.readAdmissionHealth(snapshot, admission, claim) }.exceptionOrNull()
                            is CanonicalNotSupported)
                        assertTrue(fixture.calls.none { it["method"] == JsonPrimitive(SharedChatProtocol.ActivityHealth) })
                    }
                    assertTrue(fixture.calls.none { it["method"] == JsonPrimitive(SharedChatProtocol.Submit) })
                }
            }
        }
    }

    @Test fun admissionJournalUsesOnlyItsOptedInReadAndLeavesLegacyReceiptUnchanged() = runBlocking {
        val expected = SharedAdmissionReference("admission-1", 1)
        Fixture("admission-journal").use { fixture ->
            fixture.connect().use { channel ->
                val snapshot = channel.resumeReviewed(channel.sessionInventory().review("history"),
                    beforeSend = {}, acknowledged = {}).snapshot
                val first = channel.readAdmissionActivity(snapshot, expected, 0)
                assertEquals(SharedPromptStatus.Terminal, first.status)
                assertEquals(listOf(SharedAdmissionEvent(1, SharedAdmissionEventKind.Admitted, 1_700_000_000_000L)), first.events)
                assertTrue(channel.readAdmissionActivity(snapshot, expected, 1).events.isEmpty())
                val reads = fixture.calls.filter { it["method"] == JsonPrimitive(SharedChatProtocol.Receipt) }
                assertEquals(listOf(0L, 1L), reads.map { it.getValue("params").jsonObject.getValue("activity_after").jsonPrimitive.long })
                assertTrue(reads.all { call ->
                    call.getValue("params").jsonObject.keys == setOf("session_id", "admission_id", "activity_after") &&
                        call.getValue("params").jsonObject["admission_id"] == JsonPrimitive(expected.id)
                })
                assertTrue(fixture.calls.none { it["method"] == JsonPrimitive(SharedChatProtocol.Submit) })
            }
        }
        Fixture().use { fixture ->
            fixture.connect().use { channel ->
                val snapshot = channel.resumeReviewed(channel.sessionInventory().review("history"),
                    beforeSend = {}, acknowledged = {}).snapshot
                assertTrue(runCatching { channel.readAdmissionActivity(snapshot, expected, 0) }.exceptionOrNull() is CanonicalNotSupported)
                assertEquals("Fixture reply", channel.promptReceipt(snapshot, expected.id).reply)
                val normal = fixture.calls.single { it["method"] == JsonPrimitive(SharedChatProtocol.Receipt) }.getValue("params").jsonObject
                assertEquals(setOf("session_id", "admission_id", "include_result"), normal.keys)
            }
        }
    }

    @Test fun advertisesBothJournalsAndUsesOnlyTheV2CursorWhenAvailable() = runBlocking {
        val expected = SharedAdmissionReference("admission-1", 1)
        Fixture("admission-journal-v2").use { fixture ->
            fixture.connect().use { channel ->
                val snapshot = channel.resumeReviewed(channel.sessionInventory().review("history"),
                    beforeSend = {}, acknowledged = {}).snapshot
                assertEquals(SharedAdmissionActivityVersion.V2, channel.admissionActivityVersion)
                val page = channel.readAdmissionActivity(snapshot, expected, 128)
                assertEquals(SharedAdmissionActivityVersion.V2, page.version)
                assertEquals(256L, page.events.single().sequence)
                val params = fixture.calls.single { it["method"] == JsonPrimitive(SharedChatProtocol.Receipt) }
                    .getValue("params").jsonObject
                assertEquals(setOf("session_id", "admission_id", "activity_v2_after"), params.keys)
                assertEquals(JsonPrimitive(128L), params["activity_v2_after"])
                assertEquals(JsonPrimitive(expected.id), params["admission_id"])
                assertTrue(fixture.calls.none { it["method"] == JsonPrimitive(SharedChatProtocol.Submit) })
            }
        }
    }

    @Test fun olderExactConversationIsReviewedAndRecheckedFromTheFreshFirstPage() = runBlocking {
        Fixture("paged-move").use { fixture -> withTimeout(6_000) {
            fixture.connect().use { channel ->
                val review = channel.sessionInventory(exactSessionId = "history").review("history")
                assertEquals(listOf(null, "first-review-page"), fixture.listCursors())
                assertTrue(fixture.calls.none { it["method"] == JsonPrimitive("session.resume") })
                var claims = 0
                val opened = channel.resumeReviewed(review, beforeSend = { claims++ }, acknowledged = {})
                assertEquals(listOf(null, "first-review-page", null, "fresh-review-page", "fresh-review-deeper"),
                    fixture.listCursors())
                assertEquals("history", opened.snapshot.owner.sessionId)
                val resume = fixture.calls.single { it["method"] == JsonPrimitive("session.resume") }
                assertEquals(JsonPrimitive("history"), resume.getValue("params").jsonObject["session_id"])
                assertEquals(1, claims)
                assertTrue(fixture.calls.none { it["method"] == JsonPrimitive("prompt.submit") })
            }
        } }
    }

    @Test fun changedOlderConversationFingerprintRefusesBeforeClaimOrResume() = runBlocking {
        Fixture("paged-changed").use { fixture -> withTimeout(6_000) {
            fixture.connect().use { channel ->
                val review = channel.sessionInventory(exactSessionId = "history").review("history")
                var claims = 0
                val failure = runCatching {
                    channel.resumeReviewed(review, beforeSend = { claims++ }, acknowledged = {})
                }.exceptionOrNull()
                assertTrue(failure is CanonicalReviewChanged)
                assertEquals(listOf(null, "first-review-page", null, "fresh-review-page", "fresh-review-deeper"),
                    fixture.listCursors())
                assertEquals(0, claims)
                assertTrue(fixture.calls.none { it["method"] == JsonPrimitive("session.resume") })
            }
        } }
    }

    @Test fun cyclicOrMalformedNegotiatedStoredCursorFailsClosed() = runBlocking {
        for ((mode, cursors) in listOf("paged-cycle" to listOf(null, "cycle-a", "cycle-b"),
            "paged-malformed" to listOf(null))) {
            Fixture(mode).use { fixture -> withTimeout(6_000) {
                fixture.connect().use { channel ->
                    val failure = runCatching { channel.sessionInventory(exactSessionId = "history") }.exceptionOrNull()
                    assertTrue(failure is GatewayProtocolException)
                    assertEquals(cursors, fixture.listCursors())
                    assertTrue(fixture.calls.none { it["method"] == JsonPrimitive("session.resume") })
                }
            } }
        }
    }

    @Test fun rejectedStoredCursorLeavesTheConversationUnopened() = runBlocking {
        Fixture("paged-stale").use { fixture -> withTimeout(6_000) {
            fixture.connect().use { channel ->
                val failure = runCatching { channel.sessionInventory(exactSessionId = "history") }.exceptionOrNull()
                assertTrue(failure is GatewayRpcException && failure.code == 4001)
                assertEquals(listOf(null, "older-page"), fixture.listCursors())
                assertTrue(fixture.calls.none { it["method"] == JsonPrimitive("session.resume") })
            }
        } }
    }

    @Test fun lookupStopsAfterFourPagesAndReportsUnsearchedRows() = runBlocking {
        Fixture("paged-bounded").use { fixture -> withTimeout(6_000) {
            fixture.connect().use { channel ->
                val inventory = channel.sessionInventory(exactSessionId = "history")
                assertEquals(listOf(null, "offset-1", "offset-2", "offset-3"), fixture.listCursors())
                assertEquals("offset-4", inventory.nextCursor)
                assertTrue(inventory.mayHaveUnsearchedRows)
                assertTrue(runCatching { inventory.review("history") }.exceptionOrNull() is CanonicalReviewChanged)
            }
        } }
    }

    @Test fun olderHostsIgnoreUnnegotiatedCursorsAndRemainSinglePage() = runBlocking {
        Fixture("legacy-cursor").use { fixture -> withTimeout(6_000) {
            fixture.connect().use { channel ->
                val inventory = channel.sessionInventory(exactSessionId = "history")
                assertEquals(listOf<String?>(null), fixture.listCursors())
                assertNull(inventory.nextCursor)
                assertTrue(runCatching { inventory.review("history") }.exceptionOrNull() is CanonicalReviewChanged)
            }
        } }
    }

    @Test fun onlyCorrelatedDesktopLeaseRefusalStopsTheOpeningWithoutReplay() = runBlocking {
        val reason = "runtime_coordination_required"
        val error = buildJsonObject {
            put("code", 4001); put("message", reason); putJsonObject("data") { put("reason", reason) }
        }
        for (method in listOf("session.events.since", "session.list", "prompt.submit", "session.mutate"))
            assertNull(CanonicalOpenInUse.parse(method, error))
        val invalid = listOf(
            JsonObject(error + ("message" to JsonPrimitive("session_busy"))),
            JsonObject(error + ("code" to JsonPrimitive(4002))),
            JsonObject(error + ("data" to buildJsonObject { put("reason", reason); put("admitted", true) })),
            JsonObject(error - "data")
        )
        for (payload in invalid + error) Fixture("resume-lease", payload).use { fixture ->
            fixture.connect().use { channel ->
                val review = channel.sessionInventory().review("history")
                var claims = 0
                var acknowledgements = 0
                val problem = runCatching {
                    channel.resumeReviewed(review, null, beforeSend = { claims++ }, acknowledged = { acknowledgements++ })
                }.exceptionOrNull()
                assertTrue(problem is GatewayRpcException)
                assertEquals(payload == error, problem is CanonicalOpenInUse)
                assertEquals(1, claims)
                assertEquals(0, acknowledgements)
                assertEquals(listOf("runtime.describe", "session.list", "session.list", "session.resume"),
                    fixture.calls.map { it.getValue("method").jsonPrimitive.content })
            }
        }
    }

    private fun success(mode:String,scope:CanonicalSessionScope=CanonicalSessionScope.Stored)=runBlocking {
        Fixture(mode).use {f->withTimeout(6000) {
            val channel=f.connect()
            try {
                val inventory=channel.sessionInventory(scope);val review=inventory.review("history")
                var claimed=0;var acknowledged=0
                val previous=if(mode=="checkpoint") CanonicalReplayCheckpoint(
                    CanonicalFeedOwner(f.target,f.home,"/fixture/home","instance","history",7),CanonicalReplayCursor("ring",1)) else null
                val attached=channel.resumeReviewed(review,previous,beforeSend={claimed++},acknowledged={acknowledged++})
                assertEquals(1,claimed);assertEquals(1,acknowledged)
                assertEquals(listOf(2L,3L),attached.initial.events.map {it.sequence})
                assertEquals(CanonicalFeedPhase.Following,attached.initial.status.phase)
                assertEquals(3L,attached.initial.status.cursor.sequence)
                assertEquals("history",attached.snapshot.owner.sessionId);assertEquals("reported-history",attached.snapshot.reportedStoredId)
                assertFalse(attached.snapshot.reportedRunning)
                f.send(4)
                assertEquals(listOf(4L),channel.observations().first().events.map {it.sequence})
                assertTrue(runCatching {channel.observations()}.isFailure)
                val methods=f.calls.map {it["method"]!!.jsonPrimitive.content}
                assertEquals(listOf("runtime.describe","session.list","session.list","session.resume","session.events.since"),methods)
                assertEquals(buildJsonObject {put("session_id","history");put("omit_messages",true)},f.calls[3]["params"])
                assertEquals(JsonPrimitive(1),f.calls[4]["params"]!!.jsonObject["last_sequence"])
            } finally {channel.close()}
        }}
    }
    private fun refused(mode:String,acknowledgedExpected:Int)=runBlocking {
        Fixture(mode).use {f->withTimeout(6000) {
            val channel=f.connect()
            try {
                val review=channel.sessionInventory().review("history");var claimed=0;var acknowledged=0
                val error=runCatching {channel.resumeReviewed(review,beforeSend={claimed++},acknowledged={acknowledged++})}.exceptionOrNull()
                assertNotNull(error);assertFalse("The failure must settle promptly, not by the outer deadline.",error is TimeoutCancellationException)
                assertEquals(1,claimed);assertEquals(acknowledgedExpected,acknowledged)
                assertEquals(1,f.calls.count {it["method"]==JsonPrimitive("session.resume")})
                assertTrue(f.calls.none {it["method"] in listOf(JsonPrimitive("prompt.submit"),JsonPrimitive("session.interrupt"),JsonPrimitive("approval.respond"))})
            } finally {channel.close()}
        }}
    }
    @Test fun sharedChatUsesOneAttachedSocketAndReadsTheExactReceipt() = runBlocking {
        Fixture().use { f -> withTimeout(6000) {
            f.connect().use { channel ->
                val snapshot = channel.resumeReviewed(channel.sessionInventory().review("history"),
                    beforeSend = {}, acknowledged = {}).snapshot
                val prompt = channel.submitPrompt(snapshot, "test-submission", "Continue the original chat")
                assertEquals(SharedPromptStatus.Queued, prompt?.status)
                assertTrue(prompt?.reply.isNullOrEmpty())
                val final = channel.promptReceipt(snapshot, "admission-1")
                assertEquals(SharedPromptStatus.Terminal, final.status)
                assertEquals("completed", final.outcome)
                assertEquals("Fixture reply", final.reply)
                val approval = SharedApproval("prompt-1", 2, "fixture read", "Read fixture", setOf("once", "deny"))
                assertTrue(channel.answerApproval(snapshot, approval, "once"))
                val calls = f.calls.takeLast(3).map { it.getValue("params").jsonObject }
                assertEquals(Json.parseToJsonElement("""{"session_id":"history","submission_id":"test-submission","text":"Continue the original chat"}"""), calls[0])
                assertEquals(Json.parseToJsonElement("""{"session_id":"history","admission_id":"admission-1","include_result":true}"""), calls[1])
                assertEquals(Json.parseToJsonElement("""{"session_id":"history","prompt_id":"prompt-1","execution_generation":2,"choice":"once"}"""), calls[2])
                assertTrue(runCatching { channel.answerApproval(snapshot, approval, "always") }.isFailure)
                assertEquals(1, f.calls.count { it["method"] == JsonPrimitive(SharedChatProtocol.Respond) })
            }
        }}
    }

    private fun recover(
        mode: String,
        block: suspend (CanonicalGatewayChannel, CanonicalSessionSnapshot, Fixture) -> Unit
    ) = runBlocking {
        Fixture(mode).use { fixture -> withTimeout(6000) {
            fixture.connect().use { channel ->
                val snapshot = channel.resumeReviewed(channel.sessionInventory().review("history"),
                    beforeSend = {}, acknowledged = {}).snapshot
                block(channel, snapshot, fixture)
                assertEquals(1, fixture.calls.count { it["method"] == JsonPrimitive("session.resume") })
                assertFalse(fixture.calls.any { it["method"] == JsonPrimitive(SharedChatProtocol.Submit) })
            }
        }}
    }

    @Test fun promptRecoveryUsesBoundSnapshotMetadataWithoutReadingReplayAgain() {
        for (mode in listOf("recover-snapshot", "recover-snapshot-no-sequence")) {
            recover(mode) { channel, snapshot, fixture ->
                assertFalse(snapshot.pendingPromptRows.single().jsonObject.containsKey("text"))
                val receipt = channel.recoverPromptReceipt(snapshot, "lost-submission")
                assertEquals("admission-1", receipt?.id)
                assertEquals(SharedPromptStatus.Terminal, receipt?.status)
                assertEquals(1, fixture.calls.count { it["method"] == JsonPrimitive("session.events.since") })
                assertEquals(Json.parseToJsonElement(
                    """{"session_id":"history","admission_id":"admission-1","include_result":true}"""),
                    fixture.calls.last()["params"])
            }
        }
    }

    @Test fun promptRecoveryReadsExactReceiptForRetainedPendingAndCompletionEvents() {
        for (mode in listOf("recover-pending-event", "recover-completion")) {
            recover(mode) { channel, snapshot, fixture ->
                assertEquals("admission-1", channel.recoverPromptReceipt(snapshot, "lost-submission")?.id)
                val replay = fixture.calls.filter { it["method"] == JsonPrimitive("session.events.since") }
                assertEquals(3, replay.size)
                assertNull(replay[1].getValue("params").jsonObject["replay_epoch"])
                assertEquals(JsonPrimitive("ring"), replay[2].getValue("params").jsonObject["replay_epoch"])
                assertEquals(1, fixture.calls.count { it["method"] == JsonPrimitive(SharedChatProtocol.Receipt) })
            }
        }
    }

    @Test fun promptRecoveryRefusesForeignAndConflictingEvidenceBeforeRequestingAReceipt() {
        for (mode in listOf("recover-foreign-snapshot", "recover-conflict")) {
            recover(mode) { channel, snapshot, fixture ->
                val error = runCatching { channel.recoverPromptReceipt(snapshot, "lost-submission") }.exceptionOrNull()
                assertTrue(error is CanonicalReviewChanged || error is GatewayProtocolException)
                assertFalse(fixture.calls.any { it["method"] == JsonPrimitive(SharedChatProtocol.Receipt) })
            }
        }
    }

    @Test fun promptRecoveryRefusesAChangedReceiptSequence() = recover("recover-bad-sequence") { channel, snapshot, fixture ->
        assertTrue(runCatching { channel.recoverPromptReceipt(snapshot, "lost-submission") }
            .exceptionOrNull() is CanonicalReviewChanged)
        assertEquals(1, fixture.calls.count { it["method"] == JsonPrimitive(SharedChatProtocol.Receipt) })
    }

    @Test fun promptRecoveryLeavesUnknownWhenEvidenceOrReceiptIsUnavailable() {
        for (mode in listOf("recover-empty", "recover-replay-unavailable", "recover-receipt-missing")) {
            recover(mode) { channel, snapshot, fixture ->
                assertNull(channel.recoverPromptReceipt(snapshot, "lost-submission"))
                assertEquals(if (mode == "recover-receipt-missing") 1 else 0,
                    fixture.calls.count { it["method"] == JsonPrimitive(SharedChatProtocol.Receipt) })
            }
        }
    }

    @Test fun maintenanceRefusalOnSubmitKeepsTheAttachedSocketForReceiptReads() = runBlocking {
        val error = Json.parseToJsonElement("""
            {"code":4001,"message":"runtime_draining","data":{"reason":"runtime_draining"}}
        """).jsonObject
        Fixture(submitError = error).use { fixture ->
            withTimeout(6000) {
                fixture.connect().use { channel ->
                    val snapshot = channel.resumeReviewed(channel.sessionInventory().review("history"),
                        beforeSend = {}, acknowledged = {}).snapshot
                    val failure = runCatching { channel.submitPrompt(snapshot, "once", "Fixture draft") }.exceptionOrNull()
                    assertTrue(failure is SharedChatRefused && failure.runtimeDraining && !failure.missingReceiptEvidence)
                    assertEquals("admission-1", channel.promptReceipt(snapshot, "admission-1").id)
                    assertEquals(1, fixture.calls.count { it["method"] == JsonPrimitive(SharedChatProtocol.Submit) })
                }
            }
        }
    }

    @Test fun onlyMatchingNativeSubmitMaintenanceErrorsAreDefiniteRefusals() {
        val maintenance = Json.parseToJsonElement("""
            {"code":4001,"message":"runtime_draining","data":{"reason":"runtime_draining"}}
        """).jsonObject
        for (method in listOf(SharedChatProtocol.Receipt, SharedChatProtocol.Respond, "session.events.since")) {
            assertNull(SharedChatRefused.parse(method, 4001, maintenance))
        }
        assertNull(SharedChatRefused.parse(SharedChatProtocol.Submit, 5001, maintenance))
        val malformed = listOf(
            JsonObject(maintenance - "data"),
            JsonObject(maintenance + ("message" to JsonPrimitive("unknown"))),
            JsonObject(maintenance + ("data" to buildJsonObject { put("reason", "unrecognized") })),
            JsonObject(maintenance + ("data" to buildJsonObject {
                put("reason", "runtime_draining"); put("field", "profile")
            }))
        )
        malformed.forEach { assertNull(SharedChatRefused.parse(SharedChatProtocol.Submit, 4001, it)) }
        val missingReceipt = Json.parseToJsonElement("""
            {"code":4001,"message":"not_found","data":{"reason":"not_found"}}
        """).jsonObject
        assertTrue(SharedChatRefused.parse(SharedChatProtocol.Receipt, 4001, missingReceipt)?.missingReceiptEvidence == true)
    }

    @Test fun sharedChatRejectsAnAdmissionForADifferentChat() = runBlocking {
        Fixture("foreign-prompt").use { f -> withTimeout(6000) {
            f.connect().use { channel ->
                val snapshot = channel.resumeReviewed(channel.sessionInventory().review("history"),
                    beforeSend = {}, acknowledged = {}).snapshot
                assertTrue(runCatching { channel.submitPrompt(snapshot, "once", "Fixture") }.isFailure)
                assertEquals(1, f.calls.count { it["method"] == JsonPrimitive(SharedChatProtocol.Submit) })
                assertTrue(f.calls.none { it["method"] in listOf(JsonPrimitive("session.create"), JsonPrimitive(SharedChatProtocol.Receipt)) })
            }
        }}
    }

    @Test fun attachedProjectReadsUseTheSameFollowedSocketAndOnlyTheReviewedReference() = runBlocking {
        Fixture("worker-ready").use { f -> withTimeout(6000) {
            f.connect().use { channel ->
                val attached = channel.resumeReviewed(channel.sessionInventory().review("history"),
                    beforeSend = {}, acknowledged = {})
                val project = channel.describeWorker(attached.snapshot)
                assertEquals("FIXTURE-WORKER", project.device)
                val binding = channel.prepareWorker(attached.snapshot, project)
                val listing = channel.listWorker(attached.snapshot, binding, null)
                val entry = listing.entries.single()
                assertEquals("note.txt", entry.path)
                assertEquals("hello\n", channel.previewWorker(attached.snapshot, binding, entry).text)
                f.send(4)
                assertEquals(4L, channel.observations().first().status.cursor.sequence)

                val calls = f.calls.filter { it["method"] == JsonPrimitive(AttachedWorkerProtocol.Describe) ||
                    it["method"] == JsonPrimitive(AttachedWorkerProtocol.Read) }.map { it.getValue("params").jsonObject }
                assertEquals(4, calls.size)
                assertEquals(setOf("attached_session_id", "expected_revision", "expected_generation"), calls.first().keys)
                calls.forEach {
                    assertEquals(JsonPrimitive("history"), it["attached_session_id"])
                    assertEquals(JsonPrimitive(2), it["expected_revision"])
                    assertEquals(JsonPrimitive(0), it["expected_generation"])
                    assertFalse(it.keys.any { key -> key in setOf("session_id", "worker_root", "profile", "device") })
                }
                val requests = calls.drop(1).map { it.getValue("request").jsonObject }
                assertEquals(listOf("prepare", "list", "preview"), requests.map { it.getValue("operation").jsonPrimitive.content })
                assertEquals(JsonNull, requests[1]["entry_token"])
                assertEquals(JsonPrimitive("c".repeat(64)), requests[2]["entry_token"])
                assertEquals(3, requests.map { it["request_id"] }.toSet().size)
                assertEquals(1, f.calls.count { it["method"] == JsonPrimitive("session.resume") })
            }
        } }
    }

    @Test fun unsupportedProjectReadKeepsTheOriginalSubscription() = runBlocking {
        Fixture("worker-unsupported").use { f -> withTimeout(6000) {
            f.connect().use { channel ->
                val attached = channel.resumeReviewed(channel.sessionInventory().review("history"),
                    beforeSend = {}, acknowledged = {})
                assertTrue(runCatching { channel.describeWorker(attached.snapshot) }.exceptionOrNull() is CanonicalNotSupported)
                f.send(4)
                assertEquals(4L, channel.observations().first().status.cursor.sequence)
                assertEquals(1, f.calls.count { it["method"] == JsonPrimitive("session.resume") })
            }
        } }
    }

    @Test fun attachedProjectReadDiscardsUnreviewedRootsAndForeignListingEntries() = runBlocking {
        for (mode in listOf("foreign-root", "foreign-listing")) {
            Fixture(mode).use { f -> withTimeout(6000) {
                f.connect().use { channel ->
                    val attached = channel.resumeReviewed(channel.sessionInventory().review("history"),
                        beforeSend = {}, acknowledged = {})
                    val project = channel.describeWorker(attached.snapshot)
                    val error = runCatching {
                        val binding = channel.prepareWorker(attached.snapshot, project)
                        channel.listWorker(attached.snapshot, binding, null)
                    }.exceptionOrNull()
                    assertTrue(error is GatewayProtocolException)
                    f.send(4)
                    assertEquals(4L, channel.observations().first().status.cursor.sequence)
                }
            } }
        }
    }

    @Test fun attachFirstReplayMergesRacingLiveOverlapExactlyOnce()=success("normal")
    @Test fun actualEmptyScopeHostChangeDoesNotBecomeATranscriptEvent()=success("host-empty")
    @Test fun snapshotCoveredLateDuplicateDoesNotCreateAFalseGap()=success("covered-late")
    private fun Fixture.prior(session: String = "history") = CanonicalReplayCheckpoint(
        CanonicalFeedOwner(target, home, "/fixture/home", "instance", session, 7), CanonicalReplayCursor("ring", 1)
    )

    @Test fun liveReconnectCatchesUpBeforeResumeAndOnlyPublishesTheReconciledEvents() = runBlocking {
        for (mode in listOf("reattach-idle", "reattach-progress")) Fixture(mode).use { fixture ->
            withTimeout(6_000) {
                fixture.connect().use { channel ->
                    val review = channel.sessionInventory().review("history")
                    val reads = buildJsonObject {
                        put("session_id", "history"); put("last_sequence", 1); put("replay_epoch", "ring")
                    }
                    var claims = 0
                    var acknowledgements = 0
                    val attached = channel.resumeReviewed(review.forLiveReconnect(), fixture.prior(), beforeSend = {
                        claims++
                        assertEquals(4, fixture.calls.size)
                        assertEquals("session.reconnect_probe", fixture.calls.last()["method"]?.jsonPrimitive?.content)
                    }, acknowledged = { acknowledgements++ })
                    assertEquals(1, claims)
                    assertEquals(1, acknowledgements)
                    assertEquals(listOf("runtime.describe", "session.list", "session.list", "session.reconnect_probe",
                        "session.reconnect_exact", "session.events.since"), fixture.calls.map { it.getValue("method").jsonPrimitive.content })
                    assertEquals(buildJsonObject {
                        put("session_id", "history"); put("instance_id", "instance"); put("authority_epoch", 7)
                        put("last_sequence", 1); put("replay_epoch", "ring")
                    }, fixture.calls[4]["params"])
                    assertEquals(fixture.calls[3]["params"], fixture.calls[4]["params"])
                    assertEquals(reads, fixture.calls.last()["params"])
                    assertEquals(listOf(2L, 3L), attached.initial.events.map { it.sequence })
                    assertEquals(3L, attached.initial.status.cursor.sequence)
                    assertThrows(CanonicalApprovalUsed::class.java) { review.consume(review.expected) }
                    fixture.send(4)
                    assertEquals(listOf(4L), channel.observations().first().events.map { it.sequence })
                }
            }
        }
    }

    @Test fun reconnectRefusalNeverFallsBackToOpeningAndOnlyExactFailureReleasesTheClaim() = runBlocking {
        for (mode in listOf("reattach-declined", "reattach-ambiguous")) Fixture(mode).use { fixture ->
            withTimeout(6_000) {
                fixture.connect().use { channel ->
                    val approval = channel.sessionInventory().review("history").forLiveReconnect()
                    var claims = 0
                    val failure = runCatching {
                        channel.resumeReviewed(approval, fixture.prior(), beforeSend = { claims++ },
                            acknowledged = { error("Refusal cannot acknowledge an attachment") })
                    }.exceptionOrNull()
                    assertTrue(failure is GatewayRpcException)
                    assertEquals(mode == "reattach-declined", failure is CanonicalReconnectRefused)
                    assertEquals(1, claims)
                    assertEquals(listOf("runtime.describe", "session.list", "session.list", "session.reconnect_probe",
                        "session.reconnect_exact"), fixture.calls.map { it.getValue("method").jsonPrimitive.content })
                }
            }
        }
        val error = exactRefusal(false)
        assertNull(CanonicalReconnectRefused.parse("session.resume", error))
        assertNull(CanonicalReconnectRefused.parse("session.reconnect_exact", JsonObject(error - "data")))
        assertNull(CanonicalReconnectRefused.parse("session.reconnect_exact",
            JsonObject(error + ("details" to JsonPrimitive("untrusted")))))
    }

    @Test fun unsafeLiveReplayCannotOpenAChatOrReserveAResume() = runBlocking {
        for (failure in listOf("absent", "other-chat", "foreign", "gap", "rotated", "truncated", "refused", "stock")) {
            Fixture("reattach-$failure").use { fixture ->
                withTimeout(6_000) {
                    fixture.connect().use { channel ->
                        val review = channel.sessionInventory().review("history")
                        val checkpoint = when (failure) {
                            "absent" -> null
                            "other-chat" -> fixture.prior("other")
                            else -> fixture.prior()
                        }
                        val failureResult = runCatching {
                            channel.resumeReviewed(review.forLiveReconnect(), checkpoint,
                                beforeSend = { error("No claim") }, acknowledged = { error("No adoption") })
                        }.exceptionOrNull()
                        assertTrue(failure, failureResult is CanonicalReviewChanged)
                        val methods = listOf("runtime.describe", "session.list", "session.list")
                        val expected = if (failure in setOf("absent", "other-chat", "stock")) methods
                            else methods + "session.reconnect_probe"
                        assertEquals(expected, fixture.calls.map { it.getValue("method").jsonPrimitive.content })
                        assertThrows(CanonicalApprovalUsed::class.java) { review.consume(review.expected) }
                    }
                }
            }
        }
    }

    @Test fun reconnectRejectsRegressedSnapshotOrChangedPrefixAfterAcknowledgement() = runBlocking {
        for (mode in listOf("reattach-regression", "reattach-conflict")) Fixture(mode).use { fixture ->
            withTimeout(6_000) {
                fixture.connect().use { channel ->
                    val approval = channel.sessionInventory().review("history").forLiveReconnect()
                    var claimed = 0
                    var acknowledged = 0
                    val error = runCatching {
                        channel.resumeReviewed(approval, fixture.prior(), beforeSend = { claimed++ },
                            acknowledged = { acknowledged++ })
                    }.exceptionOrNull()
                    assertTrue(if (mode == "reattach-regression") error is CanonicalReviewChanged
                        else error is GatewayProtocolException)
                    assertEquals(1, claimed)
                    assertEquals(1, acknowledged)
                    assertEquals(1, fixture.calls.count { it["method"] == JsonPrimitive("session.reconnect_exact") })
                    assertFalse(fixture.calls.any { it["method"] == JsonPrimitive("session.resume") })
                }
            }
        }
    }

    @Test fun approvedCheckpointRecoversTheGapBeforeTheNewSnapshotWatermark()=success("checkpoint")
    @Test fun liveEligibilityUsesTheExplicitLiveScope()=success("normal",CanonicalSessionScope.Live)
    @Test fun changingActivityCountsDoNotBlockAViewerAttachment()=success("activity-changed")
    @Test fun lostResumeReplyDoesNotProduceAnAcknowledgementOrReplay()=refused("resume-drop",0)
    @Test fun lostReplayReplyPreservesTheKnownResumeAcknowledgement()=refused("replay-drop",1)
    @Test fun malformedReplySettlesItsWaiterWithoutWaitingForTimeout()=refused("invalid-reply",1)
    @Test fun truncatedReplayHoldsTheViewAfterKnownAdoption()=refused("truncated",1)
    @Test fun foreignEarlyFrameCannotEnterTheAcceptedOwnerView()=refused("foreign",1)
    @Test fun conflictingCoveredFramesHoldTheViewAfterKnownAdoption()=refused("covered-conflict",1)
    @Test fun changedReviewRefusesBeforeDurableClaimAndResume()=runBlocking {
        Fixture("stale-row").use {f->withTimeout(6000) {
            val channel=f.connect()
            try {
                val review=channel.sessionInventory().review("history");var claimed=0
                val error=runCatching {channel.resumeReviewed(review,beforeSend={claimed++},acknowledged={error("No ACK expected")})}.exceptionOrNull()
                assertTrue(error is CanonicalReviewChanged);assertEquals(0,claimed)
                assertTrue(f.calls.none {it["method"]==JsonPrimitive("session.resume")})
            } finally {channel.close()}
        }}
    }
    @Test fun foreignCheckpointRefusesBeforeClaimAndResume()=runBlocking {
        Fixture().use {f->withTimeout(6000) {
            val channel=f.connect()
            try {
                val review=channel.sessionInventory().review("history");var claimed=0
                val checkpoint=CanonicalReplayCheckpoint(CanonicalFeedOwner(f.target.copy(actor="foreign"),f.home,"/fixture/home","instance","history",7),CanonicalReplayCursor("ring",1))
                val error=runCatching {channel.resumeReviewed(review,checkpoint,beforeSend={claimed++},acknowledged={error("No ACK expected")})}.exceptionOrNull()
                assertTrue(error is CanonicalReviewChanged);assertEquals(0,claimed)
                assertTrue(f.calls.none {it["method"]==JsonPrimitive("session.resume")})
            } finally {channel.close()}
        }}
    }
    @Test fun failedDurableClaimCannotSendAnAdoption()=runBlocking {
        Fixture().use {f->withTimeout(6000) {
            val channel=f.connect()
            try {
                val review=channel.sessionInventory().review("history")
                assertTrue(runCatching {channel.resumeReviewed(review,beforeSend={throw ManagementOutcomePending()},acknowledged={error("No ACK expected")})}.exceptionOrNull() is ManagementOutcomePending)
                assertTrue(f.calls.none {it["method"]==JsonPrimitive("session.resume")})
            } finally {channel.close()}
        }}
    }
}
