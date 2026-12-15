package org.hermesmobile.app

import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.hermesmobile.app.data.AppPreferences
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class MessengerFileOptionsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun revocationOfAnEarlierItemBeforeFinalApprovalRejectsTheWholeBatch() = mixedReview(revoke = true)
    @Test fun compactMixedShareRequiresEachApprovalAndKeepsOnlyTheAcceptedCopies() = mixedReview(revoke = false)

    private fun mixedReview(revoke: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val control = Uri.parse("content://org.hermesmobile.app.test.images")
        fun call(action: String, arg: String? = null) =
            checkNotNull(context.contentResolver.call(control, action, arg, null))
        fun opens() = call("share-check").getInt("opens", -1)
        val issued = mutableListOf<Uri>()
        fun grant(kind: String) = Uri.parse(checkNotNull(call("share-example", kind).getString("uri")))
            .also { issued.add(it) }
        fun withdraw(uri: Uri) {
            call("share-revoke", uri.lastPathSegment)
            assertEquals(PackageManager.PERMISSION_DENIED, context.checkUriPermission(
                uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }
        fun ready(tag: String): SemanticsNodeInteraction {
            val match = hasTestTag(tag) and isEnabled()
            compose.waitUntil(20_000) { compose.onAllNodes(match).fetchSemanticsNodes().size == 1 }
            return compose.onNode(match)
        }
        val owner = CanonicalViewerSelection(
            ManagementTarget("a".repeat(64), "https://fixture.invalid/webapp/", "default", "fixture · owner"),
            "fixture-home", 1L, "fixture-chat")
        val draft = MessengerPrivateFiles()
        var consumed = 0
        var accepted = 0
        try {
            val photo = grant("photo")
            grant("notes")
            if (!revoke) grant("voice")
            val before = opens()
            val caption = "https://fixture.invalid/project"
            val mixed = Intent(Intent.ACTION_SEND_MULTIPLE)
                .setComponent(ComponentName(context.packageName, MESSENGER_SHARE_ALIAS))
                .setType("*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(issued))
                .putExtra(Intent.EXTRA_TEXT, caption)
            mixed.clipData = ClipData.newRawUri("fixture", photo).apply {
                issued.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
            val share = checkNotNull(mainMessengerShare(context, mixed))
            assertEquals(issued, share.files)
            compose.setContent {
                MaterialTheme {
                    MessengerFileReview(owner, true, share, { consumed++ }) { files, compact ->
                        accepted++
                        assertTrue(compact)
                        assertTrue(draft.attach(files, compact))
                    }
                }
            }
            ready("messenger-attachment-compact").performScrollTo().performClick().assertIsOn()
            compose.onNodeWithTag("messenger-attachment-support")
                .assertTextContains(AttachmentWords.FileSupport.en, substring = true)
            assertEquals(before, opens())
            ready("messenger-file-preview").assertIsDisplayed().performClick()
            val approve = "messenger-file-accept"
            ready(approve).assertIsDisplayed()
            compose.onNodeWithTag("messenger-file-destination").assertTextContains("fixture-chat", substring = true)
            compose.onNodeWithTag("messenger-file-caption").assertTextEquals(caption)
            fun guidance(expected: AttachmentWords) {
                compose.onNodeWithTag("messenger-file-model").performScrollTo().assertIsDisplayed()
                    .assertTextEquals(expected.localized(AppPreferences(chinese = true, pinyin = true)))
                ready(approve).assertIsDisplayed()
            }
            compose.onNodeWithText("grove.jpg").assertExists()
            compose.onNodeWithTag("messenger-file-prepared").assertTextContains(AttachmentWords.Prepared.en, substring = true)
            guidance(AttachmentWords.Vision)
            assertEquals(before + issued.size, opens())
            ready(approve).performClick()
            compose.onNodeWithText("notes.md").assertExists()
            guidance(AttachmentWords.TextFile)
            compose.runOnIdle { assertEquals(0, accepted); assertTrue(draft.files.isEmpty()) }
            if (revoke) {
                withdraw(photo)
                ready(approve).performClick()
                compose.onNodeWithTag("messenger-file-problem").assertIsDisplayed()
                    .assertTextContains(AttachmentWords.AccessLost.en, substring = true)
                compose.onNodeWithTag(approve).assertDoesNotExist()
                compose.onNodeWithText("notes.md").assertDoesNotExist()
                compose.onNodeWithTag("messenger-file-model").assertDoesNotExist()
                compose.onNodeWithTag("messenger-file-prepared").assertDoesNotExist()
                compose.onNodeWithText(Words.Cancel.en, substring = true).performClick()
                compose.runOnIdle { assertEquals(0, accepted); assertTrue(draft.files.isEmpty()) }
            } else {
                ready(approve).performClick()
                compose.onNodeWithText("voice.wav").assertExists()
                guidance(AttachmentWords.Audio)
                ready("messenger-file-audio").assertIsEnabled()
                compose.runOnIdle { assertEquals(0, accepted); assertTrue(draft.files.isEmpty()) }
                ready(approve).performClick()
                compose.runOnIdle { assertEquals(1, accepted) }
                issued.forEach(::withdraw)
                compose.runOnIdle {
                    assertEquals(listOf("image/jpeg", "text/markdown", "audio/wav"), draft.files.map { it.mime })
                    assertTrue(draft.files.all { !it.closed && it.size > 0 })
                    assertEquals("# Orchard notes", draft.files[1].bytes.decodeToString())
                }
            }
            compose.runOnIdle { assertEquals(1, consumed) }
            assertEquals(before + issued.size, opens())
        } finally {
            draft.dispose()
            issued.forEach { call("share-revoke", it.lastPathSegment) }
        }
    }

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
