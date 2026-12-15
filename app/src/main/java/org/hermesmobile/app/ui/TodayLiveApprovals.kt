package org.hermesmobile.app.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.hermesmobile.app.data.CanonicalApprovalScanCursor
import org.hermesmobile.app.data.CanonicalApprovalInbox
import org.hermesmobile.app.background.ApprovalAlertOpen
import org.hermesmobile.app.background.mayPresentPrivateNotification
import org.hermesmobile.app.network.CanonicalNotSupported
import org.hermesmobile.app.network.CanonicalProfileTransportUnavailable
import org.hermesmobile.app.network.CanonicalScopeChanged
import org.hermesmobile.app.network.HermesHttpException

internal enum class ApprovalScanWords(override val en: String, override val zh: String, override val pin: String) : LocalizedText {
    NextBatch("Check next batch", "检查下一批", "Jiǎnchá xià yī pī")
}

internal class ApprovalCheck(
    val generation: Long,
    val request: Long,
    val attemptedAt: Long,
    val observedAt: Long,
    val inbox: CanonicalApprovalInbox?,
    val failure: Words? = null,
    val alert: ApprovalAlertOpen? = null
) {
    fun freshFor(connection: Long, pass: Long, delivery: ApprovalAlertOpen?, now: Long): Boolean =
        failure == null && inbox != null && generation == connection && request == pass && alert === delivery &&
            now - observedAt in 0..120_000L

    override fun toString() = "ApprovalCheck(redacted)"
}

