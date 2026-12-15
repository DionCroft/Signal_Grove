package org.hermesmobile.app

import android.graphics.Bitmap
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import org.hermesmobile.app.ui.MessengerPicture
import org.junit.Rule
import org.junit.Test

class MessengerPictureUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun foregroundPreviewZoomResetsOnCloseOrReplacementAndClosesWhenItsGrantLapses() {
        val picture = mutableStateOf(Bitmap.createBitmap(256, 128, Bitmap.Config.ARGB_8888))
        val authorized = mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                MessengerPicture(picture.value, "Synthetic picture", Modifier.size(96.dp).testTag("thumbnail")) {
                    authorized.value
                }
            }
        }
        fun open() = compose.onNodeWithTag("thumbnail").performClick()
        fun canvas() = compose.onNodeWithTag("messenger-zoom-canvas")
        fun scale(text: String) = canvas().assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text))
        fun plus() = compose.onNodeWithTag("messenger-zoom-in")

        open()
        scale("100%")
        compose.onNodeWithTag("messenger-zoom-out").assertIsNotEnabled()
        plus().performClick()
        scale("200%")
        plus().performClick()
        scale("400%")
        plus().assertIsNotEnabled()
        compose.onNodeWithTag("messenger-zoom-out").performClick()
        scale("200%")
        compose.onNodeWithTag("messenger-zoom-fit").performClick()
        scale("100%")
        plus().performClick()
        compose.onNodeWithTag("messenger-zoom-close").performClick()
        canvas().assertDoesNotExist()
        open()
        scale("100%")
        compose.runOnIdle { picture.value = Bitmap.createBitmap(128, 256, Bitmap.Config.ARGB_8888) }
        canvas().assertDoesNotExist()
        open()
        scale("100%")
        compose.runOnIdle { authorized.value = false }
        canvas().assertDoesNotExist()
        open()
        canvas().assertDoesNotExist()
        compose.runOnIdle { authorized.value = true }
        canvas().assertDoesNotExist()
    }
}
