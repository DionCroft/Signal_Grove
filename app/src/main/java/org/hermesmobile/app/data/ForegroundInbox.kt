package org.hermesmobile.app.data

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first

/** A bounded pass through previously enrolled chats. The cursor stays in memory for this login. */
internal data class ForegroundInboxPass(
    val after: String? = null,
    val incomplete: Boolean = false
) {
    val complete get() = after == null && !incomplete
    override fun toString() = "ForegroundInboxPass(redacted)"

    suspend fun advance(
        batch: List<CanonicalInboxSubscription>,
        visit: suspend (CanonicalInboxSubscription) -> Boolean
    ): ForegroundInboxPass {
        require(batch.isNotEmpty() && batch.size <= Limit + 1)
        var missed = after != null && incomplete
        for (chat in batch.take(Limit)) {
            currentCoroutineContext().ensureActive()
            if (!visit(chat)) missed = true
        }
        return ForegroundInboxPass(if (batch.size > Limit) batch[Limit - 1].sessionKey else null, missed)
    }

    companion object { const val Limit = 6 }
}

/** Recheck both the foreground grant and this exact consent revision around each read.
 * The page writes only the local cursor, delivery IDs and read receipts confirmed remotely.
 */
internal suspend fun CanonicalInboxDao.syncVerifiedInboxPages(
    owner: CanonicalFeedOwner,
    expected: CanonicalInboxSubscription?,
    pageLimit: Int,
    current: suspend () -> Unit,
    withdraw: suspend (List<String>) -> Unit,
    read: suspend (String?) -> CanonicalInboxPage
): CanonicalInboxSyncStatus? {
    var checkpoint = checkpoint(owner)
    repeat(pageLimit) {
        if (expected != null && (!expected.enabled || expected.sessionRef != owner.sessionId ||
                subscription(owner) != expected)) return null
        current()
        val cursor = CanonicalInboxDao.cursorFor(owner, checkpoint)
        val page = read(cursor)
        current()
        if (page.readIds.isNotEmpty()) {
            // Withdraw exact notices before moving the cursor. Replaying an interrupted page
            // repeats only a local withdrawal and never a server write.
            val notices = acknowledgeConfirmedReads(owner, checkpoint, expected, page.readIds) ?: return null
            if (notices.isNotEmpty()) withdraw(notices)
        }
        val committed = applyPage(owner, checkpoint, cursor, page, expected) ?: return null
        if (committed.caughtUp) return observeStatus(owner).first()
        checkpoint = committed
    }
    return observeStatus(owner).first()
}
