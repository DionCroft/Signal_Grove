package org.hermesmobile.app.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import java.security.MessageDigest

private val inboxDeliveryId = Regex("[a-f0-9]{64}")

private fun inboxDigest(vararg fields: String): String {
    val data = fields.joinToString("") { field -> "${field.length}:$field" }
    return MessageDigest.getInstance("SHA-256").digest(data.toByteArray()).joinToString("") { "%02x".format(it) }
}

private data class InboxKeys(val profile: String, val session: String, val instance: String) {
    companion object {
        fun profile(target: ManagementTarget, homeId: String, profileId: String): String {
            require(inboxDeliveryId.matches(homeId))
            require(profileId.isNotBlank() && profileId.length <= 8192 && profileId.none(Char::isISOControl))
            return inboxDigest("inbox-profile-v1", target.apiScope, target.url, target.profile, target.actor, homeId, profileId)
        }

        fun session(profile: String, sessionId: String) = inboxDigest("inbox-session-v1", profile, sessionId)
        fun instance(instanceId: String) = inboxDigest("inbox-instance-v1", instanceId)

        fun from(owner: CanonicalFeedOwner): InboxKeys {
            val profile = profile(owner.target, owner.homeId, owner.profileId)
            return InboxKeys(profile, session(profile, owner.sessionId), instance(owner.instanceId))
        }
    }
}

@Entity(tableName = "canonical_inbox_deliveries", indices = [
    Index(value = ["profileKey", "sessionKey", "deliveryId"], unique = true),
    Index(value = ["profileKey", "sessionKey", "arrival"]),
    Index(value = ["profileKey", "sessionKey", "seen"])
])
internal data class CanonicalInboxDelivery(
    val profileKey: String,
    val sessionKey: String,
    val deliveryId: String,
    val seen: Boolean = false,
    @PrimaryKey(autoGenerate = true) val arrival: Long = 0
) {
    override fun toString() = "CanonicalInboxDelivery(redacted)"
}

@Entity(tableName = "canonical_inbox_checkpoints", primaryKeys = ["profileKey", "sessionKey"])
internal data class CanonicalInboxCheckpoint(
    val profileKey: String,
    val sessionKey: String,
    val instanceKey: String,
    val authorityEpoch: Long,
    val cursor: String,
    val revision: Long,
    @ColumnInfo(defaultValue = "0") val caughtUp: Boolean = false
) {
    override fun toString() = "CanonicalInboxCheckpoint(redacted)"
}

@Entity(tableName = "canonical_inbox_subscriptions", primaryKeys = ["profileKey", "sessionKey"])
internal data class CanonicalInboxSubscription(
    val profileKey: String,
    val sessionKey: String,
    val sessionRef: String,
    val consentRevision: Long,
    val enabled: Boolean
) {
    override fun toString() = "CanonicalInboxSubscription(redacted)"
}

internal class CanonicalInboxRevocation(
    val subscription: CanonicalInboxSubscription,
    val noticeIds: List<String>
) {
    override fun toString() = "CanonicalInboxRevocation(redacted)"
}

internal class CanonicalInboxSeen(val changed: Boolean, val noticeId: String?) {
    override fun toString() = "CanonicalInboxSeen(redacted)"
}

internal class CanonicalInventoryUnread(val sessionKey: String, val unread: Int) {
    override fun toString() = "CanonicalInventoryUnread(redacted)"
}

internal data class CanonicalInboxStoredStatus(
    @Embedded val checkpoint: CanonicalInboxCheckpoint,
    @Embedded(prefix = "consent_") val subscription: CanonicalInboxSubscription?,
    val unread: Int
) {
    override fun toString() = "CanonicalInboxStoredStatus(redacted)"
}

@Entity(tableName = "canonical_inbox_alerts", foreignKeys = [
    ForeignKey(entity = CanonicalInboxDelivery::class, parentColumns = ["arrival"], childColumns = ["arrival"],
        onDelete = ForeignKey.CASCADE)
], indices = [
    Index(value = ["arrival"], unique = true),
    Index(value = ["profileKey", "sessionKey", "consentRevision", "posted", "arrival"])
])
internal data class CanonicalInboxAlert(
    @PrimaryKey val noticeId: String,
    val profileKey: String,
    val sessionKey: String,
    val consentRevision: Long,
    val arrival: Long,
    val posted: Boolean = false
) {
    override fun toString() = "CanonicalInboxAlert(redacted)"
}

