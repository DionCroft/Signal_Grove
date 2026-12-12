package org.hermesmobile.app.background

import android.content.Context
import java.util.UUID

private val attemptId = Regex("[0-9a-f]{32}")
private val authorityId = Regex("[0-9a-f]{64}")

internal data class ScheduledInboxMonitorGrant(
    val id: String, val authority: String, val home: String?, val chinese: Boolean, val pinyin: Boolean
) {
    init {
        require(attemptId.matches(id) && authorityId.matches(authority))
        require(home == null || authorityId.matches(home))
    }

    fun encode(): String = listOf(id, authority, home.orEmpty(), chinese.toString(), pinyin.toString()).joinToString("\n")

    override fun toString() = "ScheduledInboxMonitorGrant(redacted)"

    companion object {
        fun decode(raw: String): ScheduledInboxMonitorGrant? {
            if (raw.length > 180) return null
            val fields = raw.split('\n', limit = 6)
            if (fields.size != 5) return null
            return runCatching {
                ScheduledInboxMonitorGrant(fields[0], fields[1], fields[2].ifEmpty { null },
                    fields[3].toBooleanStrict(), fields[4].toBooleanStrict())
            }.getOrNull()
        }
    }
}

/** Allows Android to recreate a running monitor. No recorded grant starts a service by itself. */
internal class ScheduledInboxMonitorGrants(
    private val read: () -> ScheduledInboxMonitorGrant?,
    private val write: (ScheduledInboxMonitorGrant?) -> Boolean
) {
    @Synchronized
    fun begin(authority: String, chinese: Boolean, pinyin: Boolean): ScheduledInboxMonitorGrant? {
        val grant = ScheduledInboxMonitorGrant(UUID.randomUUID().toString().replace("-", ""),
            authority, null, chinese, pinyin)
        return grant.takeIf { write(it) }
    }

    @Synchronized
    fun forStart(id: String?): ScheduledInboxMonitorGrant? = read()?.takeIf { it.id == id }

    @Synchronized
    fun forReclaim(): ScheduledInboxMonitorGrant? = read()?.takeIf { it.home != null }

    @Synchronized
    fun verifyHome(id: String, home: String): Boolean {
        val grant = read()?.takeIf { it.id == id } ?: return false
        return grant.home?.let { it == home } ?: write(grant.copy(home = home))
    }

    @Synchronized
    fun retire(id: String): Boolean = read()?.id == id && write(null)

    @Synchronized
    fun stop() {
        write(null)
    }

    companion object {
        fun forApp(context: Context): ScheduledInboxMonitorGrants {
            val prefs = context.getSharedPreferences("scheduled_inbox_monitor", Context.MODE_PRIVATE)
            return ScheduledInboxMonitorGrants(
                read = { prefs.getString("grant_v1", null)?.let(ScheduledInboxMonitorGrant::decode) },
                write = { grant -> prefs.edit().putString("grant_v1", grant?.encode()).commit() }
            )
        }
    }
}
