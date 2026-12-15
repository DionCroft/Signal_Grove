package org.hermesmobile.app.local

import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.hermesmobile.app.BuildConfig

/** Read the existing verified Quick Capture pack. This path cannot acquire a pack or open a microphone. */
internal class VoiceNoteTranscriber(
    context: Context,
    private val modelFolder: File = File(context.noBackupFilesDir, "media-capture-models")
) {
    private val app = context.applicationContext

    private fun installed() = if (BuildConfig.MESSENGER) null
        else MediaCaptureModels(modelFolder).installed(MediaCaptureKind.RECORDING)

    suspend fun available() = withContext(Dispatchers.IO) { installed() != null }

    suspend fun transcribe(file: File): String = withContext(Dispatchers.Default) {
        engine.withLock {
            val model = checkNotNull(installed())
            val pcm = VoiceNotePcm.decode(file) { ensureActive() }
            try {
                ensureActive()
                val text = MediaCaptureEngines(app).transcript(pcm, model) { ensureActive() }
                ensureActive()
                require(text.isNotBlank())
                text
            } finally {
                pcm.fill(0)
            }
        }
    }

    private companion object {
        val engine = Mutex()
    }
}