/** An opaque navigation hint resolved against an authenticated profile before opening the exact session. */
internal data class CanonicalInboxNotice(
    val noticeId: String,
    val sessionRef: String,
    val deliveryId: String,
    val consentRevision: Long,
    val arrival: Long,
    val posted: Boolean,
    val seen: Boolean
) {
    internal fun sameAlert(other: CanonicalInboxNotice): Boolean =
        noticeId == other.noticeId && sessionRef == other.sessionRef && deliveryId == other.deliveryId &&
            consentRevision == other.consentRevision && arrival == other.arrival

    override fun toString() = "CanonicalInboxNotice(redacted)"
}

/** The ordered scheduled IDs from one verified oldest-first transcript page. */
internal class CanonicalInboxPage(
    val nextCursor: String, val rowCount: Int, deliveryIds: List<String>, val reset: Boolean = false,
    readIds: Set<String> = emptySet()
) {
    val deliveryIds = deliveryIds.toList()
    val readIds = readIds.toSet()

    init {
        require(validCursor(nextCursor))
        require(rowCount in 0..84 && this.deliveryIds.size <= rowCount)
        require(this.deliveryIds.all(inboxDeliveryId::matches))
        require(this.deliveryIds.toSet().size == this.deliveryIds.size)
        require(this.readIds.size <= CanonicalDeliveryRead.Limit && this.readIds.all(inboxDeliveryId::matches))
    }

    override fun toString() = "CanonicalInboxPage(redacted)"

    companion object {
        fun validCursor(cursor: String): Boolean =
            cursor.isNotBlank() && cursor.length <= 1024 && cursor.none(Char::isISOControl)
    }
}

@Dao
internal abstract class CanonicalInboxDao {
    /** The previous checkpoint is still visible after a runtime change, for exact replacement. */
    suspend fun checkpoint(owner: CanonicalFeedOwner): CanonicalInboxCheckpoint? {
        val keys = InboxKeys.from(owner)
        return readCheckpoint(keys.profile, keys.session)
    }

    companion object {
        /** Same opaque key as the subscription. Never keep the raw profile root in UI state. */
        fun profileKey(target: ManagementTarget, homeId: String, profileId: String) =
            InboxKeys.profile(target, homeId, profileId)

        /** A new or changed authority always reads the actual first transcript page. */
        fun cursorFor(owner: CanonicalFeedOwner, checkpoint: CanonicalInboxCheckpoint?): String? {
            val keys = InboxKeys.from(owner)
            return checkpoint?.takeIf { it.profileKey == keys.profile && it.sessionKey == keys.session &&
                it.instanceKey == keys.instance && it.authorityEpoch == owner.authorityEpoch }?.cursor
        }
    }

    /** Only a foreground review calls this, using the exact verified quiet checkpoint and consent it showed. */
    @Transaction
    open suspend fun subscribe(
        owner: CanonicalFeedOwner, baseline: CanonicalInboxCheckpoint, expected: CanonicalInboxSubscription?
    ): CanonicalInboxSubscription? {
        val keys = InboxKeys.from(owner)
        if (owner.sessionId != owner.sessionId.trim() || !baseline.caughtUp ||
            cursorFor(owner, baseline) == null || readCheckpoint(keys.profile, keys.session) != baseline) return null
        val current = readSubscription(keys.profile, keys.session)
        if (current != expected) return null
        if (current?.enabled == true) return current
        val next = CanonicalInboxSubscription(keys.profile, keys.session, owner.sessionId,
            nextRevision(current?.consentRevision ?: 0L), enabled = true)
        saveSubscription(next)
        return next
    }

    suspend fun subscription(owner: CanonicalFeedOwner): CanonicalInboxSubscription? {
        val keys = InboxKeys.from(owner)
        return readSubscription(keys.profile, keys.session)
    }

    @Transaction
    open suspend fun revoke(
        owner: CanonicalFeedOwner, expected: CanonicalInboxSubscription
    ): CanonicalInboxRevocation? {
        val current = subscription(owner) ?: return null
        if (current != expected) return null
        val revoked = if (current.enabled) {
            current.copy(enabled = false, consentRevision = nextRevision(current.consentRevision))
                .also { saveSubscription(it) }
        } else current
        // Android may already have accepted an alert whose posted receipt is still pending.
        val notices = readRevokedNoticeIds(current.profileKey, current.sessionKey, current.consentRevision)
        return CanonicalInboxRevocation(revoked, notices)
    }

