package org.hermesmobile.app

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.hermesmobile.app.data.AppPreferences
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.network.*
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class MessengerVoiceProgressTest {
    @get:Rule val compose = createComposeRule()
    private val owner = CanonicalFeedOwner(
        ManagementTarget("a".repeat(64), "https://fixture.invalid/", "default", "owner"),
        "b".repeat(64), "/fixture/default", "runtime", "same-chat", 1
    )
    private val admission = SharedAdmissionReference("e".repeat(32), 3)
    private val calls = CopyOnWriteArrayList<Boolean>()
    private val ready = CompletableDeferred<Unit>()
    private var current = true

    private fun reply(status: CanonicalReplyVoiceStatus) =
        CanonicalReplyVoiceProtocol.parse(owner, admission, buildJsonObject {
            put("ref", buildJsonObject {
                put("session_id", owner.sessionId)
                put("profile_id", owner.profileId)
            })
            put("admission_id", admission.id)
            put("sequence", status.sequence)
            put("status", status.wire)
            put("delivery", if (status == CanonicalReplyVoiceStatus.Ready) buildJsonObject {
                put("kind", "reply_voice")
                put("id", "c".repeat(64))
                put("attachment", buildJsonObject {
                    put("kind", "audio")
                    put("id", "d".repeat(64))
                    put("mime_type", "audio/wav")
                    put("size_bytes", 48)
                    put("sha256", "f".repeat(64))
                })
            } else JsonNull)
        })

    private fun render(otherClientStarted: Boolean) {
        compose.setContent {
            HermesAppTheme(AppPreferences(chinese = false, pinyin = false, reducedMotion = true)) {
                var reviewed by remember { mutableStateOf(false) }
                if (!reviewed) MessengerVoiceAction(null) { reviewed = true }
                else {
                    val signals = remember { ReplyVoiceSignals(admission) { 0L } }
                    LaunchedEffect(signals, signals.action) {
                        signals.observe { generate ->
                            calls += generate
                            when {
                                generate -> reply(CanonicalReplyVoiceStatus.Generating)
                                calls.size == 1 -> reply(if (otherClientStarted) CanonicalReplyVoiceStatus.Generating
                                    else CanonicalReplyVoiceStatus.Absent)
                                else -> {
                                    ready.await()
                                    reply(CanonicalReplyVoiceStatus.Ready)
                                }
                            }
                        }
                    }
                    ReplyVoiceOptions(signals, keepProgress = true, current = { current },
                        play = { fail("No automatic playback or transfer") }, close = { reviewed = false })
                }
            }
        }
        compose.onNodeWithTag("messenger-reply-voice").assertExists()
        compose.runOnIdle { assertTrue(calls.isEmpty()) }
    }

    private fun collapse() {
        compose.onNodeWithText(ReplyVoiceWords.Generating.en).assertExists()
        compose.onNodeWithText(Words.Close.en).performClick()
        compose.onNodeWithText(VoiceProgressWords.Generating.en).assertExists()
    }

    @Test fun reviewedRequestKeepsBoundedStatusVisibleAndRefreshesOnTapOnly() {
        render(otherClientStarted = false)
        compose.onNodeWithTag("messenger-reply-voice").performClick()
        compose.onNodeWithTag("canonical-reply-voice-generate").assertIsEnabled().performClick()
        collapse()
        ready.complete(Unit)
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(VoiceProgressWords.Ready.en).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(listOf(false, true, false), calls.toList())
        compose.onNodeWithTag("messenger-reply-voice").performClick()
        compose.onNodeWithTag("canonical-reply-voice-play").assertIsEnabled()
        compose.onNodeWithTag("canonical-reply-voice-generate").assertDoesNotExist()
        assertEquals(listOf(false, true, false, false), calls.toList())
    }

    @Test fun secondReaderCannotGenerateOrReadAgainFromAStaleControl() {
        render(otherClientStarted = true)
        compose.onNodeWithTag("messenger-reply-voice").performClick()
        compose.onNodeWithTag("canonical-reply-voice-generate").assertDoesNotExist()
        collapse()
        compose.waitUntil(10_000) { calls.size == 2 }
        val before = compose.runOnIdle { current = false; calls.toList() }
        compose.onNodeWithTag("messenger-reply-voice").performClick()
        compose.onNodeWithText(VoiceProgressWords.Generating.en).assertDoesNotExist()
        compose.onNodeWithTag("canonical-reply-voice-status").assertDoesNotExist()
        ready.complete(Unit)
        compose.runOnIdle {
            assertTrue(calls.isNotEmpty())
            assertTrue(calls.none { it })
            assertEquals(before, calls.toList())
        }
    }
}
