package org.hermesmobile.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.hermesmobile.app.data.Conversation
import org.hermesmobile.app.network.SharedChatProtocol

internal enum class ThreadWords(override val en: String, override val zh: String, override val pin: String) : LocalizedText {
    Options("Message options", "消息选项", "Xiāoxi xuǎnxiàng"),
    Organize("Organize on this phone", "在本机整理", "Zài běnjī zhěnglǐ"),
    Pinned("Pinned", "已置顶", "Yǐ zhìdǐng"),
    Pin("Pin", "置顶", "Zhìdǐng"),
    Unpin("Unpin", "取消置顶", "Qǔxiāo zhìdǐng"),
    Archive("Archive on this phone", "在本机归档", "Zài běnjī guīdàng"),
    Unarchive("Move to conversations", "移回对话列表", "Yí huí duìhuà lièbiǎo"),
    Archived("Archived", "已归档", "Yǐ guīdàng"),
    SaveFailed("Couldn’t save on this phone.", "无法在本机保存。", "Wúfǎ zài běnjī bǎocún."),
    Find("Find in loaded messages", "查找已加载的消息", "Cházhǎo yǐ jiāzài de xiāoxi"),
    Matches("Matches", "匹配数", "Pǐpèi shù"),
    Quote("Quote in reply", "引用回复", "Yǐnyòng huífù"),
    Copied("Copied", "已复制", "Yǐ fùzhì"),
    CopyError("Couldn’t copy the message.", "无法复制消息。", "Wúfǎ fùzhì xiāoxi."),
    TooLong("This quote won’t fit. Select a shorter excerpt to copy.", "引用过长。请选择较短的片段复制。", "Yǐnyòng guò cháng. Qǐng xuǎnzé jiào duǎn de piànduàn fùzhì."),
    Mute("Mute on this phone", "在本机静音", "Zài běnjī jìngyīn"),
    Unmute("Unmute", "取消静音", "Qǔxiāo jìngyīn")
}

internal fun messengerQuote(original: String, draft: String): String? {
    if (original.isBlank() || original.length + draft.length > SharedChatProtocol.MaxPrompt) return null
    val quoted = original.lineSequence().joinToString("\n") { "> $it" }
    return "$quoted\n\n$draft".takeIf { it.length <= SharedChatProtocol.MaxPrompt }
}

internal val LocalMessageQuery = compositionLocalOf { "" }

@Composable
internal fun ThreadSearch(
    value: String, change: (String) -> Unit, close: () -> Unit, finish: (() -> Unit)? = null
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    OutlinedTextField(value, { change(it.take(256)) }, Modifier.fillMaxWidth().padding(horizontal = 12.dp)
        .testTag("messenger-find"), singleLine = true, placeholder = { Text(label(ThreadWords.Find)) },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = {
            keyboard?.hide()
            if (finish == null) focus.clearFocus() else finish()
        }),
        trailingIcon = { IconButton(close) { Icon(Icons.Outlined.Close, label(Words.Close)) } })
}

@Composable
internal fun BubbleActions(text: String, draft: MessengerDraft?) {
    val context = LocalContext.current
    var opened by remember(text) { mutableStateOf(false) }
    var message by remember(text) { mutableStateOf<ThreadWords?>(null) }
    LaunchedEffect(message) {
        if (message != null) { kotlinx.coroutines.delay(2500); message = null }
    }
    Box {
        IconButton({ opened = true }, Modifier.testTag("messenger-message-actions")) {
            Icon(Icons.Outlined.MoreVert, label(ThreadWords.Options))
        }
        DropdownMenu(opened, { opened = false }) {
            DropdownMenuItem(text = { Text(label(Words.Copy)) }, onClick = {
                opened = false
                message = try {
                    val clip = ClipData.newPlainText("Signal Grove", text)
                    clip.description.extras = PersistableBundle().apply {
                        putBoolean("android.content.extra.IS_SENSITIVE", true)
                    }
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                    ThreadWords.Copied
                } catch (_: Exception) { ThreadWords.CopyError }
            }, modifier = Modifier.testTag("messenger-copy"))
            if (draft != null) DropdownMenuItem(text = { Text(label(ThreadWords.Quote)) },
                enabled = draft.ready && !draft.error, onClick = {
                    opened = false
                    messengerQuote(text, draft.text)?.let(draft::edit) ?: run { message = ThreadWords.TooLong }
                }, modifier = Modifier.testTag("messenger-quote"))
        }
        message?.let { feedback ->
            DropdownMenu(true, { message = null }) { Text(label(feedback), Modifier.padding(12.dp)) }
        }
    }
}

