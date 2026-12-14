package org.hermesmobile.app.background

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.hermesmobile.app.HermesApplication
import org.hermesmobile.app.MainActivity
import org.hermesmobile.app.R
import org.hermesmobile.app.data.AppPreferences
import org.hermesmobile.app.data.CanonicalInboxDao
import org.hermesmobile.app.ui.LocalizedText
import org.hermesmobile.app.ui.localized

/** Opaque routing hint. A receiver must reauthenticate and resolve it against current enrollment. */
@JvmInline
internal value class ScheduledInboxAlertKey private constructor(val value: String) {
    val notificationTag: String get() = NotificationTagPrefix + value

    override fun toString() = "ScheduledInboxAlertKey(redacted)"

    companion object {
        internal const val Length = 64
        private const val NotificationTagPrefix = "scheduled-inbox:"

        fun parseNotificationTag(tag: String?): ScheduledInboxAlertKey? =
            tag?.takeIf { it.startsWith(NotificationTagPrefix) }
                ?.let { parse(it.substring(NotificationTagPrefix.length)) }
        private val pattern = Regex("[a-f0-9]{$Length}")

        fun parse(value: String?): ScheduledInboxAlertKey? = value
            ?.takeIf { it.length == Length && pattern.matches(it) }
            ?.let(::ScheduledInboxAlertKey)
    }
}

/** A new open rechecks the same receipt without changing its durable notification identity. */
internal class ScheduledInboxAlertOpen(val key: ScheduledInboxAlertKey)

private object ScheduledInboxAlertText : LocalizedText {
    override val en = "New scheduled message"
    override val zh = "有新的定时消息"
    override val pin = "Yǒu xīn de dìngshí xiāoxi"
}

internal object ScheduledInboxAlert {
    internal const val Action = "org.hermesmobile.app.action.OPEN_SCHEDULED_INBOX"
    internal const val NotificationId = 0
    private const val UriPrefix = "signal-grove-inbox://delivery/"
    private val publication = Mutex()

    internal fun uri(key: ScheduledInboxAlertKey): String = UriPrefix + key.value

    fun read(intent: Intent): ScheduledInboxAlertOpen? =
        read(intent.action, intent.dataString)?.let(::ScheduledInboxAlertOpen)

    internal fun read(action: String?, encodedUri: String?): ScheduledInboxAlertKey? {
        // Match the complete encoded URI, without normalizing escapes, separators or authority.
        if (action != Action || encodedUri?.length != UriPrefix.length + ScheduledInboxAlertKey.Length ||
            !encodedUri.startsWith(UriPrefix)
        ) return null
        return ScheduledInboxAlertKey.parse(encodedUri.substring(UriPrefix.length))
    }

    fun cancel(context: Context, key: ScheduledInboxAlertKey) {
        context.getSystemService(NotificationManager::class.java).cancel(key.notificationTag, NotificationId)
    }

    suspend fun withdraw(context: Context, noticeIds: List<String>) {
        if (noticeIds.isEmpty()) return
        publication.withLock {
            val manager = context.getSystemService(NotificationManager::class.java)
            for (noticeId in noticeIds) {
                val key = ScheduledInboxAlertKey.parse(noticeId) ?: continue
                manager.cancel(key.notificationTag, NotificationId)
            }
        }
    }

    /** Recover alerts that survived a process loss after a read or consent change committed. */
    suspend fun reconcileWithdrawals(context: Context, inbox: () -> CanonicalInboxDao) {
        publication.withLock {
            val manager = context.getSystemService(NotificationManager::class.java)
            val noticeIds = manager.activeNotifications.mapNotNull { notification ->
                if (notification.id != NotificationId) null
                else ScheduledInboxAlertKey.parseNotificationTag(notification.tag)?.value
            }
            if (noticeIds.isEmpty()) return@withLock
            val store = inbox()
            // Bound the number of SQLite bind parameters even if the platform retains many notices.
            for (batch in noticeIds.chunked(200)) {
                for (noticeId in store.retiredNotificationIds(batch)) {
                    val key = ScheduledInboxAlertKey.parse(noticeId) ?: continue
                    manager.cancel(key.notificationTag, NotificationId)
                }
            }
        }
    }

    /** True when Android accepts the generic alert. The caller owns durable posting receipts. */
    suspend fun post(
        app: HermesApplication,
        key: ScheduledInboxAlertKey,
        monitorCurrent: suspend () -> Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        suspend fun allowed(preferences: AppPreferences): Boolean =
            preferences.notifications && !preferences.demo && BackgroundChecks.permitted(app) && monitorCurrent()

        val preferences = app.preferences.flow.first()
        if (!allowed(preferences)) return@withContext false
        try {
            BackgroundChecks.channel(app, preferences)
            val manager = app.getSystemService(NotificationManager::class.java)
            val channel = manager.getNotificationChannel(BackgroundChecks.CHANNEL) ?: return@withContext false
            if (channel.importance == NotificationManager.IMPORTANCE_NONE) return@withContext false

            val intent = Intent(app, privateNotificationActivity()).setAction(Action).setData(Uri.parse(uri(key)))
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val open = PendingIntent.getActivity(app, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            val title = app.getString(R.string.app_name)
            val text = ScheduledInboxAlertText.localized(preferences)
            fun generic() = NotificationCompat.Builder(app, BackgroundChecks.CHANNEL)
                .setSmallIcon(R.drawable.ic_notification).setContentTitle(title).setContentText(text)
                .setLocalOnly(true)

            val public = generic().setVisibility(NotificationCompat.VISIBILITY_PUBLIC).build()
            // Opening the read-only preview does not mark this delivery read.
            val alert = generic().setContentIntent(open).setAutoCancel(false).setOnlyAlertOnce(true)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(public).build()

            publication.withLock {
                // Retiring consent must also fence a notification that has reached its final check.
                if (!allowed(app.preferences.flow.first())) return@withLock false
                currentCoroutineContext().ensureActive()
                AppNotifications.post(manager, NotificationId, alert, key.notificationTag)
                true
            }
        } catch (_: SecurityException) {
            // Notification access can change after the last permission check.
            false
        }
    }
}
