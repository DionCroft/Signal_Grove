package org.hermesmobile.app.ui

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.compose.LifecycleResumeEffect
import org.hermesmobile.app.background.BackgroundChecks
import org.hermesmobile.app.data.AppPreferences

internal enum class AlertAccessWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    ChannelBlocked("Android has blocked the channel for message and approval alerts.",
        "Android 已阻止通知渠道中的消息和审批提醒。",
        "Android yǐ zǔzhǐ tōngzhī qúdào zhōng de xiāoxi hé shěnpī tíxǐng."),
    ChannelSettings("Open alert channel settings", "打开提醒渠道设置", "Dǎkāi tíxǐng qúdào shèzhì"),
    Off("Notifications are off in Signal Grove.", "Signal Grove 已关闭通知。", "Signal Grove yǐ guānbì tōngzhī.")
}

/** Monitor notices have their own channels. Seeing one does not verify that a private alert can appear. */
internal enum class AlertDeliveryAccess(val problem: LocalizedText?) {
    Ready(null), AppBlocked(Words.PermissionNeeded), ChannelBlocked(AlertAccessWords.ChannelBlocked);

    fun canToggle(running: Boolean, prefs: AppPreferences) =
        running || (prefs.notifications && !prefs.demo && this == Ready)

    fun monitorLabel(status: LocalizedText, inactive: LocalizedText, optedIn: Boolean): LocalizedText {
        if (status == Words.PermissionNeeded) return inactive
        if (status != Words.ApprovalMonitorActive && status != ScheduledInboxWords.MonitorActive) return status
        return if (!optedIn) AlertAccessWords.Off else problem ?: status
    }

    fun settings(packageName: String): Intent = if (this == ChannelBlocked) {
        Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, BackgroundChecks.CHANNEL)
    } else {
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
    }

    companion object {
        fun resolve(permitted: Boolean, importance: Int?): AlertDeliveryAccess = when {
            !permitted -> AppBlocked
            importance == NotificationManager.IMPORTANCE_NONE -> ChannelBlocked
            // A new installation creates its channel when the owner opts in or posts the first alert.
            else -> Ready
        }

        fun read(context: Context): AlertDeliveryAccess {
            if (!BackgroundChecks.permitted(context)) return AppBlocked
            val manager = context.getSystemService(NotificationManager::class.java)
            return resolve(true, manager.getNotificationChannel(BackgroundChecks.CHANNEL)?.importance)
        }
    }
}

@Composable
internal fun rememberAlertDeliveryAccess(read: () -> AlertDeliveryAccess): MutableState<AlertDeliveryAccess> {
    val access = remember { mutableStateOf(read()) }
    val latestRead by rememberUpdatedState(read)
    LifecycleResumeEffect(Unit) {
        access.value = latestRead()
        onPauseOrDispose { }
    }
    return access
}
