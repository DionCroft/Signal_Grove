package org.hermesmobile.app

import android.os.SystemClock
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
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
import kotlinx.coroutines.channels.Channel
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
import org.hermesmobile.app.data.BrowserControl
import org.hermesmobile.app.data.BrowserLeaseStatus
import org.hermesmobile.app.data.BrowserStep
import org.hermesmobile.app.data.BrowserReview
import org.hermesmobile.app.data.BrowserReviewChoice
import org.hermesmobile.app.data.BrowserTimeline
import org.hermesmobile.app.data.CanonicalReplayCheckpoint
import org.hermesmobile.app.data.CanonicalReviewChanged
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
import org.hermesmobile.app.ui.decodeBrowserReviewPreview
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
                            BrowserStep.Catalogue, BrowserStep.Review, BrowserStep.Saving, BrowserStep.Saved),
                            opened.events.map { it.step })
                        val review = opened.events.single { it.step == BrowserStep.Review }
                        val order = checkNotNull(review.order)
                        assertEquals(3, order.quantity)
                        assertEquals("B", order.pickup)
                        compose.runOnIdle { current = ObservedBrowserTimeline(owner, opened, SystemClock.elapsedRealtime()) }
                        compose.onNodeWithText("Order saved. Checking the receipt.", substring = true).assertIsDisplayed()
                        compose.onNodeWithTag("browser-receipt").assertDoesNotExist()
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


private val phoneStages = listOf(BrowserStep.Catalogue, BrowserStep.ItemSelected,
    BrowserStep.QuantityEntered, BrowserStep.PickupSelected)

private fun reviewPath(phoneSteps: Boolean) =
    listOf(BrowserStep.Received, BrowserStep.GatewayStarted) +
        (if (phoneSteps) phoneStages else listOf(BrowserStep.Catalogue)) + BrowserStep.Review

// The card has no access to the reply. Check the two surfaces separately against the lab transcript.
private fun ComposeTestRule.assertReceiptResult(timeline: BrowserTimeline, reply: String) {
    val args = InstrumentationRegistry.getArguments()
    val card = args.getString("labReceiptCard") == "true"
    val conflict = args.getString("labContradictReply") == "true"
    assertEquals(card, timeline.verifiedReceipt)
    val last = checkNotNull(timeline.latest)
    assertTrue(last.step.finished)
    if (last.step != BrowserStep.Verified) {
        assertTrue(last.reference == null)
        onNodeWithTag("browser-receipt").assertDoesNotExist()
        if (card && last.step == BrowserStep.Denied) {
            onNodeWithText("No order was saved, even if a reply says otherwise.", substring = true).assertIsDisplayed()
            onNodeWithText("ORDER-", substring = true).assertDoesNotExist()
        }
        if (conflict) {
            assertEquals(BrowserStep.Denied, last.step)
            assertEquals("Saved ORDER-000000000000. Total £0.01.", reply)
        } else assertTrue(!reply.startsWith("Saved ORDER-"))
        return
    }
    val order = checkNotNull(last.order)
    val price = "£" + order.totalPence / 100 + "." + (order.totalPence % 100).toString().padStart(2, '0')
    onNodeWithText("Item ${order.sku} · Qty ${order.quantity} · Pickup ${order.pickup} · $price", substring = true)
        .assertIsDisplayed()
    if (card) {
        val reference = checkNotNull(last.reference)
        onNodeWithTag("browser-receipt").assertIsDisplayed().assertTextContains("Receipt $reference", substring = true)
        onNodeWithText("If a reply disagrees, trust this receipt.", substring = true).assertIsDisplayed()
        assertEquals(if (conflict) "No order was saved." else "Saved $reference. Total $price.", reply)
    } else {
        onNodeWithTag("browser-receipt").assertDoesNotExist()
        assertTrue(reply.startsWith("Saved ORDER-") && reply.endsWith(". Total $price."))
    }
}

/** Both processes use the same Compose card and wait for their own resumed lab window. */
abstract class BrowserGatewayCardFixture {
    private val usb = (InstrumentationRegistry.getArguments().getString("labUsbForeground") ?: "false").toBooleanStrict()

    init {
        if (usb) {
            val runner = InstrumentationRegistry.getInstrumentation()
            check(BuildConfig.DEBUG && runner.targetContext.packageName == "org.hermesmobile.app.browserlab")
            check(runner.context.packageName == "org.hermesmobile.app.browserlab.test")
            check(InstrumentationRegistry.getArguments().getString("labControllerLease") == null)
        }
    }

    @get:Rule val compose: ComposeTestRule = if (usb) createEmptyComposeRule() else createComposeRule()
    private var foreground: ComponentActivity? = null

    // Android's USB shell starts the lab's single empty window. Run the same assertions and the same UI
    // in that foreground activity, without ActivityScenario launching a second package on teardown.
    protected fun showCard(marker: File, recovery: Boolean = false, content: @Composable () -> Unit) {
        if (!usb) {
            (compose as ComposeContentTestRule).setContent(content)
            return
        }
        val runner = InstrumentationRegistry.getInstrumentation()
        val target = runner.targetContext.packageName
        marker.writeText(if (recovery) "browser_recovery_foreground_ready" else "browser_foreground_ready")
        val deadline = SystemClock.elapsedRealtime() + 20_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            runner.runOnMainSync {
                val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .singleOrNull() as? ComponentActivity
                if (activity != null && activity.packageName == target) {
                    foreground = activity
                    activity.setContent(content = content)
                }
            }
            if (foreground != null) {
                compose.waitForIdle()
                return
            }
            SystemClock.sleep(100)
        }
        error("The isolated foreground activity did not resume")
    }

    @org.junit.After
    fun closeUsbActivity() {
        if (usb) InstrumentationRegistry.getInstrumentation().runOnMainSync {
            foreground?.finish()
            foreground = null
        }
    }
}

@RunWith(AndroidJUnit4::class)
class BrowserGatewayDecisionTest : BrowserGatewayCardFixture() {
    private fun decodedPixels(review: BrowserReview): IntArray {
        val bitmap = checkNotNull(decodeBrowserReviewPreview(checkNotNull(review.preview)))
        try {
            assertEquals(480, bitmap.width)
            assertEquals(192, bitmap.height)
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            assertTrue("Empty order preview", pixels.any { it != pixels.first() })
            return pixels
        } finally {
            bitmap.recycle()
        }
    }

