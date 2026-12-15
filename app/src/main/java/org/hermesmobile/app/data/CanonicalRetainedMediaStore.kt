package org.hermesmobile.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.hermesmobile.app.network.GatewayProtocolException

internal class CanonicalRetainedMediaGrant(
    val owner: CanonicalFeedOwner,
    val revision: Long,
    val expiresAtSeconds: Long,
    val replyVoiceAdmissionId: String? = null
) {
    override fun toString() = "CanonicalRetainedMediaGrant(redacted)"
}

internal data class RetainedMediaProfile(
    val target: ManagementTarget, val home: String, val revision: Long, val expiresAtSeconds: Long
) {
    init { require(home.matches(Regex("[a-f0-9]{64}")) && revision >= 0) }
    override fun toString() = "RetainedMediaProfile(redacted)"
}

internal class RetainedMediaReview(
    val profile: RetainedMediaProfile, val days: Int, internal val cutoff: Long,
    internal val files: Map<String, String>
) {
    val count get() = files.size
    override fun toString() = "RetainedMediaReview(redacted)"
}

internal enum class CanonicalRetainedMediaPresence { Missing, Kept }
internal enum class CanonicalRetainedMediaKeep { Kept, AlreadyKept, Full }
internal data class CanonicalRetainedMediaClear(val removedItems: Int, val removedIncomplete: Int, val failedEntries: Int)
internal class CanonicalRetainedMediaUnavailable : IOException("The retained attachment is unavailable.")

