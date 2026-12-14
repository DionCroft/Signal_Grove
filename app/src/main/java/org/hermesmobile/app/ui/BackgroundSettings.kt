package org.hermesmobile.app.ui

import android.Manifest
import android.appwidget.AppWidgetManager
import android.content.*
import android.os.Build
import android.provider.Settings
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
    var permissionBlocked by remember {mutableStateOf(false)}
    var queued by remember {mutableStateOf(false)}
    val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {allowed ->
        permissionBlocked=!allowed
        if(allowed) vm.updatePreferences(vm.preferences.value.copy(notifications=true))
    }
    HermesCard {
        Word(Words.Notifications);Text(label(if (org.hermesmobile.app.BuildConfig.MESSENGER) AlertWords.Privacy else Words.NotificationInfo))
        Button({
            if(p.notifications) vm.updatePreferences(p.copy(notifications=false),p)
            else if(Build.VERSION.SDK_INT>=33 && !BackgroundChecks.permitted(context)) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            else if(BackgroundChecks.permitted(context)) vm.updatePreferences(p.copy(notifications=true),p)
            else permissionBlocked=true
        }) {Text(label(if(p.notifications) Words.DisableNotifications else Words.EnableNotifications))}
        if(permissionBlocked || (p.notifications && !BackgroundChecks.permitted(context))) Text(label(Words.PermissionNeeded))
        TextButton({context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,context.packageName))}) {Text(label(Words.NotificationSettings))}
        if (!org.hermesmobile.app.BuildConfig.MESSENGER) {
        Row(Modifier.fillMaxWidth()) {Text(label(Words.MonitorRuns),Modifier.weight(1f));Switch(p.monitorRuns,{vm.updatePreferences(p.copy(monitorRuns=it),p)},enabled=p.notifications)}
        TextButton({BackgroundChecks.checkNow(context);queued=true},enabled=p.notifications && BackgroundChecks.permitted(context)) {Text(label(Words.CheckNow))}
        if(queued) Text(label(Words.CheckQueued))
        }
    }
    HermesCard {
        val monitor by ApprovalMonitorService.status.collectAsStateWithLifecycle()
        val running = ApprovalMonitorService.running(monitor)
        Word(Words.ApprovalMonitorTitle)
        Text(label(Words.ApprovalMonitorInfo))
        Text(label(monitor))
        if (monitor == Words.ApprovalMonitorSignIn || monitor == Words.ManagementExpired ||
            monitor == Words.ManagementSignInAgain) {
            TextButton(openManagement, Modifier.heightIn(min = 48.dp).testTag("approval-monitor-management")) {
                Text(label(Words.Management))
            }
        }
        TextButton(onClick = {
            if (running) ApprovalMonitorService.stop(context) else ApprovalMonitorService.start(context, p)
        }, modifier = Modifier.heightIn(min = 48.dp).testTag("approval-monitor-toggle"),
            enabled = running || (p.notifications && !p.demo && BackgroundChecks.permitted(context))) {
            Text(label(if (running) Words.ApprovalMonitorStop else Words.ApprovalMonitorStart))
        }
    }
    HermesCard {
        val monitor by ScheduledInboxMonitorService.status.collectAsStateWithLifecycle()
        val running = ScheduledInboxMonitorService.running(monitor)
        Text(label(ScheduledInboxWords.MonitorTitle), style = MaterialTheme.typography.titleMedium)
        Text(label(ScheduledInboxWords.MonitorInfo))
        Text(label(monitor))
        if (monitor == ScheduledInboxWords.MonitorSignIn || monitor == Words.ManagementExpired ||
            monitor == Words.ManagementSignInAgain) {
            TextButton(openManagement, Modifier.heightIn(min = 48.dp)) { Text(label(Words.Management)) }
        }
        TextButton(onClick = {
            if (running) ScheduledInboxMonitorService.stop(context) else ScheduledInboxMonitorService.start(context, p)
        }, modifier = Modifier.heightIn(min = 48.dp).testTag("scheduled-inbox-monitor-toggle"),
            enabled = running || (p.notifications && !p.demo && BackgroundChecks.permitted(context))) {
            Text(label(if (running) ScheduledInboxWords.MonitorStop else ScheduledInboxWords.MonitorStart))
        }
        if (!p.notifications || !BackgroundChecks.permitted(context)) Text(label(Words.PermissionNeeded))
    }
    if (org.hermesmobile.app.BuildConfig.MESSENGER) return
    HermesCard {
        Word(Words.TaskWidget);Text(label(Words.WidgetInfo))
        val manager=AppWidgetManager.getInstance(context)
        if(manager.isRequestPinAppWidgetSupported) Button({manager.requestPinAppWidget(ComponentName(context,TaskWidget::class.java),null,null)}) {Text(label(Words.AddWidget))}
    }
}