    private fun assertReviewClosed() {
        compose.onNodeWithTag("browser-review-preview").assertDoesNotExist()
        compose.onNodeWithTag("browser-review-allow").assertDoesNotExist()
        compose.onNodeWithTag("browser-review-deny").assertDoesNotExist()
    }

    private fun openReview(review: BrowserReview) {
        assertReviewClosed()
        compose.onNodeWithTag("browser-review-open").assertIsDisplayed().performClick()
        val order = review.order
        val total = (order.totalPence / 100).toString() + "." + (order.totalPence % 100).toString().padStart(2, '0')
        val fields = "Item " + order.sku + " · Qty " + order.quantity + " · Pickup " + order.pickup + " · £" + total
        compose.onNode(hasText(fields, substring = true) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onNodeWithText(review.destination).assertIsDisplayed()
        if (review.preview == null) {
            compose.onNodeWithTag("browser-review-preview").assertDoesNotExist()
        } else {
            // Only the secure dialog's successfully decoded Image carries this tag. Never capture the window.
            val image = hasTestTag("browser-review-preview") and hasAnyAncestor(isDialog())
            compose.waitUntil(timeoutMillis = 5_000) { compose.onAllNodes(image).fetchSemanticsNodes().size == 1 }
            compose.onNode(image).performScrollTo().assertIsDisplayed()
        }
    }

    private fun assertNoReviewActions() {
        assertReviewClosed()
        compose.onNodeWithTag("browser-review-cancel").assertDoesNotExist()
        compose.onNodeWithTag("browser-review-open").assertDoesNotExist()
        for (control in BrowserControl.entries) {
            compose.onNodeWithTag("browser-control-" + control.wire).assertDoesNotExist()
            control.pickup?.let { compose.onNodeWithTag("browser-pickup-" + it).assertDoesNotExist() }
        }
    }

    private fun assertChangedDetails(timeline: BrowserTimeline, scenario: String) {
        assertEquals(reviewPath(timeline.phoneSteps) + BrowserStep.ReviewChanged, timeline.events.map { it.step })
        val prior = checkNotNull(timeline.lastReview)
        val current = checkNotNull(timeline.latest)
        assertTrue(checkNotNull(current.revision) > checkNotNull(prior.revision))
        assertTrue(checkNotNull(current.gatewaySequence) > checkNotNull(prior.gatewaySequence))
        assertTrue(current.step.finished && BrowserControl.entries.none { timeline.permits(it) })
        val requested = checkNotNull(prior.order)
        val observed = checkNotNull(current.order)
        assertEquals(3, requested.quantity)
        assertEquals("B", requested.pickup)
        val summary = when (scenario) {
            "observed_pickup_change" -> {
                assertEquals(requested.copy(pickup = "A"), observed)
                "Pickup changed from B to A."
            }
            "observed_quantity_change" -> {
                // The host checks the new total against the seeded catalogue. Check the actual displayed amount.
                assertTrue(observed.totalPence < requested.totalPence)
                assertEquals(requested.copy(quantity = 2, totalPence = observed.totalPence), observed)
                "2 fields changed."
            }
            "observed_revision_change" -> {
                assertEquals(requested, observed)
                "New order version. All values match."
            }
            else -> error("Unexpected changed review")
        }
        compose.onNode(isDialog()).assertDoesNotExist()
        assertNoReviewActions()
        compose.onNodeWithText("Order changed. Nothing was saved.", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("browser-change-summary").assert(hasText(summary, substring = true)).assertIsDisplayed()
        compose.onNodeWithTag("browser-change-details").performScrollTo().assertIsDisplayed().performClick()
        assertNoReviewActions()
        for ((role, order) in listOf("requested" to requested, "observed" to observed)) {
            val price = "\u00A3" + (order.totalPence / 100) + "." + (order.totalPence % 100).toString().padStart(2, '0')
            for ((key, value) in listOf("sku" to order.sku, "quantity" to order.quantity.toString(),
                "pickup" to order.pickup, "total" to price)) {
                val cell = hasTestTag("browser-change-$role-$key") and hasAnyAncestor(isDialog())
                compose.onNode(cell).performScrollTo().assertIsDisplayed().assertTextEquals(value)
            }
        }
        compose.onNodeWithTag("browser-change-close").assertIsDisplayed().performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        assertNoReviewActions()
    }

    @Test
    fun reviewDecisionUsesOnlyTheOriginalBrowserRun() {
        val args = InstrumentationRegistry.getArguments()
        val base = checkNotNull(args.getString("labBase")).toHttpUrl()
        require(base.scheme == "http" && base.host == "127.0.0.1" && base.encodedPath == "/" &&
            base.query == null && base.fragment == null && base.username.isEmpty() && base.password.isEmpty())
        val nonce = checkNotNull(args.getString("labNonce")).also { require(it.matches(Regex("[a-f0-9]{24}"))) }
        val session = checkNotNull(args.getString("labSession"))
        val password = checkNotNull(args.getString("labPassword"))
        val scenario = checkNotNull(args.getString("labCase"))
        val observeChange = scenario in setOf("observed_pickup_change", "observed_quantity_change", "observed_revision_change")
        val closure = when (scenario) {
            "expired" -> "Order review expired"
            "wrong_profile" -> "Order profile mismatch"
            "revoked" -> "Order approval revoked"
            else -> null
        }
        val observeClosure = closure != null && scenario != "revoked"
        val choice = if (observeChange || observeClosure) {
            require(args.getString("labChoice") == "observe")
            null
        } else BrowserReviewChoice.entries.single { it.wire == args.getString("labChoice") }
        val restart = (args.getString("labRestart") ?: "false").toBooleanStrict()
        require(!restart || scenario == "phone_ack_lost_after_commit")
        val warnings = mapOf(
            "delayed_pickup" to "Still waiting for Hermes to pick up the request",
            "stalled_controller" to "Browser runner stopped reporting",
            "unchanged_step" to "No new browser activity"
        )
        val correction = when (scenario) {
            "correct_pickup" -> BrowserControl.ResumePickupB
            "correct_pickup_deny", "correct_pickup_allow" -> BrowserControl.ResumePickupA
            else -> null
        }
        val phoneSteps = args.getString("labPhoneSteps") == "true"
        val approvePickupA = scenario == "correct_pickup_allow"
        require(!approvePickupA || (phoneSteps && choice == BrowserReviewChoice.AllowOnce))
        val handoff = (args.getString("labControllerLease") ?: "false").toBooleanStrict()
        require(!handoff || ((correction != null || scenario == "stop_during_save") &&
            !restart && args.getString("labUsbForeground") == null))
        require(!phoneSteps || (!handoff && args.getString("labReceiptCard") == "true"))
        require((phoneSteps && (closure != null || scenario in setOf("allow_once", "browser_confirmation_lost_after_commit"))) ||
            observeChange || correction != null || scenario in warnings || scenario in setOf("phone_ack_lost_after_commit",
            "deny", "cancel_before_save", "pause_resume", "stop_during_save", "preview_withheld"))
        require((scenario in setOf("deny", "correct_pickup_deny", "preview_withheld")) == (choice == BrowserReviewChoice.Deny))
        val prompt = Base64.decode(checkNotNull(args.getString("labPrompt64")), Base64.DEFAULT).toString(Charsets.UTF_8)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val marker = File(context.filesDir, "gateway-lab-" + nonce)
        val settled = File(context.filesDir, marker.name + "-settled")
        val committed = File(context.filesDir, marker.name + "-committed")
        val databaseName = "gateway-lab-" + nonce + ".db"
        val preferences = context.getSharedPreferences("credentials", 0)
        val before = preferences.all
        val confirmed = Channel<Pair<BrowserReview, BrowserReviewChoice>>(1)
        val controls = Channel<BrowserControl>(1)
        val claims = Channel<Unit>(1)
        val proposed = Channel<ObservedBrowserTimeline>(1)
        val claimed = File(context.filesDir, marker.name + "-claimed")
        var displayed by mutableStateOf<ObservedBrowserTimeline?>(null)
        var offer by mutableStateOf<BrowserReview?>(null)
        showCard(marker) {
            displayed?.let {
                BrowserActivityCard(it, online = true, review = offer,
                    decide = { review, answer ->
                        offer = null
                        check(confirmed.trySend(review to answer).isSuccess)
                    },
                    control = { command -> check(controls.trySend(command).isSuccess) },
                    acquire = { check(claims.trySend(Unit).isSuccess) },
                    propose = { check(proposed.trySend(it).isSuccess) })
            }
        }
        val db = Room.databaseBuilder(context, HermesDatabase::class.java, databaseName).build()
        try {
            runBlocking {
                withTimeout(90_000) {
                    val api = ManagementClient(base.toString(), debugHttp = true, debugBuild = true)
                    val tokens = signIn(api, password)
                    assertEquals(tokens.userId, api.identity(tokens).userId)
                    val home = checkNotNull(api.profiles(tokens).single { it.name == "default" }.pluginHome).identity()
                    val target = ManagementTarget("c".repeat(64), api.base.toString(), "default",
                        tokens.provider + " · " + tokens.userId)
                    val repository = CanonicalSessionsRepository(db.dao(), CompletableDeferred(Unit))
                    val inventory = repository.prepare(target, home, api, tokens, CanonicalSessionScope.Live)
                    var last: BrowserTimeline? = null
                    val (admissionId, checkpoint) = repository.adopt(inventory.review(session), api, tokens).use { viewer ->
                        val owner = viewer.attachment.snapshot.owner
                        assertEquals(session, owner.sessionId)
                        assertEquals("default", owner.target.profile)
                        assertTrue(viewer.browserTimelineAvailable)
                        // Consume the canonical feed while polling the separate browser timeline, as the
                        // app does. A multi-step order can fill the bounded delivery queue before Save.
                        // Loss tests instead consume through an exact pre-disconnect checkpoint below.
                        val disconnect = observeChange || scenario == "phone_ack_lost_after_commit"
                        val completion = if (disconnect) null else async {
                            viewer.observations().first { batch -> batch.events.any { it.type == "message.complete" } }
                                .events.single { it.type == "message.complete" }
                        }
                        val admission = checkNotNull(viewer.sendPrompt(prompt) {})
                        marker.writeText("browser_prompt_admitted " + admission.id)
                        val keyguard = context.getSystemService(android.app.KeyguardManager::class.java)
                        val unlocked = { keyguard != null && !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked }
                        suspend fun awaitStep(step: BrowserStep): BrowserTimeline {
                            while (last?.latest?.step != step) {
                                check(last?.latest?.step?.finished != true) { "Unexpected terminal step before " + step }
                                delay(120)
                                last = viewer.readBrowserTimeline(last)
                            }
                            val snapshot = checkNotNull(last)
                            assertEquals(handoff, snapshot.lease != null)
                            val pending = if (step == BrowserStep.Review && (!handoff ||
                                    snapshot.lease?.status == BrowserLeaseStatus.Held)) {
                                checkNotNull(viewer.readBrowserReview(snapshot)).also {
                                    assertEquals(owner, it.owner)
                                    assertEquals(snapshot.latest?.order, it.order)
                                    assertTrue(it.matches(owner, snapshot))
                                    if (scenario == "preview_withheld") {
                                        assertTrue(it.preview == null)
                                    } else {
                                        val preview = checkNotNull(it.preview)
                                        assertEquals(it.id, preview.reviewId)
                                        assertEquals(snapshot.sequence, preview.sequence)
                                        assertEquals(480, preview.width)
                                        assertEquals(192, preview.height)
                                        assertTrue(preview.sha256.matches(Regex("[a-f0-9]{64}")))
                                    }
                                }
                            } else null
                            compose.runOnIdle {
                                displayed = ObservedBrowserTimeline(owner, snapshot, SystemClock.elapsedRealtime())
                                offer = pending
                            }
                            return snapshot
                        }
                        suspend fun tapControl(command: BrowserControl, button: BrowserControl = command) {
                            val snapshot = checkNotNull(last)
                            compose.onNodeWithTag("browser-control-" + button.wire).assertIsDisplayed().performClick()
                            val selected = controls.receive()
                            assertEquals(command, selected)
                            assertTrue(viewer.controlBrowser(snapshot, selected, unlocked))
                        }

                        fun checkWarnings(expected: String? = null) {
                            compose.waitForIdle()
                            for (text in warnings.values + "Browser activity connection lost") {
                                val node = compose.onNodeWithText(text, substring = true)
                                if (text == expected) node.assertIsDisplayed() else node.assertDoesNotExist()
                            }
                        }
                        val held = if (scenario in warnings) {
                            val pickup = scenario == "delayed_pickup"
                            val stalled = scenario == "stalled_controller"
                            val first = awaitStep(if (pickup) BrowserStep.Received else BrowserStep.Catalogue)
                            val confirmedAt = checkNotNull(first.latest).atMs
                            val label = if (pickup) "Request received" else "Opened the supply catalogue"
                            compose.onNodeWithText(label, substring = true).assertIsDisplayed()
                            compose.onNodeWithTag("browser-review-open").assertDoesNotExist()
                            checkWarnings()
                            var current = first
                            // Keep reading the real journal. Phone polling must never refresh the controller's pulse.
                            withTimeout(25_000) {
                                do {
                                    delay(450)
                                    val update = checkNotNull(viewer.readBrowserTimeline(current))
                                    assertEquals(first.runId, update.runId)
                                    assertEquals(first.events, update.events)
                                    if (stalled) assertEquals(first.heartbeatMs, update.heartbeatMs)
                                    current = update
                                    last = update
                                    compose.runOnIdle {
                                        displayed = ObservedBrowserTimeline(owner, update, SystemClock.elapsedRealtime())
                                    }
                                } while (current.serverMs - confirmedAt < 15_000 ||
                                    (stalled && current.serverMs - checkNotNull(current.heartbeatMs) < 15_000))
                            }
                            val pulse = checkNotNull(current.heartbeatMs)
                            if (stalled) {
                                assertTrue(current.serverMs - pulse >= 15_000)
                            } else {
                                assertTrue(pulse > (first.heartbeatMs ?: first.serverMs))
                                assertTrue(current.serverMs - pulse < 15_000)
                            }
                            checkWarnings(warnings.getValue(scenario))
                            compose.onNodeWithText(label, substring = true).assertIsDisplayed()
                            compose.onNodeWithText("Last confirmed", substring = true).assertIsDisplayed()
                            compose.onNodeWithTag("browser-review-open").assertDoesNotExist()
                            marker.writeText("browser_delay_observed")
                            current
                        } else null

                        if (phoneSteps) {
                            for ((position, step) in phoneStages.withIndex()) {
                                val page = awaitStep(step)
                                assertTrue(page.phoneSteps && page.verifiedReceipt)
                                assertEquals(position + 3, page.sequence)
                                val witness = checkNotNull(displayed)
                                val plan = checkNotNull(page.latest?.plan)
                                val order = plan.order
                                val price = "£" + order.totalPence / 100 + "." +
                                    (order.totalPence % 100).toString().padStart(2, '0')
                                val (observed, next) = when (step) {
                                    BrowserStep.Catalogue -> "Opened the supply catalogue" to "Select ${order.sku} · $price for 3"
                                    BrowserStep.ItemSelected -> "Item ${order.sku} selected" to "Enter quantity 3"
                                    BrowserStep.QuantityEntered -> "Quantity 3 entered" to "Choose Pickup B"
                                    BrowserStep.PickupSelected -> "Pickup B selected" to "Request order review"
                                    else -> error("Unexpected phone action")
                                }
                                compose.onNodeWithText(observed, substring = true).assertIsDisplayed()
                                compose.onNodeWithTag("browser-review-open").assertDoesNotExist()
                                compose.onNodeWithTag("browser-review-allow").assertDoesNotExist()
                                assertTrue(offer == null && confirmed.tryReceive().isFailure)
                                if (position == 0) {
                                    compose.runOnIdle { displayed = witness.copy(connected = false) }
                                    compose.onNodeWithTag("browser-plan-next").assertDoesNotExist()
                                    compose.runOnIdle { displayed = witness }
                                    try {
                                        viewer.proposeBrowserStep(page) { false }
                                        error("Planning while locked")
                                    } catch (_: CanonicalReviewChanged) {
                                        // This local refusal must not consume the offer.
                                    }
                                }
                                compose.onNodeWithText(next, substring = true).assertIsDisplayed()
                                compose.onNodeWithTag("browser-plan-next").assertIsDisplayed().performClick()
                                assertEquals(page, proposed.receive().timeline)
                                assertTrue(viewer.proposeBrowserStep(page) {
                                    unlocked() && witness.canPropose(SystemClock.elapsedRealtime())
                                })
                                // Only a proposal retry, never a browser call or an approval retry.
                                assertTrue(!viewer.proposeBrowserStep(page, unlocked))
                            }
                        }
                        var initial = awaitStep(BrowserStep.Review)
                        assertEquals(phoneSteps, initial.phoneSteps)
                        assertEquals(reviewPath(phoneSteps), initial.events.map { it.step })
                        compose.onNodeWithTag("browser-plan-next").assertDoesNotExist()
                        assertTrue(proposed.tryReceive().isFailure)
                        if (phoneSteps) {
                            assertEquals(initial.events[2].plan?.order, initial.latest?.order)
                            assertEquals(initial.events, viewer.readBrowserTimeline(null)?.events)
                        }
                        if (handoff) {
                            // Never act on the first "available" poll while the other socket is claiming.
                            while (initial.lease?.status == BrowserLeaseStatus.Available) {
                                delay(100)
                                last = viewer.readBrowserTimeline(initial)
                                initial = awaitStep(BrowserStep.Review)
                            }
                            assertEquals(BrowserLeaseStatus.Busy, initial.lease?.status)
                            compose.onNodeWithTag("browser-lease-busy").assertIsDisplayed()
                            compose.onNodeWithTag("browser-lease-acquire").assertDoesNotExist()
                            assertNoReviewActions()
                            assertTrue(offer == null && viewer.readBrowserReview(initial) == null)
                            assertTrue(claims.tryReceive().isFailure)
                            marker.writeText("browser_lease_busy")
                        }
                        val original = initial
                        if (held != null) {
                            assertEquals(held.runId, original.runId)
                            assertEquals(held.events, original.events.take(held.sequence))
                            assertEquals(listOf(BrowserStep.Received, BrowserStep.GatewayStarted,
                                BrowserStep.Catalogue, BrowserStep.Review), original.events.map { it.step })
                            compose.onNodeWithText("Order ready for review", substring = true).assertIsDisplayed()
                            checkWarnings()
                        }
                        val originalOffer = if (handoff) null else checkNotNull(offer)
                        val originalPixels = if (scenario == "preview_withheld") null else originalOffer?.let(::decodedPixels)
                        if (!handoff && (correction != null || scenario == "cancel_before_save")) {
                            openReview(checkNotNull(originalOffer))
                            compose.onNodeWithTag("browser-review-cancel").performScrollTo().performClick()
                            assertReviewClosed()
                            assertTrue(confirmed.tryReceive().isFailure && controls.tryReceive().isFailure)
                        }
                        if (handoff || scenario == "pause_resume" || correction != null) {
                            val priorPickup = if (scenario == "correct_pickup") "A" else "B"
                            val firstOrder = checkNotNull(original.latest?.order)
                            assertEquals(priorPickup, firstOrder.pickup)
                            assertEquals(3, firstOrder.quantity)
                            if (!handoff) {
                                compose.onNodeWithText("Pickup " + priorPickup, substring = true).assertIsDisplayed()
                                tapControl(BrowserControl.Pause)
                            }
                            val paused = awaitStep(BrowserStep.Paused)
                            if (handoff) {
                                val available = checkNotNull(paused.lease)
                                assertEquals(BrowserLeaseStatus.Available, available.status)
                                assertTrue(available.generation > checkNotNull(original.lease).generation)
                                assertNoReviewActions()
                                assertTrue(claims.tryReceive().isFailure)
                                compose.onNodeWithTag("browser-lease-acquire").assertIsDisplayed().performClick()
                                claims.receive()
                                assertTrue(viewer.acquireBrowserControl(paused, unlocked))
                                last = viewer.readBrowserTimeline(paused)
                                val mine = awaitStep(BrowserStep.Paused)
                                assertEquals(paused.events, mine.events)
                                assertEquals(BrowserLeaseStatus.Held, mine.lease?.status)
                                assertTrue(checkNotNull(mine.lease).generation > available.generation)
                                compose.onNodeWithTag("browser-lease-held").assertIsDisplayed()
                                compose.onNodeWithTag("browser-lease-acquire").assertDoesNotExist()
                                marker.writeText("browser_lease_claimed")
                                withTimeout(5_000) { while (!claimed.isFile) delay(50) }
                            }
                            compose.onNodeWithText("Browser paused", substring = true).assertIsDisplayed()
                            compose.onNodeWithTag("browser-review-open").assertDoesNotExist()
                            assertTrue(viewer.readBrowserReview(original) == null)
                            if (correction != null) {
                                val pickup = checkNotNull(correction.pickup)
                                compose.onNodeWithTag("browser-pickup-" + pickup).assertIsDisplayed().performClick()
                                compose.onNodeWithText("Pickup " + pickup + " pending", substring = true).assertIsDisplayed()
                                compose.onNodeWithTag("browser-review-open").assertDoesNotExist()
                                assertTrue(controls.tryReceive().isFailure && confirmed.tryReceive().isFailure)
                                // Editing the local draft must leave the same paused run in the journal.
                                val unchanged = checkNotNull(viewer.readBrowserTimeline(paused))
                                assertEquals(paused.runId, unchanged.runId)
                                assertEquals(paused.events, unchanged.events)
                            }
                            tapControl(correction ?: BrowserControl.Resume, BrowserControl.Resume)
                            val renewed = awaitStep(BrowserStep.Review)
                            assertEquals(original.runId, renewed.runId)
                            assertEquals(original.events, renewed.events.take(original.sequence))
                            assertEquals(listOf(BrowserStep.Paused, BrowserStep.Resuming, BrowserStep.Review),
                                renewed.events.drop(original.sequence).map { it.step })
                            assertTrue(checkNotNull(renewed.latest?.revision) > checkNotNull(original.latest?.revision))
                            val fresh = checkNotNull(offer)
                            val freshPixels = decodedPixels(fresh)
                            if (originalOffer != null) {
                                assertTrue(originalOffer.id != fresh.id)
                                assertEquals(originalOffer.owner, fresh.owner)
                                assertEquals(originalOffer.destination, fresh.destination)
                            } else {
                                assertEquals(BrowserLeaseStatus.Held, renewed.lease?.status)
                            }
                            if (approvePickupA) {
                                assertEquals(1, original.latest?.revision)
                                assertEquals(2, renewed.latest?.revision)
                                assertTrue(!checkNotNull(originalOffer).matches(owner, renewed))
                                assertEquals("A", fresh.order.pickup)
                            }
                            assertEquals(firstOrder.copy(pickup = correction?.pickup ?: priorPickup), fresh.order)
                            assertTrue(viewer.readBrowserReview(original) == null)
                            if (correction != null) {
                                if (originalOffer != null) {
                                    assertTrue(checkNotNull(originalOffer.preview).sha256 != checkNotNull(fresh.preview).sha256)
                                    assertTrue(!checkNotNull(originalPixels).contentEquals(freshPixels))
                                }
                                val resuming = renewed.events.single { it.step == BrowserStep.Resuming }
                                assertEquals(correction.pickup, resuming.pickup)
                                assertEquals(original.latest?.revision, resuming.revision)
                                compose.onNodeWithTag("browser-pickup-" + correction.pickup).assertDoesNotExist()
                                // A delayed prior offer cannot keep the new dialog open or display its old still.
                                openReview(fresh)
                                compose.runOnIdle { offer = originalOffer }
                                compose.onNodeWithTag("browser-review-open").assertDoesNotExist()
                                assertReviewClosed()
                                compose.runOnIdle { offer = fresh }
                                compose.onNodeWithText("Pickup " + priorPickup, substring = true).assertDoesNotExist()
                                compose.onNodeWithText("Pickup " + fresh.order.pickup, substring = true).assertIsDisplayed()
                            }
                        }

                        if (observeChange) {
                            assertEquals(3, checkNotNull(originalOffer).order.quantity)
                            assertEquals("B", originalOffer.order.pickup)
                            openReview(originalOffer)
                            compose.onNodeWithTag("browser-review-allow").assertExists()
                            compose.onNodeWithTag("browser-review-deny").assertExists()
                            assertTrue(confirmed.tryReceive().isFailure && controls.tryReceive().isFailure)
                            // Keep the dialog open while the browser witnesses a newer review.
                            marker.writeText("browser_change_ready")
                        } else if (observeClosure) {
                            val review = checkNotNull(originalOffer)
                            openReview(review)
                            compose.onNodeWithTag("browser-review-allow").assertExists()
                            if (scenario == "expired") {
                                // Advance neither clock manually. Keep the real dialog open across the deadline.
                                compose.waitUntil(timeoutMillis = 15_000) {
                                    !review.fresh(SystemClock.elapsedRealtime()) &&
                                        compose.onAllNodes(hasTestTag("browser-review-allow")).fetchSemanticsNodes().isEmpty()
                                }
                                assertReviewClosed()
                                compose.onNodeWithTag("browser-review-open").assertDoesNotExist()
                                try {
                                    viewer.decideBrowserReview(review, BrowserReviewChoice.AllowOnce, unlocked)
                                    error("Expired review passed Android preflight")
                                } catch (_: CanonicalReviewChanged) {
                                    // The separate gateway fixture checks its own deadline.
                                }
                            } else {
                                val current = checkNotNull(displayed)
                                val other = owner.copy(target = owner.target.copy(profile = "other-lab-profile"))
                                compose.runOnIdle { displayed = current.copy(owner = other) }
                                compose.onNodeWithTag("browser-activity").assertDoesNotExist()
                                assertNoReviewActions()
                            }
                            assertTrue(confirmed.tryReceive().isFailure && controls.tryReceive().isFailure)
                            marker.writeText("browser_refusal_ready")
                        } else if (scenario == "cancel_before_save") {
                            tapControl(BrowserControl.Stop)
                        } else {
                            val review = checkNotNull(offer)
                            if (scenario == "correct_pickup") {
                                // Simulate losing the active view while the dialog is open, without dropping the socket.
                                val current = checkNotNull(displayed)
                                for (lost in listOf(current.copy(connected = false),
                                    current.copy(owner = owner.copy(sessionId = "other-lab-chat")))) {
                                    openReview(review)
                                    compose.runOnIdle { displayed = lost }
                                    compose.onNodeWithTag("browser-review-open").assertDoesNotExist()
                                    assertReviewClosed()
                                    compose.runOnIdle { displayed = current }
                                    assertReviewClosed()
                                    assertTrue(confirmed.tryReceive().isFailure && controls.tryReceive().isFailure)
                                }
                            }
                            openReview(review)
                            val action = if (choice == BrowserReviewChoice.AllowOnce) "browser-review-allow" else "browser-review-deny"
                            compose.onNodeWithTag(action).performClick()
                            val (tapped, selected) = confirmed.receive()
                            assertReviewClosed()
                            assertTrue(tapped.same(review))
                            assertEquals(choice, selected)
                            assertTrue(viewer.decideBrowserReview(tapped, selected, unlocked))
                            if (scenario == "revoked") marker.writeText("browser_refusal_ready")
                        }

                        if (scenario == "stop_during_save") {
                            val saving = awaitStep(BrowserStep.Saving)
                            if (handoff) {
                                assertEquals(BrowserLeaseStatus.StopOnly, saving.lease?.status)
                                compose.onNodeWithTag("browser-lease-stop-only").assertIsDisplayed()
                                compose.onNodeWithTag("browser-review-open").assertDoesNotExist()
                                compose.onNodeWithTag("browser-lease-acquire").assertDoesNotExist()
                                for (command in BrowserControl.entries.filter { it != BrowserControl.Stop }) {
                                    assertTrue(!saving.permits(command))
                                }
                            }
                            compose.onNodeWithText("Saving the order", substring = true).assertIsDisplayed()
                            // Synchronize only the fault injection. The receipt still has to come from Hermes.
                            withTimeout(20_000) { while (!committed.isFile) delay(75) }
                            tapControl(BrowserControl.Stop)
                        }
                        if (disconnect) {
                            val snapshot = if (observeChange) {
                                val changed = awaitStep(BrowserStep.ReviewChanged)
                                assertEquals(original.runId, changed.runId)
                                assertEquals(original.events, changed.events.dropLast(1))
                                assertEquals(checkNotNull(originalOffer).order, changed.lastReview?.order)
                                assertTrue(!originalOffer.matches(owner, changed))
                                compose.onNode(isDialog()).assertDoesNotExist()
                                assertNoReviewActions()
                                assertTrue(viewer.readBrowserReview(original) == null)
                                // A delayed but locally unexpired offer cannot resurrect the old dialog or its still.
                                assertTrue(originalOffer.fresh(SystemClock.elapsedRealtime()))
                                compose.runOnIdle { offer = originalOffer }
                                assertChangedDetails(changed, scenario)
                                assertTrue(confirmed.tryReceive().isFailure && controls.tryReceive().isFailure)
                                val unchanged = checkNotNull(viewer.readBrowserTimeline(changed))
                                assertEquals(changed.events, unchanged.events)
                                changed
                            } else {
                                val saved = awaitStep(BrowserStep.Saved)
                                assertEquals(BrowserStep.Saving, saved.events.dropLast(1).last().step)
                                compose.onNodeWithText("Order saved. Checking the receipt.", substring = true).assertIsDisplayed()
                                saved
                            }
                            val boundary = checkNotNull(snapshot.latest?.gatewaySequence)
                            val delivery = viewer.observations().first { it.status.cursor.sequence >= boundary }
                            assertTrue(delivery.events.none { it.type == "message.complete" })
                            val cursor = delivery.status.cursor
                            repository.recordApplied(viewer.receipt.key, owner, cursor)
                            if (observeChange) {
                                val pending = checkNotNull(viewer.pendingPrompt())
                                assertEquals(admission.id, pending.admissionId)
                                assertEquals(admission.sequence, checkNotNull(pending.sequence))
                                compose.runOnIdle {
                                    offer = null
                                    displayed = null
                                }
                            }
                            if (restart) {
                                val pending = checkNotNull(viewer.pendingPrompt())
                                assertEquals(admission.id, pending.admissionId)
                                assertEquals(admission.sequence, checkNotNull(pending.sequence))
                                assertEquals("acknowledged", db.dao().managementOperation(pending.key)?.state)
                                val saved = checkNotNull(repository.lastApplied(target, home, session))
                                assertEquals(CanonicalReplayCheckpoint(owner, cursor), saved)
                                assertTrue("Saved credentials changed", before == preferences.all)
                                // Stay attached until the host kills this process with readback still blocked.
                                marker.writeText("browser_restart_ready " + android.os.Process.myPid() + " " +
                                    pending.admissionId + " " + snapshot.runId + " " + saved.cursor.sequence)
                                delay(30_000)
                                error("Browser lab host did not stop the first process")
                            }
                            admission.id to CanonicalReplayCheckpoint(owner, cursor)
                        } else {
                            val (step, label) = when (scenario) {
                                "expired", "wrong_profile", "revoked" -> BrowserStep.Denied to checkNotNull(closure)
                                "deny", "correct_pickup_deny", "preview_withheld" -> BrowserStep.Denied to "Order declined"
                                "cancel_before_save" -> BrowserStep.Cancelled to "Order cancelled. Nothing was saved."
                                else -> BrowserStep.Verified to "Saved order verified"
                            }
                            val result = awaitStep(step)
                            if (handoff) {
                                assertEquals(BrowserLeaseStatus.Closed, result.lease?.status)
                                assertNoReviewActions()
                                compose.onNodeWithTag("browser-lease-acquire").assertDoesNotExist()
                                assertTrue(claims.tryReceive().isFailure)
                            }
                            assertEquals(original.runId, result.runId)
                            val expected = when (scenario) {
                                "deny", "preview_withheld", "expired", "wrong_profile", "revoked" -> listOf(BrowserStep.Denied)
                                "cancel_before_save" -> listOf(BrowserStep.Stopping, BrowserStep.Cancelled)
                                "correct_pickup_deny" -> listOf(BrowserStep.Paused, BrowserStep.Resuming, BrowserStep.Review,
                                    BrowserStep.Denied)
                                "pause_resume", "correct_pickup", "correct_pickup_allow" ->
                                    listOf(BrowserStep.Paused, BrowserStep.Resuming, BrowserStep.Review,
                                        BrowserStep.Saving, BrowserStep.Saved, BrowserStep.Verified)
                                "stop_during_save" -> buildList {
                                    if (handoff) addAll(listOf(BrowserStep.Paused, BrowserStep.Resuming, BrowserStep.Review))
                                    addAll(listOf(BrowserStep.Saving, BrowserStep.Reconciling,
                                        BrowserStep.Saved, BrowserStep.Verified))
                                }
                                "allow_once", "browser_confirmation_lost_after_commit", in warnings ->
                                    listOf(BrowserStep.Saving, BrowserStep.Saved, BrowserStep.Verified)
                                else -> error("Unknown scenario")
                            }
                            assertEquals(expected, result.events.drop(original.sequence).map { it.step })
                            compose.onNodeWithText(label, substring = true).assertIsDisplayed()
                            compose.onNodeWithTag("browser-control-stop").assertDoesNotExist()
                            val pending = checkNotNull(viewer.pendingPrompt())
                            assertEquals(admission.id, pending.admissionId)
                            var receipt = viewer.checkPrompt(pending)
                            while (receipt.status != SharedPromptStatus.Terminal) {
                                delay(150)
                                receipt = viewer.checkPrompt(pending)
                            }
                            assertEquals(admission.id, receipt.id)
                            assertTrue(receipt.reply.isNotBlank())
                            assertEquals(JsonPrimitive(receipt.reply), checkNotNull(completion).await().payload["text"])
                            if (closure != null) {
                                assertEquals(scenario, result.latest?.reason?.wire)
                                assertEquals("$closure. Nothing was saved.", receipt.reply)
                                assertEquals(result.events, viewer.readBrowserTimeline(null)?.events)
                                assertTrue(viewer.readBrowserReview(original) == null)
                                // A delayed UI update carrying the old offer cannot re-open a closed review.
                                compose.runOnIdle { offer = originalOffer }
                                assertNoReviewActions()
                                compose.onNodeWithText("Order declined", substring = true).assertDoesNotExist()
                                assertTrue(confirmed.tryReceive().isFailure && controls.tryReceive().isFailure)
                            }
                            if (approvePickupA) {
                                // Replaying from zero must show the edited order, even if the initial offer arrives late.
                                val replay = checkNotNull(viewer.readBrowserTimeline(null))
                                assertEquals(original.runId, replay.runId)
                                assertEquals(result.events, replay.events)
                                assertEquals(2, replay.lastReview?.revision)
                                assertEquals(checkNotNull(original.latest?.order).copy(pickup = "A"), replay.latest?.order)
                                assertEquals(replay.events, viewer.readBrowserTimeline(replay)?.events)
                                compose.runOnIdle {
                                    displayed = ObservedBrowserTimeline(owner, replay, SystemClock.elapsedRealtime())
                                    offer = originalOffer
                                }
                                assertNoReviewActions()
                                compose.onNodeWithText("Pickup B", substring = true).assertDoesNotExist()
                                assertTrue(confirmed.tryReceive().isFailure && controls.tryReceive().isFailure)
                            }
                            compose.assertReceiptResult(result, receipt.reply)
                            admission.id to null
                        }
                    }
                    if (checkpoint != null) {
                        marker.writeText("browser_socket_closed")
                        while (!settled.isFile) delay(100)
                        val beforeReconnect = checkNotNull(last)
                        val reopened = repository.prepare(target, home, api, tokens, CanonicalSessionScope.Live)
                        assertEquals(checkpoint, repository.lastApplied(target, home, session))
                        repository.adopt(reopened.review(session), api, tokens, checkpoint).use { viewer ->
                            val owner = viewer.attachment.snapshot.owner
                            assertEquals(checkpoint.owner, owner)
                            val afterReconnect = checkNotNull(viewer.readBrowserTimeline(beforeReconnect))
                            assertEquals(beforeReconnect.runId, afterReconnect.runId)
                            val pending = checkNotNull(viewer.pendingPrompt())
                            assertEquals(admissionId, pending.admissionId)
                            val receipt = viewer.checkPrompt(pending)
                            assertEquals(SharedPromptStatus.Terminal, receipt.status)
                            assertEquals(admissionId, receipt.id)
                            if (observeChange) {
                                assertEquals(beforeReconnect.events, afterReconnect.events)
                                assertTrue(checkNotNull(afterReconnect.latest?.gatewaySequence) <= checkpoint.cursor.sequence)
                                val fresh = checkNotNull(viewer.readBrowserTimeline(null))
                                assertEquals(beforeReconnect.runId, fresh.runId)
                                assertEquals(beforeReconnect.events, fresh.events)
                                assertTrue(viewer.readBrowserReview(fresh.copy(events = fresh.events.dropLast(1))) == null)
                                assertTrue(receipt.reply.contains("Nothing was saved."))
                                assertEquals(checkNotNull(pending.sequence), receipt.sequence)
                                val initial = viewer.attachment.initial
                                val completion = if (initial.events.any { it.type == "message.complete" }) initial
                                    else viewer.observations().first { batch -> batch.events.any { it.type == "message.complete" } }
                                assertTrue(completion.events.all { it.sequence > checkpoint.cursor.sequence })
                                val event = completion.events.single { it.type == "message.complete" }
                                assertEquals(JsonPrimitive(receipt.reply), event.payload["text"])
                                assertTrue(viewer.pendingPrompt() == null)
                                compose.runOnIdle {
                                    displayed = ObservedBrowserTimeline(owner, fresh, SystemClock.elapsedRealtime())
                                }
                                assertChangedDetails(fresh, scenario)
                                assertTrue(confirmed.tryReceive().isFailure && controls.tryReceive().isFailure)
                            } else {
                                assertEquals(beforeReconnect.events, afterReconnect.events.dropLast(1))
                                assertEquals(BrowserStep.Verified, afterReconnect.latest?.step)
                                compose.runOnIdle {
                                    displayed = ObservedBrowserTimeline(owner, afterReconnect, SystemClock.elapsedRealtime())
                                }
                                compose.onNodeWithText("Saved order verified", substring = true).assertIsDisplayed()
                                compose.assertReceiptResult(afterReconnect, checkNotNull(receipt.reply))
                                assertEquals(afterReconnect.events, viewer.readBrowserTimeline(null)?.events)
                                assertEquals(afterReconnect.events, viewer.readBrowserTimeline(afterReconnect)?.events)
                            }
                        }
                    }
                    assertEquals(before, preferences.all)
                    marker.writeText("browser_verified")
                }
            }
        } finally {
            confirmed.close()
            controls.close()
            claims.close()
            claimed.delete()
            db.close()
            if (!restart) context.deleteDatabase(databaseName)
            settled.delete()
            committed.delete()
        }
    }
}

/** Starts in a fresh process. Admission, replay cursor and order identity are deliberately not test inputs. */
@RunWith(AndroidJUnit4::class)
class BrowserGatewayRestartTest : BrowserGatewayCardFixture() {
    @Test
    fun coldStartReadsTheOriginalAdmissionAndVerifiedOrder() {
        val args = InstrumentationRegistry.getArguments()
        val base = checkNotNull(args.getString("labBase")).toHttpUrl()
        require(base.scheme == "http" && base.host == "127.0.0.1" && base.encodedPath == "/" &&
            base.query == null && base.fragment == null && base.username.isEmpty() && base.password.isEmpty())
        val nonce = checkNotNull(args.getString("labNonce")).also { require(it.matches(Regex("[a-f0-9]{24}"))) }
        val session = checkNotNull(args.getString("labSession"))
        val password = checkNotNull(args.getString("labPassword"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val marker = File(context.filesDir, "gateway-lab-" + nonce)
        val databaseName = marker.name + ".db"
        check(context.getDatabasePath(databaseName).isFile) { "Missing first-process browser lab database" }
        val preferences = context.getSharedPreferences("credentials", 0)
        val before = preferences.all
        var displayed by mutableStateOf<ObservedBrowserTimeline?>(null)
        require(args.getString("labPhoneSteps") != "true" || args.getString("labReceiptCard") == "true")
        showCard(marker, recovery = true) { displayed?.let { BrowserActivityCard(it, online = true) } }
        val db = Room.databaseBuilder(context, HermesDatabase::class.java, databaseName).build()
        val recovered = try {
            runBlocking {
                withTimeout(60_000) {
                    val dao = db.dao()
                    dao.recoverManagementOperations()
                    val api = ManagementClient(base.toString(), debugHttp = true, debugBuild = true)
                    val tokens = signIn(api, password)
                    assertEquals(tokens.userId, api.identity(tokens).userId)
                    val home = checkNotNull(api.profiles(tokens).single { it.name == "default" }.pluginHome).identity()
                    val target = ManagementTarget("c".repeat(64), api.base.toString(), "default",
                        tokens.provider + " · " + tokens.userId)
                    val repository = CanonicalSessionsRepository(dao, CompletableDeferred(Unit))
                    val checkpoint = checkNotNull(repository.lastApplied(target, home, session))
                    val inventory = repository.prepare(target, home, api, tokens, CanonicalSessionScope.Live)
                    repository.adopt(inventory.review(session), api, tokens, checkpoint).use { viewer ->
                        val owner = viewer.attachment.snapshot.owner
                        assertEquals(checkpoint.owner, owner)
                        assertEquals(session, owner.sessionId)
                        assertEquals("default", owner.target.profile)
                        val pending = checkNotNull(viewer.pendingPrompt())
                        assertEquals("acknowledged", dao.managementOperation(pending.key)?.state)
                        val admissionId = checkNotNull(pending.admissionId)
                        val admissionSequence = checkNotNull(pending.sequence)
                        val initial = viewer.attachment.initial
                        val completion = if (initial.events.any { it.type == "message.complete" }) initial
                        else viewer.observations().first { batch -> batch.events.any { it.type == "message.complete" } }
                        assertTrue(completion.events.all { it.sequence > checkpoint.cursor.sequence })
                        val event = completion.events.single { it.type == "message.complete" }
                        val receipt = viewer.checkPrompt(pending)
                        assertEquals(SharedPromptStatus.Terminal, receipt.status)
                        assertEquals(admissionId, receipt.id)
                        assertEquals(admissionSequence, receipt.sequence)
                        assertTrue(event.payload["text"] == JsonPrimitive(receipt.reply))
                        assertEquals("confirmed", dao.managementOperation(pending.key)?.state)
                        assertTrue(viewer.pendingPrompt() == null)

                        val timeline = checkNotNull(viewer.readBrowserTimeline(null))
                        val phoneSteps = args.getString("labPhoneSteps") == "true"
                        assertEquals(phoneSteps, timeline.phoneSteps)
                        assertEquals(reviewPath(phoneSteps) +
                            listOf(BrowserStep.Saving, BrowserStep.Saved, BrowserStep.Verified), timeline.events.map { it.step })
                        compose.onNodeWithTag("browser-plan-next").assertDoesNotExist()
                        val saved = timeline.events.single { it.step == BrowserStep.Saved }
                        assertTrue(checkNotNull(saved.gatewaySequence) <= checkpoint.cursor.sequence)
                        assertTrue(checkNotNull(timeline.latest?.gatewaySequence) > checkpoint.cursor.sequence)
                        compose.runOnIdle {
                            displayed = ObservedBrowserTimeline(owner, timeline, SystemClock.elapsedRealtime())
                        }
                        compose.onNodeWithText("Saved order verified", substring = true).assertIsDisplayed()
                        compose.onNodeWithText("Pickup B", substring = true).assertIsDisplayed()
                        compose.assertReceiptResult(timeline, receipt.reply)
                        "browser_restarted " + android.os.Process.myPid() + " " + receipt.id + " " +
                            timeline.runId + " " + checkpoint.cursor.sequence
                    }
                }
            }
        } finally {
            db.close()
        }
        assertTrue("Saved credentials changed", before == preferences.all)
        marker.writeText(recovered)
        check(context.deleteDatabase(databaseName)) { "Browser lab database cleanup failed" }
    }
}
