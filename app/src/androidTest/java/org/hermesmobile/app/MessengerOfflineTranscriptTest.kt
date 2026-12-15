package org.hermesmobile.app

import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.hermesmobile.app.local.*
import org.hermesmobile.app.ui.VoiceTranscriptAction
import org.hermesmobile.app.ui.VoiceTranscriptEditor
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class MessengerOfflineTranscriptTest {
    @get:Rule val compose = createComposeRule()

    private val button = hasTestTag("voice-note-transcribe")
    private val field = hasTestTag("voice-note-transcript")
    private val status = hasTestTag("voice-note-local-info")
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val file = File("fixture.m4a")
    private var text by mutableStateOf("")
    private var active by mutableStateOf(file)
    private var duration by mutableLongStateOf(2_000)
    private var accepts = 0

    private fun show(ready: Boolean, recognize: suspend (File) -> String) {
        compose.setContent {
            MaterialTheme {
                Column {
                    VoiceTranscriptAction(active, duration, text, { ready }, recognize) {
                        accepts++
                        text = it
                    }
                    VoiceTranscriptEditor(text, true) { text = it }
                }
            }
        }
    }
    private fun waitFor(matcher: SemanticsMatcher) {
        compose.waitUntil(10_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1 }
    }

    @Test fun missingPackAndLongNotesAlwaysLeaveManualEntryAvailable() {
        show(false) { error("Unexpected recognition") }
        waitFor(status)
        compose.onNode(status).assertTextContains("Quick Capture", substring = true)
        compose.onNode(button).assertDoesNotExist()
        compose.runOnIdle { duration = 20_001 }
        compose.onNode(status).assertTextContains("20 seconds", substring = true)
        compose.onNode(button).assertDoesNotExist()
        compose.onNode(field).performTextReplacement("manual")
        compose.runOnIdle { assertEquals(0, accepts); assertEquals("manual", text) }
    }

    @Test fun recognitionStartsOnTapAllowsCorrectionAndDoesNotRunAgainOnClear() {
        var reads = 0
        show(true) { source ->
            assertEquals(file, source)
            reads++
            "green window"
        }
        waitFor(button)
        compose.runOnIdle { assertEquals(0, reads) }
        compose.onNode(button).performClick()
        compose.onNode(field).assertTextContains("green window").performTextReplacement("green door")
        compose.onNode(button).assertDoesNotExist()
        compose.onNode(field).performTextClearance()
        waitFor(button)
        compose.runOnIdle { assertEquals(1, accepts); assertEquals(1, reads); assertEquals("", text) }
    }

    @Test fun delayedResultCannotReplaceTypedWordsOrEnterTheNextTake() {
        val first = CompletableDeferred<String>()
        val second = CompletableDeferred<String>()
        var starts = 0
        show(true) {
            val pending = if (++starts == 1) first else second
            withContext(NonCancellable) { pending.await() }
        }
        waitFor(button)
        compose.onNode(button).performClick()
        compose.onNode(button).assertIsNotEnabled()
        compose.onNode(field).performTextReplacement("my words")
        compose.runOnIdle { first.complete("stale") }
        compose.onNode(field).assertTextContains("my words").performTextClearance()
        waitFor(button)
        compose.onNode(button).performClick()
        compose.onNode(button).assertIsNotEnabled()
        compose.runOnIdle { active = File("another.m4a") }
        compose.waitForIdle()
        compose.runOnIdle { second.complete("earlier note") }
        compose.runOnIdle { assertEquals(0, accepts); assertEquals("", text); assertEquals(2, starts) }
    }

    @Test fun decoderFailureRetainsTheReviewWithoutReturningAnErrorOrSendingAudio() {
        show(true) { error("private path or text") }
        waitFor(button)
        compose.onNode(button).performClick()
        compose.onNode(status).assertTextContains("Couldn’t transcribe", substring = true)
        compose.onNodeWithText("private path", substring = true).assertDoesNotExist()
        compose.onNode(button).assertIsEnabled()
        compose.runOnIdle { assertEquals(0, accepts) }
    }

    /** Ordinary CI uses an empty, private pack folder. The opt-in fixture also runs real Vosk. */
    @Test fun localRecognizerNeedsTheVerifiedPackAndNeverReadsTheNetwork() = runBlocking<Unit> {
        val run = InstrumentationRegistry.getArguments().getString("voiceNoteModelRun")
        val id = run ?: java.util.UUID.randomUUID().toString().replace("-", "")
        require(id.matches(Regex("[0-9a-f]{32}")))
        val root = File(context.noBackupFilesDir, "synthetic-note-$id")
        val folder = File(root, "pack")
        val service = VoiceNoteTranscriber(context, folder)
        assertFalse(service.available())
        val recording = File(root, "synthetic.m4a")
        assertTrue(runCatching { service.transcribe(recording) }.exceptionOrNull() is IllegalStateException)
        if (run == null) return@runBlocking
        require(context.packageName == "org.hermesmobile.app.debug" && Build.HARDWARE in setOf("ranchu", "goldfish"))
        require(root.canonicalFile.parentFile == context.noBackupFilesDir.canonicalFile)
        fun offline() = assertEquals(1, Settings.Global.getInt(context.contentResolver, "airplane_mode_on", 0))
        offline()
        val kind = MediaCaptureKind.RECORDING
        File(root, kind.fileName).inputStream().use { MediaCaptureModels(folder).install(kind, it) {} }
        assertTrue(service.available())
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val before = digest.digest(recording.readBytes())
        val words = service.transcribe(recording).lowercase()
        assertTrue("Expected first sentence", "green" in words && "window" in words)
        assertTrue("Expected last sentence", "seven" in words && "flowers" in words)
        assertArrayEquals(before, digest.digest(recording.readBytes()))
        offline()
    }
}
