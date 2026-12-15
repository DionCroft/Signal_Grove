package org.hermesmobile.app.ui

import android.os.SystemClock
import android.text.format.DateUtils
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.data.CanonicalWorkspaceDirectory
import org.hermesmobile.app.network.*

private enum class ActivityWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    GatewayLate("Still waiting for Hermes to accept", "仍在等待 Hermes 接收", "Réng zài děngdài Hermes jiēshōu"),
    PickupLate("Accepted · waiting for pickup", "已接收，等待处理", "Yǐ jiēshōu, děngdài chǔlǐ"),
    ProgressLate("No progress update for a minute or more", "已至少一分钟没有进度更新", "Yǐ zhìshǎo yì fēnzhōng méiyǒu jìndù gēngxīn"),
    WorkerLate("Worker heartbeat delayed", "工作端心跳延迟", "Gōngzuòduān xīntiào yánchí"),
    NoOutput("No recent model output", "模型最近没有输出", "Móxíng zuìjìn méiyǒu shūchū"),
    Recovered("Updates resumed", "已恢复更新", "Yǐ huīfù gēngxīn"),
    Earlier("Earlier recorded steps", "之前记录的步骤", "Zhīqián jìlù de bùzhòu"),
    Bound("Current conversation", "当前对话", "Dāngqián duìhuà"),
    SelectedModel("Saved chat model", "已保存的对话模型", "Yǐ bǎocún de duìhuà móxíng"),
    Heartbeat("Gateway responded", "网关已响应", "Wǎngguān yǐ xiǎngyìng"),
    LastEvent("Last recorded step", "最后记录的步骤", "Zuìhòu jìlù de bùzhòu"),
    NoEvents("Detailed activity is unavailable for this request.", "此请求暂无详细活动。", "Cǐ qǐngqiú zàn wú xiángxì huódòng."),
    Context("These details describe the chat. The request does not independently verify the execution host or project.",
        "以下是对话信息。此请求未独立验证执行主机或项目。", "Yǐxià shì duìhuà xìnxī. Cǐ qǐngqiú wèi dúlì yànzhèng zhíxíng zhǔjī huò xiàngmù."),
    Reviewed("I checked this request and its destination.", "我已核对此请求和目标。", "Wǒ yǐ héduì cǐ qǐngqiú hé mùbiāo."),
    Inspect("Check the outcome in Hermes. This phone will not repeat a decision.", "请在 Hermes 中核查结果。此手机不会重复提交决定。",
        "Qǐng zài Hermes zhōng héchá jiéguǒ. Cǐ shǒujī bù huì chóngfù tíjiāo juédìng."),
    ReceiptNote("Recording a decision does not prove that the task finished.", "已记录决定不代表任务已完成。", "Yǐ jìlù juédìng bù dàibiǎo rènwù yǐ wánchéng."),
    StorageError("Cannot protect this decision from repeat submission. Check device storage.", "无法防止重复提交。请检查设备存储空间。",
        "Wúfǎ fángzhǐ chóngfù tíjiāo. Qǐng jiǎnchá shèbèi cúnchǔ kōngjiān.")
}

private val PrivateDialog = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)

private fun SharedAdmissionEvent.stage(): LocalizedText = when (kind) {
    SharedAdmissionEventKind.Admitted -> SharedActivityWords.Admitted
    SharedAdmissionEventKind.Claimed -> SharedActivityWords.Claimed
    SharedAdmissionEventKind.Unknown -> SharedActivityWords.Unknown
    SharedAdmissionEventKind.Terminal -> SharedActivityWords.FinalRecorded
    SharedAdmissionEventKind.ToolStarted -> when (toolStep?.tool) {
        SharedAdmissionTool.ReadFile -> SharedActivityWords.ReadFileStarted
        SharedAdmissionTool.SearchFiles -> SharedActivityWords.SearchFilesStarted
        null -> Words.ViewerToolActivity
    }
    SharedAdmissionEventKind.ToolCompleted -> when (toolStep?.tool) {
        SharedAdmissionTool.ReadFile -> SharedActivityWords.ReadFileReturned
        SharedAdmissionTool.SearchFiles -> SharedActivityWords.SearchFilesReturned
        null -> Words.ViewerToolActivity
    }
}

