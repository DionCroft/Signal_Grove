package org.hermesmobile.app

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.hermesmobile.app.ui.MessengerAudioReview
import org.hermesmobile.app.ui.MessengerFilePolicy
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Real Android audio player with local, synthetic silence. No microphone or server access. */
class MessengerAudioControlsTest {
    @get:Rule val compose = createComposeRule()

    private fun wav(): ByteArray {
        val rate = 16_000
        val bytes = 30 * rate * Short.SIZE_BYTES
        return ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVE".toByteArray())
            put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            putInt(rate).putInt(2 * rate).putShort(2).putShort(16)
            put("data".toByteArray()).putInt(bytes)
        }.array()
    }

    private fun awaitNode(matcher: SemanticsMatcher) {
        compose.waitUntil(10_000) {
            compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1
        }
    }

    @Test fun transcriptReviewEditsWithoutAnyAudioPermissionOrSend() {
        var transcript by mutableStateOf("")
        compose.setContent {
            MaterialTheme {
                org.hermesmobile.app.ui.VoiceTranscriptEditor(transcript, true) { transcript = it }
            }
        }
        val field = compose.onNodeWithTag("voice-note-transcript")
        field.performTextReplacement("fixture transcript")
        field.assertTextContains("fixture transcript")
        field.performTextClearance()
        compose.runOnIdle { assertEquals("",transcript) }
    }

    @Test fun localPreviewPausesSeeksAndResumesWithoutStartingOnGrantOrRestoringAfterLoss() {
        val audio = wav()
        val file = MessengerFilePolicy.read("fixture.wav", "audio/wav", audio.size.toLong(), 0) { audio.inputStream() }
        var enabled by mutableStateOf(true)
        var visible by mutableStateOf(true)
        val play = "messenger-file-audio"
        val pause = "$play-pause-resume"
        val speed = "$play-speed"
        val seek = "$play-seek"
        try {
            compose.setContent { MaterialTheme { Column { if (visible) MessengerAudioReview(file, enabled) } } }
            compose.onNodeWithTag(pause).assertDoesNotExist()
            compose.onNodeWithTag(play).assertIsEnabled().performClick()
            awaitNode(hasTestTag(pause) and isEnabled())
            compose.onNodeWithTag(pause).performClick()
            awaitNode(hasTestTag(speed) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Disabled))
            compose.onNodeWithTag(seek).performSemanticsAction(SemanticsActions.SetProgress) { set ->
                assertTrue(set(.4f))
            }
            compose.waitUntil(5_000) {
                val slider = compose.onNodeWithTag(seek).fetchSemanticsNode()
                slider.config[SemanticsProperties.ProgressBarRangeInfo].current in 0.37f..0.43f
            }
            compose.onNodeWithTag(speed).assertIsNotEnabled()
            compose.onNodeWithTag(pause).performClick()
            awaitNode(hasTestTag(speed) and isEnabled())
            compose.onNodeWithTag(speed).performClick()
            awaitNode(hasTestTag(speed) and hasText("1.25×", substring = true))
            compose.onNodeWithTag(pause).performClick()
            awaitNode(hasTestTag(speed) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Disabled))
            compose.runOnIdle { enabled = false }
            compose.onNodeWithTag(play).assertIsNotEnabled()
            compose.onNodeWithTag(pause).assertDoesNotExist()
            compose.runOnIdle { enabled = true }
            compose.onNodeWithTag(play).assertIsEnabled()
            compose.onNodeWithTag(pause).assertDoesNotExist()
            assertArrayEquals(audio, file.bytes)
        } finally {
            compose.runOnIdle { visible = false }
            compose.waitForIdle()
            file.close()
        }
    }
}
