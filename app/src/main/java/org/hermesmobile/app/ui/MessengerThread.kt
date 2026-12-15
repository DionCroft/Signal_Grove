package org.hermesmobile.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.SharedChatProtocol
import java.text.DateFormat
import java.util.Date

private val LocalCloseMessageSearch = compositionLocalOf<() -> Unit> { {} }

@Composable
internal fun MessengerThread(
    vm: HermesViewModel, management: ManagementViewModel,
    chat: Conversation?, scope: String, selected: String, network: MessengerNetwork,
    connection: LocalizedText, back: () -> Unit, settings: () -> Unit
) {
    val messages by vm.messages.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val checking by vm.connecting.collectAsStateWithLifecycle()
    val historyLoading by vm.historyLoading.collectAsStateWithLifecycle()
    val failure by vm.error.collectAsStateWithLifecycle()
    val stored = remember(messages, selected) { storedBubbles(selected, messages) }
    val known = selected.isBlank() || chat != null
    val connected = network.online && connection == Words.Connected
    val shared = chat != null && canContinueShared(chat)
    val locked = chat != null && SessionOrigin.readOnly(chat) && !shared
    val title = chat?.title?.takeIf(String::isNotBlank) ?: label(MessengerWords.New)
    var manual by remember(selected) { mutableIntStateOf(0) }

    val searchResults = remember { FocusRequester() }
    var search by remember(scope, selected) { mutableStateOf<String?>(null) }
    androidx.activity.compose.BackHandler(search != null) { search = null }
    CompositionLocalProvider(LocalMessageQuery provides search.orEmpty().trim(),
        LocalCloseMessageSearch provides { search = null }) {
    Column(Modifier.fillMaxSize().testTag("messenger-thread")
        .focusRequester(searchResults).focusable(enabled = search != null)) {
        Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(back, Modifier.testTag("messenger-back")) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, label(MessengerWords.Threads))
            }
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(label(if (locked) Words.ReadOnlyHistory else connection), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary)
            }
            MessengerModels(vm, shared || locked, selected)
            if (chat != null) IconButton({ search = if (search == null) "" else null },
                Modifier.testTag("messenger-toggle-find")) {
                Icon(Icons.Outlined.Search, label(ThreadWords.Find))
            }
            IconButton({
                if (!connected) vm.refresh()
                else if (shared) manual++
                else if (selected.isNotBlank()) vm.select(selected)
                else vm.refresh()
            }, Modifier.testTag("messenger-check-chat"), !busy && !checking && !historyLoading) {
                Icon(Icons.Outlined.Refresh, label(Words.Refresh))
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        if (search != null && chat != null) ThreadSearch(search.orEmpty(), { search = it }, { search = null },
            finish = { searchResults.requestFocus() })
        if (historyLoading || checking) LinearProgressIndicator(Modifier.fillMaxWidth())
        failure?.let { ErrorBanner(it, vm::dismissError) }
        if (connection == Words.Offline) MessengerRouteHelp(vm, !busy && !checking && !historyLoading)
        when {
            !known -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (checking || historyLoading || busy) CircularProgressIndicator() else Text(label(Words.SharedChatUnavailable))
            }
            shared -> key(selected) {
                MessengerSharedThread(management, checkNotNull(chat), stored, network, manual, settings)
            }
            locked -> {
                MessageTimeline(stored, selected)
                ThreadNotice(label(MessengerWords.Other))
            }
            else -> {
                val draft = rememberMessengerDraft(messengerDraftKey(scope, selected))
                val inProgress = !canSendMessengerApi(chat, selected, scope)
                val verifiedKey by vm.messengerHistoryKey.collectAsStateWithLifecycle()
                val verified = selected.isEmpty() || selected == verifiedKey
                // Never resume an unacknowledged POST. The only automatic check is a GET by known run ID.
                LaunchedEffect(selected, network, chat?.runId, inProgress, busy, connected) {
                    if (!connected || busy || selected.isBlank()) return@LaunchedEffect
                    if (inProgress && !chat?.runId.isNullOrBlank()) {
                        while (true) {
                            vm.checkMessengerReceipt(selected)?.join()
                            delay(3_000)
                        }
                    } else if (!inProgress && (network.generation > 0 || !verified)) {
                        vm.historyLoading.first { !it }
                        if (selected == vm.selected.value && (network.generation > 0 ||
                            vm.messengerHistoryKey.value != selected)) vm.refreshHistory()
                    }
                }
                val run = chat?.status
                val notice = when {
                    busy && (run == null || run == "idle" || run in RunStates.terminal) -> MessengerWords.Sending
                    run == "submitting" && !busy && chat.runId.isBlank() -> Words.SharedPromptUnknown
                    run == "unknown" -> Words.SharedPromptUnknown
                    !verified && !historyLoading && !inProgress && connected -> Words.HistoryChanged
                    run != null && run != "idle" -> statusWord(run)
                    else -> null
                }
                val enabled = connected && verified && !checking && !busy && !historyLoading && !inProgress
                val loading by vm.imageLoading.collectAsStateWithLifecycle()
                val pictures by vm.imageDraft.collectAsStateWithLifecycle()
                val controlling by vm.controlBusy.collectAsStateWithLifecycle()
                val inbox = LocalOutgoingHost.current?.inbox
                fun clearComposer() = draft.ready && !draft.error && draft.text.isEmpty() &&
                    inbox?.pending == null && inbox?.selection == null
                val regenerate = enabled && !loading && !controlling && pictures == null &&
                    clearComposer() && canRegenerateApi(chat, selected, scope)
                MessageTimeline(stored, selected, replyDraft = if (!busy && !inProgress) draft else null,
                    revision = messages, regenerate = if (!regenerate) null else { prompt ->
                        if (clearComposer() && vm.messages.value === messages && vm.imageDraft.value == null &&
                            !vm.imageLoading.value && vm.conversations.value.firstOrNull { it.key == selected } == chat) {
                            vm.sendMessengerText(prompt, scope, selected, regeneration = chat) {}
                        }
                    })
                if (notice != null) ThreadNotice(label(notice))
                if (connected && !busy && !checking && !historyLoading &&
                    chat?.canInspectUnconfirmed(selected, scope) == true) {
                    InspectUnconfirmed(vm, chat)
                }
                MessengerOutgoingComposer(vm, scope, selected, draft, canEdit = !busy, canSend = enabled) { text ->
                    vm.sendMessengerText(text, scope, selected) { draft.clearIfMatches(text) }
                }
            }
        }
    }
    }
}

