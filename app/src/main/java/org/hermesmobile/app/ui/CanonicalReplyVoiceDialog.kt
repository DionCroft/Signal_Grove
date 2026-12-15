package org.hermesmobile.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.hermesmobile.app.background.ApprovalNetworkChanges
import org.hermesmobile.app.data.CanonicalCompletionMedia
import org.hermesmobile.app.network.CanonicalReplyVoice
import org.hermesmobile.app.network.CanonicalReplyVoiceStatus

internal enum class ReplyVoiceWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Title("Hermes voice reply", "Hermes 语音回复", "Hermes yǔyīn huífù"),
    Review("Generate a voice note for this completed reply using the private voice configured on Hermes.",
        "用 Hermes 上配置的私密语音朗读这条已完成的回复。",
        "Yòng Hermes shàng pèizhì de sīmì yǔyīn lǎngdú zhè tiáo yǐ wánchéng de huífù."),
    Generate("Generate voice note", "生成语音", "Shēngchéng yǔyīn"),
    Check("Check voice note status", "查看语音状态", "Chákàn yǔyīn zhuàngtài"),
    Checking("Checking voice note status…", "正在查看语音状态…", "Zhèngzài chákàn yǔyīn zhuàngtài…"),
    Generating("Hermes is generating the voice note.", "Hermes 正在生成语音。", "Hermes zhèngzài shēngchéng yǔyīn."),
    Ready("Hermes prepared this voice note for the completed reply. The text stays in the chat.",
        "Hermes 已为这条完整回复准备好语音，文字会保留在对话中。",
        "Hermes yǐ wèi zhè tiáo wánzhěng huífù zhǔnbèi hǎo yǔyīn, wénzì huì bǎoliú zài duìhuà zhōng."),
    Play("Play Hermes voice", "播放 Hermes 语音", "Bōfàng Hermes yǔyīn"),
    Unavailable("Hermes could not produce a voice note for this reply.",
        "Hermes 无法为此回复生成语音。", "Hermes wúfǎ wèi cǐ huífù shēngchéng yǔyīn."),
    Unconfirmed("Voice note status could not be confirmed. Check again when connected.",
        "无法确认语音状态。请在连接后重试。", "Wúfǎ quèrèn yǔyīn zhuàngtài. Qǐng zài liánjiē hòu chóngshì.")
}

private enum class ReplyVoiceAction { Check, Generate }

@Composable
internal fun CanonicalReplyVoiceDialog(
    controller: CanonicalViewerController,
    review: CanonicalReplyVoiceReview,
    routes: ApprovalNetworkChanges,
    routeRevision: Long,
    close: () -> Unit
) {
    val onClose by rememberUpdatedState(close)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var action by remember(review) { mutableStateOf<ReplyVoiceAction?>(ReplyVoiceAction.Check) }
    var status by remember(review) { mutableStateOf<CanonicalReplyVoice?>(null) }
    var playback by remember(review) { mutableStateOf<CanonicalReplyVoice?>(null) }

    DisposableEffect(lifecycle, review) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) onClose() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(review) {
        controller.awaitReplyVoiceInvalidation(review)
        onClose()
    }
    LaunchedEffect(routes, routeRevision) {
        routes.awaitChange(routeRevision)
        onClose()
    }
    LaunchedEffect(review) {
        awaitCompletionGrantExpiry(review.access.tokens.expiresAt)
        onClose()
    }
    LaunchedEffect(review, action) {
        val operation = action ?: return@LaunchedEffect
        val generate = operation == ReplyVoiceAction.Generate
        if (generate && status?.status != CanonicalReplyVoiceStatus.Absent) {
            action = null
            return@LaunchedEffect
        }
        try {
            status = routes.observe(routeRevision) {
                controller.checkReplyVoice(review, generate)
            }
            repeat(8) {
                if (status?.status != CanonicalReplyVoiceStatus.Generating) return@LaunchedEffect
                delay(2_500)
                status = routes.observe(routeRevision) {
                    controller.checkReplyVoice(review, generate = false)
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            status = null
        } finally {
            action = null
        }
    }

    val playable = playback
    val playableOffer = playable?.offer
    if (playable != null && playableOffer != null) {
        val preview = remember(controller, review, playable) {
            object : CanonicalCompletionPreview {
                override val offer: CanonicalCompletionMedia = playableOffer
                override val generation = review.access.generation
                override val expiresAt = review.access.tokens.expiresAt
                override val allowRetention = true
                override fun current() = controller.replyVoiceCurrent(review)
                override fun storageCurrent() = controller.replyVoiceStorageCurrent(review)
                override suspend fun authorizeRetention() = controller.verifyRetainedReplyVoice(review, playable)
                override suspend fun awaitInvalidation() = controller.awaitReplyVoiceInvalidation(review)
                override suspend fun load() = controller.loadReplyVoice(review, playable)
            }
        }
        CanonicalCompletionMediaDialog(preview, routes, routeRevision) { playback = null }
        return
    }

    val voice = status
    val feedback = when (voice?.status) {
        CanonicalReplyVoiceStatus.Absent -> if (action == ReplyVoiceAction.Generate) ReplyVoiceWords.Generating else ReplyVoiceWords.Review
        CanonicalReplyVoiceStatus.Generating -> ReplyVoiceWords.Generating
        CanonicalReplyVoiceStatus.Ready -> ReplyVoiceWords.Ready
        CanonicalReplyVoiceStatus.Unavailable -> ReplyVoiceWords.Unavailable
        null -> if (action == null) ReplyVoiceWords.Unconfirmed else ReplyVoiceWords.Checking
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(label(ReplyVoiceWords.Title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(label(feedback))
                if (action != null) QuietProgress()
            }
        },
        confirmButton = {
            when (voice?.status) {
                CanonicalReplyVoiceStatus.Absent -> TextButton(
                    { action = ReplyVoiceAction.Generate },
                    Modifier.heightIn(min = 48.dp).testTag("canonical-reply-voice-generate"),
                    enabled = action == null
                ) { Text(label(ReplyVoiceWords.Generate)) }
                CanonicalReplyVoiceStatus.Ready -> TextButton(
                    { playback = voice },
                    Modifier.heightIn(min = 48.dp).testTag("canonical-reply-voice-play"),
                    enabled = action == null && voice.offer != null
                ) { Text(label(ReplyVoiceWords.Play)) }
                CanonicalReplyVoiceStatus.Generating, null -> TextButton(
                    { action = ReplyVoiceAction.Check },
                    Modifier.heightIn(min = 48.dp).testTag("canonical-reply-voice-check"),
                    enabled = action == null
                ) { Text(label(ReplyVoiceWords.Check)) }
                CanonicalReplyVoiceStatus.Unavailable -> Unit
            }
        },
        dismissButton = { TextButton(close, Modifier.heightIn(min = 48.dp)) { Text(label(Words.Close)) } }
    )
}
