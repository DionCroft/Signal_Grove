package org.hermesmobile.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.hermesmobile.app.data.ManagementRenewal
import org.hermesmobile.app.data.ManagementRenewalRequiresSignIn
import org.hermesmobile.app.data.StoredManagementLogin
import org.hermesmobile.app.network.CanonicalScopeChanged
import org.hermesmobile.app.network.ManagementTokens
import org.junit.Assert.*
import org.junit.Test

class ManagementRenewalTest {
    private val old = ManagementTokens("old-access", "old-refresh", "password", "owner", 90)
    private val rotated = ManagementTokens("next-access", "next-refresh", "password", "owner", 300)
    private val initial = StoredManagementLogin("scope", 4, buildJsonObject {
        put("url", "https://private.example/dashboard/")
        put("profile", "worker")
        put("tokens", old.json())
    })

    private inner class Vault {
        var saved: StoredManagementLogin? = initial
        fun coordinator() = ManagementRenewal({ scope -> saved?.takeIf { it.scope == scope } },
            { expected, row ->
                if (saved != expected) false else {
                    saved = expected.copy(row = row)
                    true
                }
            }, now = { 100 })
    }

    @Test fun foregroundAndMonitorConsumeOneRotatingResponse() = runTest {
        val vault = Vault()
        val coordinator = vault.coordinator()
        val posted = CompletableDeferred<Unit>()
        val response = CompletableDeferred<ManagementTokens>()
        var requests = 0
        val first = async {
            coordinator.renew(initial) { token ->
                requests++
                assertEquals(old.json(), token.json())
                assertTrue(vault.saved!!.awaitingSignIn)
                posted.complete(Unit)
                response.await()
            }
        }
        posted.await()
        val other = async { coordinator.renew(initial) { error("The old refresh must not be reused") } }
        response.complete(rotated)
        val confirmed = first.await()
        assertEquals(confirmed, other.await())
        assertEquals(confirmed, coordinator.current(initial))
        assertTrue(initial.sameSelection(confirmed))
        assertFalse(confirmed.awaitingSignIn)
        assertEquals(rotated.json(), confirmed.tokens.json())
        assertEquals("worker", confirmed.profile)
        assertEquals(1, requests)
    }

    @Test fun uncertainSubmissionRemainsFencedAfterProcessRecreation() = runTest {
        val vault = Vault()
        val sent = runCatching { vault.coordinator().renew(initial) { error("response lost") } }
        assertTrue(sent.exceptionOrNull() is ManagementRenewalRequiresSignIn)
        val reserved = checkNotNull(vault.saved)
        assertTrue(reserved.awaitingSignIn)
        assertEquals(old.json(), reserved.tokens.json())
        val again = runCatching {
            vault.coordinator().renew(reserved) { error("The old refresh must not be reused") }
        }
        assertTrue(again.exceptionOrNull() is ManagementRenewalRequiresSignIn)
    }

    @Test fun lateRefreshCannotRestoreSignOutOrCrossAnActiveSelectionChange() = runTest {
        for (replaced in listOf(null, initial.copy(connectionRevision = 6),
            initial.copy(row = JsonObject(initial.row + ("profile" to JsonPrimitive("other")))))) {
            val vault = Vault()
            val coordinator = vault.coordinator()
            val result = runCatching {
                coordinator.renew(initial) {
                    vault.saved = replaced
                    rotated
                }
            }
            assertTrue(result.exceptionOrNull() is CanonicalScopeChanged)
            assertEquals(replaced, vault.saved)
            assertEquals(0L, coordinator.revision.value)
        }
    }

    @Test fun identityOrExpiryMismatchKeepsTheOldGrantFenced() = runTest {
        for (candidate in listOf(
            ManagementTokens("other-access", "other-refresh", "password", "other", 300),
            ManagementTokens("short-access", "short-refresh", "password", "owner", 95)
        )) {
            val vault = Vault()
            val result = runCatching { vault.coordinator().renew(initial) { candidate } }
            assertTrue(result.exceptionOrNull() is ManagementRenewalRequiresSignIn)
            assertTrue(vault.saved!!.awaitingSignIn)
            assertEquals(old.json(), vault.saved!!.tokens.json())
        }
    }

    @Test fun lossOfPermissionBeforeSendReleasesOnlyItsOwnReservation() = runTest {
        val vault = Vault()
        var checks = 0
        val result = runCatching {
            vault.coordinator().renew(initial, permit = { ++checks == 1 }) { error("No request is allowed") }
        }
        assertTrue(result.exceptionOrNull() is CanonicalScopeChanged)
        assertEquals(2, checks)
        assertEquals(initial, vault.saved)
    }

    @Test fun signOutDuringPermissionCheckStopsSubmission() = runTest {
        val vault = Vault()
        var checks = 0
        val result = runCatching {
            vault.coordinator().renew(initial, permit = {
                if (++checks == 2) vault.saved = null
                true
            }) { error("A removed grant cannot renew") }
        }
        assertTrue(result.exceptionOrNull() is CanonicalScopeChanged)
        assertNull(vault.saved)
    }
}