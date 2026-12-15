package org.hermesmobile.app.local

import java.util.concurrent.CancellationException
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class VoiceNotePcmTest {
    @Test fun exactDurationAndNoUseOfUnusedBufferTail() {
        for (count in listOf(1, 441, 44_100, 44_100 * 20)) {
            val samples = ShortArray(count + 8) { if (it < count) (-7000).toShort() else Short.MAX_VALUE }
            val pcm = VoiceNotePcm.resample(samples, count) {}
            assertEquals(maxOf(1, count * 160 / 441), pcm.size)
            assertTrue(pcm.all { it.toInt() == -7000 })
        }
    }

    @Test fun noTruncationOfTooLongOrMissingSamples() {
        val samples = ShortArray(44_100 * 20 + 1)
        for (count in listOf(0, -1, samples.size)) {
            assertThrows(IllegalArgumentException::class.java) { VoiceNotePcm.resample(samples, count) {} }
        }
        assertThrows(IllegalArgumentException::class.java) { VoiceNotePcm.resample(shortArrayOf(1), 2) {} }
    }

    @Test fun preservesSpeechToneAndSuppressesAliasingAboveEightKilohertz() {
        fun tone(hz: Int): ShortArray {
            val input = ShortArray(44_100) { (12_000 * sin(2 * PI * hz * it / 44_100)).roundToInt().toShort() }
            return VoiceNotePcm.resample(input, input.size) {}
        }
        val voice = tone(1000)
        val high = tone(12000)
        assertEquals(16_000, voice.size)
        for (i in 32 until voice.size - 32) {
            val expected = 12_000 * sin(2 * PI * 1000 * i / 16_000)
            assertTrue(abs(voice[i] - expected) < 100.0)
            assertTrue(abs(high[i].toInt()) < 100)
        }
    }

    @Test fun cancellationDuringConversionDoesNotReturnPartialSpeech() {
        var polls = 0
        val samples = ShortArray(44_100) { 1000 }
        assertThrows(CancellationException::class.java) {
            VoiceNotePcm.resample(samples, samples.size) {
                if (++polls == 6) throw CancellationException()
            }
        }
        assertEquals(6, polls)
        assertTrue(samples.all { it.toInt() == 1000 })
    }
}
