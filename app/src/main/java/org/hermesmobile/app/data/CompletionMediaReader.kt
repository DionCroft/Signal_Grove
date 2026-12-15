package org.hermesmobile.app.data

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import org.hermesmobile.app.network.GatewayUnavailable

/**
 * A connection is private to this one download. Each replacement authenticates again and
 * verifies the profile, home, session, capability and owner epoch on each range.
 */
internal interface CompletionMediaReader : AutoCloseable {
    suspend fun checkAccess()
    suspend fun read(request: CanonicalCompletionMediaRead): JsonObject
}

/** Retain only validated ranges in RAM while the original user-initiated read is open. */
internal suspend fun CanonicalCompletionMedia.readWithReconnect(
    open: suspend () -> CompletionMediaReader
): CanonicalVerifiedCompletionMedia {
    require(!isReplyVoice)
    startTransfer(owner).use { transfer ->
        var request = transfer.nextRequest(owner)
        var resumed = false
        while (true) {
            currentCoroutineContext().ensureActive()
            val finished = open().use connection@{ source ->
                source.checkAccess()
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val range = request ?: break
                    val result = try {
                        source.read(range)
                    } catch (failure: GatewayUnavailable) {
                        // Retry only a missing read-only range. No restart from zero, no retries
                        // for a denial, malformed data, an identity failure or a second drop.
                        if (range.offset == 0 || resumed) throw failure
                        resumed = true
                        return@connection false
                    }
                    currentCoroutineContext().ensureActive()
                    transfer.accept(owner, range, result)
                    request = transfer.nextRequest(owner)
                }
                source.checkAccess()
                true
            }
            if (finished) {
                currentCoroutineContext().ensureActive()
                return checkNotNull(transfer.takeVerified(owner))
            }
        }
    }
}
