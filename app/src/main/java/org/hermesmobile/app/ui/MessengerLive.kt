package org.hermesmobile.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import org.hermesmobile.app.data.*
import org.hermesmobile.app.background.mayPresentPrivateNotification

/** The history ID is only a lookup key. Only the verified gateway can grant a writable attachment. */
@Composable
internal fun ColumnScope.MessengerSharedThread(
    management: ManagementViewModel, chat: Conversation, stored: List<MessengerBubble>,
    network: MessengerNetwork, manual: Int, settings: () -> Unit
) {
    val account by management.state.collectAsStateWithLifecycle()
    val generation by management.reviewGeneration.collectAsStateWithLifecycle()
    val selected = management.sharedChatSelection(chat.scope, chat.remoteId)?.takeIf {
        it.contextGeneration == generation && account.apiScope == chat.scope
    }
    if (selected == null) {
        MessageTimeline(stored, chat.key)
        ThreadNotice(label(account.error ?: if (account.busy) Words.Loading else Words.SharedChatSignIn))
        Button(settings, Modifier.fillMaxWidth().padding(12.dp).testTag("messenger-sign-in"), enabled = !account.busy) {
            Text(label(Words.Settings))
        }
        return
    }
    val receipts by management.receipts.collectAsStateWithLifecycle()
    val opening = messengerOpeningToReview(selected, management.visibleReceipts(account, receipts))
    if (opening != null) {
        // Discard the old attachment and its reconnect consent. A local review must never
        // open a chat automatically, even if this receipt appeared during a reconnect.
        MessageTimeline(stored, chat.key)
        Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 3.dp) {
            Column(Modifier.fillMaxWidth().heightIn(max = 340.dp).verticalScroll(rememberScrollState())
                .padding(16.dp).testTag("messenger-opening-review")) {
                account.error?.let { ThreadNotice(label(it)) }
                key(opening.key, selected) {
                    CanonicalViewerReceiptCard(opening, management, account,
                        if (opening.target == selected.sessionId) MessengerWords.OpeningHere else MessengerWords.OpeningElsewhere)
                }
            }
        }
        return
    }
    key(selected) {
        val controller = remember { management.canonicalViewer }
        val viewer by controller.state.collectAsStateWithLifecycle()
        val live by controller.sharedChat.state.collectAsStateWithLifecycle()
        val draft = rememberMessengerDraft(messengerDraftKey(chat.scope, chat.remoteId, selected))
        var started by remember { mutableStateOf(false) }
        var resume by remember { mutableStateOf<MessengerResume?>(null) }
        var established by remember { mutableStateOf(false) }
        var retries by remember { mutableIntStateOf(0) }
        var lastManual by remember { mutableIntStateOf(manual) }
        var sentText by remember { mutableStateOf<String?>(null) }
        var sentAt by remember { mutableLongStateOf(0L) }
        val following = viewer.phase == CanonicalViewerPhase.Following && viewer.sessionId == selected.sessionId
        val read = viewer.transcript
        val review = viewer.review

        LifecycleStartEffect(controller) {
            started = true
            onStopOrDispose {
                started = false
                controller.suspendForReconnect()
            }
        }
        DisposableEffect(controller) { onDispose { controller.close() } }
        LaunchedEffect(network, started, manual) {
            if (!started) return@LaunchedEffect
            if (!network.online) {
                controller.suspendForReconnect()
                return@LaunchedEffect
            }
            val requested = manual != lastManual
            lastManual = manual
            val current = controller.state.value
            // A network change cannot release another writer or authorize a new opening.
            if (current.error === ChatInUse && !requested) return@LaunchedEffect
            when {
                current.phase == CanonicalViewerPhase.Following -> {
                    if (requested) {
                        controller.readTranscript()
                        controller.sharedChat.state.value.pending?.let(controller.sharedChat::checkPending)
                    }
                }
                !current.busy && current.review == null -> {
                    retries = 0
                    controller.reconnect(selected)
                }
            }
        }
        // A live socket can disappear without Android changing its default network.
        LaunchedEffect(viewer.phase, started, network.online) {
            if (following) {
                established = true
                retries = 0
            } else if (viewer.phase == CanonicalViewerPhase.Held && viewer.error != Words.ViewerHeld) {
                // A rejected replay or an unverified attachment needs a deliberate new opening.
                // Reconnect must not silently select the same unusable checkpoint again.
                established = false
                resume = null
            } else if (started && network.online && viewer.phase == CanonicalViewerPhase.Held &&
                viewer.error == Words.ViewerHeld && established && retries < 3) {
                delay(1_500L shl retries)
                retries++
                if (controller.state.value.phase == CanonicalViewerPhase.Held) controller.reconnect(selected)
            }
        }
        // A new target, server epoch or session binding always needs a fresh user review.
        LaunchedEffect(review, started, network.online) {
            val consent = resume ?: return@LaunchedEffect
            if (started && network.online && established && review != null &&
                consent.matches(review.approval) && controller.reviewCurrent(review)) {
                controller.approve(review, fresh = false, reconnect = consent)
            }
        }
        LaunchedEffect(live.status, following, live.busy, live.pending?.admissionId) {
            if (!following || live.busy) return@LaunchedEffect
            draft.reconcileClaim()
        }
        LaunchedEffect(live.terminalAdmission, following) {
            val admission = live.terminalAdmission ?: return@LaunchedEffect
            if (following) {
                sentText = null
                controller.refreshMessengerReceipt(selected, admission)
            }
        }
        // A receipt read can replace the pending object and temporarily clear its status.
        // Neither event should reset the retry budget or keep checking a different submission.
        LaunchedEffect(live.pending?.key, live.pending?.admissionId, following) {
            val pending = live.pending ?: return@LaunchedEffect
            if (!following) return@LaunchedEffect
            snapshotFlow { live.status }.first { it == Words.SharedReceiptUnavailable || it == Words.SharedPromptUnknown }
            for (pause in listOf(1_500L, 3_000L, 6_000L)) {
                delay(pause)
                val current = controller.sharedChat.state.value
                val same = current.pending?.takeIf {
                    it.key == pending.key && it.admissionId == pending.admissionId
                } ?: break
                if (!current.busy && !current.checking && (current.status == Words.SharedReceiptUnavailable ||
                    current.status == Words.SharedPromptUnknown)) controller.sharedChat.checkPending(same)
            }
        }

        val page = read.page.takeIf { following }
        val visible = messengerReplyRows(stored, read, live, following)
        val text = sentText
        // A pending send is a local projection, never a second entry in the saved transcript.
        val echo = text != null && !read.older && (live.busy || live.pending != null) &&
            visible.none { it.fromPhone && it.text == text && (it.time == null || it.time >= sentAt - 3_000) }
        val bubbles = if (echo) visible + MessengerBubble(true, checkNotNull(text), sentAt) else visible
        val inbox = LocalOutgoingHost.current?.inbox
        val batch = remember(chat.key, live.supportsFiles, following, read.older) { MessengerPrivateFiles() }
        DisposableEffect(batch) { onDispose { batch.dispose() } }
        fun clearComposer() = draft.ready && !draft.error && draft.text.isEmpty() && batch.files.isEmpty() &&
            inbox?.pending == null && inbox?.selection == null
        val allowRegenerate = started && network.online && !account.busy && draft.failedReview == null && clearComposer() &&
            canRegenerateShared(viewer, live, selected.sessionId)
        MessengerMediaHost(controller, selected) {
            MessageTimeline(bubbles, chat.key, older = if (page?.nextCursor != null && !read.reading)
                ({ controller.readTranscript(older = true) }) else null,
                latest = if (read.older && !read.reading) ({ controller.readTranscript() }) else null,
                replyDraft = if (following && !read.older && !live.busy && live.available) draft else null,
                revision = page,
                regenerate = if (!allowRegenerate) null else { prompt ->
                    val current = controller.state.value
                    val shared = controller.sharedChat
                    if (started && draft.failedReview == null && clearComposer() && !management.state.value.busy &&
                        management.sharedChatSelection(chat.scope, chat.remoteId) == selected &&
                        current.transcript.page === page && current.workspaceSnapshot === viewer.workspaceSnapshot &&
                        canRegenerateShared(current, shared.state.value, selected.sessionId)) {
                        shared.edit(prompt)
                        if (shared.state.value.draft == prompt) {
                            sentText = prompt
                            sentAt = System.currentTimeMillis()
                            // This reviewed follow-up owns a new receipt. It never claims a composer draft.
                            shared.send()
                        }
                    }
                }) { message ->
                viewer.scheduledInbox?.let { inbox ->
                    if (message.deliveryRead?.seen == true || message.deliveryId in inbox.markedRead) Text(label(ScheduledInboxWords.Read))
                    else TextButton({ controller.markScheduledMessageRead(message) },
                        enabled = following && !inbox.busy && !read.reading && inbox.status?.caughtUp == true) {
                        Text(label(ScheduledInboxWords.MarkRead))
                    }
                }
            }
        }
        val browser = viewer.browserTimeline
        if (!read.older && browser != null && browser.owner == viewer.workspaceSnapshot?.owner &&
            browser.owner.target == selected.target && browser.owner.homeId == selected.home &&
            browser.owner.sessionId == selected.sessionId) {
            val context = LocalContext.current
            val lifecycle = LocalLifecycleOwner.current.lifecycle
            val foregroundUnlocked = {
                context.mayPresentPrivateNotification(lifecycle) &&
                    management.sharedChatSelection(chat.scope, chat.remoteId) == selected
            }
            BrowserActivityCard(browser, online = started && network.online && following,
                review = viewer.browserReview?.takeUnless { it.id == viewer.browserDecisionId },
                feedback = viewer.browserDecision,
                decide = { review, choice -> controller.decideBrowserReview(review, choice, foregroundUnlocked) },
                control = { command -> controller.controlBrowser(browser, command, foregroundUnlocked) },
                controlFeedback = viewer.browserControlFeedback,
                acquire = { controller.acquireBrowserControl(browser, foregroundUnlocked) },
                propose = { controller.proposeBrowserStep(browser, foregroundUnlocked) })
        }
        if (following && !read.older && live.activity?.completedReply == true) MessengerReplyVoice(controller)
        if (!following) viewer.workspaceNotice?.let { ThreadNotice(label(it)) }
        if (viewer.busy || read.reading || viewer.workspaceChanging) LinearProgressIndicator(Modifier.fillMaxWidth())
        when {
            review != null && controller.reviewCurrent(review) && (!established || resume?.matches(review.approval) != true) ->
                OpenChatReview(review) {
                    if (started && controller.reviewCurrent(review)) {
                        resume = if (review.approval.exactReconnectAvailable) MessengerResume(review.approval) else null
                        established = false
                        // A reviewed opening reads the current transcript and follows new events.
                        // Only automatic reconnects within that opening replay the live cursor.
                        controller.approve(review, fresh = true)
                    }
                }
            following && live.available -> {
                read.problem?.let { ThreadNotice(label(it)) }
                val notice = when {
                    live.approvals.isNotEmpty() -> Words.Approval
                    live.busy -> MessengerWords.Sending
                    live.status != null && live.recoveredDecision()?.status == live.status -> DecisionWords.Recorded
                    live.status == Words.SharedPromptEnded && !read.older && read.problem == null &&
                        !read.reading && page != null && live.pending == null ->
                        visible.lastOrNull()?.dispatchNotice() ?: Words.SharedPromptEnded
                    else -> live.status ?: MessengerWords.Live
                }
                ChatAlertControls(selected, viewer.scheduledInbox, controller, notice) {
                    MessengerWorkspace(controller, viewer, selected, pending =
                        !network.online || !started || live.busy || live.checking || live.pending != null ||
                        live.questions.isNotEmpty() || live.approvals.isNotEmpty() || account.busy || management.hostProjectPending(account))
                }
                ChatQuestions(live, controller.sharedChat) {
                    started && network.online && !read.older && !account.busy && !viewer.workspaceChanging &&
                        controller.state.value.sessionId == selected.sessionId &&
                        management.sharedChatSelection(chat.scope, chat.remoteId) == selected
                }
                MessengerActivityPanel(live, controller.sharedChat, selected, viewer,
                    online = network.online && started, stillCurrent = {
                        started && controller.state.value.sessionId == selected.sessionId &&
                            management.sharedChatSelection(chat.scope, chat.remoteId) == selected
                    })
                if (live.pending != null && (live.status == Words.SharedPromptUnknown || live.status == Words.SharedReceiptUnavailable)) {
                    val pending = checkNotNull(live.pending)
                    var reviewUnknown by remember(pending.key) { mutableStateOf(false) }
                    val available = !live.busy && !live.checking && network.online
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                        TextButton({ controller.sharedChat.checkPending(pending) }, Modifier.weight(1f),
                            enabled = available) { Text(label(MessengerWords.Pending)) }
                        if (pending.admissionId == null && !read.older && page != null && read.problem == null) {
                            TextButton({ reviewUnknown = true }, Modifier.weight(1f), enabled = available) {
                                Text(label(Words.SharedReviewUnknown))
                            }
                        }
                    }
                    if (reviewUnknown && pending.admissionId == null) {
                        AlertDialog(onDismissRequest = { reviewUnknown = false },
                            title = { Text(label(Words.SharedPromptUnknown)) },
                            text = { Text(label(MessengerWords.ReviewOnly)) },
                            confirmButton = {
                                TextButton({
                                    reviewUnknown = false
                                    controller.sharedChat.reviewedUnknown(pending)
                                }, enabled = available) { Text(label(Words.SharedReviewUnknown)) }
                            }, dismissButton = { TextButton({ reviewUnknown = false }) { Text(label(Words.Cancel)) } })
                    }
                }
                if (!read.older) {
                    live.uploadPercent?.let { TransferProgress(it, controller.sharedChat::cancelUpload) }
                    if (live.queueHeld) ThreadNotice(label(SharedSendWords.QueueHeld))
                    if (started && live.pending == null && live.questions.isEmpty() && live.approvals.isEmpty() && !live.busy &&
                        !live.checking && !account.busy && !viewer.workspaceChanging && clearComposer()) {
                        draft.failedReview?.let { MessengerFailedDraft(draft, it) }
                    }
                    val attachmentsLabel = label(TransferWords.Files)
                    MessengerPrivateComposer(selected, chat.key, draft, !live.busy, network.online && !live.queueHeld && !viewer.workspaceChanging && live.pending == null && !live.busy &&
                        live.questions.isEmpty() && live.approvals.isEmpty() && live.status != Words.ManagementOutcomePending, live.supportsFiles, batch) { raw, files ->
                        val textToSend = if (files.isNotEmpty() && raw.isBlank()) "" else raw
                        val shared = controller.sharedChat
                        if (started && !shared.state.value.queueHeld && controller.state.value.sessionId == selected.sessionId && !controller.state.value.workspaceChanging &&
                            management.sharedChatSelection(chat.scope, chat.remoteId) == selected) {
                            shared.edit(textToSend)
                            if (shared.state.value.draft == textToSend) {
                                sentText = textToSend.ifEmpty { attachmentsLabel }
                                sentAt = System.currentTimeMillis()
                                shared.sendWithFiles(files.map { org.hermesmobile.app.network.PrivateUpload(it.name, it.mime, it.bytes) }) { id ->
                                    if (textToSend.isNotBlank()) draft.claim(textToSend, id)
                                }
                            } else files.forEach { it.close() }
                        } else files.forEach { it.close() }
                    }
                }
            }
            viewer.busy -> ThreadNotice(label(MessengerWords.Checking))
            else -> {
                val draftOnly = canDraftDuringWriterHold(viewer, selected)
                val notice = if (draftOnly) HeldDraftNotice else viewer.error ?:
                    if (!network.online) Words.Offline else Words.SharedChatUnavailable
                ThreadNotice(label(notice))
                Row(Modifier.padding(horizontal = 12.dp)) {
                    TextButton({ controller.reconnect(selected) }, enabled = network.online && !viewer.busy) {
                        Text(label(MessengerWords.Connect))
                    }
                    TextButton(settings) { Text(label(Words.Settings)) }
                }
                if (draftOnly) MessengerHeldDraft(draft)
            }
        }
    }
}

