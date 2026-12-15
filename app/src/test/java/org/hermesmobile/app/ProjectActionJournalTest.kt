package org.hermesmobile.app

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.hermesmobile.app.data.ProjectActionBinding
import org.hermesmobile.app.data.ProjectActionJournal
import org.hermesmobile.app.network.GatewayProtocolException
import org.hermesmobile.app.network.SharedAdmissionExecution
import org.hermesmobile.app.network.SharedAdmissionReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectActionJournalTest {
    @get:Rule val files = TemporaryFolder()
    private val owner = CanonicalViewerFixtures.owner
    private val binding = ProjectActionBinding(owner, SharedAdmissionReference("a".repeat(32), 7),
        SharedAdmissionExecution(owner.authorityEpoch, 4))
    private val first = "b".repeat(32)
    private val second = "c".repeat(32)
    private fun open() = ProjectActionJournal(files.root)
    private fun marker() = files.root.walkTopDown().single { it.isFile }

    @Test fun afterProcessLossTheOriginalExecutionCanOnlyQueryItsReceipt() {
        assertNull(open().lookup(binding))
        assertTrue(open().reserve(binding, first))
        val marker = marker()
        assertTrue(marker.name.matches(Regex("[a-f0-9]{64}")))
        val original = marker.readBytes()
        assertEquals(64, original.size)
        assertEquals(first, String(original, 0, 32, Charsets.US_ASCII))
        val later = binding.copy(owner = owner.copy(authorityEpoch = owner.authorityEpoch + 1))
        assertEquals(first, open().lookup(later))
        assertThrows(GatewayProtocolException::class.java) { open().reserve(later, second) }
        assertFalse(open().reserve(binding, first))
        assertFalse(open().reserve(binding, second))
        assertEquals(first, open().lookup(binding))
        assertArrayEquals(original, marker().readBytes())
    }

    @Test fun viewerAuthorityChatAndRunFieldsEachIsolateReservations() {
        assertTrue(open().reserve(binding, first))
        val target = owner.target
        val owners = listOf(
            owner.copy(target = target.copy(apiScope = "f".repeat(64))),
            owner.copy(target = target.copy(url = "https://hermes.test/other/")),
            owner.copy(target = target.copy(profile = "work")),
            owner.copy(target = target.copy(actor = "another")),
            owner.copy(homeId = "e".repeat(64)), owner.copy(profileId = "/fixture/other"),
            owner.copy(instanceId = "other-runtime"), owner.copy(sessionId = "other-chat")
        )
        val others = owners.map { binding.copy(owner = it) } + listOf(
            binding.copy(admission = binding.admission.copy(id = "d".repeat(32))),
            binding.copy(admission = binding.admission.copy(sequence = 8)),
            binding.copy(execution = binding.execution.copy(generation = 5)),
            binding.copy(owner = owner.copy(authorityEpoch = 8), execution = binding.execution.copy(epoch = 8))
        )
        for (other in others) {
            assertNull(open().lookup(other))
            assertTrue(open().reserve(other, second))
            assertEquals(second, open().lookup(other))
        }
        assertEquals(first, open().lookup(binding))
    }

    @Test fun invalidIdsAndUnverifiedClaimsCannotSpendAReservation() {
        for (value in listOf("", "1", "B".repeat(32), "/".repeat(32), first + "0")) {
            assertThrows(IllegalArgumentException::class.java) { open().reserve(binding, value) }
        }
        for (claim in listOf(binding.execution.copy(epoch = null), binding.execution.copy(generation = 0),
            binding.execution.copy(epoch = owner.authorityEpoch + 1))) {
            assertThrows(GatewayProtocolException::class.java) {
                open().reserve(binding.copy(execution = claim), first)
            }
        }
        assertNull(open().lookup(binding))
        assertTrue(files.root.listFiles()!!.isEmpty())
    }

    @Test fun multipleViewsCanReserveOnlyOneActionAcrossIndependentJournalInstances() {
        val pool = Executors.newFixedThreadPool(8)
        val gate = CountDownLatch(1)
        try {
            val attempts = (1..16).map {
                val candidate = it.toString(16).padStart(32, '0')
                pool.submit<String?> {
                    gate.await()
                    if (open().reserve(binding, candidate)) candidate else null
                }
            }
            gate.countDown()
            val winner = attempts.mapNotNull { it.get(10, TimeUnit.SECONDS) }.single()
            assertEquals(winner, open().lookup(binding))
            assertFalse(open().reserve(binding, second))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun emptyTruncatedExtendedAndCorruptMarkersBlockBothReadAndReplacement() {
        assertTrue(open().reserve(binding, first))
        val file = marker()
        val bytes = file.readBytes()
        for (damage in listOf(byteArrayOf(), bytes.copyOf(32), bytes + 1.toByte(),
            bytes.copyOf().also { it[0] = 'f'.code.toByte() },
            bytes.copyOf().also { it[63] = (it[63] + 1).toByte() })) {
            file.writeBytes(damage)
            val error = assertThrows(IOException::class.java) { open().lookup(binding) }
            assertNull(error.cause)
            assertFalse(error.toString().contains(file.name))
            assertThrows(IOException::class.java) { open().reserve(binding, second) }
            assertArrayEquals(damage, file.readBytes())
        }
    }

    @Test fun aValidFileCopiedFromAnotherChatCannotSelectItsReceipt() {
        assertTrue(open().reserve(binding, first))
        val file = marker()
        val other = binding.copy(owner = owner.copy(sessionId = "other-chat"))
        assertTrue(open().reserve(other, second))
        val moved = file.parentFile!!.listFiles()!!.single { it != file }
        moved.writeBytes(file.readBytes())
        assertThrows(IOException::class.java) { open().lookup(other) }
        assertThrows(IOException::class.java) { open().reserve(other, second) }
        assertEquals(first, open().lookup(binding))
    }

    @Test fun aFileInPlaceOfTheJournalDirectoryIsAStorageFailure() {
        files.newFile("project-actions-v1").writeText("retained")
        assertThrows(IOException::class.java) { open().lookup(binding) }
        assertThrows(IOException::class.java) { open().reserve(binding, first) }
        assertEquals("retained", marker().readText())
    }
}