private val Context.phoneThreadLabels by preferencesDataStore("messenger_labels_v1")

internal fun messengerLabelKey(scope: String, chat: String): String {
    val input = "${scope.length}:$scope${chat.length}:$chat".toByteArray()
    return MessageDigest.getInstance("SHA-256").digest(input).joinToString("") { "%02x".format(it) }
}

internal class PhoneLabels(val pinned: Set<String> = emptySet(), val archived: Set<String> = emptySet()) {
    fun ordered(rows: List<Conversation>, archive: Boolean): List<Conversation> {
        if (pinned.isEmpty() && archived.isEmpty()) return if (archive) emptyList() else rows
        return rows.map { it to messengerLabelKey(it.scope, it.key) }.filter { (_, key) ->
            (key in archived) == archive
        }.sortedByDescending { it.second in pinned }.map { it.first }
    }
}

internal enum class PhoneMark { Pin, Archive }
private val pins = stringSetPreferencesKey("pinned")
private val archives = stringSetPreferencesKey("archived")

@Composable
internal fun rememberPhoneLabels(): Pair<PhoneLabels, (String, PhoneMark) -> Unit> {
    val prefs = LocalContext.current.applicationContext.phoneThreadLabels
    val flow = remember(prefs) { prefs.data.map { PhoneLabels(it[pins].orEmpty(), it[archives].orEmpty()) } }
    val labels by flow.collectAsStateWithLifecycle(initialValue = PhoneLabels())
    val scope = rememberCoroutineScope()
    var problem by remember { mutableStateOf(false) }
    if (problem) AlertDialog(onDismissRequest = { problem = false },
        text = { Text(label(ThreadWords.SaveFailed)) },
        confirmButton = { TextButton({ problem = false }) { Text(label(Words.Close)) } })
    val toggle: (String, PhoneMark) -> Unit = { id, mark ->
        scope.launch {
            try {
                prefs.edit { data ->
                    val key = if (mark == PhoneMark.Pin) pins else archives
                    val values = data[key].orEmpty()
                    data[key] = if (id in values) values - id else values + id
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { problem = true }
        }
    }
    return labels to toggle
}

@Composable
internal fun RowScope.PhoneConversationActions(chat: Conversation, labels: PhoneLabels, toggle: (String, PhoneMark) -> Unit) {
    val id = remember(chat.scope, chat.key) { messengerLabelKey(chat.scope, chat.key) }
    var show by remember(id) { mutableStateOf(false) }
    if (id in labels.pinned) Icon(Icons.Outlined.Star, label(ThreadWords.Pinned), tint = MaterialTheme.colorScheme.primary)
    Box {
        IconButton({ show = true }, Modifier.testTag("messenger-organize")) {
            Icon(Icons.Outlined.MoreVert, label(ThreadWords.Organize))
        }
        DropdownMenu(show, { show = false }) {
            Text(label(ThreadWords.Organize), Modifier.padding(14.dp), style = MaterialTheme.typography.labelMedium)
            DropdownMenuItem(text = { Text(label(if (id in labels.pinned) ThreadWords.Unpin else ThreadWords.Pin)) },
                modifier = Modifier.testTag("messenger-pin"), onClick = { show = false; toggle(id, PhoneMark.Pin) })
            DropdownMenuItem(text = { Text(label(if (id in labels.archived) ThreadWords.Unarchive else ThreadWords.Archive)) },
                modifier = Modifier.testTag("messenger-archive"), onClick = { show = false; toggle(id, PhoneMark.Archive) })
        }
    }
}
