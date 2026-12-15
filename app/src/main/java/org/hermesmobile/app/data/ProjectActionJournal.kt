package org.hermesmobile.app.data

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/**
 * One immutable reservation per admitted execution, shared by all viewers on this installation.
 * The sole recoverable value is the action ID needed to ask Hermes for the receipt. Its checksum
 * detects damaged or misplaced files. Only the authenticated host can establish a decision.
 * Call on an IO dispatcher. Any exception, including an interrupted reservation, blocks dispatch.
 */
internal class ProjectActionJournal(root: File) {
    private val directory = File(root, "project-actions-v1").toPath()

    fun lookup(binding: ProjectActionBinding): String? = guarded {
        val path = marker(binding)
        if (hasDirectory()) read(path) else null
    }

    fun reserve(binding: ProjectActionBinding, actionId: String): Boolean = guarded {
        ProjectActionProtocol.current(binding)
        require(id.matches(actionId))
        val path = marker(binding)
        Files.createDirectories(directory)
        if (!hasDirectory()) throw IOException()
        val channel = try {
            FileChannel.open(path, WRITE, CREATE_NEW)
        } catch (_: FileAlreadyExistsException) {
            // A damaged reservation is never replaced or treated as an unused slot.
            if (read(path) == null) throw IOException()
            return@guarded false
        }
        channel.use {
            val bytes = ByteBuffer.wrap(record(path, actionId))
            while (bytes.hasRemaining()) if (it.write(bytes) <= 0) throw IOException()
            it.force(true)
        }
        true
    }

    private fun marker(binding: ProjectActionBinding): Path {
        val owner = binding.owner
        val target = owner.target
        val epoch = requireNotNull(binding.execution.epoch)
        val generation = requireNotNull(binding.execution.generation)
        require(epoch in 1L..owner.authorityEpoch && generation > 0)
        require(id.matches(binding.admission.id) && binding.admission.sequence >= 0)
        // Use the original execution epoch so a newer connection can recover the same receipt.
        val fields = listOf(target.apiScope, target.url, target.profile, target.actor, owner.homeId,
            owner.profileId, owner.instanceId, owner.sessionId, binding.admission.id,
            binding.admission.sequence.toString(), epoch.toString(), generation.toString())
        val key = JsonArray(fields.map(::JsonPrimitive)).toString().encodeToByteArray(throwOnInvalidSequence = true)
        return directory.resolve(sha256(key).joinToString("") { "%02x".format(it) })
    }

    private fun attributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) { null }

    private fun hasDirectory(): Boolean {
        val info = attributes(directory) ?: return false
        if (!info.isDirectory) throw IOException()
        return true
    }

    private fun read(path: Path): String? {
        val info = attributes(path) ?: return null
        if (!info.isRegularFile || info.size() != 64L) throw IOException()
        val bytes = ByteArray(64)
        DataInputStream(Files.newInputStream(path)).use {
            it.readFully(bytes)
            if (it.read() != -1) throw IOException()
        }
        val actionId = String(bytes, 0, 32, Charsets.US_ASCII)
        if (!id.matches(actionId) || !record(path, actionId).contentEquals(bytes)) throw IOException()
        return actionId
    }

    private fun record(path: Path, actionId: String) =
        actionId.toByteArray(Charsets.US_ASCII) + sha256((path.fileName.toString() + actionId).toByteArray(Charsets.US_ASCII))

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    // Avoid exposing private file paths or letting another view read a partially written marker.
    private inline fun <T> guarded(block: () -> T): T = synchronized(lock) {
        try {
            block()
        } catch (_: IOException) {
            throw IOException("Project decision storage unavailable.")
        } catch (_: SecurityException) {
            throw IOException("Project decision storage unavailable.")
        }
    }

    private companion object {
        val lock = Any()
        val id = Regex("[a-f0-9]{32}")
    }
}