@Composable
internal fun ColumnScope.MessageTimeline(
    rows: List<MessengerBubble>,
    thread: String,
    indicator: String? = null,
    older: (() -> Unit)? = null,
    latest: (() -> Unit)? = null,
    replyDraft: MessengerDraft? = null,
    revision: Any? = null,
    regenerate: ((String) -> Unit)? = null,
    deliveryAction: @Composable (org.hermesmobile.app.data.CanonicalTranscriptMessage) -> Unit = {}
) {
    val needle = LocalMessageQuery.current
    val results = if (needle.isBlank()) rows else rows.filter { it.text.contains(needle, ignoreCase = true) }
    if (needle.isNotBlank()) ThreadNotice("${label(ThreadWords.Matches)} · ${results.size}")
    key(thread) {
        val list = rememberLazyListState()
        val closeSearch = LocalCloseMessageSearch.current
        // Scope consent to the reviewed transcript and close it on disconnect, navigation or a new draft.
        var review by remember(revision, needle, regenerate != null) { mutableStateOf<String?>(null) }
        review?.let { prompt ->
            RegenerateReview(prompt, { review = null }) {
                if (review == prompt) {
                    review = null
                    regenerate?.invoke(prompt)
                    closeSearch()
                    list.requestScrollToItem(0)
                }
            }
        }
        val dates = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
        val colors = MaterialTheme.colorScheme
        LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("messenger-messages"), state = list,
            reverseLayout = true, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.Bottom)) {
            if (latest != null) item { TextButton(latest, Modifier.fillMaxWidth()) { Text(label(MessengerWords.Latest)) } }
            if (indicator != null) item {
                Text(indicator, style = MaterialTheme.typography.bodySmall, color = colors.primary)
            }
            if (rows.isEmpty() && indicator == null && needle.isEmpty()) item {
                Text(label(Words.NoChats), Modifier.padding(18.dp), style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant)
            }
            items(results.size) { index ->
                val bubble = results[results.lastIndex - index]
                val mine = bubble.fromPhone
                Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
                    Surface(Modifier.fillMaxWidth(.91f).testTag(if (mine) "messenger-sent" else "messenger-reply"),
                        shape = MaterialTheme.shapes.large,
                        color = if (mine) colors.primaryContainer else colors.surface,
                        contentColor = if (mine) colors.onPrimaryContainer else colors.onSurface,
                        tonalElevation = if (mine) 0.dp else 2.dp) {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(if (mine) label(Words.You) else "Hermes", style = MaterialTheme.typography.labelLarge)
                                bubble.time?.let { Text(dates.format(Date(it)), style = MaterialTheme.typography.labelSmall) }
                                if (bubble.text.isNotBlank()) BubbleActions(bubble.text, replyDraft)
                            }
                            if (bubble.text.isNotBlank()) SelectionContainer { Text(bubble.text, style = MaterialTheme.typography.bodyLarge) }
                            MessengerIncomingContent(bubble, thread)
                            bubble.dispatchNotice()?.let {
                                Text(label(it), color = colors.error, style = MaterialTheme.typography.bodySmall)
                            }
                            if (regenerate != null) bubble.regenerationText()?.let { prompt ->
                                TextButton({ review = prompt }, Modifier.align(Alignment.End)
                                    .heightIn(min = 48.dp).testTag("messenger-regenerate")) {
                                    Icon(Icons.Outlined.Refresh, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(label(RegenerateWords.Button))
                                }
                            }
                            bubble.delivery?.let { deliveryAction(it) }
                            if (bubble.truncated) Text(label(Words.ViewerPreviewLimited), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            if (older != null) item { TextButton(older, Modifier.fillMaxWidth()) { Text(label(MessengerWords.Earlier)) } }
        }
    }
}

@Composable
internal fun ThreadNotice(text: String) {
    Text(text, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp).testTag("messenger-status"),
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun MessageComposer(draft: MessengerDraft, canEdit: Boolean, canSend: Boolean, hasPictures: Boolean = false,
                             attach: (@Composable () -> Unit)? = null, submit: (String) -> Unit) {
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    if (draft.error) ThreadNotice(label(MessengerWords.DraftError))
    val valid = draft.ready && canSend && (SharedChatProtocol.validPrompt(draft.text) || (hasPictures && draft.text.isBlank()))
    OutlinedTextField(draft.text, draft::edit,
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp).testTag("messenger-compose"),
        enabled = draft.ready && canEdit, maxLines = 5, leadingIcon = attach,
        placeholder = { Text(label(Words.Message)) },
        trailingIcon = {
            IconButton({
                if (valid) {
                    // Legacy Android can pan the error banner above the viewport while typing.
                    keyboard?.hide()
                    focus.clearFocus(force = true)
                    submit(draft.text)
                }
            }, Modifier.testTag("messenger-send"), enabled = valid) {
                Icon(Icons.AutoMirrored.Outlined.Send, label(Words.Send))
            }
        })
}
