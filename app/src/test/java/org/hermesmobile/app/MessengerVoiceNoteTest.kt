package org.hermesmobile.app

import java.io.File
import java.io.RandomAccessFile
import org.hermesmobile.app.ui.MessengerPrivateFiles
import org.hermesmobile.app.ui.MessengerReviewedFile
import org.hermesmobile.app.ui.MessengerVoiceTake
import org.hermesmobile.app.ui.VoiceEncoder
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MessengerVoiceNoteTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun optionalTranscriptKeepsOriginalDraftAndHonorsTheWholePromptLimit() {
        val max = org.hermesmobile.app.network.SharedChatProtocol.MaxPrompt
        fun caption(text: String, addition: String) = org.hermesmobile.app.ui.voiceCaption(text, addition)
        assertEquals("", caption("", " "))
        assertEquals("Draft", caption("Draft", ""))
        assertEquals("Only words", caption("", "Only words"))
        assertEquals("Draft\nLine 1\nLine 2", caption("Draft","Line 1\nLine 2"))
        assertEquals(max, caption("x".repeat(max - 2), "z")?.length)
        assertNull(caption("x".repeat(max - 1), "z"))
        assertNull(caption("Draft", "bad\u0000text"))
    }

    private val owner = "first-context"
    private class Encoder(
        private val millis: Long = 1_420,
        private val size: Long = 1234,
        private val failStart: Boolean = false,
        private val failStop: Boolean = false
    ) : VoiceEncoder {
        lateinit var limitReached: () -> Unit
        lateinit var failed: () -> Unit
        var starts = 0
        var stops = 0
        var releases = 0
        override fun start(file: File, limit: () -> Unit, error: () -> Unit) {
            starts++
            limitReached = limit
            failed = error
            check(!failStart)
        }
        override fun finish(file: File): Long {
            stops++
            check(!failStop)
            RandomAccessFile(file, "rw").use { it.setLength(size) }
            return millis
        }
        override fun release() { releases++ }
    }

    @Test fun noCaptureWithoutBothPermissionAndForeground() {
        for ((permitted, foreground) in listOf(false to true, true to false, false to false)) {
            val output = temp.newFile()
            val encoder = Encoder()
            val take = MessengerVoiceTake(owner, output, encoder)
            take.start(permitted, foreground)
            take.start(true, true)
            assertEquals(0, encoder.starts)
            assertFalse(output.exists())
            assertNull(take.takeForDraft(owner, true))
        }
    }

    @Test fun interruptionDiscardsPartialFileAndLateCallbacksCannotRestoreIt() {
        val output = temp.newFile()
        val encoder = Encoder()
        val take = MessengerVoiceTake(owner, output, encoder)
        take.start(true, true)
        assertNull(take.takeForDraft(owner, true))
        assertNull(take.preview())
        take.interrupt()
        encoder.limitReached()
        encoder.failed()
        take.stop()
        take.discard()
        assertEquals(1, encoder.releases)
        assertEquals(0, encoder.stops)
        assertFalse(output.exists())
        assertNotNull(take.error)
        assertNull(take.takeForDraft(owner, true))
    }

    @Test fun limitStopsOnlyOnceAndRequiresReviewBeforeTransfer() {
        val output = temp.newFile()
        val encoder = Encoder(MessengerVoiceTake.MaxMillis.toLong(), MessengerVoiceTake.MaxBytes)
        val take = MessengerVoiceTake(owner, output, encoder)
        take.start(true, true)
        encoder.limitReached()
        encoder.limitReached()
        encoder.failed()
        assertEquals(MessengerVoiceTake.Phase.Review, take.phase)
        assertSame(output, take.preview())
        assertEquals(1, encoder.stops)
        assertEquals(1, encoder.releases)
        assertSame(output, take.takeForDraft(owner, true))
        assertNull(take.takeForDraft(owner, true))
        take.discard()
        assertTrue(output.exists())
    }

    @Test fun invalidAndFailedTakesDeleteFilesAndReleaseMicrophone() {
        for (encoder in listOf(Encoder(millis = 0), Encoder(size = 0),
            Encoder(millis = MessengerVoiceTake.MaxMillis + 1L), Encoder(size = MessengerVoiceTake.MaxBytes + 1),
            Encoder(failStart = true), Encoder(failStop = true))) {
            val output = temp.newFile()
            val take = MessengerVoiceTake(owner, output, encoder)
            take.start(true, true)
            take.stop()
            assertFalse(output.exists())
            assertNull(take.preview())
            assertNotNull(take.error)
            assertEquals(1, encoder.releases)
        }
    }

    @Test fun cancelChangingChatAndBackgroundRejectTheReviewedNote() {
        for (mode in 0..2) {
            val output = temp.newFile()
            val take = MessengerVoiceTake(owner, output, Encoder())
            take.start(true, true)
            take.stop()
            assertSame(output, take.preview())
            when (mode) {
                0 -> take.discard()
                1 -> assertNull(take.takeForDraft("other-context", true))
                else -> assertNull(take.takeForDraft(owner, false))
            }
            assertFalse(output.exists())
            assertNull(take.takeForDraft(owner, true))
        }
    }

    private fun file() = MessengerReviewedFile("voice-note.m4a", "audio/mp4", byteArrayOf(1, 2, 3))

    @Test fun removingAFileInvalidatesPriorSendAndClearsOnlyThatFile() {
        val draft = MessengerPrivateFiles()
        val first = file()
        val last = file()
        assertTrue(draft.attach(listOf(first, last)))
        val before = draft.files
        draft.remove(first)
        assertTrue(first.closed)
        assertArrayEquals(ByteArray(3), first.bytes)
        assertNull(draft.handOff(before))
        val displayed = draft.files
        assertEquals(listOf(last), draft.handOff(displayed))
        assertNull(draft.handOff(displayed))
        draft.dispose()
        assertFalse(last.closed)
        last.close()
    }

    @Test fun leaveAndReplacementEraseAllUnsentFilesAndLateResults() {
        val draft = MessengerPrivateFiles()
        val first = file()
        assertTrue(draft.attach(listOf(first)))
        val replacement = file()
        assertFalse(draft.attach(listOf(replacement)))
        assertTrue(replacement.closed)
        assertFalse(first.closed)
        val visible = draft.files
        draft.dispose()
        assertTrue(first.closed)
        assertArrayEquals(ByteArray(3), first.bytes)
        assertNull(draft.handOff(visible))
        val late = file()
        assertFalse(draft.attach(listOf(late)))
        assertTrue(late.closed)
    }
}
