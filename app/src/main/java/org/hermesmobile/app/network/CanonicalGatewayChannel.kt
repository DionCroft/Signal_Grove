package org.hermesmobile.app.network

import android.os.SystemClock
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.hermesmobile.app.BuildConfig
import org.hermesmobile.app.data.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.ByteString
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.data.PluginHome

internal open class CanonicalScopeChanged : Exception("Canonical profile identity changed.")
/** Only a complete, valid pre-session describe can request profile ticket negotiation. */
internal class CanonicalTicketProfileMismatch : CanonicalScopeChanged()
internal class CanonicalProfileTransportUnavailable : Exception("Profile-bound live transport is unavailable.")
internal class CanonicalNotSupported : Exception("Canonical session transport is unavailable.")

/** Only the exact owner refusal for a correlated resume can terminate that opening.
 * A lost reply, a generic 4001, or an error from replay leaves the existing guards intact. */
internal class CanonicalOpenInUse private constructor() : GatewayRpcException(4001) {
    companion object {
        private const val reason = "runtime_coordination_required"
        fun parse(method: String, error: JsonObject): CanonicalOpenInUse? {
            if (method != "session.resume" || error.keys != setOf("code", "message", "data") ||
                error["code"] != JsonPrimitive(4001) || error["message"] != JsonPrimitive(reason) ||
                error["data"] != buildJsonObject { put("reason", reason) }) return null
            return CanonicalOpenInUse()
        }
    }
}

/** Only the opt-in extension's exact pre-subscription refusal is definitive. */
internal class CanonicalReconnectRefused private constructor() : GatewayRpcException(4001) {
    companion object {
        private const val reason = "exact_reconnect_refused"
        fun parse(method: String, error: JsonObject): CanonicalReconnectRefused? {
            if (method != CanonicalSessionProtocol.ExactReconnectMethod || error != buildJsonObject {
                    put("code", 4001)
                    put("message", reason)
                    put("data", buildJsonObject { put("reason", reason); put("attached", false) })
                }) return null
            return CanonicalReconnectRefused()
        }
    }
}

