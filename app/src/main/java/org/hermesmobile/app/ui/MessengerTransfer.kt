package org.hermesmobile.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal enum class TransferWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Upload("Uploading privately", "正在私密上传", "Zhèngzài sīmì shàngchuán"),
    Stopped("Upload stopped before sending. To resume while Hermes retains the transfer, select the same files in the same order with the same size setting.",
        "上传在发送前已停止。服务器保留传输时，可按原顺序选择相同文件并使用相同的大小设置继续。",
        "Shàngchuán zài fāsòng qián yǐ tíngzhǐ. Fúwùqì bǎoliú chuánshū shí, kě àn yuán shùnxù xuǎnzé xiāngtóng wénjiàn bìng shǐyòng xiāngtóng de dàxiǎo shèzhì jìxù."),
    Files("Attachments", "附件", "Fùjiàn")
}

@Composable
internal fun TransferProgress(percent: Int, stop: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label(TransferWords.Upload) + " $percent%", style = MaterialTheme.typography.bodySmall)
            LinearProgressIndicator({ percent / 100f }, Modifier.fillMaxWidth())
        }
        TextButton(stop) { Text(label(Words.Cancel)) }
    }
}