    suspend fun activeSubscriptions(
        target: ManagementTarget, homeId: String, profileId: String, afterSessionKey: String? = null, limit: Int = 32
    ) = activeSubscriptions(InboxKeys.profile(target, homeId, profileId), afterSessionKey, limit)

    /** Local preflight. A matching runtime and current consent are still required before any transcript read. */
    suspend fun activeSubscriptions(
        profileKey: String, afterSessionKey: String?, limit: Int
    ): List<CanonicalInboxSubscription> {
        require(inboxDeliveryId.matches(profileKey))
        require((afterSessionKey == null || inboxDeliveryId.matches(afterSessionKey)) && limit in 1..100)
        return readActiveSubscriptions(profileKey, afterSessionKey.orEmpty(), limit)
    }

    @Transaction
    open suspend fun applyPage(
        owner: CanonicalFeedOwner, expected: CanonicalInboxCheckpoint?, requestedCursor: String?, page: CanonicalInboxPage,
        expectedSubscription: CanonicalInboxSubscription? = null
    ): CanonicalInboxCheckpoint? {
        val keys = InboxKeys.from(owner)
        val current = readCheckpoint(keys.profile, keys.session)
        if (current != expected || requestedCursor != cursorFor(owner, current)) return null
        if (current?.instanceKey == keys.instance && owner.authorityEpoch < current.authorityEpoch) return null
        val subscription = readSubscription(keys.profile, keys.session)?.takeIf { it.enabled }
        if (expectedSubscription != null && subscription != expectedSubscription) return null
        val caughtUp = page.nextCursor == requestedCursor && !page.reset
        if (page.nextCursor == requestedCursor) {
            require(page.rowCount == 0)
            if (current?.caughtUp == caughtUp) return current
        }
        val next = CanonicalInboxCheckpoint(keys.profile, keys.session, keys.instance, owner.authorityEpoch,
            page.nextCursor, nextRevision(current?.revision ?: 0L), caughtUp)
        val arrivals = insertDeliveries(page.deliveryIds.map {
            CanonicalInboxDelivery(keys.profile, keys.session, it, seen = it in page.readIds)
        })
        if (subscription != null) {
            insertAlerts(page.deliveryIds.zip(arrivals).mapNotNull { (id, arrival) ->
                if (arrival == -1L || id in page.readIds) null
                else CanonicalInboxAlert(
                    inboxDigest("inbox-alert-v1", keys.profile, keys.session, subscription.consentRevision.toString(), id),
                    keys.profile, keys.session, subscription.consentRevision, arrival
                )
            })
        }
        if (current == null) insertCheckpoint(next)
        else check(advanceCheckpoint(keys.profile, keys.session, current.revision, next.instanceKey,
            next.authorityEpoch, next.cursor, next.revision, next.caughtUp) == 1)
        return next
    }

    private fun nextRevision(previous: Long): Long {
        check(previous < Long.MAX_VALUE)
        return previous + 1L
    }

    fun recent(owner: CanonicalFeedOwner, beforeArrival: Long = Long.MAX_VALUE, limit: Int = 40):
        Flow<List<CanonicalInboxDelivery>> {
        require(beforeArrival > 0 && limit in 1..100)
        val keys = InboxKeys.from(owner)
        return recentForSession(keys.profile, keys.session, beforeArrival, limit)
    }

    fun unreadCount(owner: CanonicalFeedOwner): Flow<Int> {
        val keys = InboxKeys.from(owner)
        return countForSession(keys.profile, keys.session)
    }

    /** One local read for the exact verified rows, with no alias or unsynced-profile fallback. */
    fun observeInventoryUnread(inventory: CanonicalSessionInventory): Flow<Map<String, Int>> {
        require(inventory.rows.size <= CanonicalSessionProtocol.ListLimit)
        if (inventory.rows.isEmpty()) return flowOf(emptyMap())
        val binding = inventory.binding
        val profile = InboxKeys.profile(binding.target, binding.homeId, binding.profileId)
        val rows = inventory.rows.associate { InboxKeys.session(profile, it.sessionId) to it.sessionId }
        return countForInventory(profile, InboxKeys.instance(binding.instanceId), binding.authorityEpoch,
            rows.keys.toList()).map { counts ->
            counts.associate { rows.getValue(it.sessionKey) to it.unread }
        }.distinctUntilChanged()
    }

