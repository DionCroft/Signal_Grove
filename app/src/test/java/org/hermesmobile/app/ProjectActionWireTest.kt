package org.hermesmobile.app

import java.io.Closeable
import java.io.File
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import org.junit.Assert.*
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectActionWireTest {
    @get:Rule val files = TemporaryFolder()

    companion object {
        @ClassRule @JvmField val temporary = TemporaryFolder()

        // One throwaway loopback certificate per test class. Keep hostname verification on,
        // trust only that certificate and never open the app's signing or device key stores.
        private val tls by lazy {
            val dir = temporary.root
            val store = File(dir, "loopback.p12")
            val secret = UUID.randomUUID().toString()
            val executable = if (File.separatorChar == '\\') "keytool.exe" else "keytool"
            val child = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/$executable").absolutePath,
                "-J-Djava.io.tmpdir=${dir.absolutePath}", "-J-XX:-UsePerfData",
                "-genkeypair", "-alias", "loopback", "-keyalg", "EC", "-groupname", "secp256r1",
                "-keystore", store.absolutePath, "-storetype", "PKCS12", "-storepass:env", "SG_TEMP_STORE",
                "-dname", "CN=localhost", "-ext", "SAN=DNS:localhost,IP:127.0.0.1,IP:::1", "-validity", "1"
            ).directory(dir).redirectErrorStream(true).redirectOutput(File(dir, "keytool.log")).apply {
                environment()["SG_TEMP_STORE"] = secret
                for (name in listOf("TEMP", "TMP", "TMPDIR")) environment()[name] = dir.absolutePath
            }.start()
            try {
                check(child.waitFor(30, TimeUnit.SECONDS) && child.exitValue() == 0) {
                    "Unable to prepare a disposable loopback certificate"
                }
            } finally {
                if (child.isAlive) child.destroyForcibly()
            }
            val keys = KeyStore.getInstance("PKCS12")
            store.inputStream().use { keys.load(it, secret.toCharArray()) }
            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            managers.init(keys, secret.toCharArray())
            val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            trust.init(keys)
            val context = SSLContext.getInstance("TLS")
            context.init(managers.keyManagers, trust.trustManagers, null)
            context.socketFactory to trust.trustManagers.filterIsInstance<X509TrustManager>().single()
        }

        private const val current = "project.approval.current"
        private const val decide = "project.approval.decide"
        private const val receipt = "project.approval.receipt"
        private val admissionId = "a".repeat(32)
        private val actionId = "b".repeat(32)
        private val executionId = "c".repeat(32)
        private val digest = "d".repeat(64)
        private val selector = buildJsonObject {
            put("profile", "default")
            put("session_id", "history")
            put("admission_id", admissionId)
            put("authority_epoch", 7)
            put("execution_generation", 4)
        }
        private val lookup = JsonObject(selector + ("action_id" to JsonPrimitive(actionId)))
        private val pending = JsonObject(lookup + buildJsonObject {
            put("review_digest", digest)
            put("choices", buildJsonArray { add("once"); add("deny") })
            put("status", "pending")
            put("expires_in_seconds", 10)
            put("scope", buildJsonObject {
                put("project", "test-project")
                put("workspace", "private-fixture")
                put("worker", "WORKER-FIXTURE")
                put("worker_instance", "00000000-1111-4222-8333-444444444444")
                put("branch", "test-branch")
                put("commit", "e".repeat(40))
                put("access", "write")
                put("task", "Write one synthetic marker.")
            })
        })
        private fun outcome(completed: Boolean) = JsonObject(lookup + buildJsonObject {
            put("status", "confirmed")
            put("decision", "once")
            put("execution", if (completed) "completed" else "unknown")
            put("execution_id", executionId)
        })
        private fun method(frame: JsonObject) = frame.getValue("method").jsonPrimitive.content
        private fun claim(snapshot: CanonicalSessionSnapshot) = ProjectActionBinding(
            snapshot.owner, SharedAdmissionReference(admissionId, 1), SharedAdmissionExecution(7, 4)
        )
    }

    private class Fixture(val mode: String = "normal") : Closeable {
        val server = MockWebServer()
        private val http = OkHttpClient.Builder().retryOnConnectionFailure(false).followRedirects(false).apply {
            if (mode != "cleartext") {
                server.useHttps(tls.first, false)
                sslSocketFactory(tls.first, tls.second)
            }
        }.build()
        val calls = CopyOnWriteArrayList<JsonObject>()
        val projectCalls get() = calls.filter { method(it).startsWith("project.") }
        val releasePing = CompletableDeferred<() -> Unit>()
        val received = CompletableDeferred<Unit>()

        private fun upgrade(epoch: Int) = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{
                    "skin":{},"heartbeat":true,"change_events":true,"replay_epoch":"ring","session_authority":true}}}""")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = Json.parseToJsonElement(text).jsonObject
                calls += frame
                fun reply(result: JsonObject) {
                    webSocket.send(buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("id", frame.getValue("id"))
                        put("result", result)
                    }.toString())
                }
                fun json(data: String) = reply(Json.parseToJsonElement(data).jsonObject)
                when (method(frame)) {
                    "runtime.describe" -> {
                        val capabilities = buildJsonArray {
                            add("durable-admission-v1")
                            add("event-replay-v1")
                            add(if (mode == "legacy") "admission-activity-v1" else "admission-activity-v2")
                            if (mode != "missing") add("project-approval-v1")
                        }
                        json("""{"instance_id":"fixture","profile_id":"/fixture/home","authority_epoch":$epoch,
                            "capabilities":$capabilities,"session_create":{"sources":["cli"],"parameters":["title"]}}""")
                    }
                    "session.list" -> json("""{"scope":"stored","sessions":[{"id":"history","session_id":"history",
                        "title":"Fixture","source":"cli","message_count":2,"running":true}]}""")
                    "session.resume" -> json("""{"session_id":"history","stored_session_id":"history",
                        "messages":[],"messages_omitted":true,"message_count":2,"running":true,
                        "authority_epoch":$epoch,"replay_epoch":"ring","last_sequence":1,"subscription_id":"sub",
                        "revision":2,"execution_generation":4,"pending":[],"prompts":[],
                        "info":{"desktop_protocol":"hermes-gateway-v1"}}""")
                    "session.events.since" -> json("""{"epoch":"ring","replay_epoch":"ring","last_sequence":1,
                        "latest_seq":1,"events":[],"count":0,"snapshot_required":false,"truncated":false}""")
                    "gateway.ping" -> releasePing.complete { json("""{"ok":true}""") }
                    current -> reply(pending)
                    decide -> {
                        received.complete(Unit)
                        if (mode != "lost") reply(outcome(false))
                    }
                    receipt -> reply(outcome(true))
                    else -> webSocket.close(1000, "unexpected method")
                }
            }
        }).setHeader("Sec-WebSocket-Protocol", "hermes-gateway-v1")

        init {
            server.enqueue(upgrade(7))
            if (mode == "lost") server.enqueue(upgrade(8))
            server.start()
        }

        suspend fun attached(block: suspend (CanonicalGatewayChannel, CanonicalSessionSnapshot) -> Unit) {
            val base = server.url("/prefix/")
            val target = CanonicalViewerFixtures.target.copy(url = base.toString())
            withTimeout(10_000) {
                CanonicalGatewayChannel.connect(http, base, "t".repeat(43), target, CanonicalViewerFixtures.home).use { ch ->
                    val snapshot = ch.resumeReviewed(ch.sessionInventory().review("history"),
                        beforeSend = {}, acknowledged = {}).snapshot
                    block(ch, snapshot)
                }
            }
        }

        override fun close() {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
            server.close()
        }
    }

    @Test fun attachedTlsSocketSendsOnlyTheExactSelectorOneChoiceAndAReadOnlyReceipt() = runBlocking {
        Fixture().use { f ->
            f.attached { ch, snapshot ->
                assertTrue(ch.projectActionsAvailable)
                val binding = claim(snapshot)
                val other = binding.copy(owner = snapshot.owner.copy(sessionId = "neighbor"))
                assertTrue(runCatching { ch.currentProjectAction(snapshot, other) { 100L } }
                    .exceptionOrNull() is CanonicalReviewChanged)
                val review = checkNotNull(ch.currentProjectAction(snapshot, binding) { 100L })
                assertEquals(10_100L, review.expiresAtMs)
                val acknowledged = ch.decideProjectAction(snapshot, review, ConfirmedChoice.Once, { true }) { 10_099L }
                assertEquals(ConfirmedChoice.Once, acknowledged.decision)
                assertEquals(ProjectActionExecution.Unknown, acknowledged.execution)
                assertTrue(runCatching { ch.decideProjectAction(snapshot, review, ConfirmedChoice.Deny, { true }) { 10_099L } }
                    .exceptionOrNull() is GatewayProtocolException)
                val done = ch.projectReceipt(snapshot, binding, actionId, acknowledged)
                assertEquals(ProjectActionExecution.Completed, done.execution)
                assertEquals(executionId, done.executionId)
            }
            assertEquals(1, f.server.requestCount)
            val handshake = f.server.takeRequest()
            assertEquals("/prefix/api/ws", handshake.path)
            assertNotNull(handshake.handshake)
            assertNull(handshake.getHeader("Authorization"))
            assertNull(handshake.getHeader("Cookie"))
            assertEquals(listOf("runtime.describe", "session.list", "session.list", "session.resume",
                "session.events.since", current, decide, receipt), f.calls.map(::method))
            val once = JsonObject(lookup + mapOf("choice" to JsonPrimitive("once"), "review_digest" to JsonPrimitive(digest)))
            assertEquals(listOf(selector, once, lookup), f.projectCalls.map { it.getValue("params") })
        }
    }

    @Test fun missingCapabilityLegacyActivityAndCleartextBlockAllProjectMethods() = runBlocking {
        for (mode in listOf("missing", "legacy", "cleartext")) Fixture(mode).use { f ->
            f.attached { ch, snapshot ->
                val binding = claim(snapshot)
                val secure = binding.copy(owner = binding.owner.copy(target = CanonicalViewerFixtures.target))
                val review = checkNotNull(ProjectActionProtocol.review(secure, pending, 0L))
                assertFalse(ch.projectActionsAvailable)
                assertTrue(runCatching { ch.currentProjectAction(snapshot, binding) { 1L } }
                    .exceptionOrNull() is CanonicalNotSupported)
                assertTrue(runCatching { ch.decideProjectAction(snapshot, review, ConfirmedChoice.Once, { true }) { 2L } }
                    .exceptionOrNull() is CanonicalNotSupported)
                assertTrue(runCatching { ch.projectReceipt(snapshot, binding, actionId, null) }
                    .exceptionOrNull() is CanonicalNotSupported)
            }
            assertTrue(f.projectCalls.isEmpty())
        }
    }

    @Test fun revocationAndExpiryWhileAHeartbeatHoldsTheSocketPreventDispatch() = runBlocking {
        for (revoke in listOf(true, false)) Fixture().use { f ->
            f.attached { ch, snapshot ->
                val review = checkNotNull(ch.currentProjectAction(snapshot, claim(snapshot)) { 50L })
                coroutineScope {
                    val busy = async(start = CoroutineStart.UNDISPATCHED) { ch.heartbeat() }
                    val release = f.releasePing.await()
                    var permitted = true
                    var now = 60L
                    val queued = async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching { ch.decideProjectAction(snapshot, review, ConfirmedChoice.Once, { permitted }) { now } }
                    }
                    assertFalse(queued.isCompleted)
                    if (revoke) permitted = false else now = review.expiresAtMs
                    release()
                    busy.await()
                    val failure = queued.await().exceptionOrNull()
                    if (revoke) assertTrue(failure is CanonicalReviewChanged)
                    else assertTrue(failure is GatewayProtocolException)
                }
            }
            assertEquals(listOf(current, "gateway.ping"), f.calls.takeLast(2).map(::method))
        }
    }

    @Test fun lostDecisionReplyRecoversFromJournalOverANewerEpochWithoutResending() = runBlocking {
        Fixture("lost").use { f ->
            f.attached { ch, snapshot ->
                val binding = claim(snapshot)
                val review = checkNotNull(ch.currentProjectAction(snapshot, binding) { 100L })
                assertTrue(ProjectActionJournal(files.root).reserve(binding, review.actionId))
                coroutineScope {
                    val outstanding = async(start = CoroutineStart.UNDISPATCHED) {
                        ch.decideProjectAction(snapshot, review, ConfirmedChoice.Deny, { true }) { 200L }
                    }
                    f.received.await()
                    // The peer saw our choice and never acknowledged it. End this wait deterministically.
                    outstanding.cancelAndJoin()
                    assertFalse(review.isCurrent(250L))
                }
            }
            f.attached { ch, snapshot ->
                val binding = claim(snapshot)
                assertEquals(8L, binding.owner.authorityEpoch)
                val id = checkNotNull(ProjectActionJournal(files.root).lookup(binding))
                assertTrue(runCatching { ch.currentProjectAction(snapshot, binding) { 300L } }
                    .exceptionOrNull() is GatewayProtocolException)
                val settled = ch.projectReceipt(snapshot, binding, id, null)
                // Another viewer's winning choice takes precedence over the local tap.
                assertEquals(ConfirmedChoice.Once, settled.decision)
                assertEquals(ProjectActionExecution.Completed, settled.execution)
            }
            assertEquals(2, f.server.requestCount)
            assertEquals(listOf(current, decide, receipt), f.projectCalls.map(::method))
            assertEquals(JsonPrimitive("deny"), f.projectCalls[1].getValue("params").jsonObject["choice"])
            assertEquals(lookup, f.projectCalls[2].getValue("params"))
        }
    }
}
