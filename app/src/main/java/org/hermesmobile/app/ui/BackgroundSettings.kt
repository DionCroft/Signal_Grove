package org.hermesmobile.app.ui

import android.Manifest
import android.appwidget.AppWidgetManager
import android.content.*
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.hermesmobile.app.background.*

@Composable internal fun BackgroundSettings(vm: HermesViewModel, openManagement: () -> Unit) {
    val p by vm.preferences.collectAsStateWithLifecycle()
    val context=LocalContext.current
    var access by rememberAlertDeliveryAccess { AlertDeliveryAccess.read(context) }
    var queued by remember {mutableStateOf(false)}
    val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {allowed ->
        access = AlertDeliveryAccess.read(context)
        if(allowed) vm.updatePreferences(vm.preferences.value.copy(notifications=true))
    }
    HermesCard {
        Word(Words.Notifications);Text(label(if (org.hermesmobile.app.BuildConfig.MESSENGER) AlertWords.Privacy else Words.NotificationInfo))
        Button({
            if(p.notifications) vm.updatePreferences(p.copy(notifications=false),p)
            else if(Build.VERSION.SDK_INT>=33 && !BackgroundChecks.permitted(context)) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            else if(BackgroundChecks.permitted(context)) vm.updatePreferences(p.copy(notifications=true),p)
            else access = AlertDeliveryAccess.read(context)
        }) {Text(label(if(p.notifications) Words.DisableNotifications else Words.EnableNotifications))}
        access.problem?.let { Text(label(it), Modifier.testTag("alerts-blocked")) }
        TextButton({
            try {
                context.startActivity(access.settings(context.packageName))
            } catch (_: ActivityNotFoundException) {
                context.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.fromParts("package", context.packageName, null)))
            }
        }, Modifier.testTag("alerts-settings")) {
            Text(label(if (access == AlertDeliveryAccess.ChannelBlocked) AlertAccessWords.ChannelSettings else Words.NotificationSettings))
        }
        if (!org.hermesmobile.app.BuildConfig.MESSENGER) {
        Row(Modifier.fillMaxWidth()) {Text(label(Words.MonitorRuns),Modifier.weight(1f));Switch(p.monitorRuns,{vm.updatePreferences(p.copy(monitorRuns=it),p)},enabled=p.notifications)}
        TextButton({BackgroundChecks.checkNow(context);queued=true},enabled=p.notifications && access == AlertDeliveryAccess.Ready) {Text(label(Words.CheckNow))}
        if(queued) Text(label(Words.CheckQueued))
        }
    }
    HermesCard {
        val monitor by ApprovalMonitorService.status.collectAsStateWithLifecycle()
        val running = ApprovalMonitorService.running(monitor)
        Word(Words.ApprovalMonitorTitle)
        Text(label(Words.ApprovalMonitorInfo))
        Text(label(access.monitorLabel(monitor, Words.ApprovalMonitorInactive, p.notifications)))
        if (monitor == Words.ApprovalMonitorSignIn || monitor == Words.ManagementExpired ||
            monitor == Words.ManagementSignInAgain) {
            TextButton(openManagement, Modifier.heightIn(min = 48.dp).testTag("approval-monitor-management")) {
                Text(label(Words.Management))
            }
        }
        TextButton(onClick = {
            if (running) ApprovalMonitorService.stop(context) else ApprovalMonitorService.start(context, p)
        }, modifier = Modifier.heightIn(min = 48.dp).testTag("approval-monitor-toggle"),
            enabled = access.canToggle(running, p)) {
            Text(label(if (running) Words.ApprovalMonitorStop else Words.ApprovalMonitorStart))
        }
    }
    HermesCard {
        val monitor by ScheduledInboxMonitorService.status.collectAsStateWithLifecycle()
        val running = ScheduledInboxMonitorService.running(monitor)
        Text(label(ScheduledInboxWords.MonitorTitle), style = MaterialTheme.typography.titleMedium)
        Text(label(ScheduledInboxWords.MonitorInfo))
        Text(label(access.monitorLabel(monitor, ScheduledInboxWords.MonitorInactive, p.notifications)))
        if (monitor == ScheduledInboxWords.MonitorSignIn || monitor == Words.ManagementExpired ||
            monitor == Words.ManagementSignInAgain) {
            TextButton(openManagement, Modifier.heightIn(min = 48.dp)) { Text(label(Words.Management)) }
        }
        TextButton(onClick = {
            if (running) ScheduledInboxMonitorService.stop(context) else ScheduledInboxMonitorService.start(context, p)
        }, modifier = Modifier.heightIn(min = 48.dp).testTag("scheduled-inbox-monitor-toggle"),
            enabled = access.canToggle(running, p)) {
            Text(label(if (running) ScheduledInboxWords.MonitorStop else ScheduledInboxWords.MonitorStart))
        }
        if (!p.notifications) Text(label(AlertAccessWords.Off))
    }
    if (org.hermesmobile.app.BuildConfig.MESSENGER) return
    HermesCard {
        Word(Words.TaskWidget);Text(label(Words.WidgetInfo))
        val manager=AppWidgetManager.getInstance(context)
        if(manager.isRequestPinAppWidgetSupported) Button({manager.requestPinAppWidget(ComponentName(context,TaskWidget::class.java),null,null)}) {Text(label(Words.AddWidget))}
    }
}
