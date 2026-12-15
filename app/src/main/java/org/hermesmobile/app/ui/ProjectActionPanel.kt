package org.hermesmobile.app.ui

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import org.hermesmobile.app.data.ProjectActionExecution
import org.hermesmobile.app.data.ProjectActionReceipt
import org.hermesmobile.app.data.ProjectActionReview
import org.hermesmobile.app.network.ConfirmedChoice

private enum class ActionWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Read("Check project approval", "查看项目审批", "Chákàn xiàngmù shěnpī"),
    ReadReceipt("Check project receipt", "查看项目回执", "Chákàn xiàngmù huízhí"),
    Review("Review project change", "审阅项目更改", "Shěnyuè xiàngmù gēnggǎi"),
    Account("Profile and account", "配置与帐户", "Pèizhì yǔ zhànghù"),
    ChatId("Chat ID", "对话标识", "Duìhuà biāozhì"),
    ActionId("Action ID", "操作标识", "Cāozuò biāozhì"),
    ExecutionId("Execution ID", "执行标识", "Zhíxíng biāozhì"),
    Checked("I checked the task, worker and workspace.", "我已核对任务、工作节点与工作区。", "Wǒ yǐ héduì rènwù, gōngzuò jiédiǎn yǔ gōngzuòqū."),
    Once("Hermes recorded Allow once.", "Hermes 已记录仅允许一次。", "Hermes yǐ jìlù jǐn yǔnxǔ yí cì."),
    Denied("Hermes recorded Deny.", "Hermes 已记录拒绝。", "Hermes yǐ jìlù jùjué."),
    Unknown("Worker outcome unconfirmed.", "工作节点的结果尚未确认。", "Gōngzuò jiédiǎn de jiéguǒ shàng wèi quèrèn."),
    NotStarted("Work did not start.", "任务未启动。", "Rènwù wèi qǐdòng."),
    Completed("Worker completed the task.", "工作节点已完成任务。", "Gōngzuò jiédiǎn yǐ wánchéng rènwù."),
    Failed("Worker reported a failure.", "工作节点报告失败。", "Gōngzuò jiédiǎn bàogào shībài."),
    NothingPending("No project change awaits approval for this run.", "本次运行没有待审批的项目更改。", "Běn cì yùnxíng méiyǒu dài shěnpī de xiàngmù gēnggǎi."),
    Unavailable("Reconnect to this live chat to check project approvals.", "请重新连接此实时对话以查看项目审批。", "Qǐng chóngxīn liánjiē cǐ shíshí duìhuà yǐ chákàn xiàngmù shěnpī."),
    Expired("Review expired. Check the request again.", "审阅已过期，请重新查看请求。", "Shěnyuè yǐ guòqī, qǐng chóngxīn chákàn qǐngqiú."),
    Uncertain("Decision unconfirmed. Checking the receipt will never resend your choice.", "决定尚未确认。查看回执不会重新发送你的选择。", "Juédìng shàng wèi quèrèn. Chákàn huízhí bú huì chóngxīn fāsòng nǐ de xuǎnzé."),
    Previous("Could not refresh. Showing the last confirmed receipt.", "刷新失败。当前显示上次确认的回执。", "Shuāxīn shībài. Dāngqián xiǎnshì shàng cì quèrèn de huízhí."),
    InvalidJournal("Cannot verify the saved decision. Check this run in Hermes before proceeding.", "无法核实已保存的决定。请先在 Hermes 中查看本次运行。", "Wúfǎ héshí yǐ bǎocún de juédìng. Qǐng xiān zài Hermes zhōng chákàn běn cì yùnxíng.")
}

/** Placed inside the private activity view. Only an explicit tap requests a review or a receipt. */
@Composable
internal fun ProjectActionPanel(
    view: ProjectActionState,
    enabled: Boolean,
    onRead: () -> Unit,
    onDecide: (ProjectActionReview, ConfirmedChoice) -> Unit,
    onDismiss: () -> Unit
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val reserved = view.actionId
    val receipt = view.receipt?.takeIf { it.binding == view.binding && it.actionId == reserved }
    val status = when {
        view.status == ProjectActionStatus.InvalidJournal ||
            (view.receipt != null && receipt == null) -> ActionWords.InvalidJournal
        !enabled -> ActionWords.Unavailable
        view.status == ProjectActionStatus.Expired -> ActionWords.Expired
        view.status == ProjectActionStatus.Unavailable -> ActionWords.Unavailable
        view.status == ProjectActionStatus.Uncertain && receipt?.confirmed == true -> ActionWords.Previous
        reserved != null && receipt?.confirmed != true -> ActionWords.Uncertain
        view.status == ProjectActionStatus.Uncertain -> ActionWords.Uncertain
        view.status == ProjectActionStatus.NothingPending -> ActionWords.NothingPending
        else -> null
    }
    val canRead = enabled && status != ActionWords.InvalidJournal && !view.busy && view.review == null
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton({
            if (canRead && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) onRead()
        }, Modifier.fillMaxWidth().testTag("project-action-read"), enabled = canRead) {
            Text(label(if (reserved != null) ActionWords.ReadReceipt else ActionWords.Read))
        }
        if (view.busy) QuietProgress()
        else if (status != null) Text(label(status), Modifier.testTag("project-action-status")
            .semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
        if (enabled && reserved != null && status != ActionWords.InvalidJournal) {
            ActionField(ActionWords.ActionId, reserved)
            if (receipt != null && receipt.confirmed) RecordedAction(receipt)
        }
    }
    val review = view.review ?: return
    val valid = enabled && review.binding == view.binding && reserved == null && status == null && !view.busy
    key(review) { ActionReviewDialog(review, lifecycle, valid, onDecide, onDismiss) }
}

