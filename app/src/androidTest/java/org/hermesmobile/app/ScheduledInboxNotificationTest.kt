package org.hermesmobile.app

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.service.notification.StatusBarNotification
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.hermesmobile.app.background.BackgroundChecks
import org.hermesmobile.app.background.ScheduledInboxAlert
import org.hermesmobile.app.background.ScheduledInboxAlertKey
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.data.CanonicalInboxDao
import org.hermesmobile.app.data.CanonicalInboxPage
import org.hermesmobile.app.data.CanonicalSessionsRepository
import org.hermesmobile.app.data.HermesDatabase
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.data.ScheduledInboxConsent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class ScheduledInboxNotificationTest {
    @Test fun pendingNoticePostsOnlyGenericContentAndOneExactIntentUntilRevoked() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as HermesApplication
        val manager = app.getSystemService(NotificationManager::class.java)
        val previousChannel = manager.getNotificationChannel(BackgroundChecks.CHANNEL)
        val previous = app.preferences.flow.first()
        val enabled = previous.copy(notifications = true, monitorRuns = false, chinese = false, pinyin = false)
        val owner = CanonicalFeedOwner(
            ManagementTarget("a".repeat(64), "https://fixture.invalid/dashboard/", "fixture", "fixture · actor"),
            "b".repeat(64), "fixture-profile", "fixture-runtime", "notification-fixture-${UUID.randomUUID()}", 1
        )
        if (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        val db = Room.inMemoryDatabaseBuilder(app, HermesDatabase::class.java).build()
        try {
            val inbox = db.canonicalInbox()
            suspend fun enroll(scope: CanonicalFeedOwner) =
                checkNotNull(inbox.applyPage(scope, null, null, CanonicalInboxPage("prior", 0, emptyList()))).let { first ->
                    val baseline = checkNotNull(inbox.applyPage(scope, first, "prior", CanonicalInboxPage("prior", 0, emptyList())))
                    baseline to checkNotNull(inbox.subscribe(scope, baseline, null))
                }
            val (baseline, consent) = enroll(owner)
            val other = owner.copy(sessionId = "notification-fixture-other-${UUID.randomUUID()}")
            val (otherBaseline, otherConsent) = enroll(other)
            val checkpoint = checkNotNull(inbox.applyPage(owner, baseline, "prior",
                CanonicalInboxPage("next", 2, listOf("c".repeat(64), "d".repeat(64))), consent))
            checkNotNull(inbox.applyPage(other, otherBaseline, "prior",
                CanonicalInboxPage("other", 1, listOf("c".repeat(64))), otherConsent))
            val (pending, inFlight) = inbox.pendingAlerts(owner)
            val otherPending = inbox.pendingAlerts(other).single()
            val key = checkNotNull(ScheduledInboxAlertKey.parse(pending.noticeId))
            val inFlightKey = checkNotNull(ScheduledInboxAlertKey.parse(inFlight.noticeId))
            val otherKey = checkNotNull(ScheduledInboxAlertKey.parse(otherPending.noticeId))
            val repository = CanonicalSessionsRepository(db.dao(), CompletableDeferred(Unit), inbox,
                withdrawInboxAlerts = { ScheduledInboxAlert.withdraw(app, it) })
            fun notices(forKey: ScheduledInboxAlertKey = key): List<StatusBarNotification> =
                manager.activeNotifications.filter { it.tag == forKey.notificationTag }
            suspend fun current() = inbox.isCurrentAlert(owner, pending)
            var exactIntent: PendingIntent? = null
            try {
                app.preferences.patchUserSettings(enabled, previous)
                app.preferences.connection(demoValue = false)
                assertFalse(ScheduledInboxAlert.post(app, key) { false })
                assertTrue(notices().isEmpty())

                assertTrue(ScheduledInboxAlert.post(app, key, ::current))
                withTimeout(5_000) { while (notices().isEmpty()) delay(25) }
                val first = notices().single()
                assertEquals(ScheduledInboxAlert.NotificationId, first.id)
                val privateNotice = first.notification
                val publicNotice = checkNotNull(privateNotice.publicVersion)
                assertEquals(Notification.VISIBILITY_PRIVATE, privateNotice.visibility)
                assertEquals(Notification.VISIBILITY_PUBLIC, publicNotice.visibility)
                for (version in listOf(privateNotice, publicNotice)) {
                    assertEquals(app.getString(R.string.app_name), version.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
                    assertEquals("New scheduled message", version.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
                    assertTrue(version.actions.isNullOrEmpty())
                }
                assertNull(publicNotice.contentIntent)
                assertTrue(privateNotice.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
                assertEquals(0, privateNotice.flags and Notification.FLAG_AUTO_CANCEL)
                assertEquals(0, privateNotice.flags and Notification.FLAG_ONGOING_EVENT)

                val route = Intent(app, MainActivity::class.java).setAction(ScheduledInboxAlert.Action)
                    .setData(Uri.parse(ScheduledInboxAlert.uri(key)))
                exactIntent = checkNotNull(PendingIntent.getActivity(app, 0, route,
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE))
                assertEquals(exactIntent, privateNotice.contentIntent)
                if (Build.VERSION.SDK_INT >= 31) assertTrue(exactIntent.isImmutable)

                assertTrue(ScheduledInboxAlert.post(app, key, ::current))
                assertEquals(first.key, notices().single().key)
                assertEquals(exactIntent, notices().single().notification.contentIntent)

                assertTrue(inbox.markAlertPosted(owner, pending))
                assertTrue(ScheduledInboxAlert.post(app, inFlightKey) { inbox.isCurrentAlert(owner, inFlight) })
                assertTrue(ScheduledInboxAlert.post(app, otherKey) { inbox.isCurrentAlert(other, otherPending) })
                withTimeout(5_000) {
                    while (notices(inFlightKey).isEmpty() || notices(otherKey).isEmpty()) delay(25)
                }
                val revoked = repository.setScheduledInboxAlerts(owner, ScheduledInboxConsent(checkpoint, consent), false)
                assertFalse(revoked.enabled)
                withTimeout(5_000) {
                    while (notices().isNotEmpty() || notices(inFlightKey).isNotEmpty()) delay(25)
                }
                assertFalse(ScheduledInboxAlert.post(app, key, ::current))
                assertTrue(notices().isEmpty())
                assertEquals(1, notices(otherKey).size)
                assertEquals(otherConsent, inbox.subscription(other))
                assertEquals(2, inbox.unreadCount(owner).first())
                assertEquals(1, inbox.unreadCount(other).first())
            } finally {
                for (fixtureKey in listOf(key, inFlightKey, otherKey)) ScheduledInboxAlert.cancel(app, fixtureKey)
                exactIntent?.cancel()
                app.preferences.connection(demoValue = previous.demo)
                app.preferences.patchUserSettings(previous, enabled)
                if (previousChannel == null) manager.deleteNotificationChannel(BackgroundChecks.CHANNEL)
                else manager.createNotificationChannel(previousChannel)
            }
        } finally {
            db.close()
        }
    }

    @Test fun markingExactDeliveryReadWithdrawsPostedAndRacingAlerts() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as HermesApplication
        val manager = app.getSystemService(NotificationManager::class.java)
        val previousChannel = manager.getNotificationChannel(BackgroundChecks.CHANNEL)
        val previous = app.preferences.flow.first()
        val enabled = previous.copy(notifications = true, monitorRuns = false)
        val owner = CanonicalFeedOwner(
            ManagementTarget("a".repeat(64), "https://fixture.invalid/dashboard/", "fixture", "fixture · actor"),
            "b".repeat(64), "fixture-profile", "fixture-runtime", "read-fixture-${UUID.randomUUID()}", 1
        )
        if (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        val db = Room.inMemoryDatabaseBuilder(app, HermesDatabase::class.java).build()
        val keys = mutableListOf<ScheduledInboxAlertKey>()
        try {
            app.preferences.patchUserSettings(enabled, previous)
            app.preferences.connection(demoValue = false)
            val inbox = db.canonicalInbox()
            val first = checkNotNull(inbox.applyPage(owner, null, null, CanonicalInboxPage("prior", 0, emptyList())))
            val baseline = checkNotNull(inbox.applyPage(owner, first, "prior", CanonicalInboxPage("prior", 0, emptyList())))
            val consent = checkNotNull(inbox.subscribe(owner, baseline, null))
            checkNotNull(inbox.applyPage(owner, baseline, "prior",
                CanonicalInboxPage("next", 3, listOf("c".repeat(64), "d".repeat(64), "e".repeat(64))), consent))
            val (posted, racing, other) = inbox.pendingAlerts(owner)
            keys += listOf(posted, racing, other).map { checkNotNull(ScheduledInboxAlertKey.parse(it.noticeId)) }
            val (postedKey, racingKey, otherKey) = keys
            fun visible(key: ScheduledInboxAlertKey): Boolean = manager.activeNotifications.any {
                it.id == ScheduledInboxAlert.NotificationId && it.tag == key.notificationTag
            }
            val repository = CanonicalSessionsRepository(db.dao(), CompletableDeferred(Unit), inbox,
                withdrawInboxAlerts = { ScheduledInboxAlert.withdraw(app, it) })
            assertTrue(ScheduledInboxAlert.post(app, postedKey) { inbox.isCurrentAlert(owner, posted) })
            assertTrue(inbox.markAlertPosted(owner, posted))
            assertTrue(ScheduledInboxAlert.post(app, otherKey) { inbox.isCurrentAlert(owner, other) })
            withTimeout(5_000) { while (!visible(postedKey) || !visible(otherKey)) delay(25) }

            assertEquals(2, repository.markScheduledDeliverySeen(owner, posted.deliveryId))
            withTimeout(5_000) { while (visible(postedKey)) delay(25) }
            assertTrue(visible(otherKey))

            val finalCheck = CompletableDeferred<Unit>()
            val finishPost = CompletableDeferred<Unit>()
            var checks = 0
            val publisher = async {
                ScheduledInboxAlert.post(app, racingKey) {
                    val current = inbox.isCurrentAlert(owner, racing)
                    if (++checks == 2) {
                        assertTrue(current)
                        finalCheck.complete(Unit)
                        finishPost.await()
                    }
                    current
                }
            }
            try {
                withTimeout(5_000) { finalCheck.await() }
                val markRead = async { repository.markScheduledDeliverySeen(owner, racing.deliveryId) }
                withTimeout(5_000) { inbox.unreadCount(owner).first { it == 1 } }
                assertFalse(markRead.isCompleted)
                finishPost.complete(Unit)
                assertTrue(withTimeout(5_000) { publisher.await() })
                assertEquals(1, withTimeout(5_000) { markRead.await() })
                withTimeout(5_000) { while (visible(racingKey)) delay(25) }
                assertTrue(visible(otherKey))
                assertFalse(ScheduledInboxAlert.post(app, racingKey) { inbox.isCurrentAlert(owner, racing) })
                assertEquals(consent, inbox.subscription(owner))
                assertEquals(1, repository.markScheduledDeliverySeen(owner, racing.deliveryId))
            } finally {
                finishPost.complete(Unit)
            }
        } finally {
            for (key in keys) ScheduledInboxAlert.cancel(app, key)
            db.close()
            app.preferences.connection(demoValue = previous.demo)
            app.preferences.patchUserSettings(previous, enabled)
            if (previousChannel == null) manager.deleteNotificationChannel(BackgroundChecks.CHANNEL)
            else manager.createNotificationChannel(previousChannel)
        }
    }

    @Test fun startupWithdrawsOnlyRetiredAlertsAfterInterruptedCleanup() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as HermesApplication
        val manager = app.getSystemService(NotificationManager::class.java)
        val previousChannel = manager.getNotificationChannel(BackgroundChecks.CHANNEL)
        val previous = app.preferences.flow.first()
        val enabled = previous.copy(notifications = true, monitorRuns = false)
        val fixture = UUID.randomUUID().toString()
        val databaseName = "scheduled-notice-restore-$fixture"
        val retired = CanonicalFeedOwner(
            ManagementTarget("a".repeat(64), "https://fixture.invalid/dashboard/", "fixture", "fixture · actor"),
            "b".repeat(64), "fixture-profile", "fixture-runtime", "$fixture-retired", 1
        )
        val read = retired.copy(sessionId = "$fixture-read")
        val otherChat = retired.copy(sessionId = "$fixture-other")
        // The other profile owns the same session ID, so a session-only match would cancel too much.
        val otherProfile = retired.copy(profileId = "fixture-other-profile")
        val owners = listOf(retired, read, otherChat, otherProfile)
        val keys = mutableMapOf<CanonicalFeedOwner, ScheduledInboxAlertKey>()
        val unrelatedTag = "approval:${"f".repeat(64)}.1"
        val unrelatedId = ScheduledInboxAlert.NotificationId
        val differentId = unrelatedId + 1

        fun hasNotice(tag: String, id: Int = ScheduledInboxAlert.NotificationId) =
            manager.activeNotifications.any { it.tag == tag && it.id == id }

        suspend fun withDatabase(block: suspend (CanonicalInboxDao) -> Unit) {
            val db = Room.databaseBuilder(app, HermesDatabase::class.java, databaseName).build()
            try {
                block(db.canonicalInbox())
            } finally {
                db.close()
            }
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }

        try {
            app.preferences.patchUserSettings(enabled, previous)
            app.preferences.connection(demoValue = false)
            withDatabase { inbox ->
                for (owner in owners) {
                    val first = checkNotNull(inbox.applyPage(owner, null, null,
                        CanonicalInboxPage("prior", 0, emptyList())))
                    val baseline = checkNotNull(inbox.applyPage(owner, first, "prior",
                        CanonicalInboxPage("prior", 0, emptyList())))
                    val consent = checkNotNull(inbox.subscribe(owner, baseline, null))
                    checkNotNull(inbox.applyPage(owner, baseline, "prior",
                        CanonicalInboxPage("next", 1, listOf("c".repeat(64))), consent))
                    val notice = inbox.pendingAlerts(owner).single()
                    val key = checkNotNull(ScheduledInboxAlertKey.parse(notice.noticeId))
                    keys[owner] = key
                    assertTrue(ScheduledInboxAlert.post(app, key) { inbox.isCurrentAlert(owner, notice) })
                    if (owner == retired) assertTrue(inbox.markAlertPosted(owner, notice))
                }

                val unrelated = Notification.Builder(app, BackgroundChecks.CHANNEL)
                    .setSmallIcon(R.drawable.ic_notification).build()
                manager.notify(unrelatedTag, unrelatedId, unrelated)
                manager.notify(keys.getValue(retired).notificationTag, differentId, unrelated)
                withTimeout(5_000) {
                    while (keys.values.any { !hasNotice(it.notificationTag) } ||
                        !hasNotice(unrelatedTag, unrelatedId) ||
                        !hasNotice(keys.getValue(retired).notificationTag, differentId)
                    ) delay(25)
                }

                // Persist withdrawal without its Android callback, as if the process died here.
                val consent = checkNotNull(inbox.subscription(retired))
                val withdrawn = checkNotNull(inbox.revoke(retired, consent))
                assertFalse(withdrawn.subscription.enabled)
                assertEquals(listOf(keys.getValue(retired).value), withdrawn.noticeIds)
                val delivered = checkNotNull(inbox.find(read, "c".repeat(64)))
                assertEquals(keys.getValue(read).value, inbox.markSeen(read, delivered)?.noticeId)
            }

            val retiredTag = keys.getValue(retired).notificationTag
            val readTag = keys.getValue(read).notificationTag
            assertTrue(hasNotice(retiredTag))
            assertTrue(hasNotice(readTag))
            withDatabase { reopened ->
                assertFalse(checkNotNull(reopened.subscription(retired)).enabled)
                ScheduledInboxAlert.reconcileWithdrawals(app) { reopened }
                withTimeout(5_000) { while (hasNotice(retiredTag) || hasNotice(readTag)) delay(25) }
                assertTrue(checkNotNull(reopened.subscription(read)).enabled)
                assertTrue(hasNotice(keys.getValue(otherChat).notificationTag))
                assertTrue(hasNotice(keys.getValue(otherProfile).notificationTag))
                assertTrue(hasNotice(unrelatedTag, unrelatedId))
                assertTrue(hasNotice(retiredTag, differentId))
                for (owner in owners) assertEquals(if (owner == read) 0 else 1, reopened.unreadCount(owner).first())
            }
        } finally {
            for (key in keys.values) ScheduledInboxAlert.cancel(app, key)
            keys[retired]?.let { manager.cancel(it.notificationTag, differentId) }
            manager.cancel(unrelatedTag, unrelatedId)
            app.preferences.connection(demoValue = previous.demo)
            app.preferences.patchUserSettings(previous, enabled)
            app.deleteDatabase(databaseName)
            if (previousChannel == null) manager.deleteNotificationChannel(BackgroundChecks.CHANNEL)
            else manager.createNotificationChannel(previousChannel)
        }
    }
}
