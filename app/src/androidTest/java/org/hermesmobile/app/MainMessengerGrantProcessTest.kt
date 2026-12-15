package org.hermesmobile.app

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.hermesmobile.app.data.ServerConfig
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** A force-stop has no saved-instance guarantee. Test that separately from a real Bundle recreation. */
class MainMessengerGrantProcessTest {
    @get:Rule(order = 0) val credentials = CredentialFixtureRule()
    @get:Rule(order = 1) val updates = UpdateFixtureRule()
    @get:Rule(order = 2) val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as HermesApplication
    private val provider = Uri.parse("content://org.hermesmobile.app.test.images")
    private val confirm = "main-messenger-share-confirm"
    private val cancel = "main-messenger-share-cancel"
    private val created = CopyOnWriteArrayList<MainActivity>()
    @Volatile private var resumed: MainActivity? = null
    private var aliasAtRestore: Intent? = null
    @Volatile private var receivedBundle = false

    private val callbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, state: Bundle?) {
            if (activity !is MainActivity) return
            created += activity
            // Activity.onCreate dispatches this before MainActivity reads the incoming Intent.
            // Supply a valid alias and grant even if this Android version stripped the original.
            aliasAtRestore?.let {
                receivedBundle = state != null && !state.containsKey("pending_image_uris")
                activity.setIntent(Intent(it))
                aliasAtRestore = null
            }
        }
        override fun onActivityResumed(activity: Activity) { if (activity is MainActivity) resumed = activity }
        override fun onActivityPaused(activity: Activity) { if (resumed === activity) resumed = null }
        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }

    private fun control(method: String, uri: Uri? = null) =
        checkNotNull(app.contentResolver.call(provider, method, uri?.lastPathSegment, null))

    private fun granted(uri: Uri) = app.checkUriPermission(uri, Process.myPid(), Process.myUid(),
        Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED

    private fun share(uri: Uri) = Intent(Intent.ACTION_SEND)
        .setComponent(ComponentName(app.packageName, MESSENGER_SHARE_ALIAS))
        .setType("image/png").putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        .apply { clipData = ClipData.newRawUri("fixture", uri) }

    private fun awaitMain(previous: MainActivity? = null): MainActivity {
        compose.waitUntil(15_000) { resumed?.let { it !== previous && it in created } == true }
        return checkNotNull(resumed)
    }

    private fun ready(tag: String): SemanticsNodeInteraction {
        val enabled = hasTestTag(tag) and isEnabled()
        compose.waitUntil(15_000) {
            compose.onAllNodes(enabled).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
        return compose.onNode(enabled)
    }

    // onActivityResumed can precede the first composition. ViewModelStore is main-thread only.
    private fun models(activity: MainActivity) = compose.runOnIdle {
        check(activity === resumed && !activity.isDestroyed && !activity.isFinishing)
        val provider = ViewModelProvider(activity)
        provider[HermesViewModel::class.java] to provider[MainShareIntake::class.java]
    }

    private fun empty(activity: MainActivity) {
        val (vm, intake) = models(activity)
        assertNull(intake.offer)
        assertFalse(intake.conflict)
        assertNull(vm.imageDraft.value)
        assertTrue(vm.draft.value.isEmpty())
        for (tag in listOf(confirm, cancel, "share-image-review", "messenger-share-review", "messenger-conversations")) {
            compose.onNodeWithTag(tag).assertDoesNotExist()
        }
    }

    @Test fun aDroppedFileOfferCannotReturnOnRestoreOrMoveToAnotherAccount() {
        val args = InstrumentationRegistry.getArguments()
        val split = listOf("grantLossFixture", "grantLossPhase", "grantLossRun").any(args::containsKey)
        val phase = if (split) {
            check(args.getString("grantLossFixture") == "true" && BuildConfig.DEBUG &&
                app.packageName == "org.hermesmobile.app.debug" && Build.HARDWARE in setOf("ranchu", "goldfish") &&
                Build.VERSION.SDK_INT in setOf(26, 37))
            checkNotNull(args.getString("grantLossPhase")).also { require(it == "seed" || it == "verify") }
        } else "local"
        val handoff = if (split) {
            val id = checkNotNull(args.getString("grantLossRun")).also { require(it.matches(Regex("[0-9a-f]{32}"))) }
            File(app.noBackupFilesDir, "sg-file-loss-" + id)
        } else null
        if (phase == "seed") check(!checkNotNull(handoff).exists())
        val prior = if (phase == "verify") {
            val saved = checkNotNull(handoff)
            check(saved.isFile && saved.length() in 1L..64L)
            val fields = saved.readLines()
            check(fields.size == 2 && fields.first().toInt() != Process.myPid())
            val id = UUID.fromString(fields.last())
            Uri.parse("content://org.hermesmobile.app.test.sharegrant/" + id)
        } else null

        val writes = AtomicInteger()
        val firstToken = credentials.uniqueToken(phase)
        val secondToken = credentials.uniqueToken("changed")
        val issued = mutableListOf<Uri>()
        if (prior != null) issued.add(prior)
        instrumentation.runOnMainSync { app.registerActivityLifecycleCallbacks(callbacks) }
        try {
            MockWebServer().use { server ->
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.method != "GET") {
                            writes.incrementAndGet()
                            return MockResponse().setResponseCode(405)
                        }
                        if (request.getHeader("Authorization") !in setOf("Bearer " + firstToken, "Bearer " + secondToken)) {
                            return MockResponse().setResponseCode(401)
                        }
                        val body = when (request.requestUrl?.encodedPath) {
                            "/fixture/v1/capabilities" -> """{"features":{"session_resources":true,"session_chat":true}}"""
                            "/fixture/api/jobs" -> """{"jobs":[]}"""
                            "/fixture/api/sessions" -> """{"data":[],"has_more":false}"""
                            else -> return MockResponse().setResponseCode(404)
                        }
                        return MockResponse().setHeader("Content-Type", "application/json").setBody(body)
                    }
                }
                val address = server.url("fixture/").toString()
                val opens = control("share-check").getInt("opens")
                instrumentation.runOnMainSync {
                    app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                val first = awaitMain()
                val (vm, intake) = models(first)
                compose.waitUntil(15_000) { vm.connectionStatus.value == "demo" && !vm.connecting.value }
                fun connect(token: String) {
                    val expected = ServerConfig(address, token, true).scope
                    compose.runOnUiThread { vm.configure(address, token, true) }
                    compose.waitUntil(15_000) {
                        vm.profileScope.value == expected && !vm.connecting.value && vm.connectionStatus.value == "connected"
                    }
                }
                connect(firstToken)
                ready("nav-home").assertIsSelected()
                empty(first)
                if (prior != null) {
                    // A direct platform grant may outlive the process. It is never a consent record.
                    assertFalse(app.contentResolver.persistedUriPermissions.any { it.uri == prior })
                    val historical = share(prior).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
                    compose.runOnUiThread { instrumentation.callActivityOnNewIntent(first, historical) }
                    empty(first)
                    control("share-revoke", prior)
                    assertFalse(granted(prior))
                    assertNull(mainMessengerShare(app, share(prior)))
                }

                val fresh = Uri.parse(checkNotNull(control("share-grant").getString("uri")))
                issued.add(fresh)
                assertTrue(granted(fresh))
                compose.runOnUiThread {
                    instrumentation.callActivityOnNewIntent(first,
                        share(fresh).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
                }
                empty(first)
                compose.runOnUiThread { first.startActivity(share(fresh)) }
                ready(cancel).assertIsDisplayed()
                val candidate = checkNotNull(intake.offer)
                assertEquals(listOf(fresh), candidate.share?.files)
                assertEquals(vm.profileScope.value, candidate.profile?.scope)
                assertFalse(app.contentResolver.persistedUriPermissions.any { it.uri == fresh })
                assertEquals(opens, control("share-check").getInt("opens", -1))
                assertEquals(0, writes.get())
                if (phase == "seed") {
                    // Store only the companion's random identifier and PID. Never persist the share or its account.
                    val marker = checkNotNull(handoff)
                    val id = UUID.fromString(checkNotNull(fresh.lastPathSegment))
                    check(marker.createNewFile())
                    marker.writeText(Process.myPid().toString() + "\n" + id)
                    issued.remove(fresh)
                    return
                }

                connect(secondToken)
                assertNotEquals(vm.profileScope.value, candidate.profile?.scope)
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithTag(cancel).fetchSemanticsNodes().isEmpty()
                }
                ready(confirm).performClick()
                empty(first)
                // A fresh Bundle still cannot re-create the discarded review, even with a valid URI.
                assertNotNull(mainMessengerShare(app, share(fresh)))
                compose.runOnUiThread {
                    aliasAtRestore = share(fresh)
                    first.recreate()
                }
                val restored = awaitMain(first)
                ready("nav-home").assertIsSelected()
                assertTrue(receivedBundle)
                assertNull(restored.intent.action)
                assertNull(restored.intent.clipData)
                assertTrue(granted(fresh))
                empty(restored)

                // Only a new explicit send intent may offer this file to the current account.
                compose.runOnUiThread { restored.startActivity(share(fresh)) }
                ready(cancel).assertIsDisplayed()
                val replacement = checkNotNull(models(restored).second.offer)
                assertEquals(vm.profileScope.value, replacement.profile?.scope)
                assertEquals(listOf(fresh), replacement.share?.files)
                ready(cancel).performClick()
                empty(restored)
                assertEquals(opens, control("share-check").getInt("opens", -1))
                assertEquals(0, writes.get())
            }
        } finally {
            instrumentation.runOnMainSync {
                app.unregisterActivityLifecycleCallbacks(callbacks)
                created.asReversed().forEach { if (!it.isDestroyed && !it.isFinishing) it.finish() }
            }
            issued.forEach { control("share-revoke", it) }
            if (phase == "verify") checkNotNull(handoff).delete()
        }
    }
}
