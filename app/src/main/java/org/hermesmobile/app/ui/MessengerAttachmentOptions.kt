package org.hermesmobile.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.hermesmobile.app.data.ImageCodec

internal enum class AttachmentWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Compact("Use smaller attachments this time", "本次减小附件大小", "Běn cì jiǎnxiǎo fùjiàn dàxiǎo"),
    PhotoLimit("JPEG up to 1.5 MB per photo.", "每张 JPEG 最大 1.5 MB。", "Měi zhāng JPEG zuìdà 1.5 MB."),
    FileLimit("Up to 8 MiB per image, 16 MiB per other file and 24 MiB total. Camera originals must fit in 8 MB.",
        "每张图片最多 8 MiB，其他文件每个最多 16 MiB，总计 24 MiB。相机原图最多 8 MB。",
        "Měi zhāng túpiàn zuìduō 8 MiB, qítā wénjiàn měi gè zuìduō 16 MiB, zǒngjì 24 MiB. Xiàngjī yuántú zuìduō 8 MB."),
    SmallPhoto("Still JPEG up to 1,024 px and 500 kB per photo. Transparency and animation are lost.",
        "每张转换为不超过 1,024 像素和 500 kB 的静态 JPEG。透明效果和动画将丢失。",
        "Měi zhāng zhuǎnhuàn wéi bù chāoguò 1,024 xiàngsù hé 500 kB de jìngtài JPEG. Tòumíng xiàoguǒ hé dònghuà jiāng diūshī."),
    SmallFiles("Up to 4 MiB total after resizing. Choose images up to 8 MB each. Other files stay unchanged.",
        "调整后总计最多 4 MiB。每张原图最多 8 MB。其他文件保持原样。",
        "Tiáozhěng hòu zǒngjì zuìduō 4 MiB. Měi zhāng yuántú zuìduō 8 MB. Qítā wénjiàn bǎochí yuányàng."),
    FileSupport("Private uploads are available. Hermes has not confirmed which files the model can read.",
        "支持私密上传。Hermes 尚未确认模型能读取哪些文件。",
        "Zhīchí sīmì shàngchuán. Hermes shàng wèi quèrèn móxíng néng dúqǔ nǎxiē wénjiàn."),
    Vision("Hermes has not confirmed whether this model can see images.",
        "Hermes 尚未确认此模型是否支持图像。", "Hermes shàng wèi quèrèn cǐ móxíng shìfǒu zhīchí túxiàng."),
    Audio("Model audio support is unconfirmed. Add a transcript if needed.",
        "尚未确认模型能否处理音频。必要时请附上文字稿。",
        "Shàng wèi quèrèn móxíng néngfǒu chǔlǐ yīnpín. Bìyào shí qǐng fù shàng wénzìgǎo."),
    Video("Model video support is unconfirmed. Describe key scenes.",
        "尚未确认模型能否处理视频。请描述关键画面。",
        "Shàng wèi quèrèn móxíng néngfǒu chǔlǐ shìpín. Qǐng miáoshù guānjiàn huàmiàn."),
    TextFile("The model may not read attached text. Paste key lines into your message.",
        "模型可能无法读取附件中的文字。请将关键内容粘贴到消息中。",
        "Móxíng kěnéng wúfǎ dúqǔ fùjiàn zhōng de wénzì. Qǐng jiāng guānjiàn nèiróng zhāntiē dào xiāoxi zhōng."),
    Document("Document text extraction is unconfirmed. Paste key passages.",
        "尚未确认能否提取文档文字。请粘贴关键段落。",
        "Shàng wèi quèrèn néngfǒu tíqǔ wéndàng wénzì. Qǐng zhāntiē guānjiàn duànluò."),
    Prepared("Ready on this phone. Upload starts when you tap Send.",
        "文件已在本机准备好。点按“发送”后才会上传。",
        "Wénjiàn yǐ zài běnjī zhǔnbèi hǎo. Diǎn’àn “Fāsòng” hòu cái huì shàngchuán."),
    Converted("This photo will be sent as a JPEG copy.",
        "此照片将以 JPEG 副本发送。", "Cǐ zhàopiàn jiāng yǐ JPEG fùběn fāsòng."),
    AccessLost("Signal Grove can’t read one of these files. Select the files again to grant access.",
        "Signal Grove 无法读取其中一个文件。请重新选择文件以授予访问权限。",
        "Signal Grove wúfǎ dúqǔ qízhōng yī gè wénjiàn. Qǐng chóngxīn xuǎnzé wénjiàn yǐ shòuyǔ fǎngwèn quánxiàn."),
    CompactFailed("Could not prepare these files. Check the format and size. Try fewer files or turn off smaller attachments.",
        "无法准备这些文件。请检查格式和大小，减少文件数量或关闭减小附件大小。",
        "Wúfǎ zhǔnbèi zhèxiē wénjiàn. Qǐng jiǎnchá géshì hé dàxiǎo, jiǎnshǎo wénjiàn shùliàng huò guānbì jiǎnxiǎo fùjiàn dàxiǎo."),
    Preview("Preview files", "预览文件", "Yùlǎn wénjiàn")
}

/** Describe the reviewed bytes. A successful preview or transfer cannot prove model support. */
internal fun MessengerReviewedFile.modelGuidance(): AttachmentWords = when {
    mime.startsWith("image/") -> AttachmentWords.Vision
    mime.startsWith("audio/") -> AttachmentWords.Audio
    mime.startsWith("video/") -> AttachmentWords.Video
    MessengerFilePolicy.isText(mime) -> AttachmentWords.TextFile
    else -> AttachmentWords.Document
}

/** Apply a stricter local budget only. The server capability, type checks and protocol limits still apply. */
internal object MessengerAttachmentBudget {
    const val CompactBatch = 4 * 1024 * 1024

    fun accepts(files: List<MessengerReviewedFile>, compact: Boolean): Boolean {
        if (files.size !in 1..MessengerFilePolicy.MaxFiles) return false
        val total = if (compact) CompactBatch else MessengerFilePolicy.MaxBatch
        return files.sumOf { it.size.toLong() } <= total && files.all { file ->
            val limit = when {
                !file.mime.startsWith("image/") -> MessengerFilePolicy.MaxFile
                !compact -> MessengerFilePolicy.MaxImages
                file.mime == "image/jpeg" -> ImageCodec.COMPACT_IMAGE_BYTES
                else -> 0
            }
            !file.closed && file.size in 1..limit
        }
    }
}

/** Transport capabilities never establish what the model can interpret. */
@Composable
internal fun MessengerAttachmentOptions(privateFiles: Boolean, compact: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().testTag("messenger-attachment-compact")
        .toggleable(compact, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label(AttachmentWords.Compact), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = compact, onCheckedChange = null)
    }
    val limits = when {
        compact -> label(AttachmentWords.SmallPhoto) + if (privateFiles) "\n" + label(AttachmentWords.SmallFiles) else ""
        privateFiles -> label(AttachmentWords.FileLimit)
        else -> label(AttachmentWords.PhotoLimit)
    }
    Text(limits, Modifier.testTag("messenger-attachment-limits"), style = MaterialTheme.typography.bodySmall)
    Text(label(if (privateFiles) AttachmentWords.FileSupport else AttachmentWords.Vision),
        Modifier.testTag("messenger-attachment-support"), style = MaterialTheme.typography.bodySmall)
}
