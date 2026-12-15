package org.hermesmobile.app.ui

import android.net.ConnectivityManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import javax.net.ssl.SSLException
import org.hermesmobile.app.background.ApprovalNetworkChanges
import org.hermesmobile.app.background.ScheduledInboxAlertKey
import org.hermesmobile.app.background.ScheduledInboxAlertOpen
import org.hermesmobile.app.data.CanonicalCompletionMedia
import org.hermesmobile.app.data.OpenedScheduledInboxAlert
import org.hermesmobile.app.data.TranscriptRole
import org.hermesmobile.app.data.CanonicalReviewChanged
import org.hermesmobile.app.network.GatewayUnavailable
import org.hermesmobile.app.network.HermesHttpException

internal enum class ScheduledInboxAlertWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Title("Scheduled message", "定时消息", "Dìngshí xiāoxi"),
    Checking("Checking this notification with Hermes…", "正在通过 Hermes 验证此通知…", "Zhèngzài tōngguò Hermes yànzhèng cǐ tōngzhī…"),
    SignIn("Connect to Hermes and sign in to Hermes management to open this notification.", "请连接 Hermes 并登录 Hermes 管理以打开此通知。", "Qǐng liánjiē Hermes bìng dēnglù Hermes guǎnlǐ yǐ dǎkāi cǐ tōngzhī."),
    SecureConnection("A verified HTTPS Hermes connection is required to open this notification.", "打开此通知需要经过验证的 HTTPS Hermes 连接。", "Dǎkāi cǐ tōngzhī xūyào jīngguò yànzhèng de HTTPS Hermes liánjiē."),
    Unavailable("This notification could not be opened on the current Hermes connection.", "无法通过当前的 Hermes 连接打开此通知。", "Wúfǎ tōngguò dāngqián de Hermes liánjiē dǎkāi cǐ tōngzhī."),
    Occupied("Finish your current chat or attachment review before switching conversations.",
        "请先完成当前对话或附件审阅，再切换对话。", "Qǐng xiān wánchéng dāngqián duìhuà huò fùjiàn shěnyuè, zài qiēhuàn duìhuà."),
    Retry("Retry", "重试", "Chóngshì"),
    ReadOnly("Saved conversation · read only", "已保存的对话 · 只读", "Yǐ bǎocún de duìhuà · zhǐdú"),
    Earlier("The scheduled message is outside this saved page.", "此定时消息不在当前保存页。", "Cǐ dìngshí xiāoxi bú zài dāngqián bǎocún yè."),
    Highlight("Message from this notification", "此通知中的消息", "Cǐ tōngzhī zhōng de xiāoxi")
}

internal class ScheduledInboxAlertReadError(val problem: LocalizedText) : Exception()

internal class ScheduledInboxAlertView private constructor(
    private val access: CanonicalViewerAccess,
    val opened: OpenedScheduledInboxAlert
) {
    val generation: Long get() = access.generation

    fun current(apiScope: String, current: CanonicalViewerAccess?): Boolean =
        apiScope == access.target.apiScope && access.same(current)

    fun selection(apiScope: String, current: CanonicalViewerAccess?): CanonicalViewerSelection? =
        if (this.current(apiScope, current)) CanonicalViewerSelection(
            access.target, access.home, access.generation, opened.owner.sessionId
        ) else null

    override fun toString() = "ScheduledInboxAlertView(redacted)"

    companion object {
        fun verify(
            hint: ScheduledInboxAlertKey, requested: CanonicalViewerAccess, current: CanonicalViewerAccess?,
            opened: OpenedScheduledInboxAlert
        ): ScheduledInboxAlertView {
            if (!requested.same(current) || !requested.api.base.isHttps ||
                requested.api.base.toString() != requested.target.url ||
                opened.owner.target != requested.target || opened.owner.homeId != requested.home ||
                opened.notice.noticeId != hint.value || opened.notice.sessionRef != opened.owner.sessionId
            ) throw CanonicalReviewChanged()
            return ScheduledInboxAlertView(requested, opened)
        }
    }
}

