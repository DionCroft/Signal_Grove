package org.hermesmobile.app

import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.InetAddress
import java.net.UnknownHostException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.hermesmobile.app.data.BrowserStep
import org.hermesmobile.app.data.CanonicalReplayCheckpoint
import org.hermesmobile.app.data.CanonicalSessionScope
import org.hermesmobile.app.data.CanonicalSessionsRepository
import org.hermesmobile.app.data.HermesDatabase
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.network.ManagementClient
import org.hermesmobile.app.network.ManagementTokens
import org.hermesmobile.app.network.NativeLogin
import org.hermesmobile.app.network.SharedPromptStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.hermesmobile.app.ui.BrowserActivityCard
import org.hermesmobile.app.ui.ObservedBrowserTimeline
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private suspend fun signIn(api: ManagementClient, password: String): ManagementTokens {
    val cookies = mutableListOf<Cookie>()
    val browser = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .dns { host ->
            if (host !in setOf("127.0.0.1", "hermes-webapp.test")) throw UnknownHostException(host)
            listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        }
        .cookieJar(object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, incoming: List<Cookie>) {
                for (cookie in incoming) {
                    cookies.removeAll { it.name == cookie.name && it.domain == cookie.domain }
                    if (cookie.expiresAt > System.currentTimeMillis()) cookies.add(cookie)
                }
            }

            override fun loadForRequest(url: HttpUrl) = cookies.filter { it.matches(url) }
        }).build()
    try {
        return kotlinx.coroutines.coroutineScope {
            NativeLogin().use { login ->
                val waiting = async(Dispatchers.IO) { login.awaitCode(25) }
                val authorize = login.authorize(api.base)
                fun redirect(url: HttpUrl): String =
                    browser.newCall(Request.Builder().url(url).build()).execute().use {
                        assertEquals(302, it.code)
                        checkNotNull(it.header("Location"))
                    }
                val canonical = checkNotNull(authorize.resolve(redirect(authorize)))
                assertEquals("hermes-webapp.test", canonical.host)
                assertEquals(authorize.scheme, canonical.scheme)
                assertEquals(authorize.port, canonical.port)
                assertEquals(authorize.encodedPath, canonical.encodedPath)
                assertEquals(authorize.queryParameterNames + "public_host_hop", canonical.queryParameterNames)
                assertEquals(listOf("1"), canonical.queryParameterValues("public_host_hop"))
                for (parameter in authorize.queryParameterNames) {
                    check(authorize.queryParameterValues(parameter) == canonical.queryParameterValues(parameter)) {
                        "Native authorization parameter changed during the canonical redirect"
                    }
                }
                assertEquals("/login", redirect(canonical))
                browser.newCall(Request.Builder().url(canonical.resolve("/login")!!).build()).execute().use {
                    assertEquals(200, it.code)
                }
                val passwordBody = buildJsonObject {
                    put("provider", "basic")
                    put("username", "owner")
                    put("password", password)
                }.toString().toRequestBody("application/json".toMediaType())
                val request = Request.Builder().url(canonical.resolve("/auth/password-login")!!)
                    .post(passwordBody).build()
                val callback = browser.newCall(request).execute().use {
                    assertEquals(200, it.code)
                    kotlinx.serialization.json.Json.parseToJsonElement(it.body.string())
                        .jsonObject.getValue("next").jsonPrimitive.content.toHttpUrl()
                }
                val receiver = login.redirect.toHttpUrl()
                assertEquals(receiver, callback.newBuilder().query(null).build())
                browser.newCall(Request.Builder().url(callback).build()).execute().use {
                    assertEquals(200, it.code)
                }
                api.exchange(waiting.await(), login.verifier)
            }
        }
    } finally {
        browser.connectionPool.evictAll()
        browser.dispatcher.executorService.shutdown()
    }
}


