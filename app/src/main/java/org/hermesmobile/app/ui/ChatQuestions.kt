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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import org.hermesmobile.app.network.ExactQuestionProtocol

internal enum class QuestionWords(override val en: String, override val zh: String, override val pin: String) : LocalizedText {
    Review("Review question", "查看问题", "Chákàn wèntí"),
    Answer("Your answer", "你的回答", "Nǐ de huídá"),
    Send("Send answer", "发送回答", "Fāsòng huídá"),
    Hint("Answer this question in the current chat. This does not approve a tool.", "仅回答当前对话中的问题，不会批准工具请求。", "Jǐn huídá dāngqián duìhuà zhōng de wèntí, bú huì pīzhǔn gōngjù qǐngqiú."),
    Limit("Use plain text up to 4,096 UTF-8 bytes.", "请输入不超过 4,096 个 UTF-8 字节的纯文本。", "Qǐng shūrù bù chāoguò 4,096 gè UTF-8 zìjié de chún wénběn."),
    Unknown("Answer unconfirmed. Check Hermes before doing anything else. This app will not resend it.", "回答未确认。请先检查 Hermes，本应用不会重发。", "Huídá wèi quèrèn. Qǐng xiān jiǎnchá Hermes, běn yìngyòng bú huì chóngfā."),
    Unavailable("This question could not be verified. Refresh the live chat.", "无法验证问题。请刷新实时对话。", "Wúfǎ yànzhèng wèntí. Qǐng shuāxīn shíshí duìhuà."),
    Recorded("Hermes received your answer.", "Hermes 已收到你的回答。", "Hermes yǐ shōudào nǐ de huídá.")
}

@Composable
internal fun ChatQuestions(s: SharedChatState, controller: SharedChatController, available: () -> Boolean) {
    if (!s.available) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val allowed by rememberUpdatedState(available)
    val foreground = { lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && allowed() }
    s.questionStatus?.let { Text(label(it), Modifier.testTag("question-status")) }
    for (question in s.questions) {
        TextButton({ controller.reviewQuestion(question, foreground) }, enabled = !s.busy && available(),
            modifier = Modifier.testTag("question-review-" + question.id)) {
            Text(label(QuestionWords.Review) + " · " + question.id)
        }
    }
    val review = s.questionReview ?: return
    if (!available() || review.question !in s.questions) {
        LaunchedEffect(review) { controller.dismissQuestion() }
        return
    }
    DisposableEffect(lifecycle, review) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) controller.dismissQuestion()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (controller.state.value.questionReview === review) controller.dismissQuestion()
        }
    }
    LaunchedEffect(review) { delay(115_000L); controller.dismissQuestion() }
    var answer by remember(review) { mutableStateOf("") }
    val valid = ExactQuestionProtocol.validAnswer(answer)
    AlertDialog(onDismissRequest = controller::dismissQuestion,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(label(QuestionWords.Review)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(label(QuestionWords.Hint))
                Text(review.question.question)
                OutlinedTextField(answer, { if (it.length <= 8192) answer = it },
                    modifier = Modifier.fillMaxWidth().testTag("question-draft"), enabled = !s.busy,
                    label = { Text(label(QuestionWords.Answer)) }, maxLines = 4, isError = answer.isNotBlank() && !valid)
                if (answer.isNotBlank() && !valid) Text(label(QuestionWords.Limit))
            }
        },
        confirmButton = {
            TextButton({ controller.answerQuestion(review, answer, foreground) }, enabled = valid && !s.busy,
                modifier = Modifier.testTag("question-send")) { Text(label(QuestionWords.Send)) }
        },
        dismissButton = {
            TextButton(controller::dismissQuestion, enabled = !s.busy) { Text(label(Words.Cancel)) }
        })
}
