package org.hermesmobile.app.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import java.security.MessageDigest

private val inboxDeliveryId = Regex("[a-f0-9]{64}")

private fun inboxDigest(vararg fields: String): String {
    val data = fields.joinToString("") { field -> "${field.length}:$field" }
    return MessageDigest.getInstance("SHA-256").digest(data.toByteArray()).joinToString("") { "%02x".format(it) }
}

private data class InboxKeys(val profile: String, val session: String, val instance: String) {
    companion object {
        fun from(owner: CanonicalFeedOwner): InboxKeys {
            val target = owner.target
            val profile = inboxDigest("inbox-profile-v1", target.apiScope, target.url, target.profile, target.actor,
                owner.homeId, owner.profileId)
            return InboxKeys(profile, inboxDigest("inbox-session-v1", profile, owner.sessionId),
                inboxDigest("inbox-instance-v1", owner.instanceId))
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
    val revision: Long
) {
    override fun toString() = "CanonicalInboxCheckpoint(redacted)"
}

/** The ordered scheduled IDs from one verified oldest-first transcript page. */
internal class CanonicalInboxPage(
    val nextCursor: String, val rowCount: Int, deliveryIds: List<String>
) {
    val deliveryIds = deliveryIds.toList()

    init {
        require(validCursor(nextCursor))
        require(rowCount in 0..84 && this.deliveryIds.size <= rowCount)
        require(this.deliveryIds.all(inboxDeliveryId::matches))
        require(this.deliveryIds.toSet().size == this.deliveryIds.size)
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
        /** A new or changed authority always reads the actual first transcript page. */
        fun cursorFor(owner: CanonicalFeedOwner, checkpoint: CanonicalInboxCheckpoint?): String? {
            val keys = InboxKeys.from(owner)
            return checkpoint?.takeIf { it.profileKey == keys.profile && it.sessionKey == keys.session &&
                it.instanceKey == keys.instance && it.authorityEpoch == owner.authorityEpoch }?.cursor
        }
    }

    @Transaction
    open suspend fun applyPage(
        owner: CanonicalFeedOwner, expected: CanonicalInboxCheckpoint?, requestedCursor: String?, page: CanonicalInboxPage
    ): CanonicalInboxCheckpoint? {
        val keys = InboxKeys.from(owner)
        val current = readCheckpoint(keys.profile, keys.session)
        if (current != expected || requestedCursor != cursorFor(owner, current)) return null
        if (current?.instanceKey == keys.instance && owner.authorityEpoch < current.authorityEpoch) return null
        if (page.nextCursor == requestedCursor) {
            require(page.rowCount == 0)
            return current
        }
        val revision = (current?.revision ?: 0L).also { check(it < Long.MAX_VALUE) } + 1L
        val next = CanonicalInboxCheckpoint(keys.profile, keys.session, keys.instance, owner.authorityEpoch,
            page.nextCursor, revision)
        insertDeliveries(page.deliveryIds.map { CanonicalInboxDelivery(keys.profile, keys.session, it) })
        if (current == null) insertCheckpoint(next)
        else check(advanceCheckpoint(keys.profile, keys.session, current.revision, next.instanceKey,
            next.authorityEpoch, next.cursor, next.revision) == 1)
        return next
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

    suspend fun find(owner: CanonicalFeedOwner, deliveryId: String): CanonicalInboxDelivery? {
        require(inboxDeliveryId.matches(deliveryId))
        val keys = InboxKeys.from(owner)
        return readDelivery(keys.profile, keys.session, deliveryId)
    }

    /** Called after this exact row's content was authenticated and presented. */
    suspend fun markSeen(owner: CanonicalFeedOwner, presented: CanonicalInboxDelivery): Boolean {
        val keys = InboxKeys.from(owner)
        if (keys.profile != presented.profileKey || keys.session != presented.sessionKey) return false
        return updateSeen(keys.profile, keys.session, presented.deliveryId, presented.arrival) == 1
    }

    @Query("SELECT * FROM canonical_inbox_checkpoints WHERE profileKey = :profile AND sessionKey = :session")
    protected abstract suspend fun readCheckpoint(profile: String, session: String): CanonicalInboxCheckpoint?

    @Insert
    protected abstract suspend fun insertCheckpoint(checkpoint: CanonicalInboxCheckpoint)

    @Query("""
        UPDATE canonical_inbox_checkpoints SET instanceKey = :instance, authorityEpoch = :epoch,
            cursor = :cursor, revision = :revision
        WHERE profileKey = :profile AND sessionKey = :session AND revision = :previousRevision
    """)
    protected abstract suspend fun advanceCheckpoint(
        profile: String, session: String, previousRevision: Long, instance: String, epoch: Long, cursor: String, revision: Long
    ): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertDeliveries(deliveries: List<CanonicalInboxDelivery>)

    @Query("""
        SELECT * FROM canonical_inbox_deliveries WHERE profileKey = :profile AND sessionKey = :session AND arrival < :beforeArrival
        ORDER BY arrival DESC LIMIT :limit
    """)
    protected abstract fun recentForSession(profile: String, session: String, beforeArrival: Long, limit: Int): Flow<List<CanonicalInboxDelivery>>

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