    fun observeStatus(owner: CanonicalFeedOwner): Flow<CanonicalInboxSyncStatus?> {
        val keys = InboxKeys.from(owner)
        return statusForSession(keys.profile, keys.session, keys.instance, owner.authorityEpoch)
            .distinctUntilChanged().map { stored ->
                stored?.let {
                    CanonicalInboxSyncStatus(it.unread, it.checkpoint.caughtUp,
                        ScheduledInboxConsent(it.checkpoint, it.subscription))
                }
            }
    }

    suspend fun find(owner: CanonicalFeedOwner, deliveryId: String): CanonicalInboxDelivery? {
        require(inboxDeliveryId.matches(deliveryId))
        val keys = InboxKeys.from(owner)
        return readDelivery(keys.profile, keys.session, deliveryId)
    }

    /** Apply the verified remote read set before advancing this checkpoint, even on a quiet page. */
    @Transaction
    open suspend fun acknowledgeConfirmedReads(
        owner: CanonicalFeedOwner, checkpoint: CanonicalInboxCheckpoint?, expected: CanonicalInboxSubscription?,
        readIds: Set<String>
    ): List<String>? {
        val keys = InboxKeys.from(owner)
        if (readCheckpoint(keys.profile, keys.session) != checkpoint ||
            (checkpoint?.instanceKey == keys.instance && checkpoint.authorityEpoch > owner.authorityEpoch) ||
            (expected != null && readSubscription(keys.profile, keys.session) != expected)) return null
        require(readIds.size <= CanonicalDeliveryRead.Limit && readIds.all(inboxDeliveryId::matches))
        return readIds.mapNotNull { id ->
            val delivery = readDelivery(keys.profile, keys.session, id) ?: return@mapNotNull null
            updateSeen(keys.profile, keys.session, id, delivery.arrival)
            readDeliveryNoticeId(keys.profile, keys.session, delivery.arrival)
        }
    }

    /** Mark the exact presented row and resolve only its Android notice, including on a repeat. */
    @Transaction
    open suspend fun markSeen(owner: CanonicalFeedOwner, presented: CanonicalInboxDelivery): CanonicalInboxSeen? {
        val keys = InboxKeys.from(owner)
        if (keys.profile != presented.profileKey || keys.session != presented.sessionKey) return null
        val current = readDelivery(keys.profile, keys.session, presented.deliveryId)
            ?.takeIf { it.arrival == presented.arrival } ?: return null
        val changed = updateSeen(keys.profile, keys.session, current.deliveryId, current.arrival) == 1
        return CanonicalInboxSeen(changed, readDeliveryNoticeId(keys.profile, keys.session, current.arrival))
    }

    suspend fun pendingAlerts(owner: CanonicalFeedOwner, limit: Int = 20): List<CanonicalInboxNotice> {
        require(limit in 1..100)
        val keys = InboxKeys.from(owner)
        return readPendingAlerts(keys.profile, keys.session, limit)
    }

    suspend fun findAlert(
        target: ManagementTarget, homeId: String, profileId: String, noticeId: String
    ): CanonicalInboxNotice? {
        if (!inboxDeliveryId.matches(noticeId)) return null
        return readAlert(InboxKeys.profile(target, homeId, profileId), noticeId)
    }

    /** Only a current pending alert may be handed to Android. Use its opaque key as the stable notification tag. */
    suspend fun isCurrentAlert(owner: CanonicalFeedOwner, notice: CanonicalInboxNotice): Boolean =
        exactAlert(owner, notice)?.let { !it.posted && !it.seen } == true

    @Transaction
    open suspend fun markAlertPosted(owner: CanonicalFeedOwner, notice: CanonicalInboxNotice): Boolean {
        val current = exactAlert(owner, notice) ?: return false
        return current.posted || updatePosted(current.noticeId) == 1
    }

