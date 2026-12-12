package org.hermesmobile.app.ui

import android.media.AudioFormat
import android.media.MediaCodecInfo
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.IOException
import java.nio.ByteBuffer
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
        if (count !in 1..2) return false
        val tracks = List(count) { extractor.getTrackFormat(it).completionTrack() }
        if (!completionDecoderTracksEligible(asset.offer.kind, tracks)) return false
        for (index in tracks.indices) {
            extractor.selectTrack(index)
            context.ensureActive()
            val hasSample = extractor.sampleTrackIndex == index
            if (index < tracks.lastIndex) extractor.unselectTrack(index)
            if (!hasSample) return false
        }
        true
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
    else -> false
}

internal data class CompletionDecoderTrack(
    val mime: String?,
    val sampleRate: Int? = null,
    val channels: Int? = null,
    val pcmEncoding: Int? = null,
    val profile: Int? = null,
    val aacProfile: Int? = null,
    val specificConfig: ByteBuffer? = null
)

internal fun completionDecoderTracksEligible(
    kind: CanonicalCompletionMediaKind, tracks: List<CompletionDecoderTrack>
): Boolean = when (kind) {
    CanonicalCompletionMediaKind.Audio -> tracks.singleOrNull()?.let {
        completionDecoderTrackEligible(kind, 1, it.mime, it.sampleRate, it.channels, it.pcmEncoding)
    } == true
    CanonicalCompletionMediaKind.Video -> tracks.size in 1..2 &&
        tracks.count { it.mime == MediaFormat.MIMETYPE_VIDEO_AVC } == 1 &&
        tracks.all { it.mime == MediaFormat.MIMETYPE_VIDEO_AVC || it.isApprovedAacLc() }
    else -> false
}

private val aacSampleRates = listOf(48_000, 44_100, 32_000, 24_000, 22_050, 16_000, 12_000, 11_025, 8_000)

private fun CompletionDecoderTrack.isApprovedAacLc(): Boolean {
    val lc = MediaCodecInfo.CodecProfileLevel.AACObjectLC
    if (mime != MediaFormat.MIMETYPE_AUDIO_AAC || (channels != 1 && channels != 2) ||
        (profile != null && profile != lc) || (aacProfile != null && aacProfile != lc)
    ) return false
    val config = specificConfig?.duplicate() ?: return false
    val size = config.remaining()
    if (size != 2 && size != 5) return false
    val first = config.get().toInt() and 0xff
    val second = config.get().toInt() and 0xff
    val rateIndex = ((first and 7) shl 1) or (second ushr 7)
    // AudioSpecificConfig frequency indices start with 96, 88.2 and 64 kHz outside this policy.
    if (first ushr 3 != lc || sampleRate == null || aacSampleRates.getOrNull(rateIndex - 3) != sampleRate ||
        ((second ushr 3) and 15) != channels || (second and 7) != 0
    ) return false
    // FFmpeg may include the AAC sync extension explicitly telling the decoder there is no SBR.
    return !config.hasRemaining() ||
        (config.get().toInt() == 0x56 && (config.get().toInt() and 0xff) == 0xe5 && config.get().toInt() == 0)
}

private fun MediaFormat.completionTrack(): CompletionDecoderTrack {
    val mime = getString(MediaFormat.KEY_MIME)
    return when (mime) {
        MediaFormat.MIMETYPE_AUDIO_RAW -> CompletionDecoderTrack(
            mime, integer(MediaFormat.KEY_SAMPLE_RATE), integer(MediaFormat.KEY_CHANNEL_COUNT),
            pcmEncoding = integer(MediaFormat.KEY_PCM_ENCODING)
        )
        MediaFormat.MIMETYPE_AUDIO_AAC -> CompletionDecoderTrack(
            mime, integer(MediaFormat.KEY_SAMPLE_RATE), integer(MediaFormat.KEY_CHANNEL_COUNT),
            profile = integer(MediaFormat.KEY_PROFILE), aacProfile = integer(MediaFormat.KEY_AAC_PROFILE),
            specificConfig = getByteBuffer("csd-0")
        )
        else -> CompletionDecoderTrack(mime)
    }
}

private fun MediaFormat.integer(key: String): Int? = if (containsKey(key)) getInteger(key) else null

/** MediaExtractor may close this view. Only the dialog or player closes and clears the asset. */
internal class BorrowedCompletionSource(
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
