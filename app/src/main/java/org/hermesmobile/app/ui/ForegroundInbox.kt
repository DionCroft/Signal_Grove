package org.hermesmobile.app.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.hermesmobile.app.background.ScheduledInboxMonitorService
import org.hermesmobile.app.background.mayPresentPrivateNotification
import org.hermesmobile.app.data.ForegroundInboxPass
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

internal enum class InboxCatchUpWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Foreground("Inbox checked on open · background off", "打开时检查收件箱 · 后台监控已关闭",
        "Dǎkāi shí jiǎnchá shōujiànxiāng · hòutái jiānkòng yǐ guānbì"),
    Partial("Inbox check incomplete. Refresh to continue.", "收件箱检查未完成。请刷新以继续。",
        "Shōujiànxiāng jiǎnchá wèi wánchéng. Qǐng shuāxīn yǐ jìxù."),
    Checked("Last full check", "上次完整检查", "Shàng cì wánzhěng jiǎnchá")
}

internal class ForegroundInboxUi(val status: LocalizedText, val checkedAt: Long?, val refresh: (() -> Unit)?)

/** One bounded read per foreground entry, verified account, route change or deliberate refresh.
 * The existing monitor owns background delivery. This path does not post alerts or restart it.
 */
@Composable
internal fun rememberForegroundInboxCatchUp(
    vm: HermesViewModel, management: ManagementViewModel, network: MessengerNetwork, enabled: Boolean
): ForegroundInboxUi? {
    val activity = LocalActivity.current ?: return null
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val prefs by vm.preferences.collectAsStateWithLifecycle()
    val scope by vm.profileScope.collectAsStateWithLifecycle()
    val generation by vm.todayConnectionGeneration.collectAsStateWithLifecycle()
    val account by management.state.collectAsStateWithLifecycle()
    val revision by management.reviewGeneration.collectAsStateWithLifecycle()
    val monitor by ScheduledInboxMonitorService.status.collectAsStateWithLifecycle()
    if (!prefs.notifications || prefs.demo || account.apiScope != scope || !account.signedIn ||
        account.identity == null || account.profile.isBlank()) return null
    val profileKey = account.profiles.singleOrNull { it.name == account.profile }?.inboxProfileKey ?: return null
    return key(scope, profileKey, revision) {
        val subscribed by remember { management.foregroundInboxEnrolled(profileKey) }.collectAsStateWithLifecycle(false)
        if (!subscribed) null else {
            var resumed by remember { mutableStateOf(false) }
            LifecycleResumeEffect(activity) {
                resumed = true
                onPauseOrDispose { resumed = false }
            }
            val active = ScheduledInboxMonitorService.running(monitor)
            val ready = enabled && resumed && network.online && !account.busy && !active
            val latestNetwork by rememberUpdatedState(network)
            val allowed by rememberUpdatedState(ready)
            var attempt by remember { mutableIntStateOf(0) }
            var checking by remember { mutableStateOf(false) }
            var checked by remember { mutableStateOf<Long?>(null) }
            var pass by remember { mutableStateOf(ForegroundInboxPass()) }
            var status by remember { mutableStateOf<LocalizedText>(ScheduledInboxWords.MonitorInactive) }
            LaunchedEffect(ready, network, generation, attempt) {
                fun foreground() = allowed && resumed && latestNetwork == network &&
                    vm.profileScope.value == scope && vm.todayConnectionGeneration.value == generation &&
                    activity.mayPresentPrivateNotification(lifecycle)
                if (!ready) return@LaunchedEffect
                checking = true
                try {
                    // Coalesce the launch callback with Android's initial default-network report.
                    delay(400)
                    if (!foreground()) return@LaunchedEffect
                    val result = management.catchUpForegroundInbox(scope, revision, profileKey, pass, ::foreground)
                    if (!foreground() || result == null) return@LaunchedEffect
                    pass = result
                    if (result.complete) checked = System.currentTimeMillis()
                    status = if (result.complete) InboxCatchUpWords.Foreground else InboxCatchUpWords.Partial
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (foreground()) status = ScheduledInboxWords.RefreshFailed
                } finally {
                    checking = false
                }
            }
            val label = when {
                active -> monitor
                !network.online -> Words.Offline
                checking -> ScheduledInboxWords.MonitorChecking
                else -> status
            }
            ForegroundInboxUi(label, checked, if (ready && !checking) ({ attempt++ }) else null)
        }
    }
}

@Composable
internal fun ForegroundInboxStatus(view: ForegroundInboxUi?) {
    if (view == null) return
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("inbox-catch-up"),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label(view.status), style = MaterialTheme.typography.bodySmall)
            view.checkedAt?.let { checked ->
                val stamp = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)
                    .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(checked))
                Text(label(InboxCatchUpWords.Checked) + " · " + stamp, Modifier.testTag("inbox-last-check"),
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        view.refresh?.let {
            IconButton(it, Modifier.testTag("inbox-catch-up-refresh")) {
                Icon(Icons.Outlined.Refresh, label(ScheduledInboxWords.Refresh))
            }
        }
    }
}