/** Installed only by the opt-in Hermes browser lab. It uses the app's normal client and Room. */
@RunWith(AndroidJUnit4::class)
class BrowserGatewayWireTest {
    @Test
    fun onePromptAndReceiptSurviveNativeGatewayReconnect() {
        val args = InstrumentationRegistry.getArguments()
        val loopback = checkNotNull(args.getString("labBase")).toHttpUrl()
        require(loopback.scheme == "http" && loopback.host == "127.0.0.1" &&
            loopback.encodedPath == "/" && loopback.query == null && loopback.fragment == null &&
            loopback.username.isEmpty() && loopback.password.isEmpty())
        val nonce = checkNotNull(args.getString("labNonce")).also { require(it.matches(Regex("[a-f0-9]{24}"))) }
        val session = checkNotNull(args.getString("labSession"))
        val password = checkNotNull(args.getString("labPassword"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val marker = File(context.filesDir, "gateway-lab-" + nonce)
        val databaseName = "gateway-lab-" + nonce + ".db"
        val preferences = context.getSharedPreferences("credentials", 0)
        val before = preferences.all
        suspend fun <T> withDatabase(block: suspend (HermesDatabase) -> T): T {
            val database = Room.databaseBuilder(context, HermesDatabase::class.java, databaseName).build()
            return try { block(database) } finally { database.close() }
        }

        val api = ManagementClient(loopback.toString(), debugHttp = true, debugBuild = true)
        val prompt = "Signal Grove browser lab continuity probe"
        val partial = "Synthetic progress before reconnect."
        val reply = partial + " Synthetic result after reconnect."
        try {
            runBlocking {
                withTimeout(100_000) {
                    val tokens = signIn(api, password)
                    val identity = api.identity(tokens)
                    assertEquals(tokens.userId, identity.userId)
                    assertEquals("basic", identity.provider)
                    val home = checkNotNull(api.profiles(tokens).single { it.name == "default" }.pluginHome).identity()
                    val target = ManagementTarget("b".repeat(64), api.base.toString(), "default",
                        tokens.provider + " · " + tokens.userId)

                    val (cursor, admittedId) = withDatabase { database ->
                        val repo = CanonicalSessionsRepository(database.dao(), CompletableDeferred(Unit))
                        val inventory = repo.prepare(target, home, api, tokens, CanonicalSessionScope.Live)
                        repo.adopt(inventory.review(session), api, tokens).use { viewer ->
                            val owner = viewer.attachment.snapshot.owner
                            assertEquals(session, owner.sessionId)
                            assertEquals("default", owner.target.profile)
                            val admitted = checkNotNull(viewer.sendPrompt(prompt) {})
                            assertEquals(admitted.id, checkNotNull(viewer.pendingPrompt()).admissionId)
                            val partialDelivery = viewer.observations().first { delivery ->
                                delivery.events.any {
                                    it.type == "message.delta" && partial in it.payload.toString()
                                }
                            }
                            val applied = partialDelivery.status.cursor
                            repo.recordApplied(viewer.receipt.key, owner, applied)
                            CanonicalReplayCheckpoint(owner, applied) to admitted.id
                        }
                    }
                    marker.writeText("socket_closed " + admittedId)
                    val settled = File(context.filesDir, marker.name + "-settled")
                    withTimeout(32_000) {
                        while (!settled.isFile) delay(100)
                    }
                    withDatabase { database ->
                        val repo = CanonicalSessionsRepository(database.dao(), CompletableDeferred(Unit))
                        assertEquals(cursor, repo.lastApplied(target, home, session))
                        val inventory = repo.prepare(target, home, api, tokens, CanonicalSessionScope.Live)
                        repo.adopt(inventory.review(session), api, tokens, cursor).use { viewer ->
                            assertEquals(cursor.owner, viewer.attachment.snapshot.owner)
                            val initial = viewer.attachment.initial
                            val completion = if (initial.events.any { it.type == "message.complete" }) initial
                            else viewer.observations().first { batch ->
                                batch.events.any { it.type == "message.complete" }
                            }
                            assertTrue(completion.events.all { it.sequence > cursor.cursor.sequence })
                            val event = completion.events.single { it.type == "message.complete" }
                            assertEquals(JsonPrimitive(reply), event.payload["text"])
                            val receipt = viewer.checkPrompt(checkNotNull(viewer.pendingPrompt()))
                            assertEquals(SharedPromptStatus.Terminal, receipt.status)
                            assertEquals(reply, receipt.reply)
                        }
                    }
                    assertTrue("Saved credentials changed", before == preferences.all)
                    marker.writeText("verified")
                }
            }
        } finally {
            context.deleteDatabase(databaseName)
            File(context.filesDir, marker.name + "-settled").delete()
        }
    }
}


/** Connects through the normal Android app transport to the authenticated browser-order lab. */
@RunWith(AndroidJUnit4::class)
class BrowserGatewayActivityTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun readsTheOriginalBrowserTimelineAndDisplaysItsVerifiedResult() {
        val args = InstrumentationRegistry.getArguments()
        val base = checkNotNull(args.getString("labBase")).toHttpUrl()
        require(base.scheme == "http" && base.host == "127.0.0.1" && base.encodedPath == "/" &&
            base.query == null && base.fragment == null && base.username.isEmpty() && base.password.isEmpty())
        val nonce = checkNotNull(args.getString("labNonce")).also { require(it.matches(Regex("[a-f0-9]{24}"))) }
        val session = checkNotNull(args.getString("labSession"))
        val password = checkNotNull(args.getString("labPassword"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val marker = File(context.filesDir, "gateway-lab-" + nonce)
        val databaseName = "gateway-lab-" + nonce + ".db"
        val before = context.getSharedPreferences("credentials", 0).all
        var current by mutableStateOf<ObservedBrowserTimeline?>(null)
        compose.setContent { current?.let { BrowserActivityCard(it, online = true) } }
        val database = Room.databaseBuilder(context, HermesDatabase::class.java, databaseName).build()
        try {
            runBlocking {
                withTimeout(90_000) {
                    val api = ManagementClient(base.toString(), debugHttp = true, debugBuild = true)
                    val tokens = signIn(api, password)
                    assertEquals(tokens.userId, api.identity(tokens).userId)
                    val home = checkNotNull(api.profiles(tokens).single { it.name == "default" }.pluginHome).identity()
                    val target = ManagementTarget("b".repeat(64), api.base.toString(), "default",
                        tokens.provider + " · " + tokens.userId)
                    val repository = CanonicalSessionsRepository(database.dao(), CompletableDeferred(Unit))
                    val inventory = repository.prepare(target, home, api, tokens, CanonicalSessionScope.Live)
                    repository.adopt(inventory.review(session), api, tokens).use { viewer ->
                        val owner = viewer.attachment.snapshot.owner
                        assertEquals(session, owner.sessionId)
                        assertTrue(viewer.browserTimelineAvailable)
                        val opened = checkNotNull(viewer.readBrowserTimeline(null))
                        assertEquals(listOf(BrowserStep.Received, BrowserStep.GatewayStarted,
                            BrowserStep.Catalogue, BrowserStep.Review, BrowserStep.Saved), opened.events.map { it.step })
                        val review = opened.events.single { it.step == BrowserStep.Review }
                        val order = checkNotNull(review.order)
                        assertEquals(3, order.quantity)
                        assertEquals("B", order.pickup)
                        compose.runOnIdle { current = ObservedBrowserTimeline(owner, opened, SystemClock.elapsedRealtime()) }
                        compose.onNodeWithText("Order saved. Checking the receipt.", substring = true).assertIsDisplayed()
                        marker.writeText("browser_saved_observed")
                        var last = opened
                        while (last.latest?.step != BrowserStep.Verified) {
                            delay(200)
                            last = checkNotNull(viewer.readBrowserTimeline(last))
                        }
                        assertEquals(opened.runId, last.runId)
                        assertEquals(opened.events, last.events.dropLast(1))
                        assertEquals(order, last.latest?.order)
                        compose.runOnIdle { current = ObservedBrowserTimeline(owner, last, SystemClock.elapsedRealtime()) }
                        compose.onNodeWithText("Saved order verified", substring = true).assertIsDisplayed()
                        compose.onNodeWithText("Pickup B", substring = true).assertIsDisplayed()
                    }
                }
            }
            assertEquals(before, context.getSharedPreferences("credentials", 0).all)
            marker.writeText("browser_verified")
        } finally {
            database.close()
            context.deleteDatabase(databaseName)
        }
    }
}
