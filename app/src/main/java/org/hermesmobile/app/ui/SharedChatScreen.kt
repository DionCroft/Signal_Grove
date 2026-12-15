package org.hermesmobile.app.ui

import android.os.SystemClock
import android.text.format.DateUtils
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date
import kotlinx.coroutines.delay
import org.hermesmobile.app.data.Conversation
import org.hermesmobile.app.network.SharedAdmissionEventKind
import org.hermesmobile.app.network.SharedAdmissionHealthSource
import org.hermesmobile.app.network.SharedAdmissionTool
import org.hermesmobile.app.network.ConfirmedChoice
import org.hermesmobile.app.network.SharedApproval
import org.hermesmobile.app.network.SharedChatProtocol
import org.hermesmobile.app.network.SharedPromptStatus

@Composable internal fun SharedChatEntry(
    chat: Conversation,
    management: ManagementViewModel = viewModel(),
    close: (refreshHistory: Boolean) -> Unit
) {
    val s by management.state.collectAsStateWithLifecycle()
    val generation by management.reviewGeneration.collectAsStateWithLifecycle()
    LaunchedEffect(chat.scope) { management.bind(chat.scope) }
    val selection = management.sharedChatSelection(chat.scope, chat.remoteId)
        ?.takeIf { it.contextGeneration == generation }
    key(chat.key) {
        SharedChatContinuation(selection, { management.canonicalViewer }, s.busy,
            s.signedIn && s.profile.isNotBlank(), s.error, { management.refreshSharedChatAccess(chat.scope) }, close)
    }
}

@Composable
internal fun SharedChatContinuation(
    selection: CanonicalViewerSelection?,
    controller: () -> CanonicalViewerController,
    busy: Boolean,
    signedIn: Boolean,
    problem: Words?,
    verify: () -> Unit,
    close: (refreshHistory: Boolean) -> Unit
) {
    var original by remember { mutableStateOf<CanonicalViewerSelection?>(null) }
    var retired by remember { mutableStateOf(false) }
    // The history row supplies a session ID. Keep this open review bound to its first verified authority.
    val differentAuthority = selection != null && original?.let {
        it.target != selection.target || it.home != selection.home || it.sessionId != selection.sessionId
    } == true
    SideEffect {
        if (original == null && selection != null) original = selection
        if (differentAuthority) retired = true
    }
    val reviewChanged = retired || differentAuthority
    if (selection != null && !reviewChanged) {
        CanonicalSessionsDialog(controller(), available = true, pending = false,
            selection = selection, continuing = true) { close(true) }
    } else {
        AlertDialog(onDismissRequest = { close(false) }, title = { Text(label(Words.SharedChatOpen)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (reviewChanged) {
                        Text(label(Words.ManagementReviewChanged))
                    } else {
                        if (busy) QuietProgress()
                        Text(label(if (signedIn) Words.ManagementVerify else Words.SharedChatSignIn))
                        problem?.let { Text(label(it), color = MaterialTheme.colorScheme.error) }
                        if (signedIn) {
                            TextButton(verify, enabled = !busy,
                                modifier = Modifier.heightIn(min = 48.dp).testTag("shared-chat-verify")) { Text(label(Words.Refresh)) }
                        }
                    }
                }
            },
            confirmButton = { TextButton({ close(false) }) { Text(label(Words.Close)) } })
    }
}

@Composable internal fun SharedChatComposer(s: SharedChatState, controller: SharedChatController) {
    if (s.queueHeld) Text(label(SharedSendWords.QueueHeld))
    OutlinedTextField(s.draft, controller::edit, Modifier.fillMaxWidth().testTag("shared-chat-draft"),
        enabled = !s.busy && s.pending == null, maxLines = 3,
        placeholder = { Text(label(Words.SharedChatPrompt)) },
        trailingIcon = {
            IconButton(controller::send, enabled = !s.queueHeld && s.questions.isEmpty() && !s.busy && s.pending == null && SharedChatProtocol.validPrompt(s.draft),
                modifier = Modifier.testTag("shared-chat-send")) {
                Icon(Icons.AutoMirrored.Outlined.Send, label(Words.Send))
            }
        })
}

@Composable
private fun SharedChatElapsed(s: SharedChatState, timing: SharedChatTiming) {
    var now by remember(timing) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(timing) {
        if (timing.endedAt == null) {
            while (true) {
                now = System.currentTimeMillis()
                delay(1_000)
            }
        }
    }
    val seconds = NumberFormat.getIntegerInstance().format(timing.elapsedAt(now) / 1_000)
    Text(label(SharedSendWords.Elapsed).replace("{seconds}", seconds), Modifier.testTag("shared-chat-elapsed"),
        style = MaterialTheme.typography.labelMedium)
    if (s.confirmationDelayed(now)) {
        Text(label(SharedSendWords.ConfirmationDelayed), Modifier.testTag("shared-chat-awaiting-slow")
            .semantics { liveRegion = LiveRegionMode.Polite })
    }
}