private sealed interface ScheduledInboxAlertStatus {
    data object Loading : ScheduledInboxAlertStatus
    class Ready(val view: ScheduledInboxAlertView) : ScheduledInboxAlertStatus
    class Failed(val problem: LocalizedText, val retryable: Boolean = false) : ScheduledInboxAlertStatus
}

@Composable
internal fun ScheduledInboxAlertHost(
    vm: HermesViewModel, management: ManagementViewModel, open: ScheduledInboxAlertOpen?,
    mayPresent: () -> Boolean,
    openMessages: ((CanonicalViewerSelection) -> NoticeRouteResult)? = null,
    handled: (ScheduledInboxAlertOpen) -> Unit
) {
    val apiScope by vm.profileScope.collectAsStateWithLifecycle()
    val connectionGeneration by vm.todayConnectionGeneration.collectAsStateWithLifecycle()
    val connecting by vm.connecting.collectAsStateWithLifecycle()
    val managementState = management.state.collectAsStateWithLifecycle()
    val managementGeneration = management.reviewGeneration.collectAsStateWithLifecycle()
    val allowed by rememberUpdatedState(mayPresent)
    val currentOpen by rememberUpdatedState(open)
    val generation = connectionGeneration
    fun sameConnection() = vm.profileScope.value == apiScope && vm.todayConnectionGeneration.value == generation

    var continuation by remember(apiScope, connectionGeneration, managementGeneration.value) {
        mutableStateOf<CanonicalViewerSelection?>(null)
    }
    var blocked by remember(open, generation) { mutableStateOf(false) }
    var readyToPresent by remember(open) { mutableStateOf(false) }
    LaunchedEffect(open, managementState.value.busy) {
        if (open != null && !readyToPresent && allowed() && sameConnection()) {
            continuation = null
            readyToPresent = management.prepareScheduledInboxAlertPresentation()
        }
    }
    if (open == null) {
        continuation?.takeIf { allowed() && sameConnection() }?.let { selection ->
            CanonicalSessionsDialog(management.canonicalViewer, available = true, pending = false,
                selection = selection, continuing = true) { continuation = null }
        }
        return
    }

    if (!readyToPresent) return
    key(apiScope, generation) {
        ScheduledInboxAlertPreview(
            open,
            connecting = connecting,
            mayPresent = { allowed() && currentOpen === open && sameConnection() },
            read = { management.openScheduledInboxAlert(apiScope, it) },
            viewCurrent = { view ->
                managementState.value.apiScope == apiScope &&
                    managementGeneration.value == view.generation &&
                    management.scheduledInboxAlertCurrent(view, apiScope)
            },
            continueConversation = { view ->
                if (allowed() && sameConnection() && currentOpen === open) {
                    management.scheduledInboxContinuation(view, apiScope)?.let { selected ->
                        when (openMessages?.invoke(selected) ?: NoticeRouteResult.ReaderOnly) {
                            NoticeRouteResult.Open -> handled(open)
                            NoticeRouteResult.Occupied -> blocked = true
                            NoticeRouteResult.ReaderOnly -> {
                                // A session missing from phone history still has the authenticated reader.
                                continuation = selected
                                handled(open)
                            }
                        }
                    }
                }
            },
            occupied = blocked,
            close = { handled(open) },
            readEarlier = { management.openScheduledInboxAlert(apiScope, open.key, it) },
            reviewMedia = { view, offer -> management.reviewScheduledInboxMedia(view, apiScope, offer) }
        )
    }
}