@Composable
internal fun TodayLiveApprovals(
    vm: HermesViewModel, scope: String, generation: Long, connected: Boolean, busy: Boolean,
    now: Instant, formatted: DateTimeFormatter, management: ManagementViewModel,
    approvalAlert: ApprovalAlertOpen? = null, overlay: Boolean = false, inMessenger: Boolean = false,
    openMessages: ((CanonicalViewerSelection) -> NoticeRouteResult)? = null,
    approvalHandled: () -> Unit = {}
) {
    LaunchedEffect(management, scope) { management.bind(scope) }
    val state by management.state.collectAsStateWithLifecycle()
    val managementGeneration by management.reviewGeneration.collectAsStateWithLifecycle()
    val reason = when {
        busy -> Words.TodayRefreshBusy
        !connected -> Words.TodayRefreshOffline
        else -> management.todayApprovalBlockReason(scope)
    }
    val activity = LocalActivity.current as? ComponentActivity
    val mayOpenAlert = { activity?.mayPresentPrivateNotification(activity.lifecycle) == true }
    var lookup by remember(scope, managementGeneration, approvalAlert) { mutableStateOf<ApprovalCheck?>(null) }
    // Neither offsets nor old decisions survive a change of account, connection or notification delivery.
    val cursor = remember(scope, managementGeneration, generation, approvalAlert) { CanonicalApprovalScanCursor() }
    val cursorLock = remember(cursor) { Mutex() }
    var request by remember(scope, managementGeneration) { mutableLongStateOf(0L) }
    var loading by remember(scope, managementGeneration, generation) { mutableStateOf(false) }
    var showList by remember(scope, managementGeneration) { mutableStateOf(false) }
    var selection by remember(scope, managementGeneration, generation) { mutableStateOf<CanonicalViewerSelection?>(null) }
    var alertSelection by remember(approvalAlert, scope, managementGeneration, generation) {
        mutableStateOf<CanonicalViewerSelection?>(null)
    }

    val controller = management.canonicalViewer
    var verifiedOnce by remember(scope, approvalAlert) { mutableStateOf(false) }
    LaunchedEffect(scope, approvalAlert, reason, state.signedIn) {
        if (overlay && approvalAlert != null && reason == Words.ManagementVerify && !verifiedOnce &&
            state.signedIn && state.apiScope == scope && mayOpenAlert() &&
            controller.state.value.phase == CanonicalViewerPhase.Closed) {
            verifiedOnce = true
            management.refreshSharedChatAccess(scope)
        }
    }
    var active by remember(approvalAlert, scope, managementGeneration, generation) {
        mutableStateOf<ActiveApprovalReview?>(null)
    }
    var route by remember(approvalAlert, scope, managementGeneration, generation) {
        mutableStateOf<CanonicalViewerSelection?>(null)
    }
    var problem by remember(approvalAlert, scope, managementGeneration, generation, request) {
        mutableStateOf<LocalizedText?>(null)
    }
    fun signedIn(session: String): CanonicalViewerSelection? {
        if (!mayOpenAlert() || vm.profileScope.value != scope || vm.connectionStatus.value != "connected" ||
            vm.todayConnectionGeneration.value != generation) return null
        return management.sharedChatSelection(scope, session)
    }

    LaunchedEffect(scope, managementGeneration, generation, reason, request, approvalAlert) {
        if (reason != null || !mayOpenAlert()) return@LaunchedEffect
        val previous = lookup
        val time = System.currentTimeMillis()
        if (previous != null && previous.generation == generation && previous.request == request && previous.alert == approvalAlert &&
            (previous.inbox?.hasNextBatch == true || time - previous.attemptedAt in 0..120_000L)) return@LaunchedEffect
        loading = true
        try {
            // A cancelled socket may still be winding down when the next foreground check starts.
            val inbox = cursorLock.withLock {
                if (!mayOpenAlert() || vm.todayConnectionGeneration.value != generation) return@LaunchedEffect
                management.discoverTodayApprovals(scope, cursor)
            }
            lookup = ApprovalCheck(generation, request, time, System.currentTimeMillis(), inbox, alert = approvalAlert)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val word = when (error) {
                is CanonicalNotSupported -> Words.ViewerUnsupported
                is CanonicalProfileTransportUnavailable -> Words.ViewerProfileTransportUnavailable
                is CanonicalScopeChanged -> Words.ManagementReviewChanged
                is HermesHttpException -> if (error.code == 401) Words.ManagementExpired else Words.TodayApprovalReadFailed
                else -> Words.TodayApprovalReadFailed
            }
            lookup = ApprovalCheck(generation, request, time, previous?.observedAt ?: 0L, previous?.inbox, word, approvalAlert)
        } finally {
            loading = false
        }
    }

    val cached = lookup
    val inbox = cached?.inbox
    val currentTime = remember(now, cached) { System.currentTimeMillis() }
    val fresh = reason == null && !loading && cached?.freshFor(generation, request, approvalAlert, currentTime) == true
    val nextBatch = fresh && inbox?.hasNextBatch == true

    LaunchedEffect(reason) {
        if (reason != null) {
            selection = null
            alertSelection = null
            active = null
            route = null
        }
    }
    LaunchedEffect(approvalAlert) {
        if (approvalAlert != null) {
            selection = null
            showList = false
        }
    }

    val alert = approvalAlert?.key
    val matchingNotice = if (fresh && alert != null) inbox?.notices?.singleOrNull(alert::matches) else null
    val selectedAlert = alertSelection?.takeIf { reason == null }
    val onWriter = active
    val pendingRoute = route
    if (onWriter != null && inMessenger && reason == null) {
        ActiveApprovalDialog(onWriter, controller, { signedIn(onWriter.selection.sessionId) }, approvalHandled)
    } else if (pendingRoute != null && reason == null) {
        // The restricted reader has left composition and released its lease before this runs.
        LaunchedEffect(pendingRoute) {
            val outcome = if (signedIn(pendingRoute.sessionId) == pendingRoute)
                openMessages?.invoke(pendingRoute) else null
            when (outcome) {
                NoticeRouteResult.Open -> approvalHandled()
                NoticeRouteResult.Occupied -> problem = ScheduledInboxAlertWords.Occupied
                else -> problem = ScheduledInboxAlertWords.Unavailable
            }
            route = null
        }
    } else if (selectedAlert != null && alert != null) {
        val viewer by controller.state.collectAsStateWithLifecycle()
        val live by controller.sharedChat.state.collectAsStateWithLifecycle()
        val completed = completedAlertChat(alert, selectedAlert, viewer, live)
        val after: (() -> Unit)? = if (openMessages == null || completed == null) null else ({
            if (signedIn(completed.sessionId) == completed &&
                completedAlertChat(alert, selectedAlert, controller.state.value, controller.sharedChat.state.value) == completed) {
                alertSelection = null
                route = completed
            }
        })
        CanonicalSessionsDialog(controller, available = true, pending = false,
            selection = selectedAlert, continuing = true, approvalMayPresent = mayOpenAlert, afterDecision = after) {
            if (mayOpenAlert()) approvalHandled()
        }
    } else if (alert != null) {
        val status = reason ?: problem ?: cached?.takeIf { it.alert == approvalAlert }?.failure ?: when {
            !fresh && !loading && cached?.generation == generation && cached.request == request -> Words.TodayApprovalCached
            !fresh -> Words.TodayChecking
            matchingNotice == null && inbox?.incomplete == true -> Words.TodayApprovalPartial
            matchingNotice == null -> Words.ApprovalAlertUnavailable
            else -> Words.ApprovalAlertText
        }
        AlertDialog(
            onDismissRequest = approvalHandled,
            title = { Text(label(Words.SharedApprovalReview)) },
            text = { Text(label(status), Modifier.testTag("approval-alert-status")) },
            confirmButton = {
                TextButton({
                    if (!mayOpenAlert()) return@TextButton
                    val notice = matchingNotice?.forAlert(alert.generation)
                    if (problem != null) {
                        request++
                    } else if (notice != null &&
                        cached?.freshFor(generation, request, approvalAlert, System.currentTimeMillis()) == true) {
                        val session = signedIn(notice.session.sessionId)
                        val selected = management.reviewTodayApproval(scope, notice)
                        if (session == null || selected == null || selected.copy(approval = null) != session) {
                            problem = Words.ManagementReviewChanged
                        } else if (controller.state.value.phase == CanonicalViewerPhase.Closed) {
                            alertSelection = selected
                        } else {
                            val review = if (inMessenger) ActiveApprovalReview.from(alert, selected, controller, session) else null
                            if (review != null) active = review else problem = ScheduledInboxAlertWords.Occupied
                        }
                    } else if (reason == Words.ManagementVerify && controller.state.value.phase == CanonicalViewerPhase.Closed) {
                        management.refreshSharedChatAccess(scope)
                    } else request++
                }, Modifier.testTag("approval-alert-action"), enabled = !loading && (reason == null || reason == Words.ManagementVerify)) {
                    Text(label(when {
                        problem != null -> Words.Refresh
                        matchingNotice != null -> Words.SharedApprovalReview
                        nextBatch -> ApprovalScanWords.NextBatch
                        else -> Words.Refresh
                    }))
                }
            },
            dismissButton = { TextButton(approvalHandled) { Text(label(Words.Close)) } }
        )
    }

    if (overlay) return
    Word(Words.TodayLiveApprovals)
    if (state.apiScope == scope && state.profile.isNotBlank()) Text(state.profile, style = MaterialTheme.typography.labelMedium)
    TextButton({ request++ }, Modifier.testTag("today-live-approval-refresh"), enabled = reason == null && !loading) {
        Text(label(when {
            loading -> Words.TodayChecking
            nextBatch -> ApprovalScanWords.NextBatch
            else -> Words.TodayApprovalRead
        }))
    }
    (reason ?: cached?.failure)?.let {
        Text(label(it), Modifier.testTag("today-live-approval-state"), style = MaterialTheme.typography.bodySmall)
    }
    if (reason == Words.ManagementVerify && state.signedIn && state.apiScope == scope && state.profile.isNotBlank()) {
        TextButton({ management.refreshSharedChatAccess(scope) },
            Modifier.testTag("today-live-approval-verify")) { Text(label(Words.Refresh)) }
    }
    if (inbox != null) {
        Text(label(Words.TodayChecked).replace("{time}", formatted.format(Instant.ofEpochMilli(cached.observedAt))),
            style = MaterialTheme.typography.bodySmall)
        if (!fresh) Text(label(Words.TodayApprovalCached), style = MaterialTheme.typography.bodySmall)
        Text(label(Words.TodayApprovalChecked).replace("{checked}", inbox.checkedSessions.toString())
            .replace("{listed}", inbox.listedSessions.toString()), style = MaterialTheme.typography.bodySmall)
        if (inbox.incomplete) Text(label(Words.TodayApprovalPartial), style = MaterialTheme.typography.bodySmall)
        if (inbox.notices.isNotEmpty()) {
            TextButton({ showList = true }, Modifier.testTag("today-live-approval-list")) {
                Text(label(Words.TodayApprovalCount).replace("{count}", inbox.notices.size.toString()))
            }
        } else if (fresh && !inbox.incomplete) {
            Text(label(if (inbox.listedSessions == 0) Words.TodayApprovalNoLive else Words.TodayApprovalEmpty))
        }
    }

    if (showList && inbox != null) AlertDialog(
        onDismissRequest = { showList = false },
        title = { Text(label(Words.TodayLiveApprovals)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!fresh) item { Text(label(Words.TodayApprovalCached)) }
                items(inbox.notices) { notice ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(notice.session.title.ifBlank { notice.session.sessionId }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(notice.session.sessionId, style = MaterialTheme.typography.labelSmall)
                        Text(notice.request.id, style = MaterialTheme.typography.labelSmall)
                        TextButton({
                            if (cached.freshFor(generation, request, approvalAlert, System.currentTimeMillis()) &&
                                vm.profileScope.value == scope && vm.todayConnectionGeneration.value == generation &&
                                vm.connectionStatus.value == "connected") {
                                selection = management.reviewTodayApproval(scope, notice)
                                if (selection != null) showList = false
                            }
                        }, Modifier.heightIn(min = 48.dp), enabled = fresh && notice.request.reviewable) {
                            Text(label(Words.SharedApprovalReview))
                        }
                        if (!notice.request.reviewable) Text(label(Words.TodayApprovalUnreviewable))
                    }
                }
            }
        },
        confirmButton = { TextButton({ showList = false }) { Text(label(Words.Close)) } }
    )

    selection?.takeIf { reason == null && approvalAlert == null }?.let { selected ->
        CanonicalSessionsDialog(management.canonicalViewer, available = true, pending = false, selection = selected,
            continuing = true, approvalMayPresent = mayOpenAlert) {
            selection = null
            request++
        }
    }
}