/** Runtime identity only. Features are protocol support, never actor grants or execution state. */
internal class CanonicalRuntimeBinding(
    val target: ManagementTarget,
    val homeId: String,
    val profileId: String,
    val instanceId: String,
    val authorityEpoch: Long,
    val capabilities: Set<String> = emptySet(),
    val createSources: Set<String> = emptySet(),
    val createParameters: Set<String> = emptySet()
) {
    fun sameAuthority(other: CanonicalRuntimeBinding): Boolean =
        target == other.target && homeId == other.homeId && profileId == other.profileId &&
            instanceId == other.instanceId && authorityEpoch == other.authorityEpoch

    override fun toString() = "CanonicalRuntimeBinding(redacted)"

    companion object {
        internal fun parse(result: JsonObject, target: ManagementTarget, homeId: String): CanonicalRuntimeBinding {
            fun text(key: String, limit: Int) = (result[key] as? JsonPrimitive)
                ?.takeIf { it.isString }?.content
                ?.also { require(it.isNotBlank() && it.length <= limit && it.none(Char::isISOControl) && it.codePoints().noneMatch { c -> c in 0xD800..0xDFFF }) }
                ?: throw GatewayProtocolException()
            val profile = text("profile_id", 8192)
            val actualHome = PluginHome.project(JsonPrimitive(profile))?.identity() ?: throw CanonicalScopeChanged()
            val instance = text("instance_id", 512)
            val epoch = (result["authority_epoch"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
                ?.takeIf { it >= 0 } ?: throw GatewayProtocolException()
            fun strings(value: JsonElement?, limit: Int): Set<String> {
                val rows = value as? JsonArray ?: throw GatewayProtocolException()
                require(rows.size <= limit)
                val items = rows.map {
                    (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
                        ?.also { s -> require(s.isNotBlank() && s.length <= 256 && s.none(Char::isISOControl)) }
                        ?: throw GatewayProtocolException()
                }
                require(items.size == items.toSet().size)
                return items.toSet()
            }
            val features = strings(result["capabilities"], 128)
            if (!features.containsAll(setOf("durable-admission-v1", "event-replay-v1"))) throw CanonicalNotSupported()
            val create = result["session_create"] as? JsonObject ?: throw GatewayProtocolException()
            val sources = strings(create["sources"], 128)
            val parameters = strings(create["parameters"], 256)
            if (result["skin"] != null && result["skin"] != JsonNull && result["skin"] !is JsonObject) throw GatewayProtocolException()
            // Validate the complete descriptor before permitting a different ticket handshake.
            // No session/adoption/mutation has been sent on this unverified channel.
            if (actualHome != homeId) throw CanonicalTicketProfileMismatch()
            return CanonicalRuntimeBinding(target, homeId, profile, instance, epoch, features, sources, parameters)
        }
    }
}

/**
 * Separate canonical socket. Explicit reviewed resume can restore/adopt history and attach
 * a viewer. Chat actions require an exact attachment. The channel never replays mutations.
 */
internal class CanonicalGatewayChannel private constructor() : Closeable {
    private val opened = CompletableDeferred<Unit>()
    private val ready = CompletableDeferred<Unit>()
    private val runtime = CompletableDeferred<JsonObject>()
    private val stopped = AtomicBoolean(false)
    private val firstFailure = AtomicReference<Exception?>()
    private var heartbeatAdvertised = false
    private var readySeen = false
    private var describeSent = false
    private var describeAnswered = false
    private var notificationCount = 0
    private var receivedBytes = 0L
    private data class Pending(
        val id: String, val method: String, val waiter: CompletableDeferred<JsonObject>, val workspace: Boolean,
        val attachedRead: Boolean, val sharedChat: Boolean, val transcript: Boolean, val completionMedia: Boolean
    )
    private val requests = Mutex()
    private var nextId = 1L
    private var pending: Pending? = null
    private var runOnceReview: CronRunOnceReview? = null
    private var projectReview: CronProjectReview? = null
    private var resuming = false
    private var resumed = false
    private val earlyFrames = ArrayList<JsonObject>()
    private var earlyBytes = 0
    private var feed: CanonicalReplayWindow? = null
    private var snapshot: CanonicalSessionSnapshot? = null
    private var baseline: CanonicalReplayCursor? = null
    private val baselineFingerprints = linkedMapOf<Long,String>()
    private val deliveries = Channel<CanonicalFeedDelivery>(64)
    private var queuedBytes = 0
    private val consumer = AtomicBoolean(false)
    private var hostWindowStarted = System.nanoTime()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var verified: CanonicalRuntimeBinding? = null

    val binding: CanonicalRuntimeBinding
        get() = verified?.takeUnless { stopped.get() } ?: throw GatewayUnavailable()

    @Synchronized private fun fail(error: Exception) {
        firstFailure.compareAndSet(null, error)
        stopped.set(true); verified = null
        val cause = firstFailure.get() ?: error
        opened.completeExceptionally(cause); ready.completeExceptionally(cause); runtime.completeExceptionally(cause)
        pending?.waiter?.completeExceptionally(cause); pending = null
        earlyFrames.clear(); earlyBytes = 0; baselineFingerprints.clear()
        feed?.close()
        while (deliveries.tryReceive().isSuccess) { /* Clear queued private observations. */ }
        queuedBytes = 0; deliveries.close(cause)
        socket?.cancel()
    }

    /** Bound depth before invoking the JSON parser, including escaped object keys. */
    private fun frame(text: String): JsonObject {
        val maximum = when {
            verified == null -> 262_144
            // Hermes budgets up to 2 MiB for rows before adding the response envelope.
            pending?.transcript == true -> 2_097_152 + 16_384
            pending?.completionMedia == true -> 262_144
            else -> 2_097_152
        }
        require(text.length <= maximum)
        val bytes = text.toByteArray(Charsets.UTF_8).size
        if (verified == null) receivedBytes += bytes
        require(bytes <= maximum && (verified != null || receivedBytes <= 2097152))
        val containers = ArrayList<MutableSet<String>?>()
        var index = 0
        while (index < text.length) {
            when (text[index]) {
                '{' -> { require(containers.size < 32); containers.add(mutableSetOf()) }
                '[' -> { require(containers.size < 32); containers.add(null) }
                '}', ']' -> { require(containers.isNotEmpty()); containers.removeAt(containers.lastIndex) }
                '"' -> {
                    val start = index++
                    while (index < text.length && text[index] != '"') {
                        if (text[index] == '\\') index++
                        index++
                    }
                    require(index < text.length)
                    var next = index + 1
                    while (next < text.length && text[next].isWhitespace()) next++
                    if (next < text.length && text[next] == ':') {
                        val keys = containers.lastOrNull() ?: throw GatewayProtocolException()
                        val raw = text.substring(start, index + 1)
                        require(raw.length <= 4096)
                        require(keys.add(Json.decodeFromString<String>(raw)))
                    }
                }
            }
            index++
        }
        require(containers.isEmpty())
        return Json.parseToJsonElement(text) as? JsonObject ?: throw GatewayProtocolException()
    }

    @Synchronized private fun accept(text: String) {
        if (stopped.get()) return
        try {
            val j = frame(text)
            if (j["jsonrpc"] != JsonPrimitive("2.0")) throw GatewayProtocolException()
            if (!j.containsKey("id")) {
                if (j.keys != setOf("jsonrpc", "method", "params") || j["method"] != JsonPrimitive("event")) throw GatewayProtocolException()
                val params = j["params"] as? JsonObject ?: throw GatewayProtocolException()
                val type = (params["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw GatewayProtocolException()
                if (type == "gateway.ready") {
                    if (readySeen) throw GatewayProtocolException()
                    readySeen = true
                    val payload = params["payload"] as? JsonObject ?: throw GatewayProtocolException()
                    if (payload["session_authority"] != JsonPrimitive(true)) throw CanonicalNotSupported()
                    if (payload["skin"] !is JsonObject || payload["change_events"] !is JsonPrimitive ||
                        payload["change_events"]!!.jsonPrimitive.takeIf { !it.isString }?.booleanOrNull == null) throw GatewayProtocolException()
                    val epoch = (payload["replay_epoch"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw GatewayProtocolException()
                    require(epoch.isNotBlank() && epoch.length <= 256 && epoch.none(Char::isISOControl))
                    payload["heartbeat"]?.let { require(it is JsonPrimitive && !it.isString && it.booleanOrNull != null) }
                    heartbeatAdvertised = payload["heartbeat"] == JsonPrimitive(true)
                    ready.complete(Unit)
                } else {
                    // Host notifications are observations. A transcript event before attachment is unsolicited.
                    if (!readySeen || type.isBlank() || type.length > 256 || type.any(Char::isISOControl)) throw GatewayProtocolException()
                    if (text.toByteArray(Charsets.UTF_8).size > 262144) throw GatewayProtocolException()
                    // Registered surface-global notifications use an empty session ID and no
                    // session sequence. They never enter the reviewed transcript/feed or grant work.
                    val hostChange = type in setOf("sessions.changed","skin.changed","pet.changed","cron.changed",
                        "platforms.changed","projects.changed","pairing.changed","skills.changed","groups.changed","model_catalog.changed","bot_relay.outbox.pending") &&
                        params["session_id"] == JsonPrimitive("") &&
                        params.keys.all {it in setOf("type","session_id","payload")} &&
                        (!params.containsKey("payload") || params["payload"] is JsonObject)
                    if ((params.containsKey("session_id") && !hostChange) || type == "session.replay_gap") {
                        acceptSessionFrame(j)
                    } else {
                        val now = System.nanoTime()
                        if (verified != null && now - hostWindowStarted >= 1_000_000_000L) {
                            hostWindowStarted = now; notificationCount = 0
                        }
                        if (++notificationCount > 64) throw GatewayProtocolException()
                    }
                }
                return
            }
            if (!readySeen || j.containsKey("method") || j.containsKey("result") == j.containsKey("error") ||
                j.keys.any { it !in setOf("jsonrpc", "id", "result", "error") }) throw GatewayProtocolException()
            val handshake = j["id"] == JsonPrimitive("1")
            val waiter = if (handshake) {
                if (!describeSent || describeAnswered) throw GatewayProtocolException()
                describeAnswered = true; runtime
            } else {
                val current = pending ?: throw GatewayProtocolException()
                if (j["id"] != JsonPrimitive(current.id)) throw GatewayProtocolException()
                current.waiter
            }
            if (j.containsKey("error")) {
                val error = j["error"] as? JsonObject ?: throw GatewayProtocolException()
                val code = (error["code"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: throw GatewayProtocolException()
                if (!handshake && pending?.attachedRead == true && code == -32601) {
                    pending = null
                    waiter.completeExceptionally(CanonicalNotSupported())
                    return
                }
                val current = pending
                if (!handshake && current?.sharedChat == true) {
                    SharedChatRefused.parse(current.method, code, error)?.let { refusal ->
                        pending = null
                        waiter.completeExceptionally(refusal)
                        return
                    }
                }
                val refusal = when {
                    handshake || current == null -> null
                    current.workspace -> CanonicalWorkspaceRefused.parse(code, error)
                    current.method == CanonicalSessionProtocol.ExactReconnectMethod ->
                        CanonicalReconnectRefused.parse(current.method, error)
                    else -> CanonicalOpenInUse.parse(current.method, error)
                } ?: GatewayRpcException(code)
                waiter.completeExceptionally(refusal)
                throw refusal
            }
            val result = j["result"] as? JsonObject ?: throw GatewayProtocolException()
            waiter.complete(result)
            if (!handshake) pending = null
        } catch (error: Exception) {
            fail(if (error is GatewayRpcException || error is CanonicalNotSupported) error else GatewayProtocolException())
        }
    }

    @Synchronized private fun describe() {
        if (stopped.get()) throw firstFailure.get() ?: GatewayUnavailable()
        check(readySeen && !describeSent)
        describeSent = true
        if (socket?.send("""{"jsonrpc":"2.0","id":"1","method":"runtime.describe","params":{}}""") != true) throw GatewayUnavailable()
    }

    private fun coveredByBaseline(frame: JsonObject, owner: CanonicalFeedOwner, cursor: CanonicalReplayCursor): Boolean {
        val params = frame["params"] as? JsonObject ?: throw GatewayProtocolException()
        val event = CanonicalFeedEvent.parse(params, owner, cursor, 262144)
        if (event.sequence > cursor.sequence) return false
        val known = baselineFingerprints[event.sequence]
        if (known != null && known != event.fingerprint || known == null && baselineFingerprints.size >= 256) throw GatewayProtocolException()
        baselineFingerprints[event.sequence] = event.fingerprint
        return true
    }

    @Synchronized private fun acceptSessionFrame(frame: JsonObject) {
        if (resuming) {
            val size = frame.toString().toByteArray(Charsets.UTF_8).size
            if (earlyFrames.size >= 256 || earlyBytes.toLong() + size > 2097152) throw GatewayProtocolException()
            earlyFrames.add(frame); earlyBytes += size
            return
        }
        val attached = snapshot ?: throw GatewayProtocolException()
        val window = feed ?: throw GatewayProtocolException()
        if (coveredByBaseline(frame,attached.owner,checkNotNull(baseline))) return
        val delivery = window.offerLive(attached.owner, frame)
        if (delivery.status.phase == CanonicalFeedPhase.SnapshotRequired) throw GatewayProtocolException()
        if (delivery.events.isNotEmpty()) {
            val bytes = delivery.events.sumOf { it.wireBytes }
            if (queuedBytes.toLong() + bytes > 2097152 || !deliveries.trySend(delivery).isSuccess) throw GatewayProtocolException()
            queuedBytes += bytes
        }
    }

    private class ProjectDecision(
        val snapshot: CanonicalSessionSnapshot, val review: ProjectActionReview,
        val choice: ConfirmedChoice, val permitted: () -> Boolean, val nowMs: () -> Long
    )

    private suspend fun call(
        method: String, params: JsonObject, sharedReplay: Boolean = false, decision: ProjectDecision? = null,
        browserChoice: (() -> JsonObject)? = null
    ): JsonObject = requests.withLock {
        check((method == ProjectActionProtocol.Decide) == (decision != null))
        check((method == BrowserReviewProtocol.Decide || method == BrowserTimelineProtocol.Control ||
            method == BrowserLeaseProtocol.Method || method == BrowserPhonePlanProtocol.Method) == (browserChoice != null))
        val sharedMethod = method in SharedChatProtocol.methods || method in CanonicalReplyVoiceProtocol.methods ||
            method == SharedReplyPhases.Method ||
            method in MessengerFileProtocol.methods || method == ProjectActionProtocol.Current ||
            method == ProjectActionProtocol.Decide || method == ProjectActionProtocol.Receipt
        require(method in setOf("session.create", "session.list", "session.stats", "session.transcript", "session.delivery.read", "session.resume",
            CanonicalSessionProtocol.ExactReconnectProbe, CanonicalSessionProtocol.ExactReconnectMethod, "session.events.since", "gateway.ping", "session.mutate", "projects.list", "projects.get", "projects.project_sessions", CronExecutionHistory.Method, CronExecutionOutput.Method,
            CronTimingProtocol.Prepare, CronTimingProtocol.Review, CronTimingProtocol.Apply,
            CronTimingProtocol.Observe, AttachedWorkerProtocol.Describe, AttachedWorkerProtocol.Read, BrowserTimelineProtocol.Method,
            BrowserReviewProtocol.Read, BrowserReviewProtocol.Decide, BrowserTimelineProtocol.Control, BrowserLeaseProtocol.Method,
            BrowserPhonePlanProtocol.Method) || method in CanonicalCompletionMedia.RangeMethods ||
            method in CronRunOnceProtocol.methods || method in CronProjectProtocol.methods || sharedMethod)
        val request: Pending
        synchronized(this) {
            if (stopped.get()) throw firstFailure.get() ?: GatewayUnavailable()
            check(verified != null && pending == null && nextId < Long.MAX_VALUE)
            // A heartbeat or a file read can hold the queue past the review deadline.
            // Sample authority and consume the exact review only after acquiring the socket slot.
            val outbound = if (decision == null) browserChoice?.invoke() ?: params else {
                if (resuming || snapshot !== decision.snapshot || feed == null || !projectActionsAvailable ||
                    !decision.permitted()) throw CanonicalReviewChanged()
                ProjectActionProtocol.decide(decision.review.binding, decision.review, decision.choice,
                    decision.nowMs())
            }
            request = Pending((++nextId).toString(), method, CompletableDeferred(),
                method == "session.mutate" && params["operation"] == JsonPrimitive("workspace"),
                method in setOf(AttachedWorkerProtocol.Describe, AttachedWorkerProtocol.Read, BrowserTimelineProtocol.Method,
                    BrowserReviewProtocol.Read, BrowserReviewProtocol.Decide, BrowserTimelineProtocol.Control, BrowserLeaseProtocol.Method,
                    BrowserPhonePlanProtocol.Method),
                sharedMethod || sharedReplay, method == "session.transcript",
                method in CanonicalCompletionMedia.RangeMethods || method == CanonicalReplyVoiceProtocol.Read)
            pending = request
            val frame = buildJsonObject { put("jsonrpc","2.0"); put("id",request.id); put("method",method); put("params",outbound) }
            if (socket?.send(frame.toString()) != true) {
                fail(GatewayUnavailable()); throw GatewayUnavailable()
            }
        }
        try {
            withTimeoutOrNull(45000) { request.waiter.await() } ?: throw GatewayUnavailable()
        } catch (error: Exception) {
            if (error !is SharedChatRefused && (!request.attachedRead || error !is CanonicalNotSupported)) {
                fail(if (error is GatewayRpcException || error is GatewayProtocolException) error else GatewayUnavailable())
            }
            throw error
        } finally {
            synchronized(this) { if (pending === request) pending = null }
            request.waiter.cancel()
        }
    }

    internal suspend fun sessionInventory(
        scope: CanonicalSessionScope = CanonicalSessionScope.Stored, exactSessionId: String? = null
    ): CanonicalSessionInventory {
        synchronized(this) { check(!resuming && !resumed) }
        val identity = binding
        if (exactSessionId == null || scope != CanonicalSessionScope.Stored ||
            CanonicalSessionProtocol.ListCursorCapability !in identity.capabilities
        ) return sessionInventoryPage(identity, scope, null)

        // Stored list cursors locate pages, not sessions. Only an exact row in this
        // authenticated attempt is eligible for review.
        return withTimeoutOrNull(15_000) {
            var page = sessionInventoryPage(identity, scope, null)
            val seen = mutableSetOf<String>()
            repeat(3) { // At most four stored pages total.
                if (page.rows.any { it.sessionId == exactSessionId }) return@withTimeoutOrNull page
                val cursor = page.nextCursor ?: return@withTimeoutOrNull page
                seen.add(cursor)
                page = sessionInventoryPage(identity, scope, cursor)
                if (page.nextCursor?.let(seen::contains) == true) throw GatewayProtocolException()
            }
            page
        } ?: throw GatewayUnavailable()
    }

    private suspend fun sessionInventoryPage(
        identity: CanonicalRuntimeBinding, scope: CanonicalSessionScope, cursor: String?
    ): CanonicalSessionInventory {
        if (binding !== identity) throw CanonicalScopeChanged()
        val result = call("session.list", buildJsonObject {
            put("scope", scope.wire)
            put("limit", CanonicalSessionProtocol.ListLimit)
            if (cursor != null) put("cursor", cursor)
        })
        if (binding !== identity) throw CanonicalScopeChanged()
        return CanonicalSessionProtocol.inventory(result, identity, scope)
    }

    /**
     * A bounded inventory read without resuming or acknowledging. Each manual pass rechecks current
     * live rows and requests. The cursor only remembers offsets within the same authority.
     */
    internal suspend fun pendingApprovalInbox(
        cursor: CanonicalApprovalScanCursor = CanonicalApprovalScanCursor(),
        nowNanos: () -> Long = System::nanoTime
    ): CanonicalApprovalInbox {
        val start = nowNanos()
        val inventory = sessionInventory(CanonicalSessionScope.Live)
        val owner = inventory.binding
        val rows = inventory.rows.associateBy { it.sessionId }
        val notices = mutableListOf<CanonicalApprovalNotice>()
        var checked = 0
        var hasNextBatch = false
        for (session in cursor.sessions(inventory)) {
            if (nowNanos() - start >= 18.seconds.inWholeNanoseconds || notices.size == 128) {
                hasNextBatch = true
                break
            }
            // Even a hard read timeout should allow the next manual check to reach a later session.
            cursor.attempt(session)
            val available = pendingApprovals(owner, session) ?: continue
            checked++
            val batch = cursor.requests(session, available, 128 - notices.size)
            if (batch.size < available.size) hasNextBatch = true
            val row = rows.getValue(session)
            batch.forEach { notices += CanonicalApprovalNotice(owner, row, it) }
        }
        if (binding !== owner) throw CanonicalScopeChanged()
        return CanonicalApprovalInbox(owner, notices.toList(), checked, inventory.rows.size,
            inventory.mayHaveUnsearchedRows || hasNextBatch || checked != inventory.rows.size, hasNextBatch)
    }

    private suspend fun pendingApprovals(owner: CanonicalRuntimeBinding, sessionId: String): List<SharedApprovalNotice>? {
        // A cancelled waiter may survive in the legacy list until the next session resume.
        // Use the exact same projection again after replay. Never downgrade a failed filtered read.
        val method = if (SharedChatProtocol.ActionableCapability in owner.capabilities)
            SharedChatProtocol.ActionableApproval else SharedChatProtocol.PendingApproval
        val result = try {
            call(method, buildJsonObject { put("session_id", sessionId) })
        } catch (error: SharedChatRefused) {
            if (error.code == -32601) throw CanonicalNotSupported()
            return null
        }
        if (binding !== owner) throw CanonicalScopeChanged()
        return SharedChatProtocol.pendingApprovals(result)
    }

    /**
     * Finish each live session before starting another. An omitted request is never proof of settlement.
     * Keep the repository timeout around the whole read, including identity and profile revalidation.
     */
    internal suspend fun pendingApprovalObservations(
        cursor: CanonicalApprovalScanCursor = CanonicalApprovalScanCursor(),
        nowNanos: () -> Long = System::nanoTime
    ): CanonicalApprovalScan {
        val start = nowNanos()
        val inventory = sessionInventory(CanonicalSessionScope.Live)
        val authority = inventory.binding
        val observations = mutableListOf<CanonicalApprovalObservation>()
        var incomplete = inventory.mayHaveUnsearchedRows
        var remaining = 128
        for (session in cursor.sessions(inventory)) {
            if (remaining == 0 || nowNanos() - start >= 18.seconds.inWholeNanoseconds) {
                incomplete = true
                break
            }
            // Advance before I/O so even a hard socket timeout gives the next session a turn.
            cursor.attempt(session)
            val pending = pendingApprovals(authority, session)
            if (pending == null) {
                incomplete = true
                continue
            }
            val batch = cursor.requests(session, pending, remaining)
            remaining -= batch.size
            if (batch.size < pending.size || batch.any { !it.reviewable }) incomplete = true
            val waiting = batch.filter { it.reviewable }.associateBy { it.id }
            if (waiting.isEmpty()) continue
            val owner = CanonicalFeedOwner(authority.target, authority.homeId, authority.profileId,
                authority.instanceId, session, authority.authorityEpoch)
            val replay = try {
                recentSessionReplay(owner) { params -> call("session.events.since", params, sharedReplay = true) }
            } catch (error: SharedChatRefused) {
                if (error.code == -32601) throw CanonicalNotSupported()
                incomplete = true
                continue
            }
            val opened = mutableMapOf<String, SharedApproval>()
            for (event in replay) {
                when (event.type) {
                    "approval.request" -> {
                        val id = CanonicalFeedEvent.text(event.payload, "prompt_id", 256)
                        opened.remove(id)
                        SharedChatProtocol.approval(event.payload)?.takeIf { waiting[id]?.matches(it) == true }
                            ?.let { opened[id] = it }
                    }
                    "approval.settled" -> {
                        val id = CanonicalFeedEvent.text(event.payload, "prompt_id", 256)
                        if (opened[id]?.let { SharedChatProtocol.settled(it, event.payload) } == true) opened.remove(id)
                    }
                }
            }
            // Only alert from a matching second read. Missing replay alone cannot clear a request.
            val current = pendingApprovals(authority, session)
            if (current == null) {
                incomplete = true
                continue
            }
            for (request in current) {
                val confirmed = opened[request.id]?.takeIf(request::matches)
                if (confirmed == null) incomplete = true
                else observations += CanonicalApprovalObservation(owner, confirmed)
            }
        }
        if (binding !== authority) throw CanonicalScopeChanged()
        return CanonicalApprovalScan(observations.toList(), incomplete)
    }

    private suspend fun recentSessionReplay(
        owner: CanonicalFeedOwner,
        requiredCursor: CanonicalReplayCursor? = null,
        read: suspend (JsonObject) -> JsonObject
    ): List<CanonicalFeedEvent> {
        suspend fun replay(sequence: Long, epoch: String? = null) = read(buildJsonObject {
            put("session_id", owner.sessionId)
            put("last_sequence", sequence)
            if (epoch != null) put("replay_epoch", epoch)
        })
        // Without an epoch the deployed gateway returns the latest watermark and an empty gap.
        val baseline = replay(0)
        val epoch = CanonicalFeedEvent.text(baseline, "replay_epoch", 256)
        val latest = CanonicalFeedEvent.number(baseline, "latest_seq")
        if (CanonicalFeedEvent.text(baseline, "epoch", 256) != epoch ||
            CanonicalFeedEvent.number(baseline, "last_sequence") != latest ||
            baseline["snapshot_required"] != JsonPrimitive(true) || baseline["truncated"] != JsonPrimitive(true) ||
            baseline["events"] != JsonArray(emptyList()) || baseline["count"] != JsonPrimitive(0)) {
            throw GatewayProtocolException()
        }
        if (requiredCursor != null && (epoch != requiredCursor.epoch || latest < requiredCursor.sequence)) {
            throw CanonicalReviewChanged()
        }
        if (latest == 0L) return emptyList()
        // The success response has no backward page. Bound the amount of replay and recover
        // from smaller retained rings without opening a viewer or fetching prior history.
        for (lookback in listOf(128L, 32L, 8L, 1L).map { it.coerceAtMost(latest) }.distinct()) {
            val start = CanonicalReplayCursor(epoch, latest - lookback)
            val result = CanonicalReplayWindow(owner, start).use { it.reconcile(owner, replay(start.sequence, epoch)) }
            if (result.status.phase == CanonicalFeedPhase.Following && result.status.cursor.sequence >= latest) {
                return result.events
            }
            if (result.status.failure != CanonicalFeedFailure.ReplayTruncated) {
                if (requiredCursor != null) throw GatewayProtocolException()
                return emptyList()
            }
        }
        return emptyList()
    }

    internal suspend fun cronExecutionHistory(jobId: String): CronExecutionHistory {
        val expected = binding
        val reply = cronCall(CronExecutionHistory.Method, CronExecutionHistory.request(expected.target, jobId))
        return CronExecutionHistory.parse(reply, expected.target, expected.homeId, jobId)
    }

    internal suspend fun cronExecutionOutput(jobId: String, executionId: String): CronExecutionOutput {
        val expected = binding
        val reply = cronCall(CronExecutionOutput.Method, CronExecutionHistory.receiptRequest(expected.target, jobId, executionId))
        return CronExecutionOutput.parse(reply, expected.target, jobId, executionId)
    }

    internal suspend fun prepareCronTiming(jobId: String): CronTimingBaseline {
        val expected = binding
        val reply = cronCall(CronTimingProtocol.Prepare, CronTimingProtocol.prepare(expected.target, jobId))
        return CronTimingProtocol.parseBaseline(reply, expected.target, expected.homeId, jobId)
    }

    internal suspend fun cronTimingReview(base: CronTimingBaseline, draft: CronTimingDraft): CronTimingReview {
        if (binding.target != base.owner || binding.homeId != base.homeId) throw CanonicalScopeChanged()
        return CronTimingProtocol.parseReview(
            cronCall(CronTimingProtocol.Review, CronTimingProtocol.review(base, draft)), base, draft)
    }

    internal suspend fun applyCronTiming(review: CronTimingReview, id: String, proof: CronTimingReceiptProof) {
        val base = review.baseline
        if (binding.target != base.owner || binding.homeId != base.homeId) throw CanonicalScopeChanged()
        val reply = cronCall(CronTimingProtocol.Apply, CronTimingProtocol.apply(review, id))
        CronTimingProtocol.parseReceipt(reply, base.owner, base.jobId, id, proof)
    }

    internal suspend fun observeCronTiming(jobId: String, id: String, proof: CronTimingReceiptProof) {
        val owner = binding.target
        val reply = cronCall(CronTimingProtocol.Observe, CronTimingProtocol.observe(owner, jobId, id))
        CronTimingProtocol.parseReceipt(reply, owner, jobId, id, proof)
    }

    internal suspend fun prepareCronRunOnce(jobId: String): CronRunOnceReview {
        val expected = binding
        val started = SystemClock.elapsedRealtime()
        val reply = cronCall(CronRunOnceProtocol.Prepare, CronRunOnceProtocol.prepare(expected.target, jobId))
        return CronRunOnceProtocol.review(reply, expected.target, expected.homeId, jobId, started)
            .also { runOnceReview = it }
    }

    internal fun requireRunOnceReview(review: CronRunOnceReview) {
        if (stopped.get() || runOnceReview !== review) throw CronRunOnceRefused("CHANGED")
        if (SystemClock.elapsedRealtime() >= review.expiresAt) throw CronRunOnceRefused("EXPIRED")
    }

    internal suspend fun confirmCronRunOnce(review: CronRunOnceReview): CronRunOnceObservation {
        requireRunOnceReview(review)
        runOnceReview = null
        val reply = cronCall(CronRunOnceProtocol.Confirm, CronRunOnceProtocol.decide(review, CronRunOnceDecision.Approve))
        return CronRunOnceProtocol.confirmed(reply, review)
    }

    internal suspend fun dismissCronRunOnce(review: CronRunOnceReview, decision: CronRunOnceDecision) {
        require(decision != CronRunOnceDecision.Approve)
        requireRunOnceReview(review)
        runOnceReview = null
        val reply = cronCall(CronRunOnceProtocol.Dismiss, CronRunOnceProtocol.decide(review, decision))
        CronRunOnceProtocol.dismissed(reply, review, decision)
    }

    internal suspend fun observeCronRunOnce(jobId: String, request: String): CronRunOnceObservation {
        val owner = binding.target
        val reply = cronCall(CronRunOnceProtocol.Observe, CronRunOnceProtocol.observe(owner, jobId, request))
        return CronRunOnceProtocol.observed(reply, owner, jobId, request)
    }

    internal suspend fun cronProjectInbox(): CronProjectInbox {
        val owner = binding
        return CronProjectProtocol.listed(
            cronCall(CronProjectProtocol.Inbox, CronProjectProtocol.inbox(owner.target)), owner.target, owner.homeId)
    }

    internal suspend fun prepareCronProject(inbox: CronProjectInbox, entry: CronProjectEntry): CronProjectReview {
        if (binding.target != inbox.owner || binding.homeId != inbox.home || inbox.entries.none { it === entry }) {
            throw CanonicalScopeChanged()
        }
        val started = SystemClock.elapsedRealtime()
        val reply = cronCall(CronProjectProtocol.Prepare, CronProjectProtocol.select(inbox.owner, entry.occurrence))
        return CronProjectProtocol.prepared(reply, inbox, entry, started).also { projectReview = it }
    }

    internal fun requireProjectReview(review: CronProjectReview) {
        if (stopped.get() || projectReview !== review) throw CronProjectRefused("CHANGED")
        if (SystemClock.elapsedRealtime() >= review.expiresAt) throw CronProjectRefused("EXPIRED")
    }

    internal suspend fun decideCronProject(review: CronProjectReview, choice: CronRunOnceDecision): CronProjectObservation? {
        requireProjectReview(review)
        projectReview = null
        val reply = cronCall(CronProjectProtocol.Decide, CronProjectProtocol.decide(review, choice))
        return CronProjectProtocol.decided(reply, review, choice)
    }

    internal suspend fun observeCronProject(occurrence: CronProjectOccurrence): CronProjectObservation {
        val owner = binding.target
        val reply = cronCall(CronProjectProtocol.Observe, CronProjectProtocol.select(owner, occurrence))
        return CronProjectProtocol.observed(reply, owner, occurrence)
    }

    private suspend fun cronCall(method: String, params: JsonObject): JsonObject {
        synchronized(this) { check(!resuming && !resumed) }
        val expected = binding
        val reply = try {
            call(method, params)
        } catch (error: GatewayRpcException) {
            if (error.code == -32601) {
                if (method == CronExecutionHistory.Method || method == CronExecutionOutput.Method) {
                    throw CronExecutionHistoryUnavailable()
                }
                if (method in CronProjectProtocol.methods) throw CronProjectRefused("UNSUPPORTED")
                if (method in CronRunOnceProtocol.methods) throw CronRunOnceRefused("UNSUPPORTED")
                throw CronTimingRefused("UNSUPPORTED", false)
            }
            throw error
        }
        if (binding !== expected) throw CanonicalScopeChanged()
        return reply
    }

    internal suspend fun projectMetadata(id:String?=null,conversations:Boolean=false):JsonObject {
        val expected=binding
        require(!conversations || id!=null)
        id?.let {require(HostProjectProtocol.validId(it))}
        val result=call(if(conversations) "projects.project_sessions" else if(id==null) "projects.list" else "projects.get",buildJsonObject {
            put("profile",expected.target.profile)
            if(conversations) {put("project_id",checkNotNull(id));put("session_limit",HostProjectConversationProtocol.SessionLimit)} else id?.let {put("id",it)}
        })
        if(binding!==expected) throw CanonicalScopeChanged()
        return result
    }

    /** WebSocket liveness only; the real WS layer returns ok, not the authority's pong. */
    internal suspend fun heartbeat() {
        val expected = binding
        if (!heartbeatAdvertised) throw CanonicalNotSupported()
        val result = call("gateway.ping", buildJsonObject {})
        if (binding !== expected || result.keys != setOf("ok") || result["ok"] != JsonPrimitive(true)) {
            fail(GatewayProtocolException())
            throw GatewayProtocolException()
        }
    }

    internal class Attachment(val snapshot: CanonicalSessionSnapshot, val initial: CanonicalFeedDelivery) {
        override fun toString() = "CanonicalAttachment(redacted)"
    }

    /** Hermes may commit a chat before discovering that the caller cannot read it.
     * Check read access first. Even an empty live inventory is a valid response. */
    internal suspend fun verifyFileChatReader() {
        val authority = binding
        val result = call("session.list", buildJsonObject {
            put("scope", CanonicalSessionScope.Live.wire)
            put("limit", 1)
        })
        if (binding !== authority) throw CanonicalScopeChanged()
        val page = CanonicalSessionProtocol.inventory(result, authority, CanonicalSessionScope.Live)
        if (page.rows.size > 1) throw GatewayProtocolException()
    }

    /** session.create opens a viewer as part of creation. This single-use channel is closed
     * by the caller immediately after the ACK. An independent review must precede any prompt. */
    internal suspend fun createFileChat(
        review: NativeFileChatReview, beforeSend: suspend () -> Unit
    ): CanonicalSessionSnapshot {
        val authority = binding
        val params = review.consume(authority)
        verifyFileChatReader()
        synchronized(this) {
            check(!resuming && !resumed)
            resuming = true
            resumed = true
        }
        beforeSend()
        currentCoroutineContext().ensureActive()
        if (binding !== authority) throw CanonicalScopeChanged()
        return NativeFileChatReview.created(authority, call("session.create", params))
    }

    private fun reconnectParams(proof: CanonicalReplayCheckpoint) = buildJsonObject {
        put("session_id", proof.owner.sessionId)
        put("instance_id", proof.owner.instanceId)
        put("authority_epoch", proof.owner.authorityEpoch)
        put("last_sequence", proof.cursor.sequence)
        put("replay_epoch", proof.cursor.epoch)
    }

    /**
     * Establish one-use replay evidence on this socket without an opening or a new checkpoint.
     * A general session.resume may resolve to an alias between this read and the attach.
     * Only the reconciled replay after the acknowledged attachment may reach the viewer.
     */
    private suspend fun reconnectPrefix(
        review: CanonicalResumeReview, previous: CanonicalReplayCheckpoint?
    ): List<String> {
        if (previous == null || previous.owner.sessionId != review.row.sessionId ||
            review.row.resolvedId?.let { it != previous.owner.sessionId } == true) throw CanonicalReviewChanged()
        val authority = requireUnattachedOwner(previous.owner)
        if (CanonicalSessionProtocol.ExactReconnectCapability !in authority.capabilities || !review.exactReconnectAvailable)
            throw CanonicalReviewChanged()
        val replay = try {
            // General replay may adopt an evicted session. The probe can only inspect a live one.
            call(CanonicalSessionProtocol.ExactReconnectProbe, reconnectParams(previous))
        } catch (_: GatewayRpcException) {
            // A vanished or inaccessible session needs a new review, never an automatic opening.
            throw CanonicalReviewChanged()
        }
        currentCoroutineContext().ensureActive()
        if (binding !== authority) throw CanonicalScopeChanged()
        return CanonicalReplayWindow(previous.owner, previous.cursor).use { window ->
            val observed = window.reconcile(previous.owner, replay)
            if (observed.status.phase != CanonicalFeedPhase.Following ||
                observed.events.any { it.type == "session.replay_gap" }) throw CanonicalReviewChanged()
            observed.events.map { it.fingerprint }
        }
    }

    /** Caller must persist a durable sending receipt in beforeSend, after fresh review validation. */
    internal suspend fun resumeReviewed(
        review: CanonicalResumeReview,
        previous: CanonicalReplayCheckpoint? = null,
        beforeSend: suspend () -> Unit,
        acknowledged: suspend (CanonicalSessionSnapshot) -> Unit
    ): Attachment {
        // The reviewed row can have moved to another page. Start a fresh read and
        // let the same exact-row fingerprint and authority checks govern the resume.
        val current = sessionInventory(review.expected.scope, exactSessionId = review.row.sessionId)
        if (previous != null) {
            val known = previous.owner; val owner = current.binding
            if (known.target != owner.target || known.homeId != owner.homeId || known.profileId != owner.profileId ||
                known.instanceId != owner.instanceId || known.authorityEpoch != owner.authorityEpoch) throw CanonicalReviewChanged()
        }
        review.consume(current)
        val prefix = if (review.continuingOpen) reconnectPrefix(review, previous) else emptyList()
        beforeSend()
        synchronized(this) {
            check(!resuming && !resumed)
            resuming = true; resumed = true
        }
        try {
            val result = if (review.continuingOpen) {
                // Use the original cursor. The server checks the same replay and stream again
                // while attaching. Never fall through to an ordinary opening on any failure.
                call(CanonicalSessionProtocol.ExactReconnectMethod, reconnectParams(checkNotNull(previous)))
            } else call("session.resume", buildJsonObject {
                put("session_id",review.row.sessionId); put("omit_messages",true)
            })
            val accepted = CanonicalSessionProtocol.snapshot(result, current.binding, review.row.sessionId)
            acknowledged(accepted)
            val start = previous?.let {
                if (it.owner != accepted.owner || it.cursor.epoch != accepted.cursor.epoch ||
                    it.cursor.sequence > accepted.cursor.sequence ||
                    prefix.size.toLong() > accepted.cursor.sequence - it.cursor.sequence) throw CanonicalReviewChanged()
                it.cursor
            } ?: accepted.cursor
            synchronized(this) {
                if (stopped.get()) throw firstFailure.get() ?: GatewayUnavailable()
                val window = CanonicalReplayWindow(accepted.owner, start)
                baseline = start
                // Snapshot watermark already covers earlier frames; validate every covered frame
                // before discarding it, and buffer only events strictly after that watermark.
                for (frame in earlyFrames) {
                    if (!coveredByBaseline(frame,accepted.owner,start) &&
                        window.offerLive(accepted.owner, frame).status.phase == CanonicalFeedPhase.SnapshotRequired) throw GatewayProtocolException()
                }
                earlyFrames.clear(); earlyBytes = 0; snapshot = accepted; feed = window; resuming = false
            }
            val replay = call("session.events.since", buildJsonObject {
                put("session_id",accepted.owner.sessionId); put("last_sequence",start.sequence); put("replay_epoch",start.epoch)
            })
            val delivery = synchronized(this) {
                val result = feed!!.reconcile(accepted.owner, replay)
                if (result.status.phase != CanonicalFeedPhase.Following || result.status.cursor.sequence < accepted.cursor.sequence ||
                    result.events.take(prefix.size).map { it.fingerprint } != prefix) throw GatewayProtocolException()
                result
            }
            return Attachment(accepted, delivery)
        } catch (error: Exception) {
            fail(if (error is GatewayProtocolException || error is GatewayRpcException) error else GatewayUnavailable())
            throw error
        }
    }

    private fun requireUnattachedOwner(expected: CanonicalFeedOwner): CanonicalRuntimeBinding {
        synchronized(this) { check(!resuming && !resumed) }
        val current = binding
        if (current.target != expected.target || current.homeId != expected.homeId || current.profileId != expected.profileId ||
            current.instanceId != expected.instanceId || current.authorityEpoch != expected.authorityEpoch) throw CanonicalReviewChanged()
        return current
    }

    internal suspend fun readContext(expected: CanonicalFeedOwner): HermesContextStats {
        val current = requireUnattachedOwner(expected)
        val result = call("session.stats", buildJsonObject { put("session_id", expected.sessionId) })
        if (binding !== current) throw CanonicalScopeChanged()
        return HermesContextStats.parse(result)
    }

    internal suspend fun readTranscript(
        expected: CanonicalFeedOwner, cursor: String?, requestMedia: Boolean = false,
        requestPlayableMedia: Boolean = false, requestPictures: Boolean = false
    ): CanonicalTranscriptPage =
        readTranscriptPage(expected, cursor, TranscriptOrder.Latest, requestMedia, requestPlayableMedia, requestPictures)

    internal suspend fun markDeliveryRead(expected: CanonicalFeedOwner, delivery: CanonicalDeliveryRead) {
        val current = requireUnattachedOwner(expected)
        if (!delivery.availableOn(current, expected)) throw CanonicalReviewChanged()
        val receipt = call("session.delivery.read", delivery.request())
        if (binding !== current) throw CanonicalScopeChanged()
        delivery.requireAcknowledgement(receipt)
    }

    internal suspend fun readScheduledDeliveries(expected: CanonicalFeedOwner, cursor: String?): CanonicalTranscriptPage =
        readTranscriptPage(expected, cursor, TranscriptOrder.Oldest)

    private suspend fun readTranscriptPage(
        expected: CanonicalFeedOwner, cursor: String?, order: TranscriptOrder, requestMedia: Boolean = false,
        requestPlayableMedia: Boolean = false, requestPictures: Boolean = false
    ): CanonicalTranscriptPage {
        val current = requireUnattachedOwner(expected)
        if ("session-transcript-v1" !in current.capabilities) throw CanonicalNotSupported()
        val withDeliveryIdentity = CanonicalTranscriptPage.DeliveryCapability in current.capabilities
        val withPrivateNotes = withDeliveryIdentity && current.target.url.startsWith("https://") &&
            CanonicalTranscriptPage.PrivateNotesCapability in current.capabilities
        val withMedia = requestMedia && order == TranscriptOrder.Latest &&
            CanonicalTranscriptImage.Capability in current.capabilities
        val withPlayableMedia = requestPlayableMedia && order == TranscriptOrder.Latest && withDeliveryIdentity &&
            CanonicalCompletionMedia.Capability in current.capabilities
        val withPictures = requestPictures && order == TranscriptOrder.Latest && withDeliveryIdentity &&
            CanonicalCompletionMedia.PictureCapability in current.capabilities
        // Foreground transcript reads alone request document metadata. Inbox sync stays text-only.
        val withDocuments = requestPlayableMedia &&
            order == TranscriptOrder.Latest && withDeliveryIdentity && current.target.url.startsWith("https://") &&
            CanonicalCompletionMedia.DocumentCapability in current.capabilities
        if (order == TranscriptOrder.Oldest && !withDeliveryIdentity) throw CanonicalNotSupported()
        val result = call("session.transcript", buildJsonObject {
            put("session_id", expected.sessionId)
            put("order", order.wire)
            put("limit", CanonicalTranscriptPage.Limit)
            put("inline_images", false)
            if (withDeliveryIdentity) put("include_delivery_identity", true)
            if (withPrivateNotes) put("include_private_notes", true)
            if (withMedia) put("include_media", true)
            if (withPlayableMedia) put(CanonicalCompletionMedia.IncludeParameter, true)
            if (withPictures) put(CanonicalCompletionMedia.IncludePictures, true)
            if (withDocuments) put(CanonicalCompletionMedia.IncludeDocuments, true)
            if (cursor != null) put("cursor", cursor)
        })
        if (binding !== current) throw CanonicalScopeChanged()
        return CanonicalTranscriptPage.parse(
            result, expected.sessionId, cursor, withDeliveryIdentity, order, withMedia,
            playableMediaOwner = expected.takeIf { withPlayableMedia }, pictureOwner = expected.takeIf { withPictures },
            privateNoteOwner = expected.takeIf { withPrivateNotes }, documentOwner = expected.takeIf { withDocuments }
        )
    }

    internal suspend fun readCompletionMedia(
        owner: CanonicalFeedOwner, request: CanonicalCompletionMediaRead
    ): JsonObject {
        val current = requireUnattachedOwner(owner)
        if (request.method == CanonicalCompletionMedia.ReadDocument && !current.target.url.startsWith("https://")) {
            throw CanonicalNotSupported()
        }
        if (request.method !in CanonicalCompletionMedia.RangeMethods || !request.belongsTo(owner)) {
            throw CanonicalReviewChanged()
        }
        if (!current.capabilities.containsAll(setOf(
                "session-transcript-v1", CanonicalTranscriptPage.DeliveryCapability, request.capability
            ))
        ) throw CanonicalNotSupported()
        val result = call(request.method, request.params())
        if (binding !== current) throw CanonicalScopeChanged()
        return result
    }

    private suspend fun attachedWorkerCall(
        expected: CanonicalSessionSnapshot, request: JsonObject? = null
    ): JsonObject {
        val current = binding
        synchronized(this) {
            if (resuming || snapshot !== expected || feed == null) throw CanonicalReviewChanged()
        }
        val result = call(
            if (request == null) AttachedWorkerProtocol.Describe else AttachedWorkerProtocol.Read,
            AttachedWorkerProtocol.params(expected, request)
        )
        if (binding !== current) throw CanonicalScopeChanged()
        return result
    }

    private suspend fun sharedCall(expected: CanonicalSessionSnapshot, method: String, params: JsonObject): JsonObject {
        val current = binding
        synchronized(this) {
            if (resuming || snapshot !== expected || feed == null ||
                expected.owner.sessionId != expected.requestedSessionId) throw CanonicalReviewChanged()
        }
        val result = call(method, params, sharedReplay = method == "session.events.since")
        if (binding !== current) throw CanonicalScopeChanged()
        return result
    }

    internal val browserTimelineAvailable get() = BuildConfig.DEBUG && verified?.let {
        val url = it.target.url.toHttpUrlOrNull()
        url?.scheme == "http" && url.host == "127.0.0.1" && it.target.profile == "default" &&
            BrowserTimelineProtocol.HostCapability in it.capabilities
    } == true

    // Socket ownership never survives a reconnect. Only the lab gateway can grant a new lease.
    private val browserConnection = Any()

    private suspend fun leaseCall(
        expected: CanonicalSessionSnapshot, request: () -> JsonObject
    ): JsonObject {
        val current = binding
        val response = call(BrowserLeaseProtocol.Method, JsonObject(emptyMap()), browserChoice = {
            if (resuming || snapshot !== expected || feed == null || !browserTimelineAvailable ||
                expected.owner.sessionId != expected.requestedSessionId) throw CanonicalReviewChanged()
            request()
        })
        if (binding !== current) throw CanonicalScopeChanged()
        return response
    }

    internal suspend fun acquireBrowserControl(
        expected: CanonicalSessionSnapshot, timeline: BrowserTimeline, permitted: () -> Boolean
    ): Boolean {
        val prior = timeline.lease ?: throw CanonicalReviewChanged()
        val result = leaseCall(expected) {
            if (prior.connection !== browserConnection || !permitted()) throw CanonicalReviewChanged()
            BrowserLeaseProtocol.acquire(expected.owner, timeline)
        }
        return BrowserLeaseProtocol.acquired(result, prior)
    }

    internal suspend fun readBrowserTimeline(
        expected: CanonicalSessionSnapshot, previous: BrowserTimeline?
    ): BrowserTimeline? {
        if (!browserTimelineAvailable) throw CanonicalNotSupported()
        val owner = expected.owner
        val result = sharedCall(expected, BrowserTimelineProtocol.Method, BrowserTimelineProtocol.request(owner, previous))
        return BrowserTimelineProtocol.read(result, owner, previous) { runId ->
            val status = leaseCall(expected) { BrowserLeaseProtocol.status(owner, runId) }
            BrowserLeaseProtocol.read(status, browserConnection)
        }
    }

    internal suspend fun readBrowserReview(
        expected: CanonicalSessionSnapshot, timeline: BrowserTimeline
    ): BrowserReview? {
        if (!browserTimelineAvailable) throw CanonicalNotSupported()
        if (!timeline.canControl || timeline.lease?.let { it.connection !== browserConnection } == true) return null
        val sampledAt = SystemClock.elapsedRealtime()
        val result = sharedCall(expected, BrowserReviewProtocol.Read, BrowserReviewProtocol.query(expected.owner, timeline))
        return BrowserReviewProtocol.read(result, expected.owner, timeline, sampledAt)
    }

    internal suspend fun proposeBrowserStep(
        expected: CanonicalSessionSnapshot, timeline: BrowserTimeline, permitted: () -> Boolean
    ): Boolean {
        val current = binding
        val result = call(BrowserPhonePlanProtocol.Method, JsonObject(emptyMap()), browserChoice = {
            if (resuming || snapshot !== expected || feed == null || !browserTimelineAvailable ||
                expected.owner.sessionId != expected.requestedSessionId || !permitted()) throw CanonicalReviewChanged()
            BrowserPhonePlanProtocol.request(expected.owner, timeline)
        })
        if (binding !== current) throw CanonicalScopeChanged()
        return result.keys == setOf("status") && result["status"] == JsonPrimitive("recorded")
    }

    internal suspend fun controlBrowser(
        expected: CanonicalSessionSnapshot, timeline: BrowserTimeline, command: BrowserControl, permitted: () -> Boolean
    ): Boolean {
        val current = binding
        val result = call(BrowserTimelineProtocol.Control, JsonObject(emptyMap()), browserChoice = {
            if (resuming || snapshot !== expected || feed == null || !browserTimelineAvailable ||
                expected.owner.sessionId != expected.requestedSessionId || !permitted()) throw CanonicalReviewChanged()
            if (timeline.lease?.let { it.connection !== browserConnection } == true) throw CanonicalReviewChanged()
            BrowserTimelineProtocol.control(expected.owner, timeline, command)
        })
        if (binding !== current) throw CanonicalScopeChanged()
        return BrowserReviewProtocol.recorded(result)
    }

    internal suspend fun decideBrowserReview(
        expected: CanonicalSessionSnapshot, review: BrowserReview, choice: BrowserReviewChoice, permitted: () -> Boolean
    ): Boolean {
        val current = binding
        val lease = review.lease
        fun requirePermission() {
            if (resuming || snapshot !== expected || feed == null || !browserTimelineAvailable ||
                review.owner != expected.owner || review.owner.sessionId != expected.requestedSessionId ||
                (lease != null && lease.connection !== browserConnection) ||
                !permitted() || !review.fresh(SystemClock.elapsedRealtime())) throw CanonicalReviewChanged()
        }
        val result = call(BrowserReviewProtocol.Decide, JsonObject(emptyMap()), browserChoice = {
            requirePermission()
            BrowserReviewProtocol.decide(review, choice)
        })
        if (binding !== current) throw CanonicalScopeChanged()
        if (!BrowserReviewProtocol.recorded(result)) return false
        if (lease == null || choice == BrowserReviewChoice.Deny) return true
        // A pending Allow cannot dispatch Save. Check again after queuing, then seal exactly once.
        val sealed = leaseCall(expected) {
            requirePermission()
            BrowserLeaseProtocol.seal(review)
        }
        return BrowserLeaseProtocol.sealed(sealed, lease)
    }

    internal val replyVoiceAvailable get() = verified?.let {
        it.target.url.startsWith("https://") && CanonicalReplyVoiceProtocol.Capability in it.capabilities
    } == true

    internal suspend fun readReplyVoice(
        expected: CanonicalSessionSnapshot, admission: SharedAdmissionReference
    ): CanonicalReplyVoice = replyVoice(expected, admission, CanonicalReplyVoiceProtocol.Status)

    internal suspend fun requestReplyVoice(
        expected: CanonicalSessionSnapshot, admission: SharedAdmissionReference
    ): CanonicalReplyVoice = replyVoice(expected, admission, CanonicalReplyVoiceProtocol.Request)

    private suspend fun replyVoice(
        expected: CanonicalSessionSnapshot, admission: SharedAdmissionReference, method: String
    ): CanonicalReplyVoice {
        if (!replyVoiceAvailable) throw CanonicalNotSupported()
        val result = sharedCall(expected, method, CanonicalReplyVoiceProtocol.params(expected.owner, admission))
        return CanonicalReplyVoiceProtocol.parse(expected.owner, admission, result)
    }

    internal suspend fun readReplyVoiceRange(
        expected: CanonicalSessionSnapshot, request: CanonicalCompletionMediaRead
    ): JsonObject {
        if (!replyVoiceAvailable) throw CanonicalNotSupported()
        if (request.method != CanonicalReplyVoiceProtocol.Read || !request.belongsTo(expected.owner)) {
            throw CanonicalReviewChanged()
        }
        return sharedCall(expected, request.method, request.params())
    }

    internal val privateFilesAvailable get() = verified?.let {
        it.target.url.startsWith("https://") && MessengerFileProtocol.Capability in it.capabilities
    } == true

    internal suspend fun writeFilePart(expected: CanonicalSessionSnapshot, params: JsonObject): JsonObject {
        if (!privateFilesAvailable) throw CanonicalNotSupported()
        return sharedCall(expected, MessengerFileProtocol.Write, params)
    }

    internal suspend fun submitFiles(expected: CanonicalSessionSnapshot, id: String, text: String, batch: UploadedBatch): SharedPromptReceipt? {
        if (!privateFilesAvailable) throw CanonicalNotSupported()
        val result = sharedCall(expected, MessengerFileProtocol.Submit,
            MessengerFileProtocol.submit(expected.owner.sessionId, id, text, batch))
        if (SharedChatProtocol.voiceStopped(result)) return null
        return SharedChatProtocol.receipt(expected.owner, result)
    }

    internal suspend fun submitPrompt(expected: CanonicalSessionSnapshot, id: String, text: String): SharedPromptReceipt? {
        val result = sharedCall(expected, SharedChatProtocol.Submit, SharedChatProtocol.submit(expected.owner.sessionId, id, text))
        if (SharedChatProtocol.voiceStopped(result)) return null
        return SharedChatProtocol.receipt(expected.owner, result)
    }

    internal suspend fun promptReceipt(expected: CanonicalSessionSnapshot, id: String): SharedPromptReceipt {
        val params = buildJsonObject {
            put("session_id", expected.owner.sessionId)
            put("admission_id", id)
            put("include_result", true)
        }
        return SharedChatProtocol.receipt(expected.owner, sharedCall(expected, SharedChatProtocol.Receipt, params), id)
    }

    internal val admissionActivityVersion get() = SharedAdmissionActivityVersion.negotiate(binding.capabilities)

    internal val latestAdmissionActivityAvailable get() =
        admissionActivityVersion != null && SharedChatProtocol.LatestActivityCapability in binding.capabilities

    internal suspend fun readLatestAdmissionActivity(expected: CanonicalSessionSnapshot): SharedAdmissionReference? {
        if (!latestAdmissionActivityAvailable) throw CanonicalNotSupported()
        val params = buildJsonObject { put("session_id", expected.owner.sessionId) }
        val result = sharedCall(expected, SharedChatProtocol.LatestActivity, params)
        return SharedChatProtocol.latestAdmissionActivity(expected.owner, result)
    }

    internal val latestWaitingActivityAvailable get() =
        admissionActivityVersion != null && SharedChatProtocol.WaitingActivityCapability in binding.capabilities

    internal suspend fun readLatestWaitingActivity(expected: CanonicalSessionSnapshot): SharedAdmissionReference? {
        if (!latestWaitingActivityAvailable) throw CanonicalNotSupported()
        val params = buildJsonObject { put("session_id", expected.owner.sessionId) }
        val result = sharedCall(expected, SharedChatProtocol.WaitingActivity, params)
        return SharedChatProtocol.latestWaitingActivity(expected.owner, result)
    }

    internal val projectActionsAvailable get() = verified?.let {
        it.target.url.startsWith("https://") && ProjectActionProtocol.Capability in it.capabilities &&
            admissionActivityVersion == SharedAdmissionActivityVersion.V2
    } == true

    private fun requireProject(expected: CanonicalSessionSnapshot, claim: ProjectActionBinding) {
        if (!projectActionsAvailable) throw CanonicalNotSupported()
        if (expected.owner != claim.owner || expected.requestedSessionId != claim.owner.sessionId)
            throw CanonicalReviewChanged()
    }

    internal suspend fun currentProjectAction(
        expected: CanonicalSessionSnapshot, claim: ProjectActionBinding,
        nowMs: () -> Long = SystemClock::elapsedRealtime
    ): ProjectActionReview? {
        requireProject(expected, claim)
        val started = nowMs()
        val result = sharedCall(expected, ProjectActionProtocol.Current, ProjectActionProtocol.current(claim))
        return ProjectActionProtocol.review(claim, result, started)
    }

    internal suspend fun decideProjectAction(
        expected: CanonicalSessionSnapshot, review: ProjectActionReview, choice: ConfirmedChoice, permitted: () -> Boolean,
        nowMs: () -> Long = SystemClock::elapsedRealtime
    ): ProjectActionReceipt {
        val identity = binding
        requireProject(expected, review.binding)
        val result = call(ProjectActionProtocol.Decide, JsonObject(emptyMap()),
            decision = ProjectDecision(expected, review, choice, permitted, nowMs))
        if (binding !== identity) throw CanonicalScopeChanged()
        return ProjectActionProtocol.outcome(review.binding, review.actionId, result)
    }

    internal suspend fun projectReceipt(
        expected: CanonicalSessionSnapshot, claim: ProjectActionBinding, actionId: String, previous: ProjectActionReceipt?
    ): ProjectActionReceipt {
        requireProject(expected, claim)
        val result = sharedCall(expected, ProjectActionProtocol.Receipt, ProjectActionProtocol.receipt(claim, actionId))
        return ProjectActionProtocol.outcome(claim, actionId, result, previous)
    }

    internal val exactQuestionAvailable get() = verified?.let {
        it.target.url.startsWith("https://") && ExactQuestionProtocol.Capability in it.capabilities
    } == true

    internal suspend fun reviewQuestion(expected: CanonicalSessionSnapshot, q: ExactQuestion): QuestionReview? {
        if (!exactQuestionAvailable) throw CanonicalNotSupported()
        val session = expected.owner.sessionId
        val result = sharedCall(expected, ExactQuestionProtocol.Current, ExactQuestionProtocol.claim(session, q))
        return ExactQuestionProtocol.review(session, q, result)
    }

    internal suspend fun answerQuestion(
        expected: CanonicalSessionSnapshot, review: QuestionReview, answer: String
    ): Boolean {
        if (!exactQuestionAvailable) throw CanonicalNotSupported()
        val session = expected.owner.sessionId
        val result = sharedCall(expected, ExactQuestionProtocol.Respond, ExactQuestionProtocol.answer(session, review, answer))
        return ExactQuestionProtocol.resolved(session, review, result)
    }

    internal val approvalOutcomesAvailable get() =
        admissionActivityVersion == SharedAdmissionActivityVersion.V2 &&
            SharedChatProtocol.ApprovalOutcomeCapability in binding.capabilities

    internal suspend fun readApprovalOutcomes(
        expected: CanonicalSessionSnapshot, admission: SharedAdmissionReference, execution: SharedAdmissionExecution
    ): List<ConfirmedApproval> {
        if (!approvalOutcomesAvailable) throw CanonicalNotSupported()
        val result = sharedCall(expected, SharedChatProtocol.ApprovalOutcome, buildJsonObject {
            put("session_id", expected.owner.sessionId)
            put("admission_id", admission.id)
            put("authority_epoch", requireNotNull(execution.epoch))
            put("execution_generation", requireNotNull(execution.generation))
        })
        return SharedChatProtocol.confirmedApprovals(expected.owner, admission, execution, result)
    }

    internal val replyPhasesAvailable get() = verified?.let {
        it.target.url.startsWith("https://") && SharedReplyPhases.Capability in it.capabilities &&
            SharedAdmissionActivityVersion.negotiate(it.capabilities) == SharedAdmissionActivityVersion.V2
    } == true

    internal suspend fun readReplyPhases(
        expected: CanonicalSessionSnapshot, admission: SharedAdmissionReference, execution: SharedAdmissionExecution
    ): List<SharedReplyPhase> {
        if (!replyPhasesAvailable) throw CanonicalNotSupported()
        val result = sharedCall(expected, SharedReplyPhases.Method, buildJsonObject {
            put("session_id", expected.owner.sessionId)
            put("admission_id", admission.id)
        })
        return SharedReplyPhases.parse(expected.owner, admission, execution, result)
    }

    internal val replyFactsAvailable get() =
        admissionActivityVersion == SharedAdmissionActivityVersion.V2 &&
            SharedChatProtocol.ActivityFactsCapability in binding.capabilities

    internal suspend fun readReplyFacts(
        expected: CanonicalSessionSnapshot, admission: SharedAdmissionReference, execution: SharedAdmissionExecution
    ): SharedReplyFacts? {
        if (!replyFactsAvailable) throw CanonicalNotSupported()
        val result = sharedCall(expected, SharedChatProtocol.ActivityFacts, buildJsonObject {
            put("session_id", expected.owner.sessionId)
            put("admission_id", admission.id)
        })
        return SharedChatProtocol.replyFacts(expected.owner, admission, execution, result)
    }

    internal val admissionHealthAvailable get() =
        admissionActivityVersion == SharedAdmissionActivityVersion.V2 &&
            SharedChatProtocol.ActivityHealthCapability in binding.capabilities

    internal suspend fun readAdmissionHealth(
        expected: CanonicalSessionSnapshot, admission: SharedAdmissionReference, claim: SharedAdmissionExecution
    ): SharedAdmissionHealth? {
        if (!admissionHealthAvailable) throw CanonicalNotSupported()
        val includeDelegated = SharedChatProtocol.DelegatedActivityHealthCapability in binding.capabilities
        val params = buildJsonObject {
            put("session_id", expected.owner.sessionId)
            put("admission_id", admission.id)
            if (includeDelegated) put("include_delegated", true)
        }
        val result = sharedCall(expected, SharedChatProtocol.ActivityHealth, params)
        return SharedChatProtocol.admissionHealth(expected.owner, admission, claim, result, includeDelegated)
    }

    internal suspend fun readAdmissionActivity(
        expected: CanonicalSessionSnapshot, admission: SharedAdmissionReference, after: Long
    ): SharedAdmissionActivity {
        val version = admissionActivityVersion ?: throw CanonicalNotSupported()
        require(after >= 0)
        val params = buildJsonObject {
            put("session_id", expected.owner.sessionId)
            put("admission_id", admission.id)
            put(version.cursor, after)
        }
        val result = sharedCall(expected, SharedChatProtocol.Receipt, params)
        return SharedChatProtocol.admissionActivity(expected.owner, admission, after, result, version)
    }

    internal suspend fun recoverPromptReceipt(
        expected: CanonicalSessionSnapshot,
        submissionId: String
    ): SharedPromptReceipt? {
        try {
            val reference = SharedChatProtocol.recoveryReference(expected.owner, submissionId, expected.pendingPromptRows)
                ?: SharedChatProtocol.recoveryReference(expected.owner, submissionId, replay =
                    recentSessionReplay(expected.owner, expected.cursor) { params ->
                        sharedCall(expected, "session.events.since", params)
                    })
                ?: return null
            val receipt = promptReceipt(expected, reference.admissionId)
            if (reference.sequence != null && receipt.sequence != reference.sequence) throw CanonicalReviewChanged()
            return receipt
        } catch (error: SharedChatRefused) {
            if (!error.missingReceiptEvidence) throw error
            return null
        }
    }

    internal suspend fun answerApproval(expected: CanonicalSessionSnapshot, approval: SharedApproval, choice: String): Boolean {
        val params = SharedChatProtocol.respond(expected.owner.sessionId, approval, choice)
        return SharedChatProtocol.approvalResult(sharedCall(expected, SharedChatProtocol.Respond, params), approval.id)
    }

    internal suspend fun describeWorker(expected: CanonicalSessionSnapshot): AttachedWorkerProject =
        AttachedWorkerProtocol.describe(attachedWorkerCall(expected))

    internal suspend fun prepareWorker(expected: CanonicalSessionSnapshot, project: AttachedWorkerProject): AttachedWorkerBinding {
        val request = AttachedWorkerProtocol.request(project, "prepare")
        return AttachedWorkerProtocol.prepare(attachedWorkerCall(expected, request), request, project)
    }

    internal suspend fun listWorker(expected: CanonicalSessionSnapshot, binding: AttachedWorkerBinding,
                                    entry: AttachedWorkerEntry?): AttachedWorkerListing {
        require(entry == null || entry.directory)
        val request = AttachedWorkerProtocol.request(binding.project, "list", binding, entry)
        return AttachedWorkerProtocol.list(attachedWorkerCall(expected, request), request, binding)
    }

    internal suspend fun previewWorker(expected: CanonicalSessionSnapshot, binding: AttachedWorkerBinding,
                                       entry: AttachedWorkerEntry): AttachedWorkerPreview {
        require(!entry.directory)
        val request = AttachedWorkerProtocol.request(binding.project, "preview", binding, entry)
        return AttachedWorkerProtocol.preview(attachedWorkerCall(expected, request), request, binding)
    }

    /** A separately authenticated socket; no attachment, prompt or work is replayed. */
    internal suspend fun changeWorkspaceReviewed(
        review:CanonicalWorkspaceReview,beforeSend:suspend ()->Unit,
        acknowledged:suspend (CanonicalWorkspaceAcknowledgement)->Unit
    ):CanonicalWorkspaceAcknowledgement {
        val current = requireUnattachedOwner(review.expected.owner)
        val payload=review.consume(review.expected)
        beforeSend()
        currentCoroutineContext().ensureActive()
        if(binding!==current) throw CanonicalScopeChanged()
        val result=CanonicalWorkspaceAcknowledgement.parse(call("session.mutate",payload),review)
        acknowledged(result)
        return result
    }

    /** Exactly one consumer applies the initial batch before reading these queued live batches. */
    internal fun observations(): Flow<CanonicalFeedDelivery> {
        check(consumer.compareAndSet(false, true))
        return kotlinx.coroutines.flow.flow {
            for (delivery in deliveries) {
                synchronized(this@CanonicalGatewayChannel) {
                    queuedBytes -= delivery.events.sumOf { it.wireBytes }
                    if (stopped.get()) throw firstFailure.get() ?: GatewayUnavailable()
                }
                emit(delivery)
            }
        }
    }

    override fun close() = fail(GatewayUnavailable())
    override fun toString() = "CanonicalGatewayChannel(redacted)"

    companion object {
        internal suspend fun connect(
            http: OkHttpClient, base: HttpUrl, ticket: String, target: ManagementTarget, homeId: String
        ): CanonicalGatewayChannel {
            require(ticket.matches(Regex("[A-Za-z0-9_-]{16,8192}")))
            require(base.toString() == target.url && homeId.matches(Regex("[a-f0-9]{64}")))
            val connection = CanonicalGatewayChannel()
            try {
                val request = Request.Builder().url(base.newBuilder().addPathSegments("api/ws").build())
                    .header("Sec-WebSocket-Protocol", "hermes-gateway-v1, hermes-gateway-ticket.$ticket").build()
                connection.socket = http.newWebSocket(request, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        if (response.header("Sec-WebSocket-Protocol") != "hermes-gateway-v1") connection.fail(GatewayProtocolException())
                        else connection.opened.complete(Unit)
                    }
                    override fun onMessage(webSocket: WebSocket, text: String) = connection.accept(text)
                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) = connection.fail(GatewayProtocolException())
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = connection.fail(GatewayUnavailable())
                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = connection.fail(GatewayUnavailable())
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = connection.fail(GatewayUnavailable())
                })
                val result = withTimeoutOrNull(30000) {
                    connection.opened.await(); connection.ready.await(); connection.describe(); connection.runtime.await()
                } ?: throw GatewayUnavailable()
                val binding = try { CanonicalRuntimeBinding.parse(result, target, homeId) }
                catch (error: IllegalArgumentException) { throw GatewayProtocolException() }
                synchronized(connection) {
                    if (connection.stopped.get()) throw connection.firstFailure.get() ?: GatewayUnavailable()
                    connection.verified = binding
                }
                return connection
            } catch (error: Exception) { connection.close(); throw error }
        }
    }
}
