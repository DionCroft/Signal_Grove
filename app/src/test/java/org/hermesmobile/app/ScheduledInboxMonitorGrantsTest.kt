package org.hermesmobile.app

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.hermesmobile.app.background.ScheduledInboxMonitorGrant
import org.hermesmobile.app.background.ScheduledInboxMonitorGrants
import org.hermesmobile.app.data.StoredManagementLogin
import org.hermesmobile.app.network.ManagementTokens
import org.junit.Assert.*
import org.junit.Test

class ScheduledInboxMonitorGrantsTest {
    private val authority = "a".repeat(64)
    private val home = "b".repeat(64)
    private var saved: String? = null

    private fun grants() = ScheduledInboxMonitorGrants(
        read = { saved?.let(ScheduledInboxMonitorGrant::decode) },
        write = { saved = it?.encode(); true }
    )

    @Test fun onlyAUserStartVerifiedOnItsOriginalHomeCanBeReclaimed() {
        val firstProcess = grants()
        val started = checkNotNull(firstProcess.begin(authority, chinese = true, pinyin = false))
        assertEquals(started, firstProcess.forStart(started.id))
        assertNull(firstProcess.forStart(null))
        assertNull(grants().forReclaim())
        assertTrue(firstProcess.verifyHome(started.id, home))

        val restarted = grants()
        assertEquals(started.copy(home = home), restarted.forReclaim())
        assertTrue(restarted.verifyHome(started.id, home))
        assertFalse(restarted.verifyHome(started.id, "c".repeat(64)))
        assertEquals(home, restarted.forReclaim()?.home)
    }

    @Test fun stoppedAndReplacedAttemptsCannotVerifyOrRetireNewConsent() {
        val monitor = grants()
        val old = checkNotNull(monitor.begin(authority, chinese = false, pinyin = false))
        assertTrue(monitor.verifyHome(old.id, home))
        assertTrue(monitor.retire(old.id))
        assertNull(grants().forReclaim())
        assertFalse(monitor.verifyHome(old.id, home))

        val current = checkNotNull(monitor.begin(authority, chinese = false, pinyin = true))
        assertNotEquals(old.id, current.id)
        assertFalse(monitor.verifyHome(old.id, home))
        assertFalse(monitor.retire(old.id))
        assertTrue(monitor.verifyHome(current.id, home))
        assertEquals(current.copy(home = home), grants().forReclaim())

        monitor.stop()
        assertFalse(monitor.verifyHome(current.id, home))
        assertNull(grants().forStart(current.id))
        assertNull(grants().forReclaim())
    }

    @Test fun malformedStateAndFailedHomeWriteDoNotEnableReclaim() {
        saved = "unverified or corrupt"
        assertNull(grants().forReclaim())
        var writeAllowed = true
        val monitor = ScheduledInboxMonitorGrants(
            read = { saved?.let(ScheduledInboxMonitorGrant::decode) },
            write = { grant -> if (writeAllowed) saved = grant?.encode(); writeAllowed }
        )
        val pending = checkNotNull(monitor.begin(authority, chinese = false, pinyin = false))
        writeAllowed = false
        assertFalse(monitor.verifyHome(pending.id, home))
        assertEquals(pending, grants().forStart(pending.id))
        assertNull(grants().forReclaim())
    }

    @Test fun authorityBindsTheOriginalLoginAcrossProcessAndTokenRenewalOnly() {
        val old = ManagementTokens("old-access", "old-refresh", "password", "owner", 90)
        val rotated = ManagementTokens("next-access", "next-refresh", "password", "owner", 300)
        val initial = StoredManagementLogin("api-scope", 4, buildJsonObject {
            put("url", "https://private.example/dashboard/")
            put("profile", "worker")
            put("tokens", old.json())
        })
        val original = initial.scheduledInboxMonitorAuthority()
        assertTrue(Regex("[0-9a-f]{64}").matches(original))
        assertEquals(original, initial.copy(connectionRevision = 0).scheduledInboxMonitorAuthority())
        val reserved = initial.copy(row = initial.reserveRenewal())
        val renewed = reserved.copy(row = reserved.refreshed(rotated))
        assertEquals(original, renewed.scheduledInboxMonitorAuthority())

        val replacements = listOf(
            initial.copy(scope = "other-api-scope"),
            initial.copy(row = JsonObject(initial.row + ("url" to JsonPrimitive("https://different.example/")))),
            initial.copy(row = JsonObject(initial.row + ("profile" to JsonPrimitive("different-profile")))),
            initial.copy(row = JsonObject(initial.row + ("native_login_id" to JsonPrimitive("different-sign-in")))),
            renewed.copy(row = renewed.refreshed(ManagementTokens("new-access", "new-refresh", "password", "other", 300)))
        )
        replacements.forEach { assertNotEquals(original, it.scheduledInboxMonitorAuthority()) }
    }
}
