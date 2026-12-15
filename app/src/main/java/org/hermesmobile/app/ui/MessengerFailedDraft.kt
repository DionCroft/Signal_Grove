package org.hermesmobile.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

private enum class FailedDraftWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Review("Restore text from failed message?", "恢复失败消息的文字？", "Huīfù shībài xiāoxī de wénzì?"),
    Caution("Hermes reported a failure. Some actions may have run. Check the conversation before sending again. Restore puts only the text in your draft. It sends nothing and adds no files. Starting a new draft replaces this copy.",
        "Hermes 报告失败。部分操作可能已执行。请先查看对话，再决定是否重新发送。恢复只将文字填入草稿，不会发送或添加文件。新草稿会替换这份副本。",
        "Hermes bàogào shībài. Bùfen cāozuò kěnéng yǐ zhíxíng. Qǐng xiān chákàn duìhuà, zài juédìng shìfǒu chóngxīn fāsòng. Huīfù zhǐ jiāng wénzì tiánrù cǎogǎo, bú huì fāsòng huò tiānjiā wénjiàn. Xīn cǎogǎo huì tìhuàn zhè fèn fùběn."),
    Restore("Restore draft text", "恢复草稿文字", "Huīfù cǎogǎo wénzì"),
    Discard("Discard saved text", "丢弃保存的文字", "Diūqì bǎocún de wénzì")
}

/** Local draft actions only. There is no send or regenerate callback in this review. */
@Composable
internal fun MessengerFailedDraft(draft: MessengerDraft, review: FailedDraftReview) {
    var reviewing by remember(draft, review) { mutableStateOf(false) }
    TextButton({ reviewing = true }, Modifier.heightIn(min = 48.dp).testTag("messenger-failed-draft-review")) {
        Text(label(FailedDraftWords.Review))
    }
    if (reviewing) AlertDialog(
        onDismissRequest = { reviewing = false },
        title = { Text(label(FailedDraftWords.Review)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(label(FailedDraftWords.Caution))
                TextButton({
                    reviewing = false
                    draft.resolveFailure(review, restore = false)
                }, Modifier.testTag("messenger-failed-draft-discard")) {
                    Text(label(FailedDraftWords.Discard))
                }
            }
        },
        confirmButton = {
            TextButton({
                reviewing = false
                draft.resolveFailure(review, restore = true)
            }, Modifier.testTag("messenger-failed-draft-restore")) {
                Text(label(FailedDraftWords.Restore))
            }
        },
        dismissButton = { TextButton({ reviewing = false }) { Text(label(Words.Cancel)) } }
    )
}
