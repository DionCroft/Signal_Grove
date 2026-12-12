package org.hermesmobile.app.data

import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.hermesmobile.app.network.CanonicalScopeChanged
import org.hermesmobile.app.network.ManagementTokens

internal data class StoredManagementLogin(val scope: String, val connectionRevision: Long, val row: JsonObject) {
    val url = row.text("url")
    val profile = row.text("profile")
    val debugHttp = row["debugHttp"] == JsonPrimitive(true)
    val tokens = ManagementTokens.parse(row.getValue("tokens") as JsonObject)
    val awaitingSignIn = row.containsKey("renewal_pending")

    // Older saved rows acquire a stable identifier with their first renewal.
    private val signInId = row.text("native_login_id").ifEmpty {
        MessageDigest.getInstance("SHA-256").digest(tokens.refresh.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun sameSelection(other: StoredManagementLogin): Boolean =
        scope == other.scope && connectionRevision == other.connectionRevision && url == other.url &&
            debugHttp == other.debugHttp && profile == other.profile && signInId == other.signInId &&
            tokens.provider == other.tokens.provider && tokens.userId == other.tokens.userId

    /** Unlike the in-process selection revision, this authority is stable across process death and token renewal. */
    fun scheduledInboxMonitorAuthority(): String {
        val selection = listOf(scope, url, debugHttp.toString(), profile, signInId, tokens.provider, tokens.userId)
            .joinToString("") { "${it.length}:$it" }
        return MessageDigest.getInstance("SHA-256").digest(selection.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun reserveRenewal() = JsonObject(row + mapOf(
        "native_login_id" to JsonPrimitive(signInId),
        "renewal_pending" to JsonPrimitive(UUID.randomUUID().toString())
    ))

    fun refreshed(tokens: ManagementTokens) =
        JsonObject(row.filterKeys { it != "renewal_pending" } + ("tokens" to tokens.json()))

    override fun toString() = "StoredManagementLogin(redacted)"
}

internal class ManagementRenewalRequiresSignIn : IllegalStateException()

/** Serialises native refresh for the foreground and monitor using the encrypted saved row. */
internal class ManagementRenewal(
    private val read: suspend (String) -> StoredManagementLogin?,
    private val replace: suspend (StoredManagementLogin, JsonObject) -> Boolean,
    private val now: () -> Long = { System.currentTimeMillis() / 1_000 }
) {
    private val mutex = Mutex()
    private val changed = MutableStateFlow(0L)
    val revision = changed.asStateFlow()

    suspend fun current(expected: StoredManagementLogin): StoredManagementLogin? = mutex.withLock {
        read(expected.scope)?.takeIf(expected::sameSelection)
    }

    suspend fun renew(
        expected: StoredManagementLogin,
        permit: suspend () -> Boolean = { true },
        refresh: suspend (ManagementTokens) -> ManagementTokens
    ): StoredManagementLogin = mutex.withLock {
        val current = read(expected.scope)?.takeIf(expected::sameSelection) ?: throw CanonicalScopeChanged()
        if (current.awaitingSignIn) throw ManagementRenewalRequiresSignIn()
        if (current != expected) {
            if (current.tokens.expiresAt <= now()) throw ManagementRenewalRequiresSignIn()
            return@withLock current
        }
        if (!permit()) throw CanonicalScopeChanged()
        val reserved = current.copy(row = current.reserveRenewal())
        try {
            if (!replace(current, reserved.row) || !permit() || read(expected.scope) != reserved) {
                throw CanonicalScopeChanged()
            }
            currentCoroutineContext().ensureActive()
        } catch (error: Exception) {
            // The POST has not started. Undo only this attempt's reservation.
            withContext(NonCancellable) {
                runCatching { replace(reserved, current.row) }
            }
            throw error
        }
        // A lost or malformed response leaves a durable fence. Do not send the
        // old refresh token again, including after process recreation.
        val result = try {
            refresh(current.tokens)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            throw ManagementRenewalRequiresSignIn()
        }
        if (result.provider != current.tokens.provider || result.userId != current.tokens.userId ||
            result.expiresAt <= now()) throw ManagementRenewalRequiresSignIn()
        withContext(NonCancellable) {
            val updated = reserved.refreshed(result)
            if (!replace(reserved, updated)) throw CanonicalScopeChanged()
            changed.update { it + 1 }
            reserved.copy(row = updated)
        }
    }
}
