package org.hermesmobile.app.ui

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.hermesmobile.app.HermesApplication
import org.hermesmobile.app.data.ManagementOperation
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.data.SharedPromptSummary
import org.hermesmobile.app.network.SharedChatProtocol

private val Context.messengerDrafts by preferencesDataStore("messenger_drafts_v1")
private val draftScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
private val draftLock = Mutex()
private val draftSecret by lazy {
    val alias = "signal_grove_messenger_drafts_v1"
    val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    if (keys.containsAlias(alias)) keys.getKey(alias, null) as SecretKey
    else KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
        init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
    }.generateKey()
}

private const val FailedForReview = "failed-for-text-review"

internal class FailedDraftReview(internal val encryptedClaim: String) {
    override fun toString() = "FailedDraftReview(redacted)"
}

internal fun messengerClaimState(key: String, submission: String, row: ManagementOperation?): String? {
    if (row == null || row.key != submission || row.action != "SharedChatPrompt" ||
        row.projectHome.isBlank() || row.target.isBlank()) return null
    val owner = runCatching { ManagementTarget(row.apiScope, row.url, row.profile, row.actor) }.getOrNull() ?: return null
    val selection = CanonicalViewerSelection(owner, row.projectHome, 0, row.target)
    if (row.resourceScope != owner.resourceScope || key != messengerDraftKey(row.apiScope, row.target, selection)) return null
    return when (row.state) {
        "confirmed" -> if (SharedPromptSummary.failed(row.resultSummary)) FailedForReview else "confirmed"
        "reviewed", "refused" -> row.state
        else -> null // Sending, unknown and acknowledged all keep the edit hidden.
    }
}

/** Callers supply the complete, unambiguous account + profile + conversation identity. */
@Composable
internal fun rememberMessengerDraft(key: String): MessengerDraft {
    val app = LocalContext.current.applicationContext
    val store = remember(app) { MessengerDraftStore(app.messengerDrafts) { draftSecret } }
    val draft = remember(store, key) {
        MessengerDraft(key, store, draftScope, lookup = { id ->
            messengerClaimState(key, id, (app as HermesApplication).database.dao().managementOperation(id))
        })
    }
    LaunchedEffect(draft) { draft.open() }
    return draft
}

internal class MessengerDraft(
    private val key: String,
    private val store: MessengerDraftStore,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val lookup: suspend (String) -> String? = { null }
) {
    var text by mutableStateOf("")
        private set
    var ready by mutableStateOf(false)
        private set
    var error by mutableStateOf(false)
        private set
    var failedReview by mutableStateOf<FailedDraftReview?>(null)
        private set

    // Serialize both loads and edits across screen recreation. Accepted edits outlive the composition.
    private fun enqueue(work: suspend () -> Unit) = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        draftLock.withLock {
            try {
                work()
                error = false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = true
            }
        }
    }

    internal fun open() = enqueue {
        text = withContext(io) { store.resume(key, lookup) }
        failedReview = withContext(io) { store.failedReview(key, lookup) }
        ready = true
    }

    // Before transport can submit, atomically associate just this encrypted edit with the
    // durable ledger key. A crash after submit cannot turn this edit back into a new prompt.
    suspend fun claim(sent: String, submission: String) {
        check(ready && text == sent && sent.isNotBlank())
        queuedEdit = null
        draftLock.withLock {
            check(text == sent)
            try {
                withContext(io) { store.claim(key, sent, submission) }
                text = ""
            } catch (e: Exception) {
                error = true
                throw e
            }
        }
    }

    fun reconcileClaim() = enqueue {
        val restored = withContext(io) { store.settleClaim(key, lookup) }
        if (restored != null && text.isEmpty()) text = restored
        failedReview = withContext(io) { store.failedReview(key, lookup) }
    }

    // Only an explicit review may release failed text. This path cannot submit a message.
    fun resolveFailure(expected: FailedDraftReview, restore: Boolean) {
        if (!ready || error || text.isNotEmpty() || failedReview !== expected) return
        ready = false
        failedReview = null
        enqueue {
            try {
                text = withContext(io) { store.resolveFailure(key, expected, restore, lookup) }
            } finally {
                ready = true
            }
        }
    }

    // Collapse bursts of keystrokes behind an in-flight write, never across an explicit send or move.
    private class PendingEdit(var value: String)
    private var queuedEdit: PendingEdit? = null

    fun edit(text: String) {
        if (!ready || text.length > SharedChatProtocol.MaxPrompt) return
        failedReview = null
        this.text = text
        queuedEdit?.let { it.value = text; return }
        val next = PendingEdit(text)
        queuedEdit = next
        enqueue {
            if (queuedEdit === next) queuedEdit = null
            withContext(io) { store.save(key, next.value) }
        }
    }

    fun clearIfMatches(sent: String) {
        if (!ready || sent.isEmpty() || text != sent) return
        text = ""
        queuedEdit = null
        enqueue { withContext(io) { store.clearIfMatches(key, sent) } }
    }

    /** Bind an unsent draft to its newly assigned session without overwriting another draft. */
    fun moveTo(newKey: String) {
        if (!ready || text.isEmpty() || newKey == key) return
        val expected = text
        ready = false
        enqueue {
            try {
                withContext(io) { store.move(key, newKey, expected) }
                text = ""
            } finally {
                ready = true
            }
        }
    }

    override fun toString() = "MessengerDraft(redacted)"
}

