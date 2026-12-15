package org.hermesmobile.app.ui

import android.net.ConnectivityManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.hermesmobile.app.background.ApprovalNetworkChanges
import org.hermesmobile.app.data.*
import java.text.DateFormat
import java.util.Date

@Composable internal fun CanonicalSessionsDialog(
    controller:CanonicalViewerController,available:Boolean,pending:Boolean,selection:CanonicalViewerSelection?=null,
    continuing: Boolean = false, approvalMayPresent: () -> Boolean = { true },
    afterDecision: (() -> Unit)? = null, close:()->Unit
) {
    val s by controller.state.collectAsStateWithLifecycle()
    val shared by controller.sharedChat.state.collectAsStateWithLifecycle()
    var workspaceDetails by remember(s.sessionId,s.workspaceObservedAt) {mutableStateOf(false)}
    var workspaceEdit by remember(s.sessionId,s.workspaceObservedAt) {mutableStateOf(false)}
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    DisposableEffect(controller,lifecycle) {
        val observer=LifecycleEventObserver {_,event->if(event==Lifecycle.Event.ON_STOP) controller.suspendForReconnect()}
        lifecycle.addObserver(observer)
        onDispose {lifecycle.removeObserver(observer);controller.close()}
    }
    LaunchedEffect(controller, selection) {
        if (selection == null) controller.load(CanonicalSessionScope.Live)
        else if (approvalMayPresent()) controller.loadSelection(selection, continuing)
    }
    val approval = selection?.approval
    val projectContinuation = continuing && approval == null && selection?.sourceProject != null
    val playbackRoutes = remember(controller) { ApprovalNetworkChanges() }
    val application = LocalContext.current.applicationContext
    var playback by remember(controller, selection) { mutableStateOf<CanonicalCompletionPlaybackRequest?>(null) }
    var playbackRoute by remember(controller, selection) { mutableLongStateOf(0L) }
    var replyVoice by remember(controller, selection) { mutableStateOf<CanonicalReplyVoiceReview?>(null) }
    var replyVoiceRoute by remember(controller, selection) { mutableLongStateOf(0L) }
    if (continuing && approval == null) {
        DisposableEffect(application, playbackRoutes) {
            val monitor = playbackRoutes.listen(application.getSystemService(ConnectivityManager::class.java))
            onDispose { monitor.close() }
        }
    }
    playback?.let { request ->
        CanonicalCompletionMediaDialog(controller, request, playbackRoutes, playbackRoute) { playback = null }
    }
    replyVoice?.let { review ->
        CanonicalReplyVoiceDialog(controller, review, playbackRoutes, replyVoiceRoute) { replyVoice = null }
    }
    val title = when {
        approval != null -> Words.SharedApprovalReview
        continuing -> Words.SharedChatOpen
        else -> Words.ViewerTitle
    }
    AlertDialog(onDismissRequest=close,title={Text(label(title))},text={
      Column {
        LazyColumn(Modifier.heightIn(max=480.dp).weight(1f, fill = false).testTag("canonical-viewer-list"),
            verticalArrangement=Arrangement.spacedBy(12.dp)) {
            item {Text(label(when {
                approval != null -> Words.TodayApprovalAttach
                continuing -> Words.SharedChatInfo
                else -> Words.ViewerBoundary
            }))}
            if(!continuing && s.phase!=CanonicalViewerPhase.Following) {
                item {TextButton({controller.load(CanonicalSessionScope.Live)},enabled=available && !s.busy,modifier=Modifier.heightIn(min=48.dp).testTag("canonical-live")) {Text(label(Words.ViewerLive))}}
                item {TextButton({controller.load(CanonicalSessionScope.Stored)},enabled=available && !s.busy,modifier=Modifier.heightIn(min=48.dp).testTag("canonical-stored")) {Text(label(Words.ViewerStored))}}
                if(!available) item {Text(label(Words.ManagementVerify))}
            }
            if(s.busy) item {QuietProgress();Text(label(Words.Loading))}
            val canReviewAgain = s.phase == CanonicalViewerPhase.Closed || s.phase == CanonicalViewerPhase.Held ||
                (s.phase == CanonicalViewerPhase.Inventory && s.review == null)
            if (continuing && selection != null && approval == null && canReviewAgain) {
                item {
                    TextButton({ controller.reconnect(selection) },
                        enabled = available && !pending,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("canonical-reconnect")) {
                        Text(label(Words.ViewerReconnect))
                    }
                }
            } else if (s.phase == CanonicalViewerPhase.Closed) {
                item { Text(label(Words.ViewerClosed)) }
            }
            if(pending) item {
                Text(label(Words.ViewerReceiptNote))
                TextButton(close,modifier=Modifier.heightIn(min=48.dp).testTag("canonical-return-receipts")) {Text(label(Words.ViewerReturnReceipts))}
            }
            s.inventory?.takeIf { !continuing && s.phase==CanonicalViewerPhase.Inventory }?.let {inventory->
                item {Text(label(if(inventory.scope==CanonicalSessionScope.Live) Words.ViewerLive else Words.ViewerStored));Text(label(Words.ViewerLimited))}
                if(inventory.rows.isEmpty()) item {Text(label(Words.ViewerEmpty))}
                items(inventory.rows,key={it.sessionId}) {row->
                    OutlinedCard(Modifier.fillMaxWidth().testTag("canonical-session-"+row.sessionId)) {
                        Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                            Text(row.title.ifBlank {row.sessionId},style=MaterialTheme.typography.titleMedium,maxLines=3,overflow=TextOverflow.Ellipsis)
                            Text(row.sessionId,style=MaterialTheme.typography.labelSmall,maxLines=2,overflow=TextOverflow.Ellipsis)
                            s.inventoryUnread[row.sessionId]?.takeIf { it > 0 }?.let { unread ->
                                Text(label(ScheduledInboxWords.Unread).replace("{count}", unread.toString()),
                                    Modifier.testTag("canonical-inventory-unread-" + row.sessionId),
                                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            }
                            TextButton({controller.review(row.sessionId)},enabled=!s.busy && !pending,modifier=Modifier.heightIn(min=48.dp).testTag("canonical-review-"+row.sessionId)) {Text(label(Words.ViewerReview))}
                        }
                    }
                }
            }
            if(s.sessionId.isNotBlank() && s.phase in setOf(CanonicalViewerPhase.Following,CanonicalViewerPhase.Held)) {
                item {
                    Text(s.title.ifBlank {s.sessionId}, style = MaterialTheme.typography.titleMedium)
                    SelectionContainer { Text(s.sessionId) }
                    if (!continuing) Text(label(Words.ViewerSnapshotNote))
                    if (continuing && approval == null && selection != null) {
                        Text(label(Words.ManagementProfile))
                        Text(selection.target.profile, Modifier.testTag("canonical-profile"))
                        selection.sourceProject?.let { project ->
                            Text(label(Words.ViewerOpenedFromProject))
                            Text(project.name, Modifier.testTag("canonical-source-project"))
                        }
                    }
                }
                if(s.phase==CanonicalViewerPhase.Following) item {Text(label(Words.ViewerFollowing),modifier=Modifier.testTag("canonical-following"))}
                s.lastSyncedAt?.let { time ->
                    item {
                        Text(label(Words.ViewerLastSync).replace("{time}",
                            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(time))),
                            modifier = Modifier.testTag("canonical-last-sync"))
                    }
                }
                if (projectContinuation && s.phase == CanonicalViewerPhase.Following) {
                    item(key = "verified-project-workspace") {
                        s.verifiedWorkspace?.let { verified ->
                            Text(label(Words.ViewerVerifiedWorkspace).replace("{time}",
                                DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                                    .format(Date(verified.observedAt))),
                                Modifier.testTag("canonical-verified-workspace"))
                            Text(verified.project.device + " · " + verified.project.projectId)
                            SelectionContainer {
                                Text(verified.project.root, Modifier.testTag("canonical-verified-root"))
                            }
                        }
                        TextButton(controller::reviewProjectFiles, enabled = !s.workspaceChanging && !s.projectReading,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("canonical-project-files")) {
                            Text(label(when {
                                s.projectReading -> Words.Loading
                                s.verifiedWorkspace == null -> Words.ViewerVerifyWorkspace
                                else -> Words.ViewerFilesBrowse
                            }))
                        }
                    }
                }
                if (continuing) {
                    item(key = "shared-status") {
                        SharedChatStatus(shared, controller.sharedChat, approval != null, approvalMayPresent)
                    }
                    if (shared.activity?.completedReply == true && controller.reviewReplyVoice() != null) {
                        item(key = "reply-voice") {
                            TextButton(
                                onClick = {
                                    controller.reviewReplyVoice()?.let { review ->
                                        replyVoiceRoute = playbackRoutes.current
                                        replyVoice = review
                                    }
                                },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("canonical-reply-voice")
                            ) { Text(label(ReplyVoiceWords.Title)) }
                        }
                    }
                    if (s.phase == CanonicalViewerPhase.Following && !shared.available) {
                        item { Text(label(Words.SharedChatUnavailable)) }
                    }
                }
                if (continuing && approval == null) {
                    val transcript = s.transcript
                    val inbox = s.scheduledInbox
                    if (inbox != null) item(key = "scheduled-inbox") {
                        Text(label(ScheduledInboxWords.Title), style = MaterialTheme.typography.titleMedium)
                        if (inbox.status != null) {
                            Text(label(ScheduledInboxWords.Unread).replace("{count}", inbox.unreadCount.toString()),
                                Modifier.testTag("canonical-scheduled-inbox-unread"))
                        }
                        val feedback: LocalizedText? = when {
                            inbox.busy -> ScheduledInboxWords.Updating
                            inbox.problem != null -> inbox.problem
                            inbox.status?.caughtUp == true -> ScheduledInboxWords.CaughtUp
                            inbox.status != null -> ScheduledInboxWords.More
                            else -> null
                        }
                        if (feedback != null) Text(label(feedback),
                            Modifier.testTag("canonical-scheduled-inbox-status")
                                .semantics { liveRegion = LiveRegionMode.Polite })
                        TextButton(controller::refreshScheduledInbox, enabled = !inbox.busy,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("canonical-scheduled-inbox-refresh")) {
                            Text(label(ScheduledInboxWords.Refresh))
                        }
                        inbox.status?.let { status ->
                            status.consent?.let { consent ->
                                Text(label(if (consent.enabled) ScheduledInboxWords.AlertsEnabled
                                    else ScheduledInboxWords.AlertsDisabled))
                                TextButton({ controller.setScheduledInboxAlerts(!consent.enabled) },
                                    enabled = !inbox.busy && (consent.enabled || status.caughtUp),
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("canonical-scheduled-inbox-alerts")) {
                                    Text(label(if (consent.enabled) ScheduledInboxWords.AlertsDisable
                                        else ScheduledInboxWords.AlertsEnable))
                                }
                            }
                        }
                    }
                    val canRead = s.phase == CanonicalViewerPhase.Following && !transcript.reading &&
                        transcript.problem != Words.ViewerTranscriptUnsupported
                    item(key = "saved-transcript") {
                        Text(label(if (transcript.older) Words.ViewerTranscriptEarlier else Words.ViewerTranscriptTitle),
                            style = MaterialTheme.typography.titleMedium)
                        if (transcript.reading) QuietProgress()
                        transcript.problem?.let { Text(label(it)) }
                        if (transcript.returnedToLatest) Text(label(Words.ViewerTranscriptReset))
                        TextButton({ controller.readTranscript() }, enabled = canRead,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("canonical-transcript-latest")) {
                            Text(label(if (transcript.older) Words.ViewerTranscriptLatest else Words.Refresh))
                        }
                        if (transcript.page?.nextCursor != null) {
                            TextButton({ controller.readTranscript(older = true) }, enabled = canRead,
                                modifier = Modifier.heightIn(min = 48.dp).testTag("canonical-transcript-older")) {
                                Text(label(Words.ViewerTranscriptLoadEarlier))
                            }
                        }
                        if (transcript.page?.messages?.isEmpty() == true)
                            Text(label(Words.ViewerTranscriptEmpty))
                    }
                    itemsIndexed(transcript.page?.messages.orEmpty(), key = { index, message ->
                        message.deliveryId?.let { "scheduled:$it" } ?: "transcript:$index"
                    }) { _, message ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            val author = when (message.role) {
                                TranscriptRole.User -> label(Words.ViewerTranscriptYou)
                                TranscriptRole.Assistant -> "Hermes"
                                TranscriptRole.Activity -> label(Words.HermesActivity)
                            }
                            Text(author, style = MaterialTheme.typography.labelMedium)
                            SelectionContainer { Text(message.text) }
                            CanonicalTranscriptAttachments(message)
                            message.completionMedia.forEach { offer ->
                                CanonicalCompletionMediaButton(offer, enabled = playback == null && canRead) {
                                    controller.reviewCompletionPlayback(offer)?.let {
                                        playbackRoute = playbackRoutes.current
                                        playback = it
                                    }
                                }
                            }
                            if (message.truncated) Text(label(Words.ViewerPreviewLimited))
                            if (inbox != null && message.role == TranscriptRole.Activity && message.deliveryId != null) {
                                if (message.deliveryId in inbox.markedRead) {
                                    Text(label(ScheduledInboxWords.Read), style = MaterialTheme.typography.bodySmall)
                                } else {
                                    TextButton({ controller.markScheduledMessageRead(message) },
                                        enabled = inbox.status?.caughtUp == true && !inbox.busy && !transcript.reading,
                                        modifier = Modifier.heightIn(min = 48.dp).testTag("canonical-scheduled-mark-read")) {
                                        Text(label(ScheduledInboxWords.MarkRead))
                                    }
                                }
                            }
                        }
                    }
                }
                s.workspace?.takeIf { approval == null }?.let {directory->item {
                    TextButton({workspaceDetails=!workspaceDetails},Modifier.heightIn(min=48.dp).testTag("canonical-workspace-open")) {Text(label(Words.ViewerWorkspace))}
                    if(workspaceDetails) Column(Modifier.testTag("canonical-workspace-details"),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        Text(label(Words.ViewerWorkspaceSnapshot))
                        if(directory is CanonicalWorkspaceDirectory.Reported) {
                            if(directory.path.isEmpty()) Text(label(Words.ViewerWorkspaceUnset))
                            else SelectionContainer {Text(directory.path,Modifier.testTag("canonical-workspace-path"))}
                        } else Text(label(Words.ViewerWorkspaceUnavailable))
                        s.workspaceObservedAt?.let {time->Text(DateFormat.getDateTimeInstance().format(Date(time)))}
                        Text(label(Words.ViewerWorkspaceBoundary),style=MaterialTheme.typography.bodySmall)
                        if (!continuing) {
                            val ready=s.workspaceSnapshot?.let(controller::workspaceCurrent)==true
                            TextButton({workspaceEdit=true},Modifier.heightIn(min=48.dp).testTag("workspace-edit"),enabled=ready && !pending,shape=MaterialTheme.shapes.small) {Text(label(Words.WorkspaceChange))}
                            if(!ready) Text(label(Words.WorkspaceUnavailable))
                            if(pending) Text(label(Words.ManagementOutcomePending))
                        }
                    }
                }}
                if (!projectContinuation && approval == null && s.phase == CanonicalViewerPhase.Following) {
                    item(key = "project-files") {
                        TextButton(controller::reviewProjectFiles, enabled = !s.workspaceChanging && !s.projectReading,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("canonical-project-files")) {
                            Text(label(if (s.projectReading && s.projectFiles == null) Words.Loading else Words.ViewerFilesBrowse))
                        }
                    }
                }
                if (!continuing && s.phase == CanonicalViewerPhase.Following) {
                    item(key = "hermes-context") {
                        val reading = s.hermesContext
                        TextButton(controller::readContext, enabled = !s.workspaceChanging && reading != HermesContextRead.Loading,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("canonical-read-context")) {
                            Text(label(if (reading == null) Words.ViewerContextRead else Words.ViewerContextRefresh))
                        }
                        if (reading == HermesContextRead.Loading) { QuietProgress(); Text(label(Words.Loading)) }
                        if (reading is HermesContextRead.Unavailable) {
                            Text(label(reading.message), Modifier.testTag("canonical-context-unavailable"))
                        }
                    }
                    val report = s.hermesContext as? HermesContextRead.Report
                    if (report != null) {
                        val stats = report.stats
                        item { Text(label(Words.ViewerContextBoundary), style = MaterialTheme.typography.bodySmall) }
                        item {
                            val window = stats.effectiveWindow
                            Text(if (window == null) label(Words.ViewerContextWindowUnknown)
                                else label(Words.ViewerContextWindow).replace("{tokens}", window.toString()),
                                Modifier.testTag("canonical-context-window"))
                        }
                        stats.configuredWindow?.let { count ->
                            item { Text(label(Words.ViewerContextConfigured).replace("{tokens}", count.toString())) }
                        }
                        stats.contextTokens?.let { count ->
                            item { Text(label(Words.ViewerContextUsed).replace("{tokens}", count.toString()),
                                Modifier.testTag("canonical-context-used")) }
                        }
                        stats.lastPromptTokens?.let { count ->
                            item { Text(label(Words.ViewerContextLastPrompt).replace("{tokens}", count.toString())) }
                        }
                        item { Text(label(Words.ViewerContextCompressions).replace("{count}", stats.compressionCount.toString()),
                            Modifier.testTag("canonical-context-compressions")) }
                        item { Text(label(Words.ViewerContextObserved).replace("{time}",
                            DateFormat.getDateTimeInstance().format(Date(report.observedAt))), style = MaterialTheme.typography.bodySmall) }
                    }
                }
                item {Text(label(Words.ViewerActivityLimit))}
                item {Text(label(Words.ViewerEventCount).replace("{count}",s.observed.toString()))}
                s.heartbeatAt?.let {time->item {Text(label(Words.ViewerHeartbeat).replace("{time}",DateFormat.getTimeInstance().format(Date(time))))}}
                items(s.activities,key={it.sequence}) {activity->OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {Text(label(activity.kind));if(activity.text.isNotBlank()) SelectionContainer {Text(activity.text)};if(activity.truncated) Text(label(Words.ViewerPreviewLimited),style=MaterialTheme.typography.labelSmall)}
                }}
            }
            if(s.workspaceChanging) item {QuietProgress();Text(label(Words.Loading))}
            s.workspaceNotice?.let {message->item {Text(label(message),Modifier.testTag("workspace-result"))}}
            s.error?.let {message->item {Text(label(message),color=MaterialTheme.colorScheme.error,modifier=Modifier.testTag("canonical-error"))}}
        }
        if (continuing && approval == null && s.phase == CanonicalViewerPhase.Following && shared.available) {
            SharedChatComposer(shared, controller.sharedChat)
        }
      }
    },confirmButton={
        TextButton(close,modifier=Modifier.heightIn(min=48.dp).testTag("canonical-close")) { Text(label(Words.Close)) }
    }, dismissButton = {
        if (approval != null && afterDecision != null) {
            TextButton(afterDecision, Modifier.heightIn(min = 48.dp).testTag("approval-alert-continue")) {
                Text(label(Words.SharedChatOpen))
            }
        }
    })
    s.projectFiles?.takeIf { s.phase == CanonicalViewerPhase.Following }?.let {
        CanonicalProjectFilesDialog(it, controller)
    }
    if(workspaceEdit) s.workspaceSnapshot?.takeIf(controller::workspaceCurrent)?.let {snapshot->
        CanonicalWorkspaceForm(snapshot,pending,{controller.workspaceCurrent(snapshot)},{workspaceEdit=false}) {review->
            workspaceEdit=false;controller.changeWorkspace(review)
        }
    }
    s.review?.takeIf(controller::reviewCurrent)?.let {review->
        var consent by remember(review) {mutableStateOf(false)}
        var fresh by remember(review) {mutableStateOf(false)}
        val inventory = review.approval.expected
        AlertDialog(
            onDismissRequest = controller::cancelReview,
            title = { Text(label(Words.ViewerReview)) },
            text = {
                Column {
                    LazyColumn(
                        Modifier.heightIn(max = 360.dp).weight(1f, fill = false).testTag("canonical-open-review"),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        item {
                            SelectionContainer {
                                Column {
                                    Text(review.approval.row.title.ifBlank { review.approval.row.sessionId })
                                    Text(review.approval.row.sessionId)
                                }
                            }
                            Text(label(if (approval == null) Words.ViewerResumeEffect else Words.TodayApprovalAttach))
                        }
                        item {
                            Text(inventory.binding.target.url)
                            Text(inventory.binding.target.profile)
                            Text(inventory.binding.target.actor)
                        }
                        approval?.let { request ->
                            item { Text(label(Words.TodayApprovalRequestId)); Text(request.request.id) }
                        }
                        if (approval == null) item {
                            Row {
                                Checkbox(fresh, { fresh = it }, modifier = Modifier.testTag("canonical-fresh"))
                                Text(label(Words.ViewerFresh))
                            }
                            Text(label(Words.ViewerFreshNote))
                        }
                    }
                    HorizontalDivider(Modifier.padding(top = 8.dp))
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("canonical-consent")
                            .toggleable(consent, role = Role.Checkbox, onValueChange = { consent = it })
                            .padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(checked = consent, onCheckedChange = null)
                        Text(label(Words.ViewerConsent))
                    }
                }
            },
            confirmButton = {
                TextButton(
                    { if (approvalMayPresent()) controller.approve(review, fresh) },
                    enabled = consent && !pending && controller.reviewCurrent(review),
                    modifier = Modifier.heightIn(min = 48.dp).testTag("canonical-open-confirm")
                ) {
                    Text(label(if (continuing && approval == null) Words.ViewerContinueChat else Words.ViewerOpen))
                }
            },
            dismissButton = {
                TextButton(
                    controller::cancelReview,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("canonical-open-cancel")
                ) { Text(label(Words.Cancel)) }
            }
        )
    }
}

