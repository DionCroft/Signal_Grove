package org.hermesmobile.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import org.hermesmobile.app.data.RetainedMediaProfile
import org.hermesmobile.app.data.RetainedMediaReview
import org.hermesmobile.app.data.CanonicalRetainedMediaStore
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
    ClearPrompt("Delete saved media for every connection and profile on this phone? Exported copies stay outside the app.",
        "删除此手机上所有连接和配置的已保存媒体？导出的副本会保留在应用外。", "Shānchú cǐ shǒujī shàng suǒyǒu liánjiē hé pèizhì de yǐ bǎocún méitǐ? Dǎochū de fùběn huì bǎoliú zài yìngyòng wài."),
    Review("Review saved media for this profile", "查看此配置的已保存媒体", "Chákàn cǐ pèizhì de yǐ bǎocún méitǐ"),
    Scope("Only private copies with a verified profile and save date are included. Older app versions did not record these details. Exported files stay untouched.",
        "仅包括已验证配置和保存日期的私有副本。旧版本没有记录这些信息。导出的文件不受影响。",
        "Jǐn bāokuò yǐ yànzhèng pèizhì hé bǎocún rìqī de sīyǒu fùběn. Jiù bǎnběn méiyǒu jìlù zhèxiē xìnxī. Dǎochū de wénjiàn bù shòu yǐngxiǎng."),
    Age("Saved at least {days} days ago", "至少 {days} 天前保存", "Zhìshǎo {days} tiān qián bǎocún"),
    AnyDate("Any save date", "任何保存日期", "Rènhé bǎocún rìqī"),
    Matched("Copies selected for deletion · {count}", "已选择要删除的副本 · {count}", "Yǐ xuǎnzé yào shānchú de fùběn · {count}"),
    Cleared("Deleted saved media ({count}).", "已删除的媒体文件：{count}", "Yǐ shānchú de méitǐ wénjiàn: {count}"),
    ClearPartial("Some saved media files could not be deleted.", "部分已保存的媒体文件无法删除。", "Bùfèn yǐ bǎocún de méitǐ wénjiàn wúfǎ shānchú.")
}

@Composable
internal fun RetainedCompletionMediaSettings(vm: HermesViewModel, management: ManagementViewModel) {
    val app = LocalContext.current.applicationContext as HermesApplication
    val scope = rememberCoroutineScope()
    val apiScope by vm.profileScope.collectAsStateWithLifecycle()
    val connecting by vm.connecting.collectAsStateWithLifecycle()
    val account by management.state.collectAsStateWithLifecycle()
    val revision by management.reviewGeneration.collectAsStateWithLifecycle()
    val profile = remember(apiScope, account, revision, connecting) {
        if (connecting) null else management.retainedMediaProfile(apiScope)
    }
    var confirm by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<CanonicalRetainedMediaClear?>(null) }

    HermesCard {
        Text(label(RetainedMediaWords.Storage), style = MaterialTheme.typography.titleMedium)
        Text(label(RetainedMediaWords.Access))
        if (profile != null && !clearing) key(profile) {
            ProfileMediaCleanup(app.retainedCompletionMedia, profile) {
                vm.profileScope.value == profile.target.apiScope && !vm.connecting.value &&
                    management.reviewGeneration.value == profile.revision && !management.state.value.busy
            }
        }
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

/** Read only when requested. A change of profile or signed-in generation disposes the entire review. */
@Composable
internal fun ProfileMediaCleanup(store: CanonicalRetainedMediaStore, profile: RetainedMediaProfile, current: () -> Boolean) {
    val work = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var days by remember { mutableStateOf(30) }
    var review by remember { mutableStateOf<RetainedMediaReview?>(null) }
    var clearing by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<CanonicalRetainedMediaClear?>(null) }
    TextButton({
        days = 30
        review = null
        result = null
        failed = false
        open = true
    }, Modifier.heightIn(min = 48.dp).testTag("retained-media-review")) { Text(label(RetainedMediaWords.Review)) }
    result?.let {
        Text(label(RetainedMediaWords.Cleared).replace("{count}", it.removedItems.toString()))
        if (it.failedEntries > 0) Text(label(RetainedMediaWords.ClearPartial))
    }
    if (!open) return
    LaunchedEffect(profile, days) {
        val requestedDays = days
        val operation = currentCoroutineContext()
        try {
            review = withContext(Dispatchers.IO) {
                store.reviewCleanup(profile, requestedDays) { operation.isActive && current() }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            failed = true
        }
    }

    val checked = review?.takeIf { it.profile == profile && it.days == days }
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = { if (!clearing) open = false },
        title = { Text(label(RetainedMediaWords.Review)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(listOf(profile.target.url, profile.target.profile, profile.target.actor).joinToString("\n"))
                Text(label(RetainedMediaWords.Scope))
                for (age in listOf(30, 7, 0)) {
                    TextButton({
                        review = null
                        failed = false
                        days = age
                    }, enabled = !clearing && age != days,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("retained-media-age-$age")) {
                        val caption = if (age == 0) label(RetainedMediaWords.AnyDate)
                            else label(RetainedMediaWords.Age).replace("{days}", age.toString())
                        Text(if (age == days) "✓ $caption" else caption)
                    }
                }
                when {
                    failed -> Text(label(RetainedMediaWords.ChangeFailed))
                    clearing || checked == null -> QuietProgress()
                    else -> Text(label(RetainedMediaWords.Matched).replace("{count}", checked.count.toString()),
                        Modifier.testTag("retained-media-count"))
                }
            }
        },
        confirmButton = {
            TextButton({
                if (clearing || checked == null || checked !== review || checked.count <= 0) return@TextButton
                clearing = true
                work.launch(Dispatchers.Main.immediate) {
                    val operation = currentCoroutineContext()
                    try {
                        result = withContext(Dispatchers.IO) {
                            store.removeReviewed(checked, profile) { operation.isActive && current() }
                        }
                        open = false
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        review = null
                        failed = true
                    } finally { clearing = false }
                }
            }, enabled = !failed && !clearing && checked != null && checked.count > 0,
                modifier = Modifier.heightIn(min = 48.dp).testTag("retained-media-delete-reviewed")) {
                Text(label(Words.Delete))
            }
        },
        dismissButton = { TextButton({ open = false }, enabled = !clearing) { Text(label(Words.Cancel)) } }
    )
}
