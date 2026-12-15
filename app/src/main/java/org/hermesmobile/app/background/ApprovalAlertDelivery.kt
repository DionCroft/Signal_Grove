package org.hermesmobile.app.background

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Serializes posting for the foreground and monitor in the app process. */
internal class ApprovalAlertDelivery {
    private val posting = Mutex()

    suspend fun post(
        allowed: suspend () -> Boolean,
        alreadyPosted: suspend () -> Boolean,
        notify: () -> Boolean,
        recordPosted: suspend () -> Unit,
        withdraw: () -> Unit
    ) = posting.withLock {
        if (!allowed() || alreadyPosted() || !allowed() || !notify()) return@withLock
        val keep = try {
            allowed()
        } catch (failure: Exception) {
            // Cancellation or a failed credential read must not leave an unverified post in the shade.
            withdraw()
            throw failure
        }
        if (!keep) {
            withdraw()
            return@withLock
        }
        // Once Android has accepted this current alert, cancellation must not separate it from
        // its success receipt. A failed database write can retry with the same Android tag.
        withContext(NonCancellable) { recordPosted() }
    }
}
