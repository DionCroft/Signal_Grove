package org.hermesmobile.app

import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class MessengerFileOptionsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun privateShareWaitsForPreviewAndRejectsAnUnavailableGrant() {
        val target = ManagementTarget("a".repeat(64), "https://fixture.invalid/webapp/", "default", "fixture · owner")
        val owner = CanonicalViewerSelection(target, "fixture-home", 1L, "fixture-chat")
        val share = MessengerShare(files = listOf(Uri.parse("content://fixture.invalid/photo/1")), type = "image/png")
        var consumed = 0
        compose.setContent {
            MaterialTheme {
                MessengerFileReview(owner, true, share, { consumed++ }) { _, _ ->
                    fail("An ungranted share reached the draft")
                }
            }
        }
        compose.onNodeWithTag("messenger-attachment-support")
            .assertTextContains(AttachmentWords.FileSupport.en, substring = true)
        compose.onNodeWithTag("messenger-attachment-limits").assertTextContains("24 MiB", substring = true)
        compose.onNodeWithTag("messenger-file-review").assertDoesNotExist()
        compose.onNodeWithTag("messenger-attachment-compact").assertIsOff().performScrollTo().performClick().assertIsOn()
        compose.onNodeWithTag("messenger-attachment-limits").assertTextContains(AttachmentWords.SmallFiles.en, substring = true)
        val preview = compose.onNodeWithTag("messenger-file-preview")
        compose.waitForIdle()
        preview.assertIsDisplayed().assertIsEnabled().performClick()
        compose.waitForIdle()
        preview.assertDoesNotExist()
        compose.onNodeWithTag("messenger-file-review").assertIsDisplayed()
        compose.onNodeWithTag("messenger-file-problem").assertIsDisplayed()
            .assertTextContains(AttachmentWords.AccessLost.en, substring = true)
        compose.onNodeWithTag("messenger-file-accept").assertDoesNotExist()
        compose.onNodeWithText(Words.Cancel.en, substring = true).performClick()
        compose.runOnIdle { assertEquals(1, consumed) }
    }
}