/** DataStore commits across both slots atomically. A ciphertext authenticates its exact destination. */
internal class MessengerDraftStore(
    private val data: DataStore<Preferences>,
    private val secret: () -> SecretKey
) {
    private fun slot(key: String): Preferences.Key<String> {
        require(key.isNotBlank())
        val digest = MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray(throwOnInvalidSequence = true))
        return stringPreferencesKey(Base64.getUrlEncoder().withoutPadding().encodeToString(digest))
    }

    private fun encrypt(id: Preferences.Key<String>, text: String): String {
        require(text.length <= SharedChatProtocol.MaxPrompt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret())
        cipher.updateAAD(id.name.toByteArray())
        check(cipher.iv.size == 12)
        return Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(text.encodeToByteArray(throwOnInvalidSequence = true)))
    }

    private fun decrypt(id: Preferences.Key<String>, value: String): String {
        val encrypted = Base64.getDecoder().decode(value)
        require(encrypted.size in 29..(28 + SharedChatProtocol.MaxPrompt * 3))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, encrypted, 0, 12))
        cipher.updateAAD(id.name.toByteArray())
        return cipher.doFinal(encrypted, 12, encrypted.size - 12).decodeToString(throwOnInvalidSequence = true)
            .also { require(it.length <= SharedChatProtocol.MaxPrompt) }
    }

    suspend fun read(key: String): String {
        val id = slot(key)
        return data.data.first()[id]?.let { decrypt(id, it) }.orEmpty()
    }

    private fun claimSlot(key: String) = slot("submission/" + key)

    suspend fun claim(key: String, sent: String, submission: String) {
        val id = slot(key)
        val marker = claimSlot(key)
        require(submission.isNotBlank() && submission.length <= 128)
        data.edit {
            check(it[marker] == null && it[id]?.let { value -> decrypt(id, value) } == sent)
            it[marker] = encrypt(marker, submission)
        }
    }

    suspend fun resume(key: String, lookup: suspend (String) -> String?): String {
        settleClaim(key, lookup)
        val snapshot = data.data.first()
        if (snapshot[claimSlot(key)] != null) return ""
        return snapshot[slot(key)]?.let { decrypt(slot(key), it) }.orEmpty()
    }

    suspend fun settleClaim(key: String, lookup: suspend (String) -> String?): String? {
        val marker = claimSlot(key)
        val claimed = data.data.first()[marker] ?: return null
        val state = lookup(decrypt(marker, claimed))
        // Acceptance is not completion. Preserve the encrypted text behind its marker until settlement.
        if (state !in setOf("confirmed", "refused", "reviewed")) return null
        val id = slot(key)
        var unsent: String? = null
        data.edit {
            // An edit (even identical text) supersedes the claimed revision.
            if (it[marker] != claimed) return@edit
            if (state == "refused") unsent = it[id]?.let { value -> decrypt(id, value) }
            else it.remove(id)
            it.remove(marker)
        }
        return unsent
    }

    suspend fun failedReview(key: String, lookup: suspend (String) -> String?): FailedDraftReview? {
        val current = data.data.first()
        val marker = claimSlot(key)
        val claimed = current[marker] ?: return null
        if (current[slot(key)] == null || lookup(decrypt(marker, claimed)) != FailedForReview) return null
        return FailedDraftReview(claimed)
    }

    suspend fun resolveFailure(
        key: String, expected: FailedDraftReview, restore: Boolean, lookup: suspend (String) -> String?
    ): String {
        val marker = claimSlot(key)
        val id = slot(key)
        val claimed = expected.encryptedClaim
        if (data.data.first()[marker] != claimed || lookup(decrypt(marker, claimed)) != FailedForReview) return ""
        var released = ""
        data.edit {
            // A later edit has priority, even when the text happens to be identical.
            if (it[marker] != claimed) return@edit
            if (restore) released = decrypt(id, checkNotNull(it[id])) else it.remove(id)
            it.remove(marker)
        }
        return released
    }

    suspend fun save(key: String, value: String) {
        val id = slot(key)
        data.edit { prefs ->
            prefs.remove(claimSlot(key))
            if (value.isEmpty()) prefs.remove(id) else prefs[id] = encrypt(id, value)
        }
    }

    suspend fun clearIfMatches(key: String, sent: String) {
        val id = slot(key)
        data.edit { if (it[id]?.let { encoded -> decrypt(id, encoded) } == sent) it.remove(id) }
    }

    suspend fun move(key: String, newKey: String, expected: String) {
        val from = slot(key)
        val to = slot(newKey)
        data.edit {
            check(it[to] == null && it[from]?.let { encoded -> decrypt(from, encoded) } == expected)
            it[to] = encrypt(to, expected)
            it.remove(from)
        }
    }
}