@Composable
private fun SharedChatRequestFeedback(s: SharedChatState) {
    if (s.busy) QuietProgress()
    s.status?.let {
        Text(label(it), Modifier.testTag("shared-chat-status").semantics { liveRegion = LiveRegionMode.Polite })
    }
    s.timing?.let { SharedChatElapsed(s, it) }
}

@Composable
private fun SharedChatRecordedActivity(s: SharedChatState, controller: SharedChatController) {
    val activity = s.activity ?: return
    val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    if (!activity.originatedHere) {
        val observed = when (activity.status) {
            SharedPromptStatus.Queued -> SharedActivityWords.ReceiptQueued
            SharedPromptStatus.Started -> SharedActivityWords.ReceiptClaimed
            SharedPromptStatus.Unknown -> SharedActivityWords.ReceiptUnknown
            SharedPromptStatus.Terminal -> SharedActivityWords.ReceiptFinal
            null -> null
        }
        if (observed != null) Text(label(observed))
        activity.recordedTiming?.let { SharedChatRecordedElapsed(it, activity.status) }
    }
    for (event in activity.events.takeLast(4)) {
        val stage = when (event.kind) {
            SharedAdmissionEventKind.Admitted -> SharedActivityWords.Admitted
            SharedAdmissionEventKind.Claimed -> SharedActivityWords.Claimed
            SharedAdmissionEventKind.Unknown -> SharedActivityWords.Unknown
            SharedAdmissionEventKind.Terminal -> SharedActivityWords.FinalRecorded
            SharedAdmissionEventKind.ToolStarted -> when (event.toolStep?.tool) {
                SharedAdmissionTool.ReadFile -> SharedActivityWords.ReadFileStarted
                SharedAdmissionTool.SearchFiles -> SharedActivityWords.SearchFilesStarted
                null -> continue
            }
            SharedAdmissionEventKind.ToolCompleted -> when (event.toolStep?.tool) {
                SharedAdmissionTool.ReadFile -> SharedActivityWords.ReadFileReturned
                SharedAdmissionTool.SearchFiles -> SharedActivityWords.SearchFilesReturned
                null -> continue
            }
        }
        val description = label(stage).replace("{time}", time.format(Date(event.recordedAtMs)))
        val toolId = when (stage) {
            SharedActivityWords.ReadFileStarted, SharedActivityWords.ReadFileReturned -> "read_file"
            SharedActivityWords.SearchFilesStarted, SharedActivityWords.SearchFilesReturned -> "search_files"
            else -> null
        }
        Text(toolId?.let { "$it · $description" } ?: description,
            Modifier.testTag("shared-chat-activity-stage"), style = MaterialTheme.typography.labelMedium)
    }
    activity.health?.let { SharedChatRunHealth(it, time) }
    activity.checkedAt?.let {
        Text(label(SharedActivityWords.LastChecked).replace("{time}", time.format(Date(it))),
            Modifier.testTag("shared-chat-activity-checked"), style = MaterialTheme.typography.labelMedium)
        if (activity.events.isEmpty() && !activity.unavailable) Text(label(SharedActivityWords.Empty))
    }
    if (activity.unavailable) Text(label(SharedActivityWords.Unavailable))
    if (s.available) {
        TextButton({ controller.checkActivity(activity) },
            modifier = Modifier.heightIn(min = 48.dp).testTag("shared-chat-activity-check"),
            enabled = !s.busy && !s.checking && !activity.reading) {
            Text(label(if (activity.reading) SharedActivityWords.Checking else SharedActivityWords.Check))
        }
    }
}

@Composable
private fun SharedChatRecordedElapsed(timing: SharedChatTiming, status: SharedPromptStatus?) {
    val live = status == SharedPromptStatus.Queued || status == SharedPromptStatus.Started
    val word = when {
        live && timing.endedAt == null -> SharedActivityWords.ElapsedInHermes
        status == SharedPromptStatus.Terminal && timing.endedAt?.let { it >= timing.startedAt } == true ->
            SharedActivityWords.RecordedDuration
        else -> return
    }
    val wallClock = remember(timing) { System.currentTimeMillis() }
    if (live && wallClock < timing.startedAt) return
    val initialElapsed = timing.elapsedAt(wallClock)
    var elapsed by remember(timing) { mutableLongStateOf(initialElapsed) }
    if (live) {
        LaunchedEffect(timing) {
            val observedAt = SystemClock.elapsedRealtime()
            while (true) {
                delay(1_000)
                elapsed = initialElapsed + (SystemClock.elapsedRealtime() - observedAt)
            }
        }
    }
    Text(label(word).replace("{duration}", DateUtils.formatElapsedTime(elapsed / 1_000)),
        Modifier.testTag("shared-chat-recorded-elapsed"), style = MaterialTheme.typography.labelMedium)
}

