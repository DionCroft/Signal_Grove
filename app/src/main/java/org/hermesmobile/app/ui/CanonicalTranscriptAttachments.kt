package org.hermesmobile.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.hermesmobile.app.data.CanonicalTranscriptImage
import org.hermesmobile.app.data.CanonicalTranscriptLink
import org.hermesmobile.app.data.CanonicalTranscriptMessage
import org.hermesmobile.app.data.TranscriptRole

private enum class CanonicalMediaWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    OpenLink("Open link", "打开链接", "Dǎkāi liànjiē"),
    Unavailable("Attachments unavailable. Signal Grove couldn’t verify them.",
        "附件不可用。Signal Grove 无法验证这些附件。",
        "Fùjiàn bù kě yòng. Signal Grove wúfǎ yànzhèng zhèxiē fùjiàn."),
    LinkUnavailable("No browser could open this link.", "没有浏览器能够打开此链接。", "Méiyǒu liúlǎnqì nénggòu dǎkāi cǐ liànjiē.")
}

@Composable
internal fun UnavailableAttachments(message: CanonicalTranscriptMessage) {
    if (message.attachmentsUnavailable) {
        Text(label(CanonicalMediaWords.Unavailable), Modifier.testTag("canonical-attachments-unavailable"))
    }
}

@Composable
internal fun CanonicalTranscriptAttachments(
    message: CanonicalTranscriptMessage, canOpenLink: () -> Boolean = { true }
) {
    UnavailableAttachments(message)
    if (message.role == TranscriptRole.Assistant) {
        message.images.forEachIndexed { index, image ->
            key(image) { CanonicalTranscriptImagePreview(image, index) }
        }
    }
    val links = remember(message.text) { CanonicalTranscriptLink.find(message.text) }
    val browser = LocalUriHandler.current
    var linkUnavailable by remember(message) { mutableStateOf(false) }
    for ((index, link) in links.withIndex()) {
        TextButton(
            onClick = {
                if (canOpenLink()) linkUnavailable = runCatching { browser.openUri(link.destination) }.isFailure
            },
            enabled = canOpenLink(),
            modifier = Modifier.heightIn(min = 48.dp).testTag("canonical-transcript-link-$index")
        ) {
            Text(label(CanonicalMediaWords.OpenLink) + " · " + link.host, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
    if (linkUnavailable) Text(label(CanonicalMediaWords.LinkUnavailable))
}

@Composable
private fun CanonicalTranscriptImagePreview(image: CanonicalTranscriptImage, index: Int) {
    val bitmap by produceState<Bitmap?>(null, image) {
        value = withContext(Dispatchers.Default) { decodeCanonicalTranscriptImage(image) }
    }
    bitmap?.let { preview ->
        Image(
            bitmap = preview.asImageBitmap(),
            contentDescription = label(Words.ImagePreview) + " " + (index + 1),
            modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp).testTag("canonical-transcript-image-$index"),
            contentScale = ContentScale.Fit
        )
    }
}

internal fun decodeCanonicalTranscriptImage(image: CanonicalTranscriptImage): Bitmap? =
    image.decode { bytes -> decodeCanonicalRaster(bytes, image.mimeType) }

internal fun decodeCanonicalRaster(bytes: ByteArray, mimeType: String): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outMimeType != mimeType ||
        bounds.outWidth !in 1..CanonicalTranscriptImage.MaxImageSide ||
        bounds.outHeight !in 1..CanonicalTranscriptImage.MaxImageSide) return null
    val options = BitmapFactory.Options().apply {
        inSampleSize = if (maxOf(bounds.outWidth, bounds.outHeight) > 1024) 2 else 1
    }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}
