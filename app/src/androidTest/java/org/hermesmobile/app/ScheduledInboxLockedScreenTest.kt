package org.hermesmobile.app

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.util.Consumer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.hermesmobile.app.background.ApprovalAlert
import org.hermesmobile.app.background.ApprovalAlertKey
import org.hermesmobile.app.background.BackgroundChecks
import org.hermesmobile.app.background.ScheduledInboxAlert
import org.hermesmobile.app.background.ScheduledInboxAlertKey
import org.hermesmobile.app.background.ScheduledInboxAlertOpen
import org.hermesmobile.app.data.AppPreferences
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.data.CanonicalInboxPage
import org.hermesmobile.app.data.CanonicalTranscriptMessage
import org.hermesmobile.app.data.CanonicalTranscriptPage
import org.hermesmobile.app.data.HermesDatabase
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.data.OpenedScheduledInboxAlert
import org.hermesmobile.app.data.PluginHome
import org.hermesmobile.app.data.TranscriptRole
import org.hermesmobile.app.network.ManagementClient
import org.hermesmobile.app.network.ManagementTokens
import org.hermesmobile.app.network.SharedApproval
import org.hermesmobile.app.ui.CanonicalViewerAccess
import org.hermesmobile.app.ui.HermesAppTheme
import org.hermesmobile.app.ui.HermesViewModel
import org.hermesmobile.app.ui.ManagementViewModel
import org.hermesmobile.app.ui.ScheduledInboxAlertPreview
import org.hermesmobile.app.ui.ScheduledInboxAlertView
import org.hermesmobile.app.ui.ScheduledInboxAlertWords
import org.hermesmobile.app.ui.Words
import org.hermesmobile.app.ui.localized
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