private fun MessengerActivitySignal.summary(live: SharedChatState): LocalizedText = when (this) {
    MessengerActivitySignal.GatewayDelayed -> ActivityWords.GatewayLate
    MessengerActivitySignal.WaitingForGateway -> live.status ?: SharedSendWords.AwaitingConfirmation
    MessengerActivitySignal.WaitingForPickup -> SharedActivityWords.ReceiptQueued
    MessengerActivitySignal.PickupDelayed -> ActivityWords.PickupLate
    MessengerActivitySignal.WorkerQuiet -> ActivityWords.WorkerLate
    MessengerActivitySignal.ProviderQuiet -> ActivityWords.NoOutput
    MessengerActivitySignal.ProgressQuiet -> ActivityWords.ProgressLate
    MessengerActivitySignal.WorkerRecovered, MessengerActivitySignal.ProviderRecovered,
    MessengerActivitySignal.ProgressResumed -> ActivityWords.Recovered
    MessengerActivitySignal.Unconfirmed -> SharedActivityWords.ReceiptUnknown
    MessengerActivitySignal.Ended -> Words.HermesActivity
    MessengerActivitySignal.Active -> live.activity?.events?.lastOrNull()?.stage() ?: Words.HermesActivity
}

private fun date(value: Long) = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(value))

