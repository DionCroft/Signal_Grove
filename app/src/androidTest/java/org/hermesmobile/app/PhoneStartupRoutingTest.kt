package org.hermesmobile.app

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.hermesmobile.app.data.ImageContent
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.hermesmobile.app.data.ServerConfig
import org.hermesmobile.app.data.LaunchTarget
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Uses the normal activity and intent routes with demo credentials isolated by the fixture. */
class PhoneStartupRoutingTest {
    @get:Rule(order = 0) val credentials = CredentialFixtureRule()
    @get:Rule(order = 1) val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as HermesApplication
    private val created = mutableListOf<Activity>()
    private var original: Boolean? = null
    private val lifecycle = ActivityLifecycleMonitorRegistry.getInstance()
    private val record = ActivityLifecycleCallback { activity, stage ->
        if (stage == Stage.CREATED && (activity is MainActivity || activity is LocalAiActivity)) {
            created.add(activity)
        }
    }

    @Before fun trackActivities() {
        original = readStartup()
        instrumentation.runOnMainSync { lifecycle.addLifecycleCallback(record) }
    }

    @After fun restore() {
        instrumentation.runOnMainSync {
            lifecycle.removeLifecycleCallback(record)
            created.asReversed().forEach { if (!it.isFinishing) it.finish() }
        }
        original?.let(::setStartup)
    }