/** Explicit emulator gate for the OS route and a separate synthetic exact-receipt preview. */
class ScheduledInboxLockedScreenTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @get:Rule(order = 0) val disposableEmulator: ExternalResource = object : ExternalResource() {
        override fun before() {
            check(InstrumentationRegistry.getArguments().getString("scheduledInboxLockscreenFixture") == "true")
            check(Build.HARDWARE in setOf("ranchu", "goldfish")) { "Run only on a disposable Android emulator." }
            val context = instrumentation.targetContext
            val keyguard = context.getSystemService(KeyguardManager::class.java)
            val power = context.getSystemService(PowerManager::class.java)
            check(power.isInteractive && !keyguard.isKeyguardLocked && !keyguard.isDeviceSecure) {
                "Start with an awake, unlocked Swipe keyguard and no device credential."
            }
            check(Build.VERSION.SDK_INT < 33 ||
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            ) { "Grant notification permission on the disposable emulator before this gate." }
        }
    }

    @get:Rule(order = 1) val credentials = CredentialFixtureRule()
    @get:Rule(order = 2) val compose = createAndroidComposeRule<MainActivity>()

    @Test fun scheduledNotificationWaitsForUnlockAndRecoversOnlyItsReceipt() {
        val activity = compose.activity
        val app = activity.application as HermesApplication
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        val power = app.getSystemService(PowerManager::class.java)
        val notifications = app.getSystemService(NotificationManager::class.java)
        val previousChannel = notifications.getNotificationChannel(BackgroundChecks.CHANNEL)
        val vm = ViewModelProvider(activity)[HermesViewModel::class.java]
        compose.waitUntil(10_000) { !vm.connecting.value && vm.connectionStatus.value == "demo" }
        val previous = runBlocking { app.preferences.flow.first() }
        val enabled = previous.copy(notifications = true, monitorRuns = false, chinese = false, pinyin = false)
        val database = Room.inMemoryDatabaseBuilder(app, HermesDatabase::class.java).build()
        val inbox = database.canonicalInbox()
        val target = ManagementTarget("a".repeat(64), "https://fixture.test/dashboard/", "default", "fixture · owner")
        val owner = CanonicalFeedOwner(target, "b".repeat(64), "/fixture/profile", "fixture-runtime", "scheduled-chat", 1)
        val deliveredId = "c".repeat(64)
        val otherId = "d".repeat(64)
        val received = CopyOnWriteArrayList<Pair<ScheduledInboxAlertOpen, Boolean>>()
        val observeTap = Consumer<Intent> { intent ->
            ScheduledInboxAlert.read(intent)?.let { received += it to keyguard.isKeyguardLocked }
        }
        var key: ScheduledInboxAlertKey? = null
        var notificationIntent: PendingIntent? = null
        try {
            val notice = runBlocking {
                val quiet = CanonicalInboxPage("baseline", 0, emptyList())
                val start = checkNotNull(inbox.applyPage(owner, null, null, quiet))
                val baseline = checkNotNull(inbox.applyPage(owner, start, "baseline", quiet))
                val consent = checkNotNull(inbox.subscribe(owner, baseline, null))
                checkNotNull(inbox.applyPage(owner, baseline, "baseline",
                    CanonicalInboxPage("arrival", 2, listOf(deliveredId, otherId)), consent))
                app.preferences.patchUserSettings(enabled, previous)
                app.preferences.connection(demoValue = false)
                inbox.pendingAlerts(owner).single { it.deliveryId == deliveredId }
            }
            val exactKey = checkNotNull(ScheduledInboxAlertKey.parse(notice.noticeId))
            key = exactKey
            val route = Intent(app, MainActivity::class.java).setAction(ScheduledInboxAlert.Action)
                .setData(Uri.parse(ScheduledInboxAlert.uri(exactKey)))
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val exactText = "Exact scheduled keyguard fixture"
            val otherText = "Unrelated scheduled keyguard fixture"

            // Keep the real Activity eligible to resume over the test keyguard. This exercises the
            // explicit keyguard check as well as the normal Activity lifecycle restriction.
            compose.runOnUiThread {
                activity.addOnNewIntentListener(observeTap)
                showWhileLocked(activity, true)
            }
            shell("input keyevent KEYCODE_SLEEP")
            awaitDevice { !power.isInteractive }
            shell("input keyevent KEYCODE_WAKEUP")
            awaitDevice { power.isInteractive && keyguard.isKeyguardLocked && resumed(activity) }

            fun posted() = notifications.activeNotifications.filter { it.tag == exactKey.notificationTag }
            runBlocking {
                repeat(2) {
                    assertTrue(ScheduledInboxAlert.post(app, exactKey) {
                        inbox.isCurrentAlert(owner, notice)
                    })
                }
                withTimeout(5_000) { while (posted().isEmpty()) delay(25) }
                assertTrue(inbox.markAlertPosted(owner, notice))
            }
            val notification = posted().single().notification
            val publicVersion = checkNotNull(notification.publicVersion)
            assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
            assertEquals(Notification.VISIBILITY_PUBLIC, publicVersion.visibility)
            for (version in listOf(notification, publicVersion)) {
                assertEquals("New scheduled message", version.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
                assertTrue(version.actions.isNullOrEmpty())
            }
            assertNull(publicVersion.contentIntent)
            notificationIntent = checkNotNull(PendingIntent.getActivity(app, 0, route,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE))
            assertEquals(notificationIntent, notification.contentIntent)
            if (Build.VERSION.SDK_INT >= 31) assertTrue(notificationIntent.isImmutable)

            notificationIntent.send()
            awaitDevice { received.isNotEmpty() }
            compose.waitForIdle()
            val (firstOpen, lockedAtDelivery) = received.single()
            assertEquals(exactKey, firstOpen.key)
            assertTrue("Android must deliver the intent while the keyguard is still locked", lockedAtDelivery)
            assertTrue(keyguard.isKeyguardLocked)
            assertTrue(resumed(activity))
            compose.onNodeWithTag("scheduled-inbox-alert").assertDoesNotExist()
            compose.onNodeWithText(exactText).assertDoesNotExist()

            shell("wm dismiss-keyguard")
            awaitDevice { !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked && resumed(activity) }
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("scheduled-inbox-alert-unavailable").fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithTag("scheduled-inbox-alert-unavailable")
                .assertTextEquals(ScheduledInboxAlertWords.SignIn.localized(enabled))
            compose.onNodeWithTag("scheduled-inbox-alert-continue").assertDoesNotExist()

            // The live Activity has no configured Hermes connection in this gate. Exercise the same
            // immutable hint through the real verifier and preview with a synthetic, local read.
            val access = CanonicalViewerAccess(target, owner.homeId, 2, ManagementClient(target.url, debugHttp = false),
                ManagementTokens("fixture-access", "fixture-refresh", "fixture", "owner", 4102444800))
            val reads = CopyOnWriteArrayList<ScheduledInboxAlertKey>()
            val continuations = AtomicInteger()
            compose.runOnUiThread {
                activity.setContent {
                    HermesAppTheme(AppPreferences(chinese = false, pinyin = false, reducedMotion = true)) {
                        ScheduledInboxAlertPreview(
                            firstOpen,
                            connecting = false,
                            mayPresent = { !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked },
                            read = { requested ->
                                reads += requested
                                val receipt = checkNotNull(inbox.findAlert(target, owner.homeId, owner.profileId, requested.value))
                                val text = if (receipt.deliveryId == deliveredId) exactText else otherText
                                val page = CanonicalTranscriptPage(listOf(CanonicalTranscriptMessage(
                                    TranscriptRole.Activity, text, false, receipt.deliveryId
                                )), null, false)
                                ScheduledInboxAlertView.verify(requested, access, access, OpenedScheduledInboxAlert(owner, receipt, page))
                            },
                            viewCurrent = { it.current(target.apiScope, access) },
                            continueConversation = { continuations.incrementAndGet() },
                            close = {}
                        )
                    }
                }
            }
            compose.waitUntil(10_000) { compose.onAllNodesWithText(exactText).fetchSemanticsNodes().size == 1 }
            compose.onNodeWithText(exactText).assertIsDisplayed()
            compose.onNodeWithText(otherText).assertDoesNotExist()
            compose.onNodeWithTag("scheduled-inbox-alert-continue").assertIsEnabled()
            assertEquals(1, received.size)
            assertEquals(listOf(exactKey), reads.toList())
            assertEquals(0, continuations.get())
            runBlocking {
                assertFalse(checkNotNull(inbox.find(owner, deliveredId)).seen)
                assertFalse(checkNotNull(inbox.find(owner, otherId)).seen)
            }
        } finally {
            try {
                shell("input keyevent KEYCODE_WAKEUP")
                shell("wm dismiss-keyguard")
                instrumentation.runOnMainSync {
                    activity.removeOnNewIntentListener(observeTap)
                    showWhileLocked(activity, false)
                }
            } finally {
                key?.let { ScheduledInboxAlert.cancel(app, it) }
                notificationIntent?.cancel()
                runBlocking {
                    app.preferences.connection(demoValue = previous.demo)
                    app.preferences.patchUserSettings(previous, enabled)
                }
                if (previousChannel == null) notifications.deleteNotificationChannel(BackgroundChecks.CHANNEL)
                else notifications.createNotificationChannel(previousChannel)
                database.close()
            }
        }
    }

    @Test fun approvalNotificationWaitsForUnlockBeforeReadingOrOpeningItsReview() {
        TodayLiveApprovalUiTest.GatewayFixture().use { fixture ->
            val activity = compose.activity
            val app = activity.application as HermesApplication
            val keyguard = app.getSystemService(KeyguardManager::class.java)
            val power = app.getSystemService(PowerManager::class.java)
            val notifications = app.getSystemService(NotificationManager::class.java)
            val previousChannel = notifications.getNotificationChannel(BackgroundChecks.CHANNEL)
            val vm = ViewModelProvider(activity)[HermesViewModel::class.java]
            val management = ViewModelProvider(activity)[ManagementViewModel::class.java]
            val previous = runBlocking { app.preferences.flow.first() }
            val enabled = previous.copy(notifications = true, monitorRuns = false, chinese = false, pinyin = false)
            val received = CopyOnWriteArrayList<Pair<ApprovalAlertKey, Boolean>>()
            val observer = Consumer<Intent> { intent ->
                ApprovalAlert.read(intent)?.let { received += it.key to keyguard.isKeyguardLocked }
            }
            val alertStatus = "approval-alert-status"
            val openReview = "canonical-open-review"
            var notificationTag: String? = null
            var openIntent: PendingIntent? = null

            fun pendingReads() = fixture.calls.count { it["method"] == JsonPrimitive("approval.pending") }
            fun isPresent(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
            fun lock() {
                shell("input keyevent KEYCODE_SLEEP")
                awaitDevice { !power.isInteractive }
                shell("input keyevent KEYCODE_WAKEUP")
                awaitDevice { power.isInteractive && keyguard.isKeyguardLocked && resumed(activity) }
            }
            fun unlock() {
                shell("wm dismiss-keyguard")
                awaitDevice { !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked && resumed(activity) }
            }
            fun awaitExactAlert() {
                val expected = Words.ApprovalAlertText.localized(enabled)
                compose.waitUntil(15_000) {
                    compose.onAllNodes(hasTestTag(alertStatus) and hasText(expected))
                        .fetchSemanticsNodes().size == 1
                }
                compose.onNodeWithTag("approval-alert-action").assertIsEnabled()
            }

            try {
                compose.waitUntil(15_000) {
                    vm.preferences.value.demo && vm.connectionStatus.value == "demo" &&
                        !vm.connecting.value && !vm.busy.value && !vm.jobBusy.value && !vm.controlBusy.value
                }
                val token = credentials.uniqueToken("approval-keyguard")
                val address = fixture.address
                compose.runOnUiThread { vm.configure(address, token, true) }
                compose.waitUntil(15_000) { !vm.connecting.value && vm.connectionStatus.value == "connected" }
                val scope = vm.profileScope.value
                app.credentials.saveManagement(scope, buildJsonObject {
                    put("url", fixture.dashboard)
                    put("profile", "default")
                    put("debugHttp", true)
                    put("tokens", fixture.tokens.json())
                })
                compose.restoreFixtureManagement(management, scope)
                compose.waitUntil(15_000) { management.state.value.signedIn }
                compose.onNodeWithTag("today-live-approval-verify").performScrollTo().performClick()
                compose.waitUntil(15_000) { isPresent("today-live-approval-list") }

                val home = "/fixture/default"
                val owner = CanonicalFeedOwner(
                    ManagementTarget(scope, fixture.dashboard, "default", "password · today-owner"),
                    checkNotNull(PluginHome.project(JsonPrimitive(home))).identity(), home,
                    "today-runtime-fixture", "desktop", 4
                )
                val request = SharedApproval("desktop-request", 3, "fixture read", "Read fixture", setOf("once", "deny"))
                val key = ApprovalAlertKey.from(owner, request)
                val tag = "approval:" + key.value
                notificationTag = tag
                runBlocking {
                    app.preferences.patchUserSettings(enabled, previous)
                    ApprovalAlert.post(app, owner, request) { true }
                }
                compose.waitUntil(15_000) { notifications.activeNotifications.any { it.tag == tag } }
                val posted = notifications.activeNotifications.single { it.tag == tag }.notification
                val pending = checkNotNull(posted.contentIntent)
                openIntent = pending
                if (Build.VERSION.SDK_INT >= 31) assertTrue(pending.isImmutable)
                assertEquals(Notification.VISIBILITY_PRIVATE, posted.visibility)
                val public = checkNotNull(posted.publicVersion)
                assertNull(public.contentIntent)
                for (version in listOf(posted, public)) {
                    assertEquals(Words.ApprovalAlertText.localized(enabled),
                        version.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
                    assertTrue(version.actions.isNullOrEmpty())
                }

                compose.runOnUiThread {
                    activity.addOnNewIntentListener(observer)
                    showWhileLocked(activity, true)
                }
                lock()
                compose.waitForIdle()
                val beforeTap = pendingReads()
                pending.send()
                awaitDevice { received.isNotEmpty() }
                assertEquals(listOf(key to true), received.toList())
                // Observe across the visibility check rather than assuming Android delayed delivery.
                repeat(2) {
                    compose.onNodeWithTag(alertStatus).assertDoesNotExist()
                    compose.onNodeWithTag(openReview).assertDoesNotExist()
                    assertTrue(keyguard.isKeyguardLocked && resumed(activity))
                    assertEquals(beforeTap, pendingReads())
                    runBlocking { delay(300) }
                }

                unlock()
                awaitExactAlert()
                assertTrue(pendingReads() > beforeTap)
                compose.onNodeWithTag("approval-alert-action").performClick()
                compose.waitUntil(15_000) { isPresent(openReview) }
                assertEquals(owner.sessionId, management.canonicalViewer.state.value.review?.approval?.row?.sessionId)
                compose.onNodeWithTag(openReview).performScrollToNode(hasText(request.id))
                compose.onNodeWithText(request.id).assertIsDisplayed()

                val beforeRelock = pendingReads()
                lock()
                compose.waitUntil(10_000) { !isPresent(openReview) && !isPresent(alertStatus) }
                assertTrue(keyguard.isKeyguardLocked && resumed(activity))
                runBlocking { delay(350) }
                assertEquals(beforeRelock, pendingReads())
                unlock()
                awaitExactAlert()
                assertTrue(pendingReads() > beforeRelock)
                compose.onNodeWithTag(openReview).assertDoesNotExist()
                assertEquals(listOf(key to true), received.toList())
                assertTrue(fixture.calls.none { it["method"] == JsonPrimitive("approval.respond") })
            } finally {
                try {
                    shell("input keyevent KEYCODE_WAKEUP")
                    shell("wm dismiss-keyguard")
                    instrumentation.runOnMainSync {
                        activity.removeOnNewIntentListener(observer)
                        showWhileLocked(activity, false)
                    }
                    compose.waitUntil(15_000) { !vm.connecting.value && !vm.controlBusy.value }
                    compose.runOnUiThread { vm.forgetServer() }
                    compose.waitUntil(15_000) { vm.preferences.value.demo && !vm.connecting.value }
                } finally {
                    notificationTag?.let { notifications.cancel(it, 0) }
                    openIntent?.cancel()
                    runBlocking { app.preferences.patchUserSettings(previous, enabled) }
                    if (previousChannel == null) notifications.deleteNotificationChannel(BackgroundChecks.CHANNEL)
                    else notifications.createNotificationChannel(previousChannel)
                }
            }
        }
    }

    private fun resumed(activity: MainActivity): Boolean {
        var resumed = false
        instrumentation.runOnMainSync { resumed = activity.lifecycle.currentState == Lifecycle.State.RESUMED }
        return resumed
    }

    private fun awaitDevice(condition: () -> Boolean) = runBlocking {
        withTimeout(10_000) { while (!condition()) delay(25) }
    }

    @Suppress("DEPRECATION")
    private fun showWhileLocked(activity: MainActivity, enabled: Boolean) {
        if (Build.VERSION.SDK_INT >= 27) activity.setShowWhenLocked(enabled)
        else if (enabled) activity.window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
    }

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes() }
    }
}