    /** Call only after the content associated with this exact active notice has been authenticated and presented. */
    @Transaction
    open suspend fun acknowledgeAlert(owner: CanonicalFeedOwner, notice: CanonicalInboxNotice): Boolean {
        val current = exactAlert(owner, notice) ?: return false
        val keys = InboxKeys.from(owner)
        return current.seen || updateSeen(keys.profile, keys.session, current.deliveryId, current.arrival) == 1
    }

    private suspend fun exactAlert(owner: CanonicalFeedOwner, notice: CanonicalInboxNotice): CanonicalInboxNotice? =
        findAlert(owner.target, owner.homeId, owner.profileId, notice.noticeId)
            ?.takeIf { it.sessionRef == owner.sessionId && it.sameAlert(notice) }

    @Query("SELECT * FROM canonical_inbox_subscriptions WHERE profileKey = :profile AND sessionKey = :session")
    protected abstract suspend fun readSubscription(profile: String, session: String): CanonicalInboxSubscription?

    @Query("SELECT EXISTS(SELECT 1 FROM canonical_inbox_subscriptions WHERE profileKey = :profile AND enabled = 1)")
    abstract fun hasActiveSubscriptions(profile: String): Flow<Boolean>

    @Upsert
    protected abstract suspend fun saveSubscription(subscription: CanonicalInboxSubscription)

    @Query("""
        SELECT * FROM canonical_inbox_subscriptions
        WHERE profileKey = :profile AND enabled = 1 AND sessionKey > :afterSessionKey ORDER BY sessionKey LIMIT :limit
    """)
    protected abstract suspend fun readActiveSubscriptions(profile: String, afterSessionKey: String, limit: Int):
        List<CanonicalInboxSubscription>

    @Query("""
        SELECT a.noticeId, s.sessionRef, d.deliveryId, a.consentRevision, a.arrival, a.posted, d.seen
        FROM canonical_inbox_alerts a
        JOIN canonical_inbox_subscriptions s ON s.profileKey = a.profileKey AND s.sessionKey = a.sessionKey
            AND s.consentRevision = a.consentRevision AND s.enabled = 1
        JOIN canonical_inbox_deliveries d ON d.arrival = a.arrival AND d.profileKey = a.profileKey AND d.sessionKey = a.sessionKey
        WHERE a.profileKey = :profile AND a.sessionKey = :session AND a.posted = 0 AND d.seen = 0
        ORDER BY a.arrival LIMIT :limit
    """)
    protected abstract suspend fun readPendingAlerts(profile: String, session: String, limit: Int): List<CanonicalInboxNotice>

    @Query("""
        SELECT a.noticeId, s.sessionRef, d.deliveryId, a.consentRevision, a.arrival, a.posted, d.seen
        FROM canonical_inbox_alerts a
        JOIN canonical_inbox_subscriptions s ON s.profileKey = a.profileKey AND s.sessionKey = a.sessionKey
            AND s.consentRevision = a.consentRevision AND s.enabled = 1
        JOIN canonical_inbox_deliveries d ON d.arrival = a.arrival AND d.profileKey = a.profileKey AND d.sessionKey = a.sessionKey
        WHERE a.profileKey = :profile AND a.noticeId = :noticeId
    """)
    protected abstract suspend fun readAlert(profile: String, noticeId: String): CanonicalInboxNotice?

    @Query("""
        SELECT noticeId FROM canonical_inbox_alerts
        WHERE profileKey = :profile AND sessionKey = :session AND consentRevision <= :revision
    """)
    protected abstract suspend fun readRevokedNoticeIds(profile: String, session: String, revision: Long): List<String>

    @Query("SELECT noticeId FROM canonical_inbox_alerts WHERE profileKey = :profile AND sessionKey = :session AND arrival = :arrival")
    protected abstract suspend fun readDeliveryNoticeId(profile: String, session: String, arrival: Long): String?

    @Query("""
        SELECT a.noticeId FROM canonical_inbox_alerts a
        JOIN canonical_inbox_deliveries d ON d.arrival = a.arrival
            AND d.profileKey = a.profileKey AND d.sessionKey = a.sessionKey
        WHERE a.noticeId IN (:noticeIds) AND (d.seen = 1 OR NOT EXISTS (
            SELECT 1 FROM canonical_inbox_subscriptions s
            WHERE s.profileKey = a.profileKey AND s.sessionKey = a.sessionKey
                AND s.consentRevision = a.consentRevision AND s.enabled = 1
        ))
    """)
    abstract suspend fun retiredNotificationIds(noticeIds: List<String>): List<String>