/** Call on an I/O dispatcher. Grant guards must be thread-safe and recheck the current foreground authorization. */
internal class CanonicalRetainedMediaStore(
    private val directory: File,
    private val key: (createIfAbsent: Boolean) -> SecretKey?,
    private val now: () -> Long = System::currentTimeMillis,
    private val maxStoredBytes: Long = 64L * 1024 * 1024,
    private val maxItems: Int = 32
) {
    private val lock = locks.getOrPut(directory.absolutePath) { Any() }

    init {
        require(maxStoredBytes in 1L..64L * 1024 * 1024 && maxItems in 1..32)
    }

    fun status(
        offer: CanonicalCompletionMedia, grant: CanonicalRetainedMediaGrant,
        isCurrent: (CanonicalRetainedMediaGrant) -> Boolean
    ): CanonicalRetainedMediaPresence = access {
        requireGrant(offer, grant, isCurrent)
        val existing = existing(offer)
        requireGrant(offer, grant, isCurrent)
        if (existing == null) CanonicalRetainedMediaPresence.Missing else CanonicalRetainedMediaPresence.Kept
    }

    /** Explicit Keep. The caller still owns the verified source whether saving succeeds or fails. */
    fun retain(
        media: CanonicalVerifiedCompletionMedia, grant: CanonicalRetainedMediaGrant,
        isCurrent: (CanonicalRetainedMediaGrant) -> Boolean
    ): CanonicalRetainedMediaKeep = access {
        val offer = media.offer
        requireGrant(offer, grant, isCurrent)
        if (existing(offer) != null) {
            checkNotNull(open(offer, grant, isCurrent)).close()
            return@access CanonicalRetainedMediaKeep.AlreadyKept
        }
        val entries = entries()
        val used = entries.sumOf { it.length().coerceAtMost(maxStoredBytes) }
        if (entries.count { itemPattern.matches(it.name) } >= maxItems ||
            fileBytes(offer.sizeBytes) + stampBytes > maxStoredBytes - used
        ) {
            requireGrant(offer, grant, isCurrent)
            return@access CanonicalRetainedMediaKeep.Full
        }
        if (!directory.isDirectory && !directory.mkdirs()) throw CanonicalRetainedMediaUnavailable()
        val identity = identity(offer)
        val target = file(identity)
        val staging = File(directory, "pending-${UUID.randomUUID()}.part")
        requireGrant(offer, grant, isCurrent)
        val secret = key(true) ?: throw CanonicalRetainedMediaUnavailable()
        Files.createFile(staging.toPath())
        var published = false
        try {
            write(staging, secret, identity, media) { requireGrant(offer, grant, isCurrent) }
            requireGrant(offer, grant, isCurrent)
            if (Files.exists(target.toPath(), NOFOLLOW_LINKS)) throw CanonicalRetainedMediaUnavailable()
            Files.move(staging.toPath(), target.toPath(), ATOMIC_MOVE)
            published = true
            requireGrant(offer, grant, isCurrent)
            CanonicalRetainedMediaKeep.Kept
        } catch (error: Exception) {
            if (published) Files.deleteIfExists(target.toPath())
            throw error
        } finally {
            Files.deleteIfExists(staging.toPath())
        }
    }

    /** Reopens an explicitly kept file for the exact verified offer. The caller owns and must close the returned bytes. */
    fun open(
        offer: CanonicalCompletionMedia, grant: CanonicalRetainedMediaGrant,
        isCurrent: (CanonicalRetainedMediaGrant) -> Boolean
    ): CanonicalVerifiedCompletionMedia? = access {
        requireGrant(offer, grant, isCurrent)
        val entry = existing(offer)
        if (entry == null) {
            requireGrant(offer, grant, isCurrent)
            return@access null
        }
        val secret = key(false) ?: throw CanonicalRetainedMediaUnavailable()
        val payload = ByteArray(offer.sizeBytes)
        var released = false
        try {
            read(entry.file, secret, entry.identity, payload, grant.owner) { requireGrant(offer, grant, isCurrent) }
            requireGrant(offer, grant, isCurrent)
            val media = CanonicalVerifiedCompletionMedia.restoreRetained(offer, payload)
            requireGrant(offer, grant, isCurrent)
            released = true
            media
        } finally {
            if (!released) payload.fill(0)
        }
    }

    /** Exact-item deletion is available for an unusable or corrupt file under the same current scope. */
    fun remove(
        offer: CanonicalCompletionMedia, grant: CanonicalRetainedMediaGrant,
        isCurrent: (CanonicalRetainedMediaGrant) -> Boolean
    ): Boolean = access {
        requireGrant(offer, grant, isCurrent)
        requireSafeDirectory()
        val primary = file(identity(offer))
        val candidates = if (offer.isReplyVoice) listOf(primary) else listOf(file(identity(offer, legacy = true)), primary)
        val targets = candidates.filter { Files.exists(it.toPath(), NOFOLLOW_LINKS) }
        if (targets.any { !regular(it) }) throw CanonicalRetainedMediaUnavailable()
        var removed = false
        for (target in targets) {
            requireGrant(offer, grant, isCurrent)
            if (Files.deleteIfExists(target.toPath())) removed = true
        }
        removed
    }

    /** Local review only. Never attribute an old or unauthenticated copy to the active profile. */
    fun reviewCleanup(profile: RetainedMediaProfile, days: Int, current: () -> Boolean): RetainedMediaReview = access {
        require(days == 7 || days == 30 || days == 0)
        val cutoff = now() - days * 86_400_000L
        val files = candidates(profile, cutoff, current)
        RetainedMediaReview(profile, days, cutoff, files)
    }

    fun removeReviewed(
        review: RetainedMediaReview, profile: RetainedMediaProfile, current: () -> Boolean
    ): CanonicalRetainedMediaClear = access {
        if (review.profile != profile || review.cutoff > now() - review.days * 86_400_000L) throw CanonicalReviewChanged()
        val verified = candidates(profile, review.cutoff, current)
        if (verified != review.files) throw CanonicalReviewChanged()
        var removed = 0
        for (name in verified.keys) {
            if (!active(profile, current)) break
            val target = File(directory, name)
            try {
                if (regular(target) && Files.deleteIfExists(target.toPath())) removed++
            } catch (_: IOException) {
                // Count the item as unresolved, and continue only while the review is current.
            }
        }
        CanonicalRetainedMediaClear(removed, 0, verified.size - removed)
    }

    private fun active(profile: RetainedMediaProfile, current: () -> Boolean) =
        profile.expiresAtSeconds > now() / 1000 && current()

    private fun candidates(profile: RetainedMediaProfile, cutoff: Long, current: () -> Boolean): Map<String, String> {
        if (!active(profile, current)) throw CanonicalReviewChanged()
        val items = entries().filter { itemPattern.matches(it.name) }
        if (items.isEmpty()) return emptyMap()
        if (items.size > maxItems) throw CanonicalRetainedMediaUnavailable()
        val secret = key(false) ?: throw CanonicalRetainedMediaUnavailable()
        val found = mutableMapOf<String, String>()
        for (item in items) {
            if (!active(profile, current)) throw CanonicalReviewChanged()
            DataInputStream(BufferedInputStream(item.inputStream())).use { input ->
                if (item.length() < magic.size + stampBytes + nonceBytes + tagBytes ||
                    !ByteArray(magic.size).also(input::readFully).contentEquals(markedMagic)) return@use
                val stamp = ByteArray(stampBytes).also(input::readFully)
                val firstNonce = ByteArray(nonceBytes).also(input::readFully)
                val savedAt = try {
                    savedTime(secret, profile.target, profile.home, item.name, firstNonce, stamp)
                } catch (_: GeneralSecurityException) {
                    // Another profile or a damaged marker. Neither is a deletion candidate.
                    return@use
                }
                if (savedAt in 1..cutoff) found[item.name] = stamp.hex()
            }
        }
        if (!active(profile, current)) throw CanonicalReviewChanged()
        return found
    }

    /** Explicit device-local action. No grant, scope inventory, or deletion outside this vault. */
    fun clearAll(): CanonicalRetainedMediaClear = access {
        requireSafeDirectory()
        if (!directory.exists()) return@access CanonicalRetainedMediaClear(0, 0, 0)
        val entries = directory.listFiles() ?: throw CanonicalRetainedMediaUnavailable()
        var kept = 0
        var incomplete = 0
        var failed = 0
        for (entry in entries) {
            val isItem = itemPattern.matches(entry.name)
            if (!isItem && !pendingPattern.matches(entry.name)) continue
            if (!regular(entry)) {
                failed++
                continue
            }
            try {
                if (Files.deleteIfExists(entry.toPath())) {
                    if (isItem) kept++ else incomplete++
                }
            } catch (_: IOException) {
                failed++
            }
        }
        CanonicalRetainedMediaClear(kept, incomplete, failed)
    }

    private fun requireGrant(
        offer: CanonicalCompletionMedia, grant: CanonicalRetainedMediaGrant,
        isCurrent: (CanonicalRetainedMediaGrant) -> Boolean
    ) {
        if (grant.owner != offer.owner || grant.replyVoiceAdmissionId != offer.replyVoiceAdmissionId ||
            grant.revision < 0 || grant.expiresAtSeconds <= now() / 1000 || !isCurrent(grant)
        ) throw CanonicalReviewChanged()
    }

    private fun requireSafeDirectory() {
        val path = directory.toPath()
        if (Files.isSymbolicLink(path) || Files.exists(path, NOFOLLOW_LINKS) && !Files.isDirectory(path, NOFOLLOW_LINKS)) {
            throw CanonicalRetainedMediaUnavailable()
        }
    }

    private data class StoredEntry(val file: File, val identity: ByteArray)

    private fun existing(offer: CanonicalCompletionMedia): StoredEntry? {
        requireSafeDirectory()
        val primary = existing(offer, identity(offer))
        return if (primary != null || offer.isReplyVoice) primary else existing(offer, identity(offer, legacy = true))
    }

    private fun existing(offer: CanonicalCompletionMedia, identity: ByteArray): StoredEntry? {
        val file = file(identity)
        if (!Files.exists(file.toPath(), NOFOLLOW_LINKS)) return null
        val legacySize = fileBytes(offer.sizeBytes)
        if (!regular(file) || file.length() !in setOf(legacySize, legacySize + stampBytes))
            throw CanonicalRetainedMediaUnavailable()
        return StoredEntry(file, identity)
    }

    private fun entries(): List<File> {
        requireSafeDirectory()
        if (!directory.exists()) return emptyList()
        val known = (directory.listFiles() ?: throw CanonicalRetainedMediaUnavailable())
            .filter { itemPattern.matches(it.name) || pendingPattern.matches(it.name) }
        if (known.any { !regular(it) }) throw CanonicalRetainedMediaUnavailable()
        return known
    }

    private fun file(identity: ByteArray): File = File(directory, identity.hex() + ".vault")

    private fun <T> access(block: () -> T): T = synchronized(lock) {
        try {
            block()
        } catch (_: IOException) {
            throw CanonicalRetainedMediaUnavailable()
        } catch (_: GeneralSecurityException) {
            throw CanonicalRetainedMediaUnavailable()
        } catch (_: GatewayProtocolException) {
            throw CanonicalRetainedMediaUnavailable()
        } catch (_: SecurityException) {
            throw CanonicalRetainedMediaUnavailable()
        }
    }

    private fun write(
        path: File, secret: SecretKey, identity: ByteArray, media: CanonicalVerifiedCompletionMedia, requireGrant: () -> Unit
    ) {
        val scratch = ByteArray(minOf(blockBytes, media.sizeBytes))
        val encrypted = ByteArray(scratch.size + tagBytes)
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            FileOutputStream(path).use { output ->
                output.write(markedMagic)
                for (offset in 0 until media.sizeBytes step blockBytes) {
                    requireGrant()
                    val take = minOf(blockBytes, media.sizeBytes - offset)
                    if (media.readAt(offset.toLong(), scratch, 0, take) != take) throw CanonicalRetainedMediaUnavailable()
                    digest.update(scratch, 0, take)
                    val cipher = Cipher.getInstance(cipherName).apply {
                        init(Cipher.ENCRYPT_MODE, secret)
                        updateAAD(partAssociatedData(identity, offset))
                    }
                    val written = finishBlock(cipher, scratch, take, encrypted, 0)
                    if (cipher.iv.size != nonceBytes || written != take + tagBytes)
                        throw CanonicalRetainedMediaUnavailable()
                    if (offset == 0) {
                        val owner = media.offer.owner
                        val seal = Cipher.getInstance(cipherName).apply {
                            init(Cipher.ENCRYPT_MODE, secret)
                            updateAAD(stampData(owner.target, owner.homeId, file(identity).name, cipher.iv))
                        }
                        val stamp = seal.doFinal(ByteBuffer.allocate(8).putLong(now()).array())
                        if (seal.iv.size != nonceBytes || stamp.size != 8 + tagBytes)
                            throw CanonicalRetainedMediaUnavailable()
                        output.write(seal.iv)
                        output.write(stamp)
                    }
                    output.write(cipher.iv)
                    output.write(encrypted, 0, written)
                    scratch.fill(0)
                }
                if (digest.digest().hex() != media.offer.sha256) throw CanonicalRetainedMediaUnavailable()
                output.fd.sync()
            }
        } finally {
            scratch.fill(0)
        }
    }

    private fun savedTime(
        secret: SecretKey, target: ManagementTarget, home: String, name: String, firstNonce: ByteArray, stamp: ByteArray
    ): Long {
        val cipher = Cipher.getInstance(cipherName).apply {
            init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(tagBytes * 8, stamp, 0, nonceBytes))
            updateAAD(stampData(target, home, name, firstNonce))
        }
        return ByteBuffer.wrap(cipher.doFinal(stamp, nonceBytes, stamp.size - nonceBytes)).long
    }

    private fun read(path: File, secret: SecretKey, identity: ByteArray, payload: ByteArray,
                     owner: CanonicalFeedOwner, requireGrant: () -> Unit) {
        DataInputStream(BufferedInputStream(path.inputStream())).use { reader ->
            val header = ByteArray(magic.size).also(reader::readFully)
            val stamp = when {
                header.contentEquals(markedMagic) -> ByteArray(stampBytes).also(reader::readFully)
                header.contentEquals(magic) -> null
                else -> throw CanonicalRetainedMediaUnavailable()
            }
            val iv = ByteArray(nonceBytes)
            val encrypted = ByteArray(minOf(blockBytes, payload.size) + tagBytes)
            for (offset in payload.indices step blockBytes) {
                requireGrant()
                val take = minOf(blockBytes, payload.size - offset)
                reader.readFully(iv)
                if (offset == 0 && stamp != null)
                    savedTime(secret, owner.target, owner.homeId, path.name, iv, stamp)
                reader.readFully(encrypted, 0, take + tagBytes)
                val cipher = Cipher.getInstance(cipherName).apply {
                    init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(tagBytes * 8, iv))
                    updateAAD(partAssociatedData(identity, offset))
                }
                if (finishBlock(cipher, encrypted, take + tagBytes, payload, offset) != take)
                    throw CanonicalRetainedMediaUnavailable()
            }
            if (reader.read() != -1) throw CanonicalRetainedMediaUnavailable()
        }
    }

    private fun finishBlock(
        cipher: Cipher, input: ByteArray, inputSize: Int, output: ByteArray, outputOffset: Int
    ): Int {
        // Keep the authenticated SGCM1 block. Older AndroidKeyStore providers truncate large one-shot inputs.
        var consumed = 0
        var written = 0
        while (inputSize - consumed > cipherInputBytes) {
            written += cipher.update(input, consumed, cipherInputBytes, output, outputOffset + written)
            consumed += cipherInputBytes
        }
        return written + cipher.doFinal(input, consumed, inputSize - consumed, output, outputOffset + written)
    }

    companion object {
        private const val blockBytes = 256 * 1024
        private const val cipherInputBytes = 64 * 1024
        private const val nonceBytes = 12
        private const val tagBytes = 16
        private const val cipherName = "AES/GCM/NoPadding"
        private const val keyAlias = "hermes_retained_completion_media_v1"
        private val magic = "SGCM1".toByteArray(Charsets.US_ASCII)
        private val markedMagic = "SGCM2".toByteArray(Charsets.US_ASCII)
        private const val stampBytes = nonceBytes + 8 + tagBytes
        private val itemPattern = Regex("[a-f0-9]{64}\\.vault")
        private val pendingPattern = Regex("pending-[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}\\.part")
        private val locks = ConcurrentHashMap<String, Any>()
        private val keyLock = Any()

        fun forApp(context: Context): CanonicalRetainedMediaStore =
            forAndroidKeyStore(File(context.noBackupFilesDir, "canonical-retained-media-v1"), keyAlias)

        internal fun forAndroidKeyStore(directory: File, alias: String): CanonicalRetainedMediaStore =
            CanonicalRetainedMediaStore(directory, { create -> androidKey(alias, create) })

        private fun androidKey(alias: String, createIfAbsent: Boolean): SecretKey? = synchronized(keyLock) {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (store.containsAlias(alias)) return@synchronized store.getKey(alias, null) as? SecretKey
            if (!createIfAbsent) return@synchronized null
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build())
            }.generateKey()
        }

        private fun identity(offer: CanonicalCompletionMedia, legacy: Boolean = false): ByteArray {
            val owner = offer.owner
            val target = owner.target
            val admission = offer.replyVoiceAdmissionId
            val fields = buildList {
                add(when {
                    admission != null -> "signal-grove-retained-reply-voice-v1"
                    legacy -> "signal-grove-retained-completion-media-v1"
                    else -> "signal-grove-retained-completion-media-v2"
                })
                addAll(listOf(target.apiScope, target.url, target.profile, target.actor, owner.homeId, owner.profileId))
                // Old scheduled files can only be looked up with the original live owner identity.
                if (legacy) addAll(listOf(owner.instanceId, owner.authorityEpoch.toString()))
                add(owner.sessionId)
                if (admission != null) add(admission)
                addAll(listOf(offer.deliveryId, offer.id, offer.mimeType, offer.sizeBytes.toString(), offer.sha256))
            }
            return digest(fields)
        }

        // The save timestamp is the only extra metadata. Bind it to the profile, item
        // and this encryption of the payload. No plaintext profile index is created.
        private fun stampData(target: ManagementTarget, home: String, name: String, firstNonce: ByteArray) =
            digest(listOf("signal-grove-retained-saved-at-v1", target.apiScope, target.url, target.profile,
                target.actor, home, name, firstNonce.hex()))

        private fun digest(fields: List<String>): ByteArray {
            val digest = MessageDigest.getInstance("SHA-256")
            for (field in fields) {
                digest.update(ByteBuffer.allocate(4).putInt(field.length).array())
                for (character in field) {
                    digest.update((character.code ushr 8).toByte())
                    digest.update(character.code.toByte())
                }
            }
            return digest.digest()
        }

        private fun partAssociatedData(identity: ByteArray, offset: Int): ByteArray =
            ByteBuffer.allocate(identity.size + 4).put(identity).putInt(offset).array()

        private fun fileBytes(size: Int): Long = magic.size + size.toLong() +
            ((size + blockBytes - 1) / blockBytes).toLong() * (nonceBytes + tagBytes)

        private fun regular(file: File): Boolean = Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)

        private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
    }
}
