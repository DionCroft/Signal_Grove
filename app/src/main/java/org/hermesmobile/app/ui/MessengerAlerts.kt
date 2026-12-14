package org.hermesmobile.app.ui

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.util.Consumer
import androidx.core.content.edit
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import org.hermesmobile.app.background.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

internal enum class AlertWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Inbox("Alerts and approvals", "通知和审批", "Tōngzhī hé shěnpī"),
    Privacy("Alerts hide message text. Start each monitor here. After a restart, check its status and start it again if needed.",
        "通知会隐藏消息内容。请分别启动监控，重启后检查状态并按需重新启动。",
        "Tōngzhī huì yǐncáng xiāoxi nèiróng. Qǐng fēnbié qǐdòng jiānkòng, chóngqǐ hòu jiǎnchá zhuàngtài bìng àn xū chóngxīn qǐdòng."),
    Quiet("Quiet hours on this phone", "本机免打扰时间", "Běnjī miǎn dǎrǎo shíjiān"),
    From("From", "开始", "Kāishǐ"),
    Until("Until", "结束", "Jiéshù"),
    Mute("Mute this chat on this phone", "在本机静音此对话", "Zài běnjī jìngyīn cǐ duìhuà"),
    Details("Quiet hours and mute silence new message and approval alerts. Requests can expire while silenced.",
        "免打扰和静音会暂停新消息和审批通知。请求仍可能过期。",
        "Miǎn dǎrǎo hé jìngyīn huì zàntíng xīn xiāoxi hé shěnpī tōngzhī. Qǐngqiú réng kěnéng guòqī."),
    NoInbox("This server has no private inbox for this chat.", "此服务器未为该对话提供私人收件箱。", "Cǐ fúwùqì wèi wèi gāi duìhuà tígōng sīrén shōujiànxiāng.")
}

@Composable
internal fun MessengerAlertSettings(vm: HermesViewModel) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton({ open = true }, Modifier.fillMaxWidth().testTag("messenger-alert-settings")) {
        Text(label(AlertWords.Inbox))
    }
    if (!open) return
    val prefs = LocalContext.current.alertPrefs()
    var quiet by remember { mutableStateOf(prefs.getBoolean("quiet", false)) }
    var start by remember { mutableIntStateOf(prefs.getInt("start", 22)) }
    var end by remember { mutableIntStateOf(prefs.getInt("end", 7)) }
    AlertDialog(onDismissRequest = { open = false }, title = { Text(label(AlertWords.Inbox)) },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(label(AlertWords.Quiet), Modifier.weight(1f))
                    Switch(quiet, { quiet = it; prefs.edit { putBoolean("quiet", it) } })
                }
                if (quiet) Row {
                    HourPicker(AlertWords.From, start, end) { start = it; prefs.edit { putInt("start", it) } }
                    HourPicker(AlertWords.Until, end, start) { end = it; prefs.edit { putInt("end", it) } }
                }
                Text(label(AlertWords.Details))
                BackgroundSettings(vm) { open = false }
            }
        }, confirmButton = { TextButton({ open = false }) { Text(label(Words.Close)) } })
}

@Composable
private fun HourPicker(title: AlertWords, hour: Int, exclude: Int, change: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton({ open = true }) { Text(label(title) + " %02d:00".format(hour)) }
        DropdownMenu(open, { open = false }) {
            for (value in 0..23) if (value != exclude) DropdownMenuItem(
                text = { Text("%02d:00".format(value)) }, onClick = { change(value); open = false })
        }
    }
}

