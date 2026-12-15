package org.hermesmobile.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.hermesmobile.app.data.ManagementOutcomePending
import org.hermesmobile.app.data.NativeFileChatReview
import org.hermesmobile.app.network.CanonicalScopeChanged

internal enum class FileChatWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Start("New chat for files and voice", "新建文件和语音对话", "Xīnjiàn wénjiàn hé yǔyīn duìhuà"),
    Empty("Start with a blank draft. Your current text and photos stay here.",
        "请从空白草稿开始。当前文字和照片保留在这里。",
        "Qǐng cóng kōngbái cǎogǎo kāishǐ. Dāngqián wénzì hé zhàopiàn bǎoliú zài zhèlǐ."),
    Review("Hermes will save an empty chat using this profile’s defaults. Creating it opens and closes a viewer and may run configured hooks. You’ll review opening the live chat separately. No prompt or attachment will be sent.",
        "Hermes 会按此配置的默认设置保存一个空对话。创建时会打开并关闭查看器，可能运行已配置的钩子。打开实时对话需另行确认。不会发送提示词或附件。",
        "Hermes huì àn cǐ pèizhì de mòrèn shèzhì bǎocún yí gè kōng duìhuà. Chuàngjiàn shí huì dǎkāi bìng guānbì chákànqì, kěnéng yùnxíng yǐ pèizhì de gōuzi. Dǎkāi shíshí duìhuà xū lìngxíng quèrèn. Bú huì fāsòng tíshìcí huò fùjiàn."),
    Confirm("Create empty chat", "创建空对话", "Chuàngjiàn kōng duìhuà"),
    Unsupported("Couldn’t verify private file chat support for this profile. Your draft is unchanged.",
        "无法验证此配置的私人文件对话功能。草稿未更改。",
        "Wúfǎ yànzhèng cǐ pèizhì de sīrén wénjiàn duìhuà gōngnéng. Cǎogǎo wèi gēnggǎi."),
    Missing("Hermes created the chat. Refresh Conversations and check the original profile before creating another.",
        "Hermes 已创建对话。再次创建前，请刷新对话列表并检查原配置。",
        "Hermes yǐ chuàngjiàn duìhuà. Zàicì chuàngjiàn qián, qǐng shuāxīn duìhuà lièbiǎo bìng jiǎnchá yuán pèizhì."),
    Unknown("Check the original Hermes profile and management receipts before creating another chat. Nothing will be retried automatically.",
        "再次创建前，请检查原 Hermes 配置和管理回执。不会自动重试。",
        "Zàicì chuàngjiàn qián, qǐng jiǎnchá yuán Hermes pèizhì hé guǎnlǐ huízhí. Bú huì zìdòng chóngshì."),
    Reviewed("I checked whether Hermes created this chat. Reviewing the receipt only clears the local hold.",
        "我已检查 Hermes 是否创建了此对话。确认回执只会解除本地暂停。",
        "Wǒ yǐ jiǎnchá Hermes shìfǒu chuàngjiàn le cǐ duìhuà. Quèrèn huízhí zhǐ huì jiěchú běndì zàntíng.")
}

@Composable
internal fun NewFileChatOption(host: OutgoingHostState, scope: String, draft: MessengerDraft, enabled: Boolean) {
    val phone = host.vm
    val management = host.management
    val user by management.state.collectAsStateWithLifecycle()
    val generation by management.reviewGeneration.collectAsStateWithLifecycle()
    val connection by phone.todayConnectionGeneration.collectAsStateWithLifecycle()
    val ui = rememberCoroutineScope()
    var review by remember(scope, connection, generation) { mutableStateOf<NativeFileChatReview?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember(scope, connection, generation) { mutableStateOf<LocalizedText?>(null) }
    val pictures by phone.imageDraft.collectAsStateWithLifecycle()
    val loading by phone.imageLoading.collectAsStateWithLifecycle()
    val support by phone.capabilities.collectAsStateWithLifecycle()
    val blank = draft.ready && !draft.error && draft.text.isEmpty() && host.inbox.pending == null &&
        host.inbox.selection == null && pictures == null && !loading
    fun empty() = draft.ready && !draft.error && draft.text.isEmpty() && host.inbox.pending == null &&
        host.inbox.selection == null && phone.imageDraft.value == null && !phone.imageLoading.value
    fun available() = empty() && phone.profileScope.value == scope && phone.selected.value.isEmpty() &&
        phone.todayConnectionGeneration.value == connection && management.reviewGeneration.value == generation &&
        phone.connectionStatus.value == "connected" && phone.capabilities.value?.sessions == true &&
        !phone.busy.value && !phone.controlBusy.value && !phone.connecting.value && !phone.historyLoading.value
    val signedIn = user.apiScope == scope && user.signedIn && user.identity != null && user.profile.isNotBlank()
    OutlinedButton({
        if (!busy && available()) {
            busy = true
            notice = null
            ui.launch {
                try {
                    val prepared = management.prepareFileChat(scope)
                    if (available()) review = prepared
                } catch (error: CancellationException) {
                    throw error
                } catch (_: ManagementOutcomePending) {
                    notice = FileChatWords.Unknown
                } catch (_: CanonicalScopeChanged) {
                    notice = Words.SharedChatSignIn
                } catch (_: Exception) {
                    notice = FileChatWords.Unsupported
                } finally {
                    busy = false
                }
            }
        }
    }, Modifier.fillMaxWidth().testTag("messenger-new-files"),
        enabled = signedIn && !user.busy && !busy && enabled && blank && support?.sessions == true && review == null) {
        Text(label(FileChatWords.Start))
    }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    val hint = notice ?: when {
        !blank -> FileChatWords.Empty
        !signedIn -> Words.SharedChatSignIn
        support?.sessions != true -> FileChatWords.Unsupported
        else -> null
    }
    hint?.let { Text(label(it), style = MaterialTheme.typography.bodySmall) }
    val current = review ?: return
    val target = current.binding.target
    AlertDialog(
        onDismissRequest = { if (!busy) review = null },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(label(FileChatWords.Confirm)) },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(target.url)
                Text(target.actor)
                Text(target.profile)
                Text(label(FileChatWords.Review))
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            TextButton({
                if (!busy && review === current && available()) {
                    busy = true
                    ui.launch {
                        try {
                            if (!management.createFileChat(current, phone, ::available)) notice = FileChatWords.Missing
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Exception) {
                            notice = FileChatWords.Unknown
                        } finally {
                            review = null
                            busy = false
                        }
                    }
                }
            }, Modifier.testTag("messenger-create-files"), enabled = !busy && enabled && blank && signedIn && !user.busy && support?.sessions == true) {
                Text(label(FileChatWords.Confirm))
            }
        },
        dismissButton = { TextButton({ review = null }, enabled = !busy) { Text(label(Words.Cancel)) } }
    )
}
