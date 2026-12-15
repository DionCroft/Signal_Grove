package org.hermesmobile.app.ui

import android.os.SystemClock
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
    Requesting("Requesting a voice note. Waiting for Hermes to confirm.",
        "已发起语音请求，等待 Hermes 确认。", "Yǐ fāqǐ yǔyīn qǐngqiú, děngdài Hermes quèrèn."),
    RequestAge("Requested from this phone {seconds} s ago.", "本机于 {seconds} 秒前发起请求。", "Běnjī yú {seconds} miǎo qián fāqǐ qǐngqiú."),
    Generating("Hermes reported voice generation in progress.",
        "Hermes 报告正在生成语音。", "Hermes bàogào zhèngzài shēngchéng yǔyīn."),
    ReportAge("This phone received that status {seconds} s ago.",
        "本机于 {seconds} 秒前收到此状态。", "Běnjī yú {seconds} miǎo qián shōudào cǐ zhuàngtài."),
    PreviousReportAge("This phone last received a generation report {seconds} s ago.",
        "本机上次收到语音生成报告是在 {seconds} 秒前。", "Běnjī shàngcì shōudào yǔyīn shēngchéng bàogào shì zài {seconds} miǎo qián."),
    Ready("Hermes prepared this voice note for the completed reply. The text stays in the chat.",
        "Hermes 已为这条完整回复准备好语音，文字会保留在对话中。",
        "Hermes yǐ wèi zhè tiáo wánzhěng huífù zhǔnbèi hǎo yǔyīn, wénzì huì bǎoliú zài duìhuà zhōng."),
    Play("Play Hermes voice", "播放 Hermes 语音", "Bōfàng Hermes yǔyīn"),
    Unavailable("Hermes reports that the voice note is unavailable for this reply.",
        "Hermes 报告此回复的语音不可用。", "Hermes bàogào cǐ huífù de yǔyīn bù kěyòng."),
    Unconfirmed("Voice note status is unconfirmed. Checking status won’t request another note.",
        "无法确认语音状态。检查状态不会再次请求生成语音。", "Wúfǎ quèrèn yǔyīn zhuàngtài. Jiǎnchá zhuàngtài bú huì zàicì qǐngqiú shēngchéng yǔyīn.")
}

@Composable
private fun ReplyVoiceTiming(signals: ReplyVoiceSignals) {
    val initial = signals.timing() ?: return
    var age by remember(signals, initial.first) { mutableStateOf(initial) }
    LaunchedEffect(signals, initial.first) {
        while (true) {
            age = signals.timing() ?: break
            delay(1_000)
        }
    }
    Text(label(age.first).replace("{seconds}", age.second.toString()), Modifier.testTag("canonical-reply-voice-timing"))
}

@Composable
internal fun CanonicalReplyVoiceDialog(
    controller: CanonicalViewerController,
    review: CanonicalReplyVoiceReview,
    routes: ApprovalNetworkChanges,
    routeRevision: Long,
    keepProgress: Boolean = false,
    close: () -> Unit
) {
    val onClose by rememberUpdatedState(close)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val signals = remember(review) { ReplyVoiceSignals(review.admission, SystemClock::elapsedRealtime) }
    val action = signals.action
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
    LaunchedEffect(signals, action) {
        signals.observe { generate ->
            routes.observe(routeRevision) { controller.checkReplyVoice(review, generate) }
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

    ReplyVoiceOptions(signals, keepProgress,
        current = { routes.current == routeRevision && controller.replyVoiceCurrent(review) },
        play = { playback = it }, close = close)
}

/** Only an already reviewed voice request can keep an inline status in Messages.
 * The original observer owns its finite polling budget. The line starts no work. */
@Composable
internal fun ReplyVoiceOptions(
    signals: ReplyVoiceSignals,
    keepProgress: Boolean,
    current: () -> Boolean,
    play: (CanonicalReplyVoice) -> Unit,
    close: () -> Unit
) {
    var expanded by remember(signals) { mutableStateOf(true) }
    if (keepProgress) {
        MessengerVoiceAction(if (expanded) null else signals) {
            if (!current()) close()
            else if (!expanded) {
                signals.reopen()
                expanded = true
            }
        }
        if (!expanded) return
    }
    val dismiss: () -> Unit = { if (keepProgress && current()) expanded = false else close() }
    val action = signals.action
    val voice = signals.voice
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(label(ReplyVoiceWords.Title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(label(signals.feedback), Modifier.testTag("canonical-reply-voice-status"))
                ReplyVoiceTiming(signals)
                if (action != null) QuietProgress()
            }
        },
        confirmButton = {
            when (voice?.status) {
                CanonicalReplyVoiceStatus.Absent -> TextButton(
                    { if (current()) signals.generate() else close() },
                    Modifier.heightIn(min = 48.dp).testTag("canonical-reply-voice-generate"),
                    enabled = action == null
                ) { Text(label(ReplyVoiceWords.Generate)) }
                CanonicalReplyVoiceStatus.Ready -> TextButton(
                    { if (current()) play(voice) else close() },
                    Modifier.heightIn(min = 48.dp).testTag("canonical-reply-voice-play"),
                    enabled = action == null && voice.offer != null
                ) { Text(label(ReplyVoiceWords.Play)) }
                CanonicalReplyVoiceStatus.Generating, null -> TextButton(
                    { if (current()) signals.check() else close() },
                    Modifier.heightIn(min = 48.dp).testTag("canonical-reply-voice-check"),
                    enabled = action == null
                ) { Text(label(ReplyVoiceWords.Check)) }
                CanonicalReplyVoiceStatus.Unavailable -> Unit
            }
        },
        dismissButton = { TextButton(dismiss, Modifier.heightIn(min = 48.dp)) { Text(label(Words.Close)) } }
    )
}