    @Query("UPDATE canonical_inbox_alerts SET posted = 1 WHERE noticeId = :noticeId AND posted = 0")
    protected abstract suspend fun updatePosted(noticeId: String): Int

    @Insert
    protected abstract suspend fun insertAlerts(alerts: List<CanonicalInboxAlert>)

    @Query("SELECT * FROM canonical_inbox_checkpoints WHERE profileKey = :profile AND sessionKey = :session")
    protected abstract suspend fun readCheckpoint(profile: String, session: String): CanonicalInboxCheckpoint?

    @Insert
    protected abstract suspend fun insertCheckpoint(checkpoint: CanonicalInboxCheckpoint)

    @Query("""
        UPDATE canonical_inbox_checkpoints SET instanceKey = :instance, authorityEpoch = :epoch,
            cursor = :cursor, revision = :revision, caughtUp = :caughtUp
        WHERE profileKey = :profile AND sessionKey = :session AND revision = :previousRevision
    """)
    protected abstract suspend fun advanceCheckpoint(
        profile: String, session: String, previousRevision: Long, instance: String, epoch: Long, cursor: String,
        revision: Long, caughtUp: Boolean
    ): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertDeliveries(deliveries: List<CanonicalInboxDelivery>): List<Long>

    @Query("""
        SELECT * FROM canonical_inbox_deliveries WHERE profileKey = :profile AND sessionKey = :session AND arrival < :beforeArrival
        ORDER BY arrival DESC LIMIT :limit
    """)
    protected abstract fun recentForSession(profile: String, session: String, beforeArrival: Long, limit: Int): Flow<List<CanonicalInboxDelivery>>

    @Query("""
        SELECT c.*, s.profileKey AS consent_profileKey, s.sessionKey AS consent_sessionKey,
            s.sessionRef AS consent_sessionRef, s.consentRevision AS consent_consentRevision,
            s.enabled AS consent_enabled, (
                SELECT COUNT(*) FROM canonical_inbox_deliveries d
                WHERE d.profileKey = c.profileKey AND d.sessionKey = c.sessionKey AND d.seen = 0
            ) AS unread
        FROM canonical_inbox_checkpoints c
        LEFT JOIN canonical_inbox_subscriptions s ON s.profileKey = c.profileKey AND s.sessionKey = c.sessionKey
        WHERE c.profileKey = :profile AND c.sessionKey = :session AND c.instanceKey = :instance AND c.authorityEpoch = :epoch
    """)
    protected abstract fun statusForSession(profile: String, session: String, instance: String, epoch: Long):
        Flow<CanonicalInboxStoredStatus?>

    @Query("""
        SELECT c.sessionKey, COUNT(d.arrival) AS unread
        FROM canonical_inbox_checkpoints c
        LEFT JOIN canonical_inbox_deliveries d ON d.profileKey = c.profileKey
            AND d.sessionKey = c.sessionKey AND d.seen = 0
        WHERE c.profileKey = :profile AND c.instanceKey = :instance AND c.authorityEpoch = :epoch
            AND c.sessionKey IN (:sessions)
        GROUP BY c.sessionKey
    """)
    protected abstract fun countForInventory(profile: String, instance: String, epoch: Long, sessions: List<String>):
        Flow<List<CanonicalInventoryUnread>>

    @Query("SELECT COUNT(*) FROM canonical_inbox_deliveries WHERE profileKey = :profile AND sessionKey = :session AND seen = 0")
    protected abstract fun countForSession(profile: String, session: String): Flow<Int>

    @Query("""
        SELECT * FROM canonical_inbox_deliveries
        WHERE profileKey = :profile AND sessionKey = :session AND deliveryId = :deliveryId
    """)
    protected abstract suspend fun readDelivery(profile: String, session: String, deliveryId: String): CanonicalInboxDelivery?

    @Query("""
        UPDATE canonical_inbox_deliveries SET seen = 1
        WHERE profileKey = :profile AND sessionKey = :session AND deliveryId = :deliveryId AND arrival = :arrival AND seen = 0
    """)
    protected abstract suspend fun updateSeen(profile: String, session: String, deliveryId: String, arrival: Long): Int
}
