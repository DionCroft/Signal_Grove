package org.hermesmobile.app.local

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Decode a finished, app-recorded voice note on a worker thread. Never shorten a long
 * note to fit the recognizer. The caller owns and must wipe the returned samples.
 */
internal object VoiceNotePcm {
    private const val SourceRate = 44_100
    private const val MaxSamples = SourceRate * CAPTURE_MAX_RECORDING_SECONDS
    private const val MaxBytes = 2L * 1024 * 1024
    private const val MaxMicros = CAPTURE_MAX_RECORDING_SECONDS * 1_000_000L
    private const val AacFrame = 1024

    fun decode(file: File, check: () -> Unit): ShortArray {
        check()
        require(file.extension == "m4a" && Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS))
        val samples = ShortArray(MaxSamples)
        try {
            val count = file.inputStream().use { input ->
                val size = input.channel.size()
                require(size in 12L..MaxBytes)
                // A local MP4 descriptor only. Never pass an arbitrary URI to the extractor.
                val prefix = ByteArray(8)
                try {
                    require(input.read(prefix) == prefix.size && String(prefix, 4, 4, Charsets.US_ASCII) == "ftyp")
                } finally { prefix.fill(0) }
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(input.fd, 0L, size)
                    require(extractor.trackCount == 1)
                    val format = extractor.getTrackFormat(0)
                    require(format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC)
                    requireMono(format)
                    // MPEG-4 AudioSpecificConfig for AAC-LC, 44.1 kHz, one channel, 1024 samples.
                    val config = requireNotNull(format.getByteBuffer("csd-0")).duplicate()
                    require(config.remaining() >= 2 && config.get().toInt() == 0x12 && config.get().toInt() == 0x08)
                    val duration = format.getLong(MediaFormat.KEY_DURATION)
                    require(duration in 1L..MaxMicros)
                    check()
                    extractor.selectTrack(0)
                    val count = readPcm(extractor, format, samples, check)
                    // Allow for AAC priming/padding. An early decoder EOS is not a successful note.
                    val expected = duration * SourceRate / 1_000_000L
                    require(count > 0 && count + 2 * AacFrame >= expected && input.channel.size() == size)
                    count
                } finally { extractor.release() }
            }
            return resample(samples, count, check)
        } finally { samples.fill(0) }
    }

    private fun requireMono(format: MediaFormat) {
        require(format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 1 &&
            format.getInteger(MediaFormat.KEY_SAMPLE_RATE) == SourceRate)
    }

    private fun readPcm(
        extractor: MediaExtractor, format: MediaFormat, samples: ShortArray, check: () -> Unit
    ): Int {
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            val start = System.nanoTime()
            var inputDone = false
            var frames = 0
            var used = 0
            var raw = false
            while (true) {
                check()
                require(System.nanoTime() - start < 20_000_000_000L)
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(5_000)
                    if (index >= 0) {
                        if (extractor.sampleTrackIndex == -1) {
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            require(++frames <= MaxSamples / AacFrame + 4)
                            val input = checkNotNull(codec.getInputBuffer(index))
                            input.clear()
                            val size = extractor.readSampleData(input, 0)
                            require(size > 0)
                            codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val out = codec.dequeueOutputBuffer(info, 5_000)
                if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val pcm = codec.outputFormat
                    requireMono(pcm)
                    require(pcm.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_RAW)
                    require(!pcm.containsKey(MediaFormat.KEY_PCM_ENCODING) ||
                        pcm.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT)
                    raw = true
                } else if (out >= 0) {
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val n = info.size / 2
                            require(raw && info.size % 2 == 0 && n <= samples.size - used)
                            val data = checkNotNull(codec.getOutputBuffer(out)).duplicate()
                            require(info.offset >= 0 && info.offset <= data.limit() - info.size)
                            data.position(info.offset)
                            data.order(ByteOrder.nativeOrder()).asShortBuffer().get(samples, used, n)
                            used += n
                        }
                    } finally { codec.releaseOutputBuffer(out, false) }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        require(inputDone && frames > 0)
                        return used
                    }
                }
            }
        } finally { codec.release() }
    }

    // 441 input samples advance exactly 160 output samples. A windowed low-pass
    // filter attenuates content above the new Nyquist frequency before decimation.
    private const val Step = SourceRate / 100
    private const val Phases = CAPTURE_SAMPLE_RATE / 100
    private const val Radius = 24
    private val filters by lazy {
        Array(Phases) { phase ->
            val taps = DoubleArray(2 * Radius) { i ->
                val x = i - Radius + 1 - phase.toDouble() / Phases
                val cutoff = 7_000.0 / SourceRate
                val sinc = if (x == 0.0) 2 * cutoff else sin(2 * PI * cutoff * x) / (PI * x)
                sinc * (1 + cos(PI * x / Radius)) / 2
            }
            val sum = taps.sum()
            FloatArray(taps.size) { (taps[it] / sum).toFloat() }
        }
    }

    internal fun resample(samples: ShortArray, count: Int, check: () -> Unit): ShortArray {
        require(count in 1..MaxSamples && count <= samples.size)
        check()
        val bank = filters
        val output = ShortArray((count * Phases + Step - 1) / Step)
        var returned = false
        try {
            for (index in output.indices) {
                if (index % 1024 == 0) check()
                val position = index * Step
                val base = position / Phases - Radius + 1
                val taps = bank[position % Phases]
                var value = 0f
                for (i in taps.indices) value += taps[i] * samples[(base + i).coerceIn(0, count - 1)]
                output[index] = value.roundToInt().coerceIn(-32768, 32767).toShort()
            }
            check()
            returned = true
            return output
        } finally {
            if (!returned) output.fill(0)
        }
    }
}
