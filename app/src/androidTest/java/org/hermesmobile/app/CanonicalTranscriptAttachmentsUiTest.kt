package org.hermesmobile.app

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlinx.serialization.json.*
import org.hermesmobile.app.data.CanonicalTranscriptPage
import org.hermesmobile.app.data.CanonicalTranscriptMessage
import org.hermesmobile.app.data.TranscriptRole
import org.hermesmobile.app.ui.CanonicalTranscriptAttachments
import org.hermesmobile.app.ui.decodeCanonicalTranscriptImage
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CanonicalTranscriptAttachmentsUiTest {
    @get:Rule val compose = createComposeRule()

    private fun storedImage(
        width: Int, height: Int, text: String
    ) = CanonicalTranscriptPage.parse(
        buildJsonObject {
            put("session_id", "fixture")
            put("next_cursor", JsonNull)
            put("reset", true)
            put("rows", buildJsonArray {
                add(buildJsonObject {
                    put("row_kind", "message")
                    put("role", "assistant")
                    put("row_id", 11)
                    put("text", text)
                    put("media", buildJsonArray {
                        add(buildJsonObject {
                            val buffer = ByteArrayOutputStream()
                            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                            try {
                                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffer))
                            } finally {
                                bitmap.recycle()
                            }
                            val bytes = buffer.toByteArray()
                            put("kind", "image")
                            put("id", "e".repeat(64))
                            put("mime_type", "image/png")
                            put("size_bytes", bytes.size)
                            put("content_base64", Base64.getEncoder().encodeToString(bytes))
                        })
                    })
                })
            })
        }, "fixture", null, withMedia = true
    ).messages.single()

    @Test fun rejectedBatchShowsOnlyAnInertWarningForTheCurrentMessage() {
        val message = mutableStateOf(CanonicalTranscriptMessage(TranscriptRole.Activity,
            "Your report", false, "a".repeat(64), attachmentsUnavailable = true))
        compose.setContent { MaterialTheme { CanonicalTranscriptAttachments(message.value) } }
        val warning = compose.onNodeWithTag("canonical-attachments-unavailable")
        warning.assertHasNoClickAction().assertTextContains("Attachments unavailable", substring = true)
        compose.onNodeWithTag("canonical-transcript-link-0").assertDoesNotExist()
        compose.onNodeWithTag("canonical-transcript-image-0").assertDoesNotExist()
        compose.runOnIdle {
            message.value = CanonicalTranscriptMessage(TranscriptRole.Activity, "Another message", false)
        }
        warning.assertDoesNotExist()
    }

    @Test fun renderDecodesOnlyInMemoryAndBrowserOpensOnlyTheTappedLink() {
        val state = mutableStateOf(storedImage(
            13, 11, "[Review](https://safe.example/selected) ![Remote image](https://never.example/image.png)\n[image]"
        ))
        val opened = mutableListOf<String>()
        compose.setContent {
            val browser = object : UriHandler {
                override fun openUri(uri: String) { opened.add(uri) }
            }
            CompositionLocalProvider(LocalUriHandler provides browser) {
                MaterialTheme { Column { CanonicalTranscriptAttachments(state.value) } }
            }
        }
        compose.waitUntil(5000) { compose.onAllNodesWithTag("canonical-transcript-image-0").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("canonical-transcript-image-0").assertExists()
        compose.onNodeWithTag("canonical-transcript-link-0").assertExists()
        compose.onNodeWithTag("canonical-transcript-link-1").assertDoesNotExist()
        compose.runOnIdle { assertTrue(opened.isEmpty()) }
        compose.onNodeWithTag("canonical-transcript-link-0").performClick()
        compose.runOnIdle {
            assertEquals(listOf("https://safe.example/selected"), opened)
            state.value = storedImage(2049, 1, "[image]")
        }
        compose.waitUntil(5000) {
            compose.onAllNodesWithTag("canonical-transcript-image-0").fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithTag("canonical-transcript-link-0").assertDoesNotExist()
        compose.runOnIdle { assertNull(decodeCanonicalTranscriptImage(state.value.images.single())) }
    }
}
