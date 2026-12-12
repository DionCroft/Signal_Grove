package org.hermesmobile.app.ui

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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.hermesmobile.app.background.ScheduledInboxAlertKey
import org.hermesmobile.app.data.OpenedScheduledInboxAlert
import org.hermesmobile.app.data.TranscriptRole
import org.hermesmobile.app.data.CanonicalReviewChanged
import org.hermesmobile.app.network.HermesHttpException

internal enum class ScheduledInboxAlertWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Title("Scheduled message", "定时消息", "Dìngshí xiāoxi"),
    Checking("Checking this notification with Hermes…", "正在通过 Hermes 验证此通知…", "Zhèngzài tōngguò Hermes yànzhèng cǐ tōngzhī…"),
    SignIn("Connect to Hermes and sign in to Hermes management to open this notification.", "请连接 Hermes 并登录 Hermes 管理以打开此通知。", "Qǐng liánjiē Hermes bìng dēnglù Hermes guǎnlǐ yǐ dǎkāi cǐ tōngzhī."),
    SecureConnection("A verified HTTPS Hermes connection is required to open this notification.", "打开此通知需要经过验证的 HTTPS Hermes 连接。", "Dǎkāi cǐ tōngzhī xūyào jīngguò yànzhèng de HTTPS Hermes liánjiē."),
    Unavailable("This notification could not be opened on the current Hermes connection.", "无法通过当前的 Hermes 连接打开此通知。", "Wúfǎ tōngguò dāngqián de Hermes liánjiē dǎkāi cǐ tōngzhī."),
    ReadOnly("Saved conversation · read only", "已保存的对话 · 只读", "Yǐ bǎocún de duìhuà · zhǐdú"),
    Earlier("The scheduled message is outside the newest saved page.", "此定时消息不在最新一页。", "Cǐ dìngshí xiāoxi bú zài zuìxīn yī yè."),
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
    class Failed(val problem: LocalizedText) : ScheduledInboxAlertStatus
}

@Composable
internal fun ScheduledInboxAlertHost(
    vm: HermesViewModel, management: ManagementViewModel, hint: String?,
    mayPresent: () -> Boolean, handled: (String) -> Unit
) {
    val apiScope by vm.profileScope.collectAsStateWithLifecycle()
    val connectionGeneration by vm.todayConnectionGeneration.collectAsStateWithLifecycle()
    val connecting by vm.connecting.collectAsStateWithLifecycle()
    val managementState by management.state.collectAsStateWithLifecycle()
    val managementGeneration by management.reviewGeneration.collectAsStateWithLifecycle()
    val allowed by rememberUpdatedState(mayPresent)
    val currentHint by rememberUpdatedState(hint)
    val key = remember(hint) { ScheduledInboxAlertKey.parse(hint) }
    val generation = connectionGeneration
    fun sameConnection() = vm.profileScope.value == apiScope && vm.todayConnectionGeneration.value == generation

    var continuation by remember(apiScope, connectionGeneration, managementGeneration) {
        mutableStateOf<CanonicalViewerSelection?>(null)
    }
    var readyToPresent by remember(key) { mutableStateOf(false) }
    LaunchedEffect(key, managementState.busy) {
        if (key != null && !readyToPresent && allowed() && sameConnection()) {
            continuation = null
            readyToPresent = management.prepareScheduledInboxAlertPresentation()
        }
    }
    if (key == null) {
        continuation?.takeIf { allowed() && sameConnection() }?.let { selection ->
            CanonicalSessionsDialog(management.canonicalViewer, available = true, pending = false,
                selection = selection, continuing = true) { continuation = null }
        }
        return
    }

    if (!readyToPresent) return
    var status by remember(key, apiScope, generation) {
        mutableStateOf<ScheduledInboxAlertStatus>(ScheduledInboxAlertStatus.Loading)
    }
    LaunchedEffect(key, apiScope, generation, connecting) {
        if (connecting || !allowed()) return@LaunchedEffect
        fun presentCurrent() = allowed() && currentHint == key.value && sameConnection()
        status = ScheduledInboxAlertStatus.Loading
        try {
            val view = management.openScheduledInboxAlert(apiScope, key)
            currentCoroutineContext().ensureActive()
            if (presentCurrent()) status = if (management.scheduledInboxAlertCurrent(view, apiScope))
                ScheduledInboxAlertStatus.Ready(view)
            else ScheduledInboxAlertStatus.Failed(ScheduledInboxAlertWords.Unavailable)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (presentCurrent()) status = ScheduledInboxAlertStatus.Failed(when {
                error is ScheduledInboxAlertReadError -> error.problem
                error is HermesHttpException && error.code == 401 -> Words.ManagementExpired
                else -> ScheduledInboxAlertWords.Unavailable
            })
        }
    }

    if (!allowed() || !sameConnection()) return
    val view = (status as? ScheduledInboxAlertStatus.Ready)?.view?.takeIf {
        !connecting && managementState.apiScope == apiScope && managementGeneration == it.generation &&
            management.scheduledInboxAlertCurrent(it, apiScope)
    }
    val close = { handled(key.value) }
    AlertDialog(
        onDismissRequest = close,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        modifier = Modifier.testTag("scheduled-inbox-alert"),
        title = { Text(label(ScheduledInboxAlertWords.Title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    view != null -> ScheduledInboxAlertConversation(view.opened)
                    status == ScheduledInboxAlertStatus.Loading -> {
                        QuietProgress()
                        Text(label(ScheduledInboxAlertWords.Checking))
                    }
                    else -> Text(label((status as? ScheduledInboxAlertStatus.Failed)?.problem
                        ?: ScheduledInboxAlertWords.Unavailable), Modifier.testTag("scheduled-inbox-alert-unavailable"))
                }
            }
        },
        confirmButton = {
            if (view == null) TextButton(close) { Text(label(Words.Close)) }
            else TextButton({
                if (allowed() && currentHint == key.value && sameConnection()) management.scheduledInboxContinuation(view, apiScope)?.let {
                    continuation = it
                    close()
                }
            }, Modifier.heightIn(min = 48.dp).testTag("scheduled-inbox-alert-continue")) {
                Text(label(Words.SharedChatOpen))
            }
        },
        dismissButton = { if (view != null) TextButton(close) { Text(label(Words.Close)) } }
    )
}

@Composable
private fun ScheduledInboxAlertConversation(opened: OpenedScheduledInboxAlert) {
    val matchingIndex = opened.page.messages.indexOfFirst { it.deliveryId == opened.notice.deliveryId }
    val list = rememberLazyListState()
    LaunchedEffect(opened, matchingIndex) {
        if (matchingIndex >= 0) list.scrollToItem(matchingIndex)
    }
    Text(label(ScheduledInboxAlertWords.ReadOnly), style = MaterialTheme.typography.labelMedium)
    if (matchingIndex < 0) Text(label(ScheduledInboxAlertWords.Earlier))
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
                if (message.truncated) Text(label(Words.ViewerPreviewLimited))
            }
        }
    }
}