private object HeldDraftNotice : LocalizedText {
    override val en = "Draft here while another device has this chat open. Close the chat there, then reconnect and review before sending."
    override val zh = "其他设备正在使用此对话。可在这里写草稿。在那台设备上关闭此对话后，重新连接并确认，再发送。"
    override val pin = "Qítā shèbèi zhèngzài shǐyòng cǐ duìhuà. Kě zài zhèlǐ xiě cǎogǎo. Zài nà tái shèbèi shàng guānbì cǐ duìhuà hòu, chóngxīn liánjiē bìng quèrèn, zài fāsòng."
}

internal fun canDraftDuringWriterHold(viewer: CanonicalViewerState, selected: CanonicalViewerSelection): Boolean {
    if (viewer.phase != CanonicalViewerPhase.Held || viewer.error !== ChatInUse ||
        viewer.sessionId != selected.sessionId || selected.sessionId.isBlank() || selected.approval != null) return false
    val inventory = viewer.inventory ?: return false
    if (inventory.binding.target != selected.target || inventory.binding.homeId != selected.home) return false
    val row = inventory.rows.singleOrNull { it.sessionId == selected.sessionId } ?: return false
    return row.resolvedId == null || row.resolvedId == selected.sessionId
}

// Reuse the local, encrypted draft. No transfer, attachment or dispatch callback is available here.
@Composable
internal fun MessengerHeldDraft(draft: MessengerDraft) {
    MessageComposer(draft, canEdit = true, canSend = false, submit = {})
}

@Composable
private fun OpenChatReview(review: CanonicalViewerReview, confirm: () -> Unit) {
    val row = review.approval.row
    val owner = review.approval.expected.binding.target
    Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 3.dp) {
        Column(Modifier.fillMaxWidth().heightIn(max = 340.dp).verticalScroll(rememberScrollState())
            .padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(label(MessengerWords.CheckIdentity), style = MaterialTheme.typography.titleMedium)
            Text(listOf(row.title, row.sessionId, owner.url, owner.profile, owner.actor)
                .filter(String::isNotBlank).joinToString("\n"), style = MaterialTheme.typography.bodySmall)
            Text(label(Words.ViewerResumeEffect), style = MaterialTheme.typography.bodyMedium)
            val automatic = review.approval.exactReconnectAvailable
            if (!automatic) Text(label(MessengerWords.ReopenReview), style = MaterialTheme.typography.bodySmall)
            Button(confirm, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("messenger-open-live")) {
                Text(label(if (automatic) MessengerWords.Resume else MessengerWords.OpenOnce))
            }
        }
    }
}
