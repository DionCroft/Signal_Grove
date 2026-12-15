package org.hermesmobile.app.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ZoomIn
import androidx.compose.material.icons.outlined.ZoomOut
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.roundToInt

private enum class PictureWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    In("Zoom in", "放大", "Fàngdà"),
    Out("Zoom out", "缩小", "Suōxiǎo"),
    Fit("Fit to screen", "适应屏幕", "Shìyìng píngmù")
}

/** Pan is measured from the center of the fitted raster. Never drag a letterboxed axis off center. */
internal data class PictureZoom(val scale: Float = 1f, val x: Float = 0f, val y: Float = 0f) {
    fun move(
        image: IntSize, view: IntSize, factor: Float, dx: Float = 0f, dy: Float = 0f,
        focusX: Float = 0f, focusY: Float = 0f
    ): PictureZoom {
        if (image.width <= 0 || image.height <= 0 || view.width <= 0 || view.height <= 0 ||
            !factor.isFinite() || factor <= 0f || !dx.isFinite() || !dy.isFinite() ||
            !focusX.isFinite() || !focusY.isFinite()) return this
        val next = (scale * factor).coerceIn(1f, Max)
        if (next == 1f) return PictureZoom()
        val fit = minOf(view.width.toFloat() / image.width, view.height.toFloat() / image.height)
        val maxX = ((image.width * fit * next - view.width) / 2f).coerceAtLeast(0f)
        val maxY = ((image.height * fit * next - view.height) / 2f).coerceAtLeast(0f)
        val shiftedX = (x - focusX) * (next / scale) + focusX + dx
        val shiftedY = (y - focusY) * (next / scale) + focusY + dy
        if (!shiftedX.isFinite() || !shiftedY.isFinite()) return this
        return PictureZoom(next, shiftedX.coerceIn(-maxX, maxX), shiftedY.coerceIn(-maxY, maxY))
    }

    companion object { const val Max = 4f }
}

/** Reuse the already decoded foreground preview. No second fetch, decode, file or saved state. */
@Composable
internal fun MessengerPicture(
    bitmap: Bitmap, description: String, modifier: Modifier, current: () -> Boolean = { true }
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var expanded by remember(bitmap, lifecycle) { mutableStateOf(false) }
    val raster = remember(bitmap) { bitmap.asImageBitmap() }
    Image(raster, description, modifier.clickable(onClickLabel = label(Words.EnlargeImage)) {
        if (lifecycle.currentState == Lifecycle.State.RESUMED && current()) expanded = true
    }, contentScale = ContentScale.Fit)
    if (!expanded) return
    if (!current()) {
        SideEffect { expanded = false }
        return
    }
    DisposableEffect(lifecycle, bitmap) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_DESTROY) expanded = false
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    Dialog(
        onDismissRequest = { expanded = false },
        properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn,
            decorFitsSystemWindows = false)
    ) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding()) {
                val image = IntSize(bitmap.width, bitmap.height)
                var view by remember(bitmap) { mutableStateOf(IntSize.Zero) }
                var zoom by remember(bitmap, view) { mutableStateOf(PictureZoom()) }
                val percent = (zoom.scale * 100).roundToInt().toString() + "%"
                Box(Modifier.weight(1f).fillMaxWidth().clipToBounds().onSizeChanged { view = it }
                    .testTag("messenger-zoom-canvas").semantics { stateDescription = percent }
                    .pointerInput(bitmap, view) {
                        detectTransformGestures { center, pan, factor, _ ->
                            if (center != Offset.Unspecified && pan != Offset.Unspecified) {
                                zoom = zoom.move(image, view, factor, pan.x, pan.y,
                                    center.x - view.width / 2f, center.y - view.height / 2f)
                            }
                        }
                    }
                    .pointerInput(bitmap, view) {
                        detectTapGestures(onDoubleTap = { tap ->
                            zoom = if (zoom.scale > 1f) PictureZoom() else zoom.move(image, view, 2f,
                                focusX = tap.x - view.width / 2f, focusY = tap.y - view.height / 2f)
                        })
                    }) {
                    Image(raster, description, Modifier.fillMaxSize().graphicsLayer {
                        scaleX = zoom.scale
                        scaleY = zoom.scale
                        translationX = zoom.x
                        translationY = zoom.y
                    }, contentScale = ContentScale.Fit)
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ zoom = zoom.move(image, view, .5f) }, Modifier.testTag("messenger-zoom-out"),
                        enabled = zoom.scale > 1f) { Icon(Icons.Outlined.ZoomOut, label(PictureWords.Out)) }
                    val fitLabel = label(PictureWords.Fit)
                    TextButton({ zoom = PictureZoom() }, Modifier.weight(1f, fill = false).heightIn(min = 48.dp)
                        .testTag("messenger-zoom-fit").semantics { contentDescription = fitLabel }) {
                        Text(percent, maxLines = 1)
                    }
                    IconButton({ zoom = zoom.move(image, view, 2f) }, Modifier.testTag("messenger-zoom-in"),
                        enabled = zoom.scale < PictureZoom.Max) { Icon(Icons.Outlined.ZoomIn, label(PictureWords.In)) }
                    IconButton({ expanded = false }, Modifier.testTag("messenger-zoom-close")) {
                        Icon(Icons.Outlined.Close, label(Words.Close))
                    }
                }
            }
        }
    }
}
