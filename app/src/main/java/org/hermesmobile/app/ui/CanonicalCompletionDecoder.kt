package org.hermesmobile.app.ui

import android.media.AudioFormat
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.hermesmobile.app.data.CanonicalCompletionMediaKind
import org.hermesmobile.app.data.CanonicalVerifiedCompletionMedia

/** Checks the platform's interpretation before the foreground player takes ownership. */
internal suspend fun completionDecoderSupports(asset: CanonicalVerifiedCompletionMedia): Boolean =
    withContext(Dispatchers.IO) {
        withTimeoutOrNull(5_000) { probeCompletionDecoder(asset) } == true
    }

private suspend fun probeCompletionDecoder(asset: CanonicalVerifiedCompletionMedia): Boolean {
    val context = currentCoroutineContext()
    context.ensureActive()
    val source = BorrowedCompletionSource(asset) { context.isActive }
    val extractor = MediaExtractor()
    return try {
        extractor.setDataSource(source)
        context.ensureActive()
        val count = extractor.trackCount
        if (count != 1) return false
        val track = extractor.getTrackFormat(0)
        val eligible = completionDecoderTrackEligible(
            asset.offer.kind, count, track.getString(MediaFormat.KEY_MIME),
            track.integer(MediaFormat.KEY_SAMPLE_RATE),
            track.integer(MediaFormat.KEY_CHANNEL_COUNT),
            track.integer(MediaFormat.KEY_PCM_ENCODING)
        )
        if (!eligible) return false
        extractor.selectTrack(0)
        context.ensureActive()
        extractor.sampleTrackIndex == 0
    } catch (error: CancellationException) {
        throw error
    } catch (_: IOException) {
        false
    } catch (_: RuntimeException) {
        false
    } finally {
        source.close()
        extractor.release()
    }
}

internal fun completionDecoderTrackEligible(
    kind: CanonicalCompletionMediaKind,
    count: Int,
    mime: String?,
    sampleRate: Int? = null,
    channels: Int? = null,
    pcmEncoding: Int? = null
): Boolean = count == 1 && when (kind) {
    CanonicalCompletionMediaKind.Audio ->
        mime == MediaFormat.MIMETYPE_AUDIO_RAW && sampleRate != null && sampleRate in 8_000..48_000 &&
            (channels == 1 || channels == 2) &&
            // Older extractors may omit this key. Hermes has already verified the PCM16 WAV.
            (pcmEncoding == null || pcmEncoding == AudioFormat.ENCODING_PCM_16BIT)
    CanonicalCompletionMediaKind.Video -> mime == MediaFormat.MIMETYPE_VIDEO_AVC
}

private fun MediaFormat.integer(key: String): Int? = if (containsKey(key)) getInteger(key) else null

/** MediaExtractor may close this view. Only the dialog or player closes and clears the asset. */
private class BorrowedCompletionSource(
    private val asset: CanonicalVerifiedCompletionMedia,
    private val active: () -> Boolean
) : MediaDataSource() {
    private val closed = AtomicBoolean()

    override fun getSize(): Long = if (available()) asset.sizeBytes.toLong() else -1L

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
        if (available()) asset.readAt(position, buffer, offset, size) else -1

    override fun close() {
        closed.set(true)
    }

    private fun available() = !closed.get() && active()
}
