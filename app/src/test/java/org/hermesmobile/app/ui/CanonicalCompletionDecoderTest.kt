package org.hermesmobile.app.ui

import android.media.AudioFormat
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.nio.ByteBuffer
import org.hermesmobile.app.data.CanonicalCompletionMediaKind
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CanonicalCompletionDecoderTest {
    @Test fun acceptsOnePcmOrAvcTrack() {
        assertTrue(completionDecoderTrackEligible(
            CanonicalCompletionMediaKind.Audio, 1, MediaFormat.MIMETYPE_AUDIO_RAW,
            8_000, 1, AudioFormat.ENCODING_PCM_16BIT
        ))
        assertTrue(completionDecoderTrackEligible(
            CanonicalCompletionMediaKind.Audio, 1, MediaFormat.MIMETYPE_AUDIO_RAW, 48_000, 2
        ))
        assertTrue(completionDecoderTrackEligible(
            CanonicalCompletionMediaKind.Video, 1, MediaFormat.MIMETYPE_VIDEO_AVC
        ))
    }

    @Test fun rejectsMislabeledUnsupportedAndExtraTracks() {
        assertFalse(completionDecoderTrackEligible(
            CanonicalCompletionMediaKind.Video, 1, MediaFormat.MIMETYPE_AUDIO_RAW,
            22_050, 1, AudioFormat.ENCODING_PCM_16BIT
        ))
        assertFalse(completionDecoderTrackEligible(
            CanonicalCompletionMediaKind.Audio, 1, MediaFormat.MIMETYPE_VIDEO_AVC
        ))
        assertFalse(completionDecoderTrackEligible(
            CanonicalCompletionMediaKind.Video, 1, MediaFormat.MIMETYPE_VIDEO_HEVC
        ))
        assertFalse(completionDecoderTrackEligible(
            CanonicalCompletionMediaKind.Audio, 1, MediaFormat.MIMETYPE_AUDIO_AAC, 22_050, 1
        ))
        for (count in listOf(0, 2)) {
            assertFalse(completionDecoderTrackEligible(
                CanonicalCompletionMediaKind.Video, count, MediaFormat.MIMETYPE_VIDEO_AVC
            ))
        }
    }

    @Test fun rejectsPcmMetadataOutsideReviewedFormats() {
        fun pcm(sampleRate: Int?, channels: Int?, encoding: Int? = null) =
            completionDecoderTrackEligible(
                CanonicalCompletionMediaKind.Audio, 1, MediaFormat.MIMETYPE_AUDIO_RAW,
                sampleRate, channels, encoding
            )

        assertFalse(pcm(7_999, 1))
        assertFalse(pcm(48_001, 1))
        assertFalse(pcm(22_050, 3))
        assertFalse(pcm(null, 1))
        assertFalse(pcm(22_050, null))
        assertFalse(pcm(22_050, 1, AudioFormat.ENCODING_PCM_FLOAT))
    }

    @Test fun acceptsAvcWithOneAacLcTrackInEitherOrderAndPreservesSilentVideo() {
        val avc = CompletionDecoderTrack(MediaFormat.MIMETYPE_VIDEO_AVC)
        val compact = ByteBuffer.wrap(byteArrayOf(0x11, 0x90.toByte()))
        val ffmpeg = ByteBuffer.wrap(byteArrayOf(0x55, 0x12, 0x08, 0x56, 0xe5.toByte(), 0))
            .apply { position(1) }
        val stereo = aac(compact, rate = 48_000, channels = 2)
        val mono = aac(ffmpeg, profile = MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        for (tracks in listOf(listOf(avc), listOf(avc, stereo), listOf(mono, avc))) {
            assertTrue(completionDecoderTracksEligible(CanonicalCompletionMediaKind.Video, tracks))
        }
        org.junit.Assert.assertEquals(1, ffmpeg.position())
        org.junit.Assert.assertEquals(0, compact.position())
        assertFalse(completionDecoderTracksEligible(CanonicalCompletionMediaKind.Audio, listOf(mono)))
    }

    @Test fun rejectsAacThatContradictsTheAvcLcContract() {
        val avc = CompletionDecoderTrack(MediaFormat.MIMETYPE_VIDEO_AVC)
        val lc = ByteBuffer.wrap(byteArrayOf(0x12, 0x08))
        val good = aac(lc)
        val rejected = listOf(
            aac(ByteBuffer.wrap(byteArrayOf(0x2a, 0x08))),
            aac(ByteBuffer.wrap(byteArrayOf(0x12, 0x08, 0x56, 0xe5.toByte(), 0x80.toByte()))),
            aac(ByteBuffer.wrap(byteArrayOf(0x12, 0x0c))),
            aac(ByteBuffer.wrap(byteArrayOf(0x12, 0x08, 0x00))),
            aac(ByteBuffer.wrap(byteArrayOf(0x12))),
            aac(lc, rate = 48_000),
            aac(lc, channels = 2),
            aac(lc, profile = MediaCodecInfo.CodecProfileLevel.AACObjectHE),
            good.copy(aacProfile = MediaCodecInfo.CodecProfileLevel.AACObjectHE_PS),
            good.copy(specificConfig = null),
            good.copy(mime = MediaFormat.MIMETYPE_AUDIO_MPEG),
            good.copy(mime = MediaFormat.MIMETYPE_VIDEO_HEVC),
            avc
        )
        for (audio in rejected) {
            assertFalse(completionDecoderTracksEligible(CanonicalCompletionMediaKind.Video, listOf(avc, audio)))
        }
        assertFalse(completionDecoderTracksEligible(CanonicalCompletionMediaKind.Video, listOf(good)))
        assertFalse(completionDecoderTracksEligible(CanonicalCompletionMediaKind.Video, listOf(avc, good, good)))
    }

    private fun aac(config: ByteBuffer, rate: Int = 44_100, channels: Int = 1, profile: Int? = null) =
        CompletionDecoderTrack(
            MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels, profile = profile, specificConfig = config
        )
}