@Composable
internal fun ScheduledInboxAlertPreview(
    open: ScheduledInboxAlertOpen,
    connecting: Boolean,
    mayPresent: () -> Boolean,
    read: suspend (ScheduledInboxAlertKey) -> ScheduledInboxAlertView,
    viewCurrent: (ScheduledInboxAlertView) -> Boolean,
    continueConversation: (ScheduledInboxAlertView) -> Unit,
    close: () -> Unit,
    occupied: Boolean = false,
    readEarlier: (suspend (ScheduledInboxAlertView) -> ScheduledInboxAlertView)? = null,
    reviewMedia: ((ScheduledInboxAlertView, CanonicalCompletionMedia) -> CanonicalCompletionPreview?)? = null
) {
    var attempt by remember(open) { mutableIntStateOf(0) }
    var previousPage by remember(open) { mutableStateOf<ScheduledInboxAlertView?>(null) }
    var status by remember(open) {
        mutableStateOf<ScheduledInboxAlertStatus>(ScheduledInboxAlertStatus.Loading)
    }
    LaunchedEffect(open, connecting, attempt) {
        if (connecting || !mayPresent()) return@LaunchedEffect
        status = ScheduledInboxAlertStatus.Loading
        try {
            val previous = previousPage
            val view = if (previous == null) read(open.key) else checkNotNull(readEarlier)(previous)
            currentCoroutineContext().ensureActive()
            if (mayPresent()) status = ScheduledInboxAlertStatus.Ready(view)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (mayPresent()) status = when (error) {
                is ScheduledInboxAlertReadError -> ScheduledInboxAlertStatus.Failed(error.problem)
                is HermesHttpException -> when (error.code) {
                    401 -> ScheduledInboxAlertStatus.Failed(Words.ManagementExpired)
                    408, 429, in 500..599 -> ScheduledInboxAlertStatus.Failed(ScheduledInboxAlertWords.Unavailable, retryable = true)
                    else -> ScheduledInboxAlertStatus.Failed(ScheduledInboxAlertWords.Unavailable)
                }
                is GatewayUnavailable -> ScheduledInboxAlertStatus.Failed(ScheduledInboxAlertWords.Unavailable, retryable = true)
                is IOException -> ScheduledInboxAlertStatus.Failed(ScheduledInboxAlertWords.Unavailable, retryable = error !is SSLException)
                else -> ScheduledInboxAlertStatus.Failed(ScheduledInboxAlertWords.Unavailable)
            }
        }
    }

    if (!mayPresent()) return
    val browser = LocalUriHandler.current
    val view = (status as? ScheduledInboxAlertStatus.Ready)?.view?.takeIf { !connecting && viewCurrent(it) }
    fun currentView(expected: ScheduledInboxAlertView): Boolean =
        mayPresent() && (status as? ScheduledInboxAlertStatus.Ready)?.view === expected && viewCurrent(expected)
    val playbackRoutes = remember(open) { ApprovalNetworkChanges() }
    val application = LocalContext.current.applicationContext
    if (reviewMedia != null) {
        DisposableEffect(application, playbackRoutes) {
            val monitor = playbackRoutes.listen(application.getSystemService(ConnectivityManager::class.java))
            onDispose { monitor.close() }
        }
    }
    var playback by remember(open, view) { mutableStateOf<CanonicalCompletionPreview?>(null) }
    var playbackRoute by remember(open, view) { mutableLongStateOf(0L) }
    playback?.let { source ->
        CanonicalCompletionMediaDialog(source, playbackRoutes, playbackRoute) { playback = null }
    }
    val failure = status as? ScheduledInboxAlertStatus.Failed
    val canRetry = !connecting && failure?.retryable == true
    AlertDialog(
        onDismissRequest = close,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        modifier = Modifier.testTag("scheduled-inbox-alert"),
        title = { Text(label(ScheduledInboxAlertWords.Title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (occupied && view != null)
                    Text(label(ScheduledInboxAlertWords.Occupied), Modifier.testTag("notice-chat-occupied"))
                when {
                    view != null -> CompositionLocalProvider(LocalUriHandler provides browser) {
                        ScheduledInboxAlertConversation(
                            view.opened,
                            canAct = { playback == null && currentView(view) },
                            earlier = if (readEarlier != null && view.opened.page.nextCursor != null) {
                                {
                                    if (playback == null && currentView(view)) {
                                        previousPage = view
                                        status = ScheduledInboxAlertStatus.Loading
                                        attempt++
                                    }
                                }
                            } else null,
                            openMedia = reviewMedia?.let { review ->
                                { offer ->
                                    if (playback == null && currentView(view)) {
                                        review(view, offer)?.let { source ->
                                            playbackRoute = playbackRoutes.current
                                            playback = source
                                        }
                                    }
                                }
                            }
                        )
                    }
                    connecting || status == ScheduledInboxAlertStatus.Loading -> {
                        QuietProgress()
                        Text(label(ScheduledInboxAlertWords.Checking))
                    }
                    else -> Text(label(failure?.problem ?: ScheduledInboxAlertWords.Unavailable),
                        Modifier.testTag("scheduled-inbox-alert-unavailable"))
                }
            }
        },
        confirmButton = {
            when {
                view != null -> TextButton({
                    if (playback == null && currentView(view)) continueConversation(view)
                }, Modifier.heightIn(min = 48.dp).testTag("scheduled-inbox-alert-continue"), enabled = playback == null) {
                    Text(label(Words.SharedChatOpen))
                }
                canRetry -> TextButton({
                    if (mayPresent() && status === failure) {
                        status = ScheduledInboxAlertStatus.Loading
                        attempt++
                    }
                }, Modifier.heightIn(min = 48.dp).testTag("scheduled-inbox-alert-retry")) {
                    Text(label(ScheduledInboxAlertWords.Retry))
                }
                else -> TextButton(close) { Text(label(Words.Close)) }
            }
        },
        dismissButton = { if (view != null || canRetry) TextButton(close) { Text(label(Words.Close)) } }
    )
}

@Composable
private fun ScheduledInboxAlertConversation(
    opened: OpenedScheduledInboxAlert, canAct: () -> Boolean, earlier: (() -> Unit)?,
    openMedia: ((CanonicalCompletionMedia) -> Unit)?
) {
    val matchingIndex = opened.page.messages.indexOfFirst { it.deliveryId == opened.notice.deliveryId }
    val list = rememberLazyListState()
    LaunchedEffect(opened, matchingIndex) {
        if (matchingIndex >= 0) list.scrollToItem(matchingIndex)
    }
    Text(label(ScheduledInboxAlertWords.ReadOnly), style = MaterialTheme.typography.labelMedium)
    if (matchingIndex < 0) {
        Text(label(ScheduledInboxAlertWords.Earlier))
        if (earlier != null) TextButton(
            earlier, enabled = canAct(),
            modifier = Modifier.heightIn(min = 48.dp).testTag("scheduled-inbox-alert-earlier")
        ) { Text(label(Words.ViewerTranscriptLoadEarlier)) }
    }
    LazyColumn(state = list, modifier = Modifier.heightIn(max = 380.dp).testTag("scheduled-inbox-alert-transcript"),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(opened.page.messages) { message ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (message.deliveryId == opened.notice.deliveryId) {
                    Text(label(ScheduledInboxAlertWords.Highlight), color = MaterialTheme.colorScheme.primary)
                }
                Text(when (message.role) {
                    TranscriptRole.User -> label(Words.ViewerTranscriptYou)
                    TranscriptRole.Assistant -> "Hermes"
                    TranscriptRole.Activity -> label(Words.HermesActivity)
                }, style = MaterialTheme.typography.labelMedium)
                SelectionContainer { Text(message.text) }
                if (message.deliveryId == opened.notice.deliveryId) {
                    CanonicalTranscriptAttachments(message, canOpenLink = canAct)
                    if (openMedia != null) message.completionMedia.filter(opened::exposes).forEach { offer ->
                        CanonicalCompletionMediaButton(offer, enabled = canAct()) { openMedia(offer) }
                    }
                }
                if (message.truncated) Text(label(Words.ViewerPreviewLimited))
            }
        }
    }
}
