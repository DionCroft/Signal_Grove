package org.hermesmobile.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import org.hermesmobile.app.data.*

/** A history read is never evidence of admission. No matching by text, title or time. */
internal fun Conversation.canInspectUnconfirmed(selected: String, profile: String): Boolean =
    key == selected && scope == profile && scope !in setOf("demo", "unconfigured") &&
        remoteId.isNotBlank() && pendingKey.isNotBlank() && runId.isBlank() && transport == "runs" &&
        status in setOf("unknown", "submitting") && !SessionOrigin.readOnly(this)

internal fun Conversation.recentText(snapshot: MessageHistory): List<MessengerBubble> {
    require(snapshot.sessionId == remoteId && remoteId.isNotBlank())
    return snapshot.rows.asReversed().asSequence()
        .filter { it.role in setOf("user", "assistant") && it.content.isNotBlank() }
        .take(12)
        .map { MessengerBubble(it.role == "user", it.content.take(2000), it.timestamp, it.content.length > 2000) }
        .toList()
}

private enum class InspectWords(override val en: String, override val zh: String, override val pin: String) : LocalizedText {
    Check("View recent text in Hermes", "查看 Hermes 中的近期消息", "Chákàn Hermes zhōng de jìnqī xiāoxi"),
    Help("Hermes didn’t return a run ID. These messages are shown newest first. Delivery is still unknown. Nothing was resent.",
        "Hermes 未返回运行标识。最新消息在前。送达状态仍未知，没有重发。", "Hermes wèi fǎnhuí yùnxíng biāozhì. Zuìxīn xiāoxi zài qián. Sòngdá zhuàngtài réng wèizhī, méiyǒu chóngfā."),
    Empty("No saved text was found.", "没有找到已保存的文本。", "Méiyǒu zhǎodào yǐ bǎocún de wénběn."),
    Failed("Couldn’t verify this chat’s history. Reconnect and check again.", "无法核实此对话的历史记录。请重新连接后再查看。", "Wúfǎ héshí cǐ duìhuà de lìshǐ jìlù. Qǐng chóngxīn liánjiē hòu zài chákàn.")
}

@Composable
internal fun InspectUnconfirmed(vm: HermesViewModel, chat: Conversation) {
    // Drop the entire preview on dismissal, selection change or loss of the connected state.
    key(chat.scope, chat.key, chat.remoteId, chat.pendingKey, chat.pendingAt) {
        var open by remember { mutableStateOf(false) }
        TextButton({ open = true }, Modifier.fillMaxWidth().testTag("messenger-check-saved")) {
            Text(label(InspectWords.Check))
        }
        if (open) {
            var rows by remember { mutableStateOf<List<MessengerBubble>?>(null) }
            var failed by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                try {
                    rows = vm.inspectUnconfirmed(chat)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    failed = true
                }
            }
            // Keep dismissal above the scrolling content, including during a keyboard resize.
            Dialog(onDismissRequest = { open = false },
                properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
                Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Column(Modifier.fillMaxWidth().imePadding().padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(label(InspectWords.Check), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                                maxLines = 3, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            IconButton({ open = false }, Modifier.size(48.dp).testTag("messenger-saved-close")) {
                                Icon(Icons.Outlined.Close, label(Words.Close))
                            }
                        }
                        LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth().testTag("messenger-saved-text"),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            item { Text(label(InspectWords.Help)) }
                            when {
                                failed -> item { Text(label(InspectWords.Failed)) }
                                rows == null -> item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                                rows.isNullOrEmpty() -> item { Text(label(InspectWords.Empty)) }
                                else -> items(rows.orEmpty()) { bubble ->
                                    Column {
                                        Text(if (bubble.fromPhone) label(Words.You) else "Hermes",
                                            style = MaterialTheme.typography.labelLarge)
                                        Text(bubble.text)
                                        if (bubble.truncated) Text(label(Words.ViewerPreviewLimited))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
