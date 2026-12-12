package org.hermesmobile.app.ui

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.hermesmobile.app.HermesApplication
import org.hermesmobile.app.data.CanonicalRetainedMediaClear

internal enum class RetainedMediaWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Keep("Keep on this phone", "保存到此手机", "Bǎocún dào cǐ shǒujī"),
    Remove("Remove saved copy", "移除已保存的副本", "Yíchú yǐ bǎocún de fùběn"),
    Kept("Saved on this phone", "已保存到此手机", "Yǐ bǎocún dào cǐ shǒujī"),
    Full("Saved media storage is full.", "已保存媒体的存储空间已满。", "Yǐ bǎocún méitǐ de cúnchǔ kōngjiān yǐ mǎn."),
    Unavailable("This saved copy could not be read.", "无法读取已保存的副本。", "Wúfǎ dúqǔ yǐ bǎocún de fùběn."),
    ChangeFailed("Saved media could not be changed.", "无法更改已保存的媒体。", "Wúfǎ gēnggǎi yǐ bǎocún de méitǐ."),
    Storage("Saved media", "已保存媒体", "Yǐ bǎocún méitǐ"),
    Access("Open a saved copy from its verified Hermes chat.", "从已经过验证的 Hermes 对话打开已保存的副本。", "Cóng yǐ jīngguò yànzhèng de Hermes duìhuà dǎkāi yǐ bǎocún de fùběn."),
    Clear("Clear saved media", "清除已保存的媒体", "Qīngchú yǐ bǎocún de méitǐ"),
    ClearPrompt("Delete all saved scheduled pictures, audio and video from this phone?",
        "从此手机删除所有已保存的定时图片、音频和视频？", "Cóng cǐ shǒujī shānchú suǒyǒu yǐ bǎocún de dìngshí túpiàn, yīnpín hé shìpín?"),
    Cleared("Deleted saved media ({count}).", "已删除的媒体文件：{count}", "Yǐ shānchú de méitǐ wénjiàn: {count}"),
    ClearPartial("Some saved media files could not be deleted.", "部分已保存的媒体文件无法删除。", "Bùfèn yǐ bǎocún de méitǐ wénjiàn wúfǎ shānchú.")
}

@Composable
internal fun RetainedCompletionMediaSettings() {
    val app = LocalContext.current.applicationContext as HermesApplication
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<CanonicalRetainedMediaClear?>(null) }

    HermesCard {
        Text(label(RetainedMediaWords.Storage), style = MaterialTheme.typography.titleMedium)
        Text(label(RetainedMediaWords.Access))
        TextButton(
            { confirm = true }, enabled = !clearing,
            modifier = Modifier.heightIn(min = 48.dp).testTag("clear-retained-completion-media")
        ) { Text(label(RetainedMediaWords.Clear)) }
        if (clearing) QuietProgress()
        if (failed) Text(label(RetainedMediaWords.ChangeFailed))
        result?.let { cleared ->
            Text(label(RetainedMediaWords.Cleared).replace("{count}", cleared.removedItems.toString()))
            if (cleared.failedEntries > 0) Text(label(RetainedMediaWords.ClearPartial))
        }
    }

    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(label(RetainedMediaWords.Clear)) },
        text = { Text(label(RetainedMediaWords.ClearPrompt)) },
        confirmButton = {
            TextButton({
                confirm = false
                clearing = true
                result = null
                failed = false
                scope.launch(Dispatchers.Main.immediate) {
                    try {
                        result = withContext(Dispatchers.IO) { app.retainedCompletionMedia.clearAll() }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        failed = true
                    } finally {
                        clearing = false
                    }
                }
            }, Modifier.heightIn(min = 48.dp).testTag("confirm-clear-retained-completion-media")) {
                Text(label(Words.Delete))
            }
        },
        dismissButton = { TextButton({ confirm = false }, Modifier.heightIn(min = 48.dp)) { Text(label(Words.Cancel)) } }
    )
}
