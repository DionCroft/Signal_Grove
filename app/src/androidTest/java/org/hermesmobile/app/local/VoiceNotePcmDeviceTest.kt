package org.hermesmobile.app.local

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.CancellationException
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Encodes a synthetic tone with Android's AAC encoder. No microphone, real speech or model. */
@RunWith(AndroidJUnit4::class)
class VoiceNotePcmDeviceTest {
    private fun fixture(action: (File) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("tone-", ".m4a", context.cacheDir)
        try { action(file) } finally { file.delete() }
    }

    @Test fun monoAacCanBeDecodedAgainAfterCancellationWithoutChangingTheRecording() = fixture { file ->
        encode(file, 44_100)
        val original = file.readBytes()
        var polls = 0
        assertThrows(CancellationException::class.java) {
            VoiceNotePcm.decode(file) { if (++polls == 7) throw CancellationException() }
        }
        val pcm = VoiceNotePcm.decode(file) {}
        try {
            // 36 AAC frames plus the platform's codec delay.
            assertTrue(pcm.size in 12_000..15_000)
            assertTrue(pcm.count { abs(it.toInt()) > 1_000 } > 5_000)
            assertArrayEquals(original, file.readBytes())
        } finally { pcm.fill(0) }
    }

    @Test fun differentSampleRateAndExtraVideoTrackAreRejected() = fixture { file ->
        encode(file, 48_000)
        assertThrows(IllegalArgumentException::class.java) { VoiceNotePcm.decode(file) {} }
        val fixture = InstrumentationRegistry.getInstrumentation().context.assets
            .open("canonical-aac-completion.synthetic.json").bufferedReader().use { it.readText() }
        val video = Json.parseToJsonElement(fixture).jsonObject.getValue("avc-aac-lc.mp4").jsonPrimitive.content
        file.writeBytes(Base64.getDecoder().decode(video))
        assertThrows(IllegalArgumentException::class.java) { VoiceNotePcm.decode(file) {} }
    }

    @Test fun emptyMalformedAndOversizedFilesFailBeforeCodecStartup() = fixture { file ->
        for (size in listOf(0, 256, 2 * 1024 * 1024 + 1)) {
            file.writeBytes(ByteArray(size))
            assertThrows(IllegalArgumentException::class.java) { VoiceNotePcm.decode(file) {} }
        }
    }

    private fun encode(file: File, rate: Int) {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val info = MediaCodec.BufferInfo()
                val start = System.nanoTime()
                var track = -1
                var samples = 0
                var inputDone = false
                var written = 0
                while (true) {
                    check(System.nanoTime() - start < 15_000_000_000L)
                    if (!inputDone) {
                        val index = codec.dequeueInputBuffer(5_000)
                        if (index >= 0) {
                            val time = samples * 1_000_000L / rate
                            if (samples == 36 * 1024) {
                                codec.queueInputBuffer(index, 0, 0, time, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val buffer = checkNotNull(codec.getInputBuffer(index)).order(ByteOrder.nativeOrder())
                                buffer.clear()
                                repeat(1024) {
                                    val value = 12_000 * sin(2 * PI * 1000 * samples++ / rate)
                                    buffer.putShort(value.toInt().toShort())
                                }
                                codec.queueInputBuffer(index, 0, buffer.position(), time, 0)
                            }
                        }
                    }
                    val out = codec.dequeueOutputBuffer(info, 5_000)
                    if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                    } else if (out >= 0) {
                        try {
                            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                check(track >= 0)
                                info.presentationTimeUs = written++ * 1024L * 1_000_000L / rate
                                muxer.writeSampleData(track, checkNotNull(codec.getOutputBuffer(out)), info)
                            }
                        } finally { codec.releaseOutputBuffer(out, false) }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
                muxer.stop()
            } finally { muxer.release() }
        } finally { codec.release() }
    }
}
