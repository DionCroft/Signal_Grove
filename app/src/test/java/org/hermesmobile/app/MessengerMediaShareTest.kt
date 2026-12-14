package org.hermesmobile.app

import org.hermesmobile.app.ui.MessengerMediaGrant
import org.junit.Assert.*
import org.junit.Test

class MessengerMediaShareTest {
    private val address = "content://fixture.messenger-share/share/test"
    private fun grant(data: ByteArray) = MessengerMediaGrant(
        address, "audio/wav", "Signal-Grove.wav", data, grantedMs = 1000L, expiresAtSeconds = 250L
    )

    @Test fun onlyExactRandomUriGetsBoundedReadsAndNoPrivateMetadataIsLogged() {
        val data = byteArrayOf(1, 2, 3, 4)
        val media = grant(data)
        val target = ByteArray(6)
        assertFalse(media.toString().contains("fixture"))
        for (other in listOf(address + "/child", address + "?other", address + "#other", "file:///local")) {
            assertEquals(-1, media.read(other, 1001, 100, 0, 6, target))
        }
        assertEquals(-1, media.read(address, 1001, 100, -1, 6, target))
        assertEquals(-1, media.read(address, 1001, 100, 0, 7, target))
        assertEquals(0, media.read(address, 1001, 100, 4, 6, target))
        assertArrayEquals(ByteArray(6), target)
        assertEquals(3, media.read(address, 1001, 100, 1, 6, target))
        assertArrayEquals(byteArrayOf(2, 3, 4, 0, 0, 0), target)
        media.close()
        assertTrue(data.all { it == 0.toByte() })
    }

    @Test fun bothExpiryClocksAndExplicitRevocationStopOpenDescriptorsAndWipeBytes() {
        for ((elapsed, wall) in listOf(61_000L to 120L, 3_000L to 250L, 999L to 120L)) {
            val bytes = byteArrayOf(12, 34)
            val media = grant(bytes)
            assertTrue(media.acquire())
            assertTrue(media.current(address, 1000, 100))
            assertFalse(media.current(address, elapsed, wall))
            assertArrayEquals(ByteArray(2), bytes)
            assertEquals(-1, media.read(address, 1001, 120, 0, 2, ByteArray(2)))
            assertFalse(media.acquire())
            media.release()
        }
        val media = grant(byteArrayOf(1))
        repeat(8) { assertTrue(media.acquire()) }
        assertFalse(media.acquire())
        media.release()
        assertTrue(media.acquire())
        media.close()
        assertEquals(-1, media.read(address, 1001, 120, 0, 1, ByteArray(1)))
    }
}