/** Never routes a canonical session receipt into the MCP-name observer. */
@Composable internal fun CanonicalViewerReceiptCard(
    receipt: ManagementOperation, vm: ManagementViewModel?, s: ManagementState?,
    openingNote: LocalizedText = Words.ViewerReceiptNote
) {
    var review by remember(receipt.key,s?.apiScope,s?.url,s?.profile,s?.identity) {mutableStateOf<ReviewedManagementUncertainty?>(null)}
    Column(Modifier.fillMaxWidth().testTag("canonical-receipt-"+receipt.key),verticalArrangement=Arrangement.spacedBy(6.dp)) {
        val creation = receipt.action == NativeFileChatReview.Action
        Text(label(if (creation) FileChatWords.Confirm else if(receipt.action==CanonicalWorkspaceAction.Id) Words.WorkspaceChange else Words.ViewerOpen));Text(receipt.target)
        val workspace=receipt.action==CanonicalWorkspaceAction.Id
        Text(label(when {
            !workspace && receipt.action == CanonicalResumeAction.Id && receipt.state == "refused" -> ChatInUse
            workspace && receipt.state == "confirmed" -> Words.ManagementAcknowledged
            else -> managementStateWord(receipt.state)
        }))
        if(workspace) {
            Text(label(Words.WorkspaceRequestId))
            SelectionContainer {Text(receipt.key,Modifier.testTag("workspace-receipt-request-id"))}
        }
        if (!creation) Text(label(Words.ViewerSnapshotNote))
        if (creation && receipt.state == "acknowledged") Text(label(FileChatWords.Missing))
        else if(receipt.state=="acknowledged") Text(label(if(receipt.action==CanonicalWorkspaceAction.Id) Words.WorkspaceAcknowledged else Words.ViewerAdoptionKnown))
        if(receipt.state=="unknown") {
            Text(label(if (creation) FileChatWords.Unknown else if(workspace) Words.WorkspaceUncertain else openingNote),Modifier.testTag("canonical-receipt-unknown-note"))
            if(vm!=null && s!=null) TextButton({review=vm.prepareManagementUncertainty(receipt.key)},enabled=!s.busy && vm.prepareManagementUncertainty(receipt.key)!=null,modifier=Modifier.heightIn(min=48.dp).testTag("canonical-receipt-review")) {Text(label(Words.ManagementReview))}
        }
    }
    review?.takeIf {vm?.managementUncertaintyCurrent(it)==true}?.let {frozen->
        var consent by remember(frozen) {mutableStateOf(false)}
        AlertDialog(onDismissRequest={review=null},title={Text(label(Words.ManagementReview))},text={
            LazyColumn(Modifier.heightIn(max=360.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                item {Text(frozen.target.url);Text(frozen.target.profile);Text(receipt.target);Text(label(if(receipt.action==NativeFileChatReview.Action) FileChatWords.Unknown else if(receipt.action==CanonicalWorkspaceAction.Id) Words.WorkspaceLocalReviewEffect else Words.ViewerLocalReviewEffect))}
                item {Row {Checkbox(consent,{consent=it},modifier=Modifier.testTag("canonical-local-review-consent"));Text(label(if(receipt.action==NativeFileChatReview.Action) FileChatWords.Reviewed else if(receipt.action==CanonicalWorkspaceAction.Id) Words.WorkspaceLocalReviewConsent else Words.ViewerLocalReviewConsent))}}
            }
        },confirmButton={TextButton({vm!!.reviewReceipt(receipt.key,frozen.target,frozen.projectHome);review=null},enabled=consent && s?.busy!=true && vm?.managementUncertaintyCurrent(frozen)==true,modifier=Modifier.heightIn(min=48.dp).testTag("canonical-local-review-confirm")) {Text(label(Words.Confirm))}},
            dismissButton={TextButton({review=null},modifier=Modifier.heightIn(min=48.dp)) {Text(label(Words.Cancel))}})
    }
}