@Composable
internal fun ChatAlertControls(owner: CanonicalViewerSelection, inbox: CanonicalScheduledInboxRead?,
    controller: CanonicalViewerController, notice: LocalizedText, workspace: @Composable () -> Unit) {
    val prefs = LocalContext.current.alertPrefs()
    val id = remember(owner) { muteKey(owner.target, owner.home, owner.sessionId) }
    var muted by remember(id) { mutableStateOf(prefs.getBoolean(id, false)) }
    var open by remember(id) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label(notice), Modifier.weight(1f).testTag("messenger-status"), style = MaterialTheme.typography.bodySmall)
        workspace()
        TextButton({ open = true }, Modifier.testTag("messenger-thread-alerts")) {
            if ((inbox?.unreadCount ?: 0) > 0) Text(inbox?.unreadCount.toString())
            Icon(Icons.Outlined.Notifications, label(AlertWords.Inbox))
        }
    }
    if (!open) return
    AlertDialog(onDismissRequest = { open = false }, title = { Text(label(AlertWords.Inbox)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(label(AlertWords.Mute), Modifier.weight(1f))
                    Switch(muted, { muted = it; prefs.edit { putBoolean(id, it) } })
                }
                Text(label(AlertWords.Details))
                if (inbox == null) Text(label(AlertWords.NoInbox)) else {
                    val status = inbox.status
                    if (status != null) Text(label(ScheduledInboxWords.Unread).replace("{count}", inbox.unreadCount.toString()))
                    Text(label(when {
                        inbox.busy -> ScheduledInboxWords.Updating
                        inbox.problem != null -> inbox.problem
                        status?.caughtUp == true -> ScheduledInboxWords.CaughtUp
                        status != null -> ScheduledInboxWords.More
                        else -> ScheduledInboxWords.Title
                    }))
                    TextButton(controller::refreshScheduledInbox, enabled = !inbox.busy) {
                        Text(label(ScheduledInboxWords.Refresh))
                    }
                    status?.consent?.let { consent ->
                        TextButton({ controller.setScheduledInboxAlerts(!consent.enabled) },
                            enabled = !inbox.busy && (consent.enabled || status.caughtUp)) {
                            Text(label(if (consent.enabled) ScheduledInboxWords.AlertsDisable else ScheduledInboxWords.AlertsEnable))
                        }
                    }
                }
            }
        }, confirmButton = { TextButton({ open = false }) { Text(label(Words.Close)) } })
}

// Notification URIs contain opaque hints only. The host rechecks the unlocked activity,
// exact login, live request generation and conversation before revealing private content.
@Composable
internal fun MessengerAlertRoute(ready: Boolean, show: Boolean, vm: HermesViewModel,
    management: ManagementViewModel, scope: String, connected: Boolean, busy: Boolean,
    navigate: () -> Unit, close: () -> Unit, settings: () -> Unit) {
    val activity = LocalActivity.current as? ComponentActivity ?: return
    var approvalKey by rememberSaveable { mutableStateOf<String?>(null) }
    var messageKey by rememberSaveable { mutableStateOf<String?>(null) }
    var consumed by rememberSaveable { mutableStateOf(false) }
    var resumed by remember { mutableStateOf(false) }
    var unlocked by remember { mutableStateOf(false) }
    var route by rememberSaveable { mutableIntStateOf(0) }
    val mayPresent = { activity.mayPresentPrivateNotification(activity.lifecycle) }
    LifecycleResumeEffect(key1 = activity) {
        resumed = true
        onPauseOrDispose { resumed = false; unlocked = false }
    }
    // MainActivity already owns initial and subsequent notification intents.
    // In the combined app the embedded inbox only opens by explicit navigation.
    if (org.hermesmobile.app.BuildConfig.MESSENGER) DisposableEffect(activity) {
        val listener = Consumer<Intent> { intent ->
            val request = ApprovalAlert.read(intent)?.key?.value
            val message = ScheduledInboxAlert.read(intent)?.key?.value
            if (request != null || message != null) {
                approvalKey = request
                messageKey = message
                route++
            }
        }
        if (!consumed) { consumed = true; listener.accept(activity.intent) }
        activity.addOnNewIntentListener(listener)
        onDispose { activity.removeOnNewIntentListener(listener) }
    }
    LaunchedEffect(ready, resumed, show, route) {
        if (!ready || !resumed || (!show && messageKey == null && approvalKey == null)) return@LaunchedEffect
        while (!mayPresent()) delay(250)
        unlocked = true
        if (!show) navigate()
    }
    fun clear() { approvalKey = null; messageKey = null }
    if (!show || !unlocked || !resumed || !mayPresent()) return
    androidx.activity.compose.BackHandler { clear(); close() }
    val generation by vm.todayConnectionGeneration.collectAsStateWithLifecycle()
    val formatted = remember { DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault()) }
    val approval = remember(approvalKey, route) { ApprovalAlertKey.parse(approvalKey)?.let(::ApprovalAlertOpen) }
    val message = remember(messageKey, route) { ScheduledInboxAlertKey.parse(messageKey)?.let(::ScheduledInboxAlertOpen) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).testTag("messenger-alerts"),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label(AlertWords.Inbox), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            TextButton({ clear(); close() }) { Text(label(Words.Close)) }
        }
        TextButton({ clear(); settings() }) { Text(label(Words.Settings)) }
        key(route, scope) {
            ScheduledInboxAlertHost(vm, management, message, mayPresent) {
                if (it === message) messageKey = null
            }
        }
        if (message == null) key(route, scope, "approvals") {
            TodayLiveApprovals(vm, scope, generation, connected, busy, Instant.now(), formatted,
                management, approval) { approvalKey = null }
        }
    }
}