    @Test fun savedAccountStartsInMessengerAndRemembersHomeChoiceWithoutWriting() {
        val before = runBlocking { app.preferences.flow.first() }
        val writes = AtomicInteger()
        setStartup(false)
        try {
            MockWebServer().use { server ->
                val token = credentials.uniqueToken("launch")
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.method != "GET") {
                            writes.incrementAndGet()
                            return MockResponse().setResponseCode(405)
                        }
                        if (request.getHeader("Authorization") != "Bearer $token") return MockResponse().setResponseCode(401)
                        val body = when (request.requestUrl?.encodedPath) {
                            "/launch/v1/capabilities" -> """{"features":{"session_resources":true,"session_chat":true}}"""
                            "/launch/api/jobs" -> """{"jobs":[]}"""
                            "/launch/api/sessions" -> """{"data":[],"has_more":false}"""
                            else -> return MockResponse().setResponseCode(404)
                        }
                        return MockResponse().setBody(body)
                    }
                }
                val config = ServerConfig(server.url("launch/").toString(), token, true)
                app.credentials.writeConfig(config)
                runBlocking {
                    app.preferences.patchUserSettings(before.copy(openMessenger = true), before)
                    app.preferences.connection(config.url, false, true)
                    assertEquals(LaunchTarget.Messenger, app.preferences.launchTarget.first())
                }
                start(launcher())
                val first = awaitActivity<MainActivity>()
                awaitNode("messenger-conversations").assertIsDisplayed()
                instrumentation.runOnMainSync { first.recreate() }
                awaitActivity<MainActivity> { it !== first }
                awaitNode("messenger-conversations").assertIsDisplayed()
                androidx.test.espresso.Espresso.pressBack()
                selected("home")
                start(launcher(), fresh = false)
                selected("home")
                awaitNode("nav-chat").performClick()
                selected("chat")
                awaitNode("nav-settings").performClick()
                awaitNode("open-messenger-startup").performScrollTo().assertIsOn().performClick()
                runBlocking { withTimeout(10_000) { app.preferences.launchTarget.first { it == LaunchTarget.Home } } }
                start(launcher())
                awaitActivity<MainActivity>()
                selected("home")
                // Untrusted destination extras cannot select the internal startup route.
                start(launcher().putExtra("destination", "Messenger"))
                awaitActivity<MainActivity>()
                selected("home")
                assertEquals(0, writes.get())
            }
        } finally {
            runBlocking {
                val current = app.preferences.flow.first()
                app.preferences.patchUserSettings(current.copy(openMessenger = before.openMessenger), current)
            }
        }
    }

    @Test fun defaultLauncherAndRecreatedHermesRemainOnHermes() {
        setStartup(false)
        start(launcher())
        val main = awaitActivity<MainActivity>()
        selected("home")

        setStartup(true)
        instrumentation.runOnMainSync { main.recreate() }
        awaitActivity<MainActivity> { it !== main }
        selected("home")
        compose.onNodeWithTag("phone-open-hermes").assertDoesNotExist()
    }

    @Test fun setupSwitchPersistsAndFreshLauncherOpensAnUnloadedPhone() {
        setStartup(false)
        start(launcher())
        val main = awaitActivity<MainActivity>()
        selected("home")
        instrumentation.runOnMainSync { main.startActivity(Intent(main, LocalAiActivity::class.java)) }
        val phoneFromHermes = awaitActivity<LocalAiActivity>()
        awaitNode("phone-chat-options").assertIsDisplayed().performClick()
        awaitNode("phone-chat-offline-setup").assertIsDisplayed().performClick()
        val toggle = awaitNode("phone-startup-toggle").performScrollTo().assertIsOff()
        toggle.assertIsEnabled().performClick()
        runBlocking { withTimeout(10_000) { app.preferences.phoneStartup.first { it } } }
        toggle.assertIsOn()
        compose.onNodeWithTag("phone-offline-setup-close").performClick()

        start(launcher())
        val phoneFromLauncher = awaitActivity<LocalAiActivity> { it !== phoneFromHermes }
        assertTrue(readStartup())
        assertNull(app.localAi.state.value.loaded)
        compose.onNodeWithTag("phone-send").assertIsNotEnabled()
        compose.onNodeWithTag("nav-home").assertDoesNotExist()
        val openHermes = compose.onNodeWithTag("phone-open-hermes")
        compose.waitUntil(10_000) { openHermes.isDisplayed() }
        compose.onNodeWithTag("phone-draft").assertIsDisplayed().performTouchInput { click() }
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                ViewCompat.getRootWindowInsets(phoneFromLauncher.window.decorView)
                    ?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
        }
        compose.onNodeWithTag("phone-draft").assertIsDisplayed()
        compose.waitUntil(10_000) { openHermes.isDisplayed() }
        openHermes.assertIsDisplayed().performTouchInput { click() }

        awaitActivity<MainActivity>()
        selected("home")
        assertTrue(readStartup())
    }

    @Test fun repeatedLauncherEntryPreservesAnUnsentPhoneDraft() {
        setStartup(true)
        start(launcher())
        val first = awaitActivity<LocalAiActivity>()
        compose.waitUntil(10_000) { !app.localAi.state.value.busy }
        val localDraft = "Offline startup fixture"
        compose.onNodeWithTag("phone-draft").performTextReplacement(localDraft)

        start(launcher(), fresh = false)
        compose.waitForIdle()
        assertSame(first, awaitActivity<LocalAiActivity>())
        compose.onNodeWithTag("phone-draft").assertTextContains(localDraft)
        assertNull(app.localAi.state.value.loaded)
        compose.onNodeWithTag("phone-send").assertIsNotEnabled()
    }

    @Test fun widgetAndNotificationOpenTheirHermesDestinationsWithLocalStartupEnabled() {
        setStartup(true)
        start(launcher())
        awaitActivity<LocalAiActivity>()

        sendDestination("Tasks", 5241)
        val main = awaitActivity<MainActivity>()
        selected("tasks")
        sendDestination("Chat", 5242)
        assertSame(main, awaitActivity<MainActivity>())
        selected("chat")
    }

    @Test fun singleAndMultipleImageIntentsRetainTheHermesReview() {
        setStartup(true)
        start(launcher())
        awaitActivity<LocalAiActivity>()

        val first = Uri.parse("content://signal-grove-fixture/startup-one")
        val second = Uri.parse("content://signal-grove-fixture/startup-two")
        start(Intent(app, MainActivity::class.java).setAction(Intent.ACTION_SEND).setType("image/png")
            .putExtra(Intent.EXTRA_STREAM, first), fresh = false)
        val singleReviewActivity = awaitActivity<MainActivity>()
        assertSharedImageReview(1)

        start(Intent(app, MainActivity::class.java).setAction(Intent.ACTION_SEND_MULTIPLE).setType("image/png")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(first, second)))
        awaitActivity<MainActivity> { it !== singleReviewActivity }
        assertSharedImageReview(2)
        assertTrue(readStartup())
    }

    private fun assertSharedImageReview(count: Int) {
        val imageCount = "$count / ${ImageContent.MAX_IMAGES}"
        awaitNode("share-image-review").assertIsDisplayed().performScrollToNode(hasText(imageCount))
        compose.onNodeWithText(imageCount).assertIsDisplayed()
        compose.onNodeWithTag("use-shared-images").assertExists()
    }

    private fun awaitNode(tag: String): SemanticsNodeInteraction {
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
        return compose.onNodeWithTag(tag)
    }

    private fun readStartup() = runBlocking { withTimeout(10_000) { app.preferences.phoneStartup.first() } }

    private fun setStartup(enabled: Boolean) = runBlocking {
        withTimeout(10_000) { app.preferences.setPhoneStartup(enabled) }
    }

    private fun launcher() = Intent(app, MainActivity::class.java)
        .setAction(Intent.ACTION_MAIN)
        .addCategory(Intent.CATEGORY_LAUNCHER)

    private fun start(intent: Intent, fresh: Boolean = true) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (fresh) intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
        instrumentation.runOnMainSync { app.startActivity(intent) }
    }

    private fun sendDestination(route: String, requestCode: Int) {
        val intent = Intent(app, MainActivity::class.java).putExtra("destination", route)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        PendingIntent.getActivity(app, requestCode, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT).send()
    }

    private fun selected(destination: String) {
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasTestTag("nav-$destination") and isSelected())
                .fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
        compose.onNodeWithTag("nav-$destination").assertIsSelected()
    }

    private inline fun <reified T : Activity> awaitActivity(crossinline keep: (T) -> Boolean = { true }): T {
        var resumed: T? = null
        compose.waitUntil(10_000) {
            instrumentation.runOnMainSync {
                resumed = lifecycle.getActivitiesInStage(Stage.RESUMED).filterIsInstance<T>().singleOrNull {
                    it in created && !it.isFinishing && keep(it)
                }
            }
            resumed != null
        }
        compose.waitForIdle()
        return checkNotNull(resumed)
    }
}