@Composable
private fun SharedChatRunHealth(health: SharedChatHealthView, time: DateFormat) {
    var stale by remember(health) { mutableStateOf(health.freshForMs(SystemClock.elapsedRealtime()) == 0L) }
    LaunchedEffect(health) {
        delay(health.freshForMs(SystemClock.elapsedRealtime()))
        stale = true
    }
    val sample = health.sample
    val message = when (sample.source) {
        SharedAdmissionHealthSource.ProviderOutput ->
            if (stale) SharedActivityWords.ProviderQuiet else SharedActivityWords.ProviderOutput
        SharedAdmissionHealthSource.WorkerControl ->
            if (stale) SharedActivityWords.WorkerHeartbeatLate else SharedActivityWords.WorkerResponsive
        SharedAdmissionHealthSource.ExternalProviderOutput ->
            if (stale) SharedActivityWords.ExternalProviderQuiet else SharedActivityWords.ExternalProviderOutput
        SharedAdmissionHealthSource.ExternalWorkerControl ->
            if (stale) SharedActivityWords.ExternalWorkerHeartbeatLate else SharedActivityWords.ExternalWorkerResponsive
    }
    Text(label(message).replace("{device}", sample.device.orEmpty()).replace("{time}", time.format(Date(sample.observedAtMs))),
        Modifier.testTag("shared-chat-run-health").semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.labelMedium)
    if (!stale) sample.recoveredAtMs?.let { recovered ->
        val recovery = when (sample.source) {
            SharedAdmissionHealthSource.ProviderOutput -> SharedActivityWords.ProviderResumed
            SharedAdmissionHealthSource.WorkerControl -> SharedActivityWords.WorkerRecovered
            SharedAdmissionHealthSource.ExternalProviderOutput -> SharedActivityWords.ExternalProviderResumed
            SharedAdmissionHealthSource.ExternalWorkerControl -> SharedActivityWords.ExternalWorkerRecovered
        }
        Text(label(recovery).replace("{device}", sample.device.orEmpty()).replace("{time}", time.format(Date(recovered))),
            Modifier.testTag("shared-chat-run-recovered"), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable internal fun SharedChatStatus(
    s: SharedChatState, controller: SharedChatController, showApprovalIdentity: Boolean = false,
    approvalMayPresent: () -> Boolean = { true }, showApprovalActions: Boolean = true
) {
    var review by remember { mutableStateOf<SharedApproval?>(null) }
    val decisions = s.recordedDecisions()
    val covered = s.recoveredDecision(decisions)
    val feedback = if (covered != null && s.status == covered.status) s.copy(status = null) else s
    var unknownReview by remember(s.pending) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val localActivity = s.activity?.originatedHere == true
        if (s.timing != null || localActivity) {
            HermesCard(Modifier.testTag("shared-chat-request-activity")) {
                SharedChatRequestFeedback(feedback)
                if (localActivity) SharedChatRecordedActivity(s, controller)
            }
        } else {
            SharedChatRequestFeedback(feedback)
        }
        if (s.activity?.originatedHere == false) {
            HermesCard(Modifier.testTag("shared-chat-observed-activity")) {
                SharedChatRecordedActivity(s, controller)
            }
        }
        val local = s.unsavedReply
        if (local != null) {
            Text(label(ReplyStorageWords.Caution), Modifier.testTag("shared-reply-storage-warning"),
                color = MaterialTheme.colorScheme.error)
            if (local.text.isNotBlank()) {
                Text(label(ReplyStorageWords.Temporary), style = MaterialTheme.typography.labelMedium)
                SelectionContainer { Text(local.text, Modifier.testTag("shared-temporary-reply")) }
                if (local.truncated) Text(label(Words.ViewerPreviewLimited))
            }
        } else {
            if (s.reply.isNotBlank()) SelectionContainer { Text(s.reply, Modifier.testTag("shared-chat-reply")) }
            if (s.replyTruncated) Text(label(Words.ViewerPreviewLimited))
        }
        s.pending?.takeIf { s.available }?.let { pending ->
            if (pending.admissionId == null || s.status == Words.SharedPromptUnknown || s.status == Words.SharedReceiptUnavailable) {
                TextButton({ controller.checkPending(pending) }, enabled = !s.busy && !s.checking) {
                    Text(label(Words.SharedCheckOriginalMessage))
                }
            }
        }
        s.pending?.takeIf { s.available && it.admissionId == null }?.let { pending ->
            TextButton({ unknownReview = true }, enabled = !s.busy) { Text(label(Words.SharedReviewUnknown)) }
            if (unknownReview) AlertDialog(onDismissRequest = { unknownReview = false },
                title = { Text(label(Words.SharedPromptUnknown)) },
                confirmButton = {
                    TextButton({ unknownReview = false; controller.reviewedUnknown(pending) }, enabled = !s.busy) {
                        Text(label(Words.SharedReviewUnknown))
                    }
                }, dismissButton = { TextButton({ unknownReview = false }) { Text(label(Words.Cancel)) } })
        }
        if (decisions.isNotEmpty()) {
            Column(Modifier.testTag("shared-confirmed-decisions"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(label(DecisionWords.Recorded), style = MaterialTheme.typography.titleSmall)
                for (entry in decisions) {
                    val choice = when (entry.choice) {
                        ConfirmedChoice.Once -> Words.AllowOnce
                        ConfirmedChoice.Deny -> Words.Deny
                    }
                    Text(label(choice) + " · " + entry.requestId)
                }
                Text(label(DecisionWords.Execution), style = MaterialTheme.typography.bodySmall)
            }
        }
        s.decision?.takeIf { s.available && covered == null }?.let { receipt ->
            Column(Modifier.testTag("shared-decision-receipt"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(label(Words.TodayApprovalRequestId) + " · " + receipt.requestId)
                Text(label(Words.TodayApprovalGeneration) + " · " + receipt.generation)
                if (s.status != receipt.status) Text(label(receipt.status),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (receipt.status == Words.SharedApprovalUnknown || receipt.status == DecisionWords.Closed)
                    Text(label(DecisionWords.Inspect))
                Text(label(DecisionWords.Execution), style = MaterialTheme.typography.bodySmall)
            }
        }
        if (showApprovalActions) ChatQuestions(s, controller, approvalMayPresent)
        if (showApprovalActions) for (approval in s.approvals) {
            TextButton({ if (approvalMayPresent() && controller.decisionOwner(approval) != null) review = approval },
                enabled = !s.busy && controller.decisionOwner(approval) != null, modifier = Modifier.heightIn(min = 48.dp)
                .testTag("shared-chat-approval-" + approval.id)) {
                Text(label(Words.SharedApprovalReview) + " · " + approval.id.take(80),
                    maxLines = 3, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
        }
    }
    review?.let { approval ->
        val owner = controller.decisionOwner(approval)
        if (owner == null || !approvalMayPresent()) {
            LaunchedEffect(approval) { review = null }
            return@let
        }
        AlertDialog(onDismissRequest = { review = null }, title = { Text(label(Words.Approval)) },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            text = {
                SelectionContainer {
                    Column(Modifier.heightIn(max = 350.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (showApprovalIdentity) {
                            Text(label(Words.TodayApprovalRequestId))
                            Text(approval.id, Modifier.testTag("shared-reviewed-request"))
                            Text(label(Words.TodayApprovalGeneration))
                            Text(approval.generation.toString(), Modifier.testTag("shared-reviewed-generation"))
                        }
                        if (approval.description.isNotBlank()) Text(approval.description)
                        if (approval.command.isNotBlank() && approval.command != approval.description) Text(approval.command)
                        if (!showApprovalIdentity) {
                            Text(label(Words.TodayApprovalRequestId) + " · " + approval.id)
                            Text(label(Words.TodayApprovalGeneration) + " · " + approval.generation)
                        }
                        HorizontalDivider()
                        Text(owner.target.profile + " · " + owner.target.actor, Modifier.testTag("shared-decision-profile"))
                        Text(owner.sessionId, Modifier.testTag("shared-decision-conversation"))
                        Text(label(DecisionWords.Scope))
                        Text(label(DecisionWords.NoWorker), style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                if ("once" in approval.choices) TextButton({
                    if (approvalMayPresent()) {
                        review = null
                        controller.decide(approval, "once", approvalMayPresent)
                    }
                },
                    enabled = !s.busy, modifier = Modifier.testTag("shared-approval-once")) { Text(label(Words.AllowOnce)) }
            },
            dismissButton = {
                Row {
                    TextButton({ review = null }) { Text(label(Words.Cancel)) }
                    if ("deny" in approval.choices) TextButton({
                        if (approvalMayPresent()) {
                            review = null
                            controller.decide(approval, "deny", approvalMayPresent)
                        }
                    },
                        enabled = !s.busy, modifier = Modifier.testTag("shared-approval-deny")) { Text(label(Words.Deny)) }
                }
            })
    }
}