@Composable
private fun RecordedAction(receipt: ProjectActionReceipt) {
    val decision = when (receipt.decision) {
        ConfirmedChoice.Once -> ActionWords.Once
        ConfirmedChoice.Deny -> ActionWords.Denied
        null -> return
    }
    Text(label(decision), Modifier.testTag("project-action-choice"))
    val outcome = when (receipt.execution) {
        ProjectActionExecution.Unknown -> ActionWords.Unknown
        ProjectActionExecution.NotStarted -> ActionWords.NotStarted
        ProjectActionExecution.Completed -> ActionWords.Completed
        ProjectActionExecution.Failed -> ActionWords.Failed
    }
    Text(label(outcome), Modifier.testTag("project-action-outcome"))
    receipt.executionId?.let { ActionField(ActionWords.ExecutionId, it) }
}

@Composable
private fun ActionField(word: LocalizedText, value: String) {
    Column {
        Text(label(word), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ActionReviewDialog(
    review: ProjectActionReview,
    lifecycle: Lifecycle,
    valid: Boolean,
    onDecide: (ProjectActionReview, ConfirmedChoice) -> Unit,
    onDismiss: () -> Unit
) {
    val dismiss by rememberUpdatedState(onDismiss)
    var closed by remember { mutableStateOf(false) }
    var checked by remember { mutableStateOf(false) }
    fun current() = valid && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        review.isCurrent(SystemClock.elapsedRealtime())
    fun close() {
        if (closed) return
        closed = true
        dismiss()
    }
    fun choose(choice: ConfirmedChoice) {
        if (!checked || closed) return
        if (!current()) return close()
        closed = true
        onDecide(review, choice)
    }
    if (closed) return
    if (!current()) {
        LaunchedEffect(Unit) { close() }
        return
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) close()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(review) {
        delay((review.expiresAtMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
        close()
    }
    Dialog(onDismissRequest = ::close, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(shape = MaterialTheme.shapes.extraLarge, tonalElevation = 6.dp) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp)
                    .testTag("project-action-review"),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(label(ActionWords.Review), style = MaterialTheme.typography.titleMedium)
                val owner = review.binding.owner
                ActionField(Words.ServerUrl, owner.target.url)
                ActionField(ActionWords.Account, owner.target.profile + "\n" + owner.target.actor)
                ActionField(ActionWords.ChatId, owner.sessionId)
                ActionField(Words.TodayApprovalRunId, review.binding.admission.id)
                ActionField(Words.TodayApprovalGeneration, review.binding.execution.generation.toString())
                ActionField(ActionWords.ActionId, review.actionId)
                HorizontalDivider()
                val scope = review.scope
                Text(label(Words.HostCronRunOnceWrites), color = MaterialTheme.colorScheme.error)
                ActionField(Words.HostProjectId, checkNotNull(scope.project))
                ActionField(Words.HostCronRunOnceWorkspace, scope.workspace)
                ActionField(Words.HostCronRunOnceBranch, checkNotNull(scope.branch))
                ActionField(Words.HostCronRunOnceCommit, checkNotNull(scope.commit))
                ActionField(Words.HostCronRunOnceWorker, scope.worker + "\n" + scope.workerInstance)
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Box(Modifier.padding(12.dp)) { ActionField(Words.HostCronRunOnceTask, scope.task) }
                }
                Row(Modifier.fillMaxWidth().testTag("project-action-check")
                    .toggleable(checked, role = Role.Checkbox) { checked = it },
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked, onCheckedChange = null)
                    Spacer(Modifier.width(10.dp))
                    Text(label(ActionWords.Checked))
                }
                Button({ choose(ConfirmedChoice.Once) }, Modifier.fillMaxWidth().testTag("project-action-once"),
                    enabled = checked) { Text(label(Words.AllowOnce)) }
                OutlinedButton({ choose(ConfirmedChoice.Deny) }, Modifier.fillMaxWidth().testTag("project-action-deny"),
                    enabled = checked) { Text(label(Words.Deny)) }
                TextButton(::close, Modifier.fillMaxWidth().testTag("project-action-cancel")) {
                    Text(label(Words.Cancel))
                }
            }
        }
    }
}
