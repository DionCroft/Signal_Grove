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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.hermesmobile.app.background.BackgroundChecks
import org.hermesmobile.app.background.ScheduledInboxAlert
import org.hermesmobile.app.background.ScheduledInboxAlertKey
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.data.CanonicalInboxPage
import org.hermesmobile.app.data.HermesDatabase
import org.hermesmobile.app.data.ManagementTarget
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
            val firstPage = checkNotNull(inbox.applyPage(owner, null, null, CanonicalInboxPage("prior", 0, emptyList())))
            val baseline = checkNotNull(inbox.applyPage(owner, firstPage, "prior", CanonicalInboxPage("prior", 0, emptyList())))
            val consent = checkNotNull(inbox.subscribe(owner, baseline, null))
            checkNotNull(inbox.applyPage(owner, baseline, "prior", CanonicalInboxPage("next", 1, listOf("c".repeat(64))), consent))
            val pending = inbox.pendingAlerts(owner).single()
            val key = checkNotNull(ScheduledInboxAlertKey.parse(pending.noticeId))
            fun notices(): List<StatusBarNotification> = manager.activeNotifications.filter { it.tag == key.notificationTag }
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

                val route = Intent(app, MainActivity::class.java).setAction(ScheduledInboxAlert.Action)
                    .setData(Uri.parse(ScheduledInboxAlert.uri(key)))
                exactIntent = checkNotNull(PendingIntent.getActivity(app, 0, route,
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE))
                assertEquals(exactIntent, privateNotice.contentIntent)
                if (Build.VERSION.SDK_INT >= 31) assertTrue(exactIntent.isImmutable)

                assertTrue(ScheduledInboxAlert.post(app, key, ::current))
                assertEquals(first.key, notices().single().key)
                assertEquals(exactIntent, notices().single().notification.contentIntent)

                checkNotNull(inbox.revoke(owner, consent))
                ScheduledInboxAlert.cancel(app, key)
                withTimeout(5_000) { while (notices().isNotEmpty()) delay(25) }
                assertFalse(ScheduledInboxAlert.post(app, key, ::current))
                assertTrue(notices().isEmpty())
            } finally {
                ScheduledInboxAlert.cancel(app, key)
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
}