/** One request at a time, identified by the receipt, independent of transcript paging. */
@Composable
internal fun MessengerActivityPanel(
    live: SharedChatState,
    controller: SharedChatController,
    selected: CanonicalViewerSelection,
    viewer: CanonicalViewerState,
    online: Boolean,
    stillCurrent: () -> Boolean
) {
    val snapshot = viewer.workspaceSnapshot ?: return
    val owner = snapshot.owner
    if (!live.available || viewer.phase != CanonicalViewerPhase.Following ||
        viewer.sessionId != selected.sessionId || owner.target != selected.target ||
        owner.homeId != selected.home || owner.sessionId != selected.sessionId) return
    val activity = live.activity
    val approvals = live.approvals
    val timing = if (activity?.originatedHere == false) activity.recordedTiming else live.timing ?: activity?.recordedTiming
    val hasDecision = live.status in listOf(Words.SharedApprovalRecorded, Words.SharedApprovalUnknown, Words.SharedApprovalAlreadyResolved)
    if (timing == null && activity == null && approvals.isEmpty() && !hasDecision) return
    val id = activity?.admission?.id ?: live.pending?.admissionId
    var details by remember(owner, id, timing?.startedAt) { mutableStateOf(false) }
    var approval by remember(snapshot) { mutableStateOf<SharedApproval?>(null) }
    val running = timing?.endedAt == null && activity?.status != SharedPromptStatus.Terminal &&
        (timing != null || activity?.status == SharedPromptStatus.Started)
    var clock by remember(owner, id, timing?.startedAt) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(owner, id, timing?.startedAt, running, online) {
        while (running && online) {
            clock = SystemClock.elapsedRealtime()
            delay(1_000L)
        }
    }
    val now = System.currentTimeMillis()
    val confirmed = live.messengerSignal(now, clock)
    val point = if (running && online) live.progressPoint(confirmed) else null
    var watch by remember(owner, id) { mutableStateOf<MessengerProgressWatch?>(null) }
    LaunchedEffect(owner, id, point) {
        watch = point?.observe(watch, SystemClock.elapsedRealtime())
    }
    val signal = watch?.takeIf { it.point == point }?.signal(clock) ?: confirmed
    val step = activity?.events?.lastOrNull()
    val summary = label(signal.summary(live)).replace("{time}", step?.let { date(it.recordedAtMs) }.orEmpty())
    val elapsed = timing?.takeIf { running && now >= it.startedAt && signal != MessengerActivitySignal.Ended }
        ?.let { DateUtils.formatElapsedTime(it.elapsedAt(now) / 1_000) }
    val caption = if (approvals.isNotEmpty()) label(Words.TodayApprovalCount).replace("{count}", approvals.size.toString())
        else summary
    TextButton({
        if (approvals.size == 1 && online && stillCurrent()) approval = approvals.single()
        else details = true
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("messenger-activity")) {
        Column(Modifier.weight(1f)) {
            Text(caption, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (approvals.isEmpty() && (signal == MessengerActivitySignal.ProgressQuiet ||
                signal == MessengerActivitySignal.WorkerQuiet || signal == MessengerActivitySignal.ProviderQuiet)) {
                val lastStep = if (step == null) label(SharedActivityWords.ReceiptClaimed)
                    else label(step.stage()).replace("{time}", date(step.recordedAtMs))
                Text(lastStep,
                    Modifier.testTag("messenger-last-confirmed-step"), style = MaterialTheme.typography.labelSmall,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        elapsed?.let { Text(it, style = MaterialTheme.typography.labelMedium) }
        Icon(Icons.Outlined.ExpandMore, contentDescription = null)
    }

    if (details && approval == null) AlertDialog(
        onDismissRequest = { details = false }, properties = PrivateDialog,
        title = { Text(label(Words.HermesActivity)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 460.dp).testTag("messenger-activity-detail"),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(approvals, key = { it.id }) { request ->
                    OutlinedButton({ if (online && stillCurrent()) approval = request },
                        enabled = online && !live.busy, modifier = Modifier.fillMaxWidth()) {
                        Text(label(Words.SharedApprovalReview) + " · " + request.id)
                    }
                }
                item {
                    if (id != null) Text(label(Words.TodayApprovalRunId) + " · " + id, style = MaterialTheme.typography.labelMedium)
                    Text(summary)
                    viewer.heartbeatAt?.let { Text(label(ActivityWords.Heartbeat) + " · " + date(it)) }
                    step?.let { Text(label(ActivityWords.LastEvent) + " · " +
                        label(it.stage()).replace("{time}", date(it.recordedAtMs))) }
                    if (activity == null && live.pending?.admissionId != null) Text(label(ActivityWords.NoEvents))
                    // Preserve native health / recorded-at checks. Never repeat the reply or render
                    // raw event payloads and approval commands in a progress feed.
                    SharedChatStatus(live.copy(reply = "", replyTruncated = false, pending = null,
                        approvals = emptyList(), available = online), controller)
                    if (hasDecision) Text(label(ActivityWords.ReceiptNote))
                }
                val earlier = activity?.events.orEmpty().dropLast(4)
                if (earlier.isNotEmpty()) {
                    item { Text(label(ActivityWords.Earlier), style = MaterialTheme.typography.titleSmall) }
                    items(earlier) { event ->
                        Text(label(event.stage()).replace("{time}", date(event.recordedAtMs)),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                item { MessengerActivityContext(viewer, owner) }
            }
        },
        confirmButton = { TextButton({ details = false }) { Text(label(Words.Close)) } }
    )

    val request = approval ?: return
    if (!online || !stillCurrent() || live.approvals.none { it === request }) {
        LaunchedEffect(request) { approval = null }
        return
    }
    key(snapshot, request) {
        MessengerDecisionDialog(request, owner, selected, viewer, live, controller, stillCurrent) {
            approval = null
            details = false
        }
    }
}

@Composable
private fun MessengerActivityContext(viewer: CanonicalViewerState, owner: CanonicalFeedOwner) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label(ActivityWords.Bound), style = MaterialTheme.typography.titleSmall)
        Text(owner.target.url)
        Text(owner.target.profile + " · " + owner.target.actor)
        Text(owner.sessionId)
        viewer.inventory?.rows?.singleOrNull { it.sessionId == owner.sessionId }?.model?.let { model ->
            Text(label(ActivityWords.SelectedModel) + " · " + model)
        }
        (viewer.workspace as? CanonicalWorkspaceDirectory.Reported)?.let { dir ->
            Text(label(Words.WorkspaceDirectory))
            Text(dir.path)
        }
        viewer.verifiedWorkspace?.let { verified ->
            Text(verified.project.projectId + " · " + verified.project.device)
            Text(verified.project.root)
            Text(date(verified.observedAt))
        }
        Text(label(ActivityWords.Context), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun MessengerDecisionDialog(
    request: SharedApproval,
    owner: CanonicalFeedOwner,
    selected: CanonicalViewerSelection,
    viewer: CanonicalViewerState,
    live: SharedChatState,
    controller: SharedChatController,
    stillCurrent: () -> Boolean,
    close: () -> Unit
) {
    val context = LocalContext.current.applicationContext
    val guard = remember(context) { MessengerDecisionGuard(File(context.noBackupFilesDir, "messenger-decisions-v1")) }
    val scope = rememberCoroutineScope()
    var blocked by remember { mutableStateOf<Boolean?>(null) }
    var checked by remember { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }
    var storageFailure by remember { mutableStateOf(false) }
    val bound by rememberUpdatedState(stillCurrent)
    val lastPing by rememberUpdatedState(viewer.heartbeatAt)
    LaunchedEffect(owner, request) {
        blocked = withContext(Dispatchers.IO) { guard.blocked(owner, request) }
    }
    fun allowed(choice: String): Boolean {
        val ping = lastPing ?: return false
        return System.currentTimeMillis() - ping in 0L until MessengerWaitMs && bound() &&
            messengerApprovalCurrent(controller.state.value, request, choice, selected, owner)
    }
    fun answer(choice: String) {
        if (!checked || submitting || blocked != false || !allowed(choice)) return
        submitting = true
        scope.launch {
            val reserved = withContext(Dispatchers.IO) { guard.reserve(owner, request) }
            blocked = true
            if (!reserved) {
                storageFailure = !withContext(Dispatchers.IO) { guard.blocked(owner, request) }
                submitting = false
                return@launch
            }
            if (allowed(choice)) controller.decide(request, choice)
            close()
        }
    }
    AlertDialog(
        onDismissRequest = { if (!submitting) close() }, properties = PrivateDialog,
        title = { Text(label(Words.SharedApprovalReview)) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())
                .testTag("messenger-approval-detail"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(label(Words.TodayApprovalRequestId) + " · " + request.id)
                Text(label(Words.TodayApprovalGeneration) + " · " + request.generation)
                // The exact action appears only in the private, user-opened review.
                if (request.description.isNotBlank()) Text(request.description)
                if (request.command.isNotBlank() && request.command != request.description) Text(request.command)
                HorizontalDivider()
                MessengerActivityContext(viewer, owner)
                Text(label(ActivityWords.ReceiptNote), style = MaterialTheme.typography.bodySmall)
                when {
                    storageFailure -> Text(label(ActivityWords.StorageError))
                    blocked == true || live.status == Words.SharedApprovalUnknown -> Text(label(ActivityWords.Inspect))
                    blocked == null || submitting -> QuietProgress()
                    request.choices.none(::allowed) -> Text(label(Words.TodayApprovalCached))
                    else -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked, { checked = it }, Modifier.testTag("messenger-approval-checked"))
                        Text(label(ActivityWords.Reviewed))
                    }
                }
            }
        },
        confirmButton = {
            if ("once" in request.choices) {
                TextButton({ answer("once") }, Modifier.testTag("messenger-approval-once"),
                    enabled = checked && !submitting && blocked == false && allowed("once")) { Text(label(Words.AllowOnce)) }
            }
        },
        dismissButton = {
            TextButton(close, enabled = !submitting) { Text(label(Words.Cancel)) }
            if ("deny" in request.choices) {
                TextButton({ answer("deny") }, Modifier.testTag("messenger-approval-deny"),
                    enabled = checked && !submitting && blocked == false && allowed("deny")) { Text(label(Words.Deny)) }
            }
        }
    )
}
