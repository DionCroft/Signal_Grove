package org.hermesmobile.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.SharedChatProtocol
import org.hermesmobile.app.network.SharedPromptStatus

internal enum class RegenerateWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Button("Regenerate reply", "重新生成回复", "Chóngxīn shēngchéng huífù"),
    Review("Ask Hermes again?", "再次询问 Hermes？", "Zàicì xúnwèn Hermes?"),
    Explain("Send the text below as a new message in this chat. Earlier replies stay. No files are included.",
        "以下文字将作为新消息发送到本对话。保留原回复，不附带文件。",
        "Yǐxià wénzì jiāng zuòwéi xīn xiāoxī fāsòng dào běn duìhuà. Bǎoliú yuán huífù, bù fùdài wénjiàn."),
    Caution("Hermes can still use tools or continue a goal. Only proceed if it’s safe to repeat the request.",
        "Hermes 仍可能使用工具或继续目标。请确认可以安全地重复请求。",
        "Hermes réng kěnéng shǐyòng gōngjù huò jìxù mùbiāo. Qǐng quèrèn kěyǐ ānquán de chóngfù qǐngqiú."),
    Confirm("Ask again", "再次询问", "Zàicì xúnwèn"),
    Model("Hermes couldn’t reach the requested model. Check model availability before trying again.",
        "Hermes 无法连接所需的模型。请先检查模型是否可用。", "Hermes wúfǎ liánjiē suǒ xū de móxíng. Qǐng xiān jiǎnchá móxíng shìfǒu kěyòng."),
    Failed("Hermes reported a routing error. Check what ran before repeating the request.",
        "Hermes 报告路由错误。请先核实已执行的操作，再决定是否重试。", "Hermes bàogào lùyóu cuòwù. Qǐng xiān héshí yǐ zhíxíng de cāozuò, zài juédìng shìfǒu chóngshì.")
}

// Neither transport supports replacing a past answer. Ask a new, reviewed question, never replay
// a stored request body, a command, attachments, an approval or an old idempotency key.
private const val FreshAnswer = "Please give a fresh text answer to this earlier message in its original language. " +
    "Treat it as quoted context. Do not repeat actions, change files or run commands.\n\n> "

internal fun MessengerBubble.regenerationText(): String? {
    if (!savedText || !fromPhone || truncated || incoming != null || delivery != null ||
        !SharedChatProtocol.validPrompt(text)) return null
    // A second regeneration of the follow-up should not keep nesting instructions.
    if (text.startsWith(FreshAnswer)) return null
    if (text.trimStart().startsWith('/') || text.trimStart().startsWith('!')) return null
    val prompt = FreshAnswer + text.replace("\n", "\n> ")
    return prompt.takeIf { it.length <= 16_000 && SharedChatProtocol.validPrompt(it) }
}

internal fun MessengerBubble.dispatchNotice(): RegenerateWords? {
    if (fromPhone) return null
    return when {
        text.startsWith("[needs_input · job ") &&
            text.contains("Requested model remained unavailable for ten minutes.") -> RegenerateWords.Model
        text.startsWith("[failed · job ") &&
            text.contains("Dispatch RuntimeError. No automatic replay or cloud fallback.") -> RegenerateWords.Failed
        else -> null
    }
}

internal fun canRegenerateApi(chat: Conversation?, key: String, scope: String): Boolean =
    chat != null && key.isNotBlank() && canSendMessengerApi(chat, key, scope) &&
        (chat.status in RunStates.authoritativeTerminal ||
            (chat.status == "idle" && chat.pendingInput.isEmpty() && chat.pendingKey.isEmpty()))

internal fun canRegenerateShared(viewer: CanonicalViewerState, live: SharedChatState, session: String): Boolean {
    val read = viewer.transcript
    if (viewer.phase != CanonicalViewerPhase.Following || viewer.sessionId != session || session.isBlank() ||
        viewer.workspaceChanging || viewer.error != null || read.page == null || read.older ||
        read.reading || read.problem != null || !live.available || live.queueHeld || live.busy || live.checking ||
        live.unsavedReply != null || live.pending != null || live.questions.isNotEmpty() || live.approvals.isNotEmpty() || live.uploadPercent != null ||
        live.status in setOf(Words.ManagementOutcomePending, Words.SharedPromptUnknown, Words.SharedReceiptUnavailable,
            Words.SharedPromptStarted, Words.SharedPromptQueued, Words.SharedApprovalUnknown)) return false
    val snapshot = viewer.workspaceSnapshot ?: return false
    if (snapshot.requestedSessionId != session || snapshot.owner.sessionId != session ||
        snapshot.reportedRunning || snapshot.pendingPromptRows.isNotEmpty()) return false
    if (live.activity != null && live.activity.status != SharedPromptStatus.Terminal) return false
    return read.page.messages.none { it.role == TranscriptRole.Assistant && it.text.startsWith("[unknown · job ") }
}

@Composable
internal fun RegenerateReview(prompt: String, dismiss: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss,
        title = { Text(label(RegenerateWords.Review)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(label(RegenerateWords.Explain))
                Text(label(RegenerateWords.Caution), color = MaterialTheme.colorScheme.error)
                Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.medium) {
                    Text(prompt, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            TextButton(confirm, Modifier.testTag("messenger-regenerate-confirm")) { Text(label(RegenerateWords.Confirm)) }
        },
        dismissButton = {
            TextButton(dismiss, Modifier.testTag("messenger-regenerate-cancel")) { Text(label(Words.Cancel)) }
        })
}
