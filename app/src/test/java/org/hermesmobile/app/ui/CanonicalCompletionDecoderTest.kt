package org.hermesmobile.app.ui

import android.media.AudioFormat
import android.media.MediaFormat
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
}
