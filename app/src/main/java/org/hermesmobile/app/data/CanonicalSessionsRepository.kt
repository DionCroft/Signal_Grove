package org.hermesmobile.app.data

import java.io.Closeable
import java.io.IOException
import java.util.UUID
import javax.net.ssl.SSLException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import org.hermesmobile.app.network.*

internal class CanonicalAdoptionAcknowledged(val receipt: ManagementOperation, cause: Exception) :
    Exception("Session adoption was acknowledged, but the live view is unavailable.", cause) {
    override fun toString() = "CanonicalAdoptionAcknowledged(redacted)"
}

internal class CanonicalSessionConnection(
    private val channel: CanonicalGatewayChannel,
    override val attachment: CanonicalGatewayChannel.Attachment,
    override val receipt: ManagementOperation,
    private val verifyScope:suspend ()->Unit,
    private val dao: HermesDao,
    override val scheduledInboxAvailable: Boolean
) : CanonicalViewerLink {
    override fun observations(): Flow<CanonicalFeedDelivery> = channel.observations()
    override suspend fun heartbeat() {channel.heartbeat();verifyScope()}
    private suspend fun <T> withVerifiedScope(block: suspend (CanonicalSessionSnapshot) -> T): T {
        verifyScope()
        val result = block(attachment.snapshot)
        verifyScope()
        return result
    }

    override suspend fun describeWorker() = withVerifiedScope { channel.describeWorker(it) }
    override suspend fun prepareWorker(project: AttachedWorkerProject) =
        withVerifiedScope { channel.prepareWorker(it, project) }
    override suspend fun listWorker(binding: AttachedWorkerBinding, entry: AttachedWorkerEntry?) =
        withVerifiedScope { channel.listWorker(it, binding, entry) }
    override suspend fun previewWorker(binding: AttachedWorkerBinding, entry: AttachedWorkerEntry) =
        withVerifiedScope { channel.previewWorker(it, binding, entry) }

    private val sharedChat = SharedChatOperations(dao, channel, attachment.snapshot, verifyScope)
    override val sharedChatAvailable get() = sharedChat.available
    override val privateFilesAvailable get() = sharedChatAvailable && channel.privateFilesAvailable
    override suspend fun stageFiles(files: List<PrivateUpload>, progress: (Int, Int) -> Unit): UploadedBatch {
        if (!privateFilesAvailable) throw CanonicalNotSupported()
        return MessengerFileProtocol.upload(attachment.snapshot.owner.sessionId, files, progress) { params ->
            withVerifiedScope { channel.writeFilePart(it, params) }
        }
    }
    override suspend fun sendFiles(text: String, batch: UploadedBatch, onClaimed: suspend () -> Unit) =
        sharedChat.send(text, onClaimed, batch)
    override val admissionActivityVersion get() = channel.admissionActivityVersion.takeIf { sharedChatAvailable }
    override val latestAdmissionActivityAvailable get() = sharedChatAvailable && channel.latestAdmissionActivityAvailable
    override suspend fun readLatestAdmissionActivity() = withVerifiedScope { channel.readLatestAdmissionActivity(it) }
    override val latestWaitingActivityAvailable get() = sharedChatAvailable && channel.latestWaitingActivityAvailable
    override suspend fun readLatestWaitingActivity() = withVerifiedScope { channel.readLatestWaitingActivity(it) }
    override suspend fun readAdmissionActivity(admission: SharedAdmissionReference, after: Long) =
        withVerifiedScope { channel.readAdmissionActivity(it, admission, after) }
    override val browserTimelineAvailable get() = sharedChatAvailable && channel.browserTimelineAvailable
    override suspend fun readBrowserTimeline(previous: BrowserTimeline?) =
        withVerifiedScope { channel.readBrowserTimeline(it, previous) }
    override suspend fun readBrowserReview(timeline: BrowserTimeline) =
        withVerifiedScope { channel.readBrowserReview(it, timeline) }
    override suspend fun acquireBrowserControl(
        timeline: BrowserTimeline, permitted: () -> Boolean
    ) = withVerifiedScope { channel.acquireBrowserControl(it, timeline, permitted) }
    override suspend fun proposeBrowserStep(
        timeline: BrowserTimeline, permitted: () -> Boolean
    ) = withVerifiedScope { channel.proposeBrowserStep(it, timeline, permitted) }
    override suspend fun controlBrowser(
        timeline: BrowserTimeline, command: BrowserControl, permitted: () -> Boolean
    ) = withVerifiedScope { channel.controlBrowser(it, timeline, command, permitted) }
    override suspend fun decideBrowserReview(
        review: BrowserReview, choice: BrowserReviewChoice, permitted: () -> Boolean
    ) = withVerifiedScope { channel.decideBrowserReview(it, review, choice, permitted) }
    override val projectActionsAvailable get() = sharedChatAvailable && channel.projectActionsAvailable
    override suspend fun currentProjectAction(binding: ProjectActionBinding) =
        withVerifiedScope { channel.currentProjectAction(it, binding) }
    override suspend fun decideProjectAction(
        review: ProjectActionReview, choice: ConfirmedChoice, permitted: () -> Boolean
    ) = withVerifiedScope { channel.decideProjectAction(it, review, choice, permitted) }
    override suspend fun projectReceipt(
        binding: ProjectActionBinding, actionId: String, previous: ProjectActionReceipt?
    ) = withVerifiedScope { channel.projectReceipt(it, binding, actionId, previous) }
    override val exactQuestionAvailable get() = sharedChatAvailable && channel.exactQuestionAvailable
    override suspend fun reviewQuestion(q: ExactQuestion) = withVerifiedScope { channel.reviewQuestion(it, q) }
    override suspend fun answerQuestion(review: QuestionReview, answer: String) =
        withVerifiedScope { channel.answerQuestion(it, review, answer) }
    override val approvalOutcomesAvailable get() = sharedChatAvailable && channel.approvalOutcomesAvailable
    override suspend fun readApprovalOutcomes(admission: SharedAdmissionReference, execution: SharedAdmissionExecution) =
        withVerifiedScope { channel.readApprovalOutcomes(it, admission, execution) }
    override val replyPhasesAvailable get() = sharedChatAvailable && channel.replyPhasesAvailable
    override suspend fun readReplyPhases(admission: SharedAdmissionReference, execution: SharedAdmissionExecution) =
        withVerifiedScope { channel.readReplyPhases(it, admission, execution) }
    override val replyFactsAvailable get() = sharedChatAvailable && channel.replyFactsAvailable
    override suspend fun readReplyFacts(admission: SharedAdmissionReference, execution: SharedAdmissionExecution) =
        withVerifiedScope { channel.readReplyFacts(it, admission, execution) }
    override val admissionHealthAvailable get() = sharedChatAvailable && channel.admissionHealthAvailable
    override suspend fun readAdmissionHealth(admission: SharedAdmissionReference, claim: SharedAdmissionExecution) =
        withVerifiedScope { channel.readAdmissionHealth(it, admission, claim) }
    override val replyVoiceAvailable get() = sharedChatAvailable && channel.replyVoiceAvailable
    override suspend fun readReplyVoice(admission: SharedAdmissionReference) =
        withVerifiedScope { channel.readReplyVoice(it, admission) }

    override suspend fun requestReplyVoice(admission: SharedAdmissionReference) =
        withVerifiedScope { channel.requestReplyVoice(it, admission) }

    override suspend fun loadReplyVoice(offer: CanonicalCompletionMedia): CanonicalVerifiedCompletionMedia {
        if (!replyVoiceAvailable) throw CanonicalNotSupported()
        if (!offer.isReplyVoice) throw CanonicalReviewChanged()
        var verified: CanonicalVerifiedCompletionMedia? = null
        try {
            val result = withContext(Dispatchers.IO) {
                withTimeoutOrNull(120_000) {
                    withVerifiedScope { snapshot ->
                        offer.startTransfer(snapshot.owner).use { transfer ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val request = transfer.nextRequest(snapshot.owner) ?: break
                                transfer.accept(snapshot.owner, request, channel.readReplyVoiceRange(snapshot, request))
                            }
                            checkNotNull(transfer.takeVerified(snapshot.owner)).also { verified = it }
                        }
                    }
                } ?: throw GatewayUnavailable()
            }
            verified = null
            return result
        } finally {
            verified?.close()
        }
    }

    override suspend fun pendingPrompt() = sharedChat.pending()
    override suspend fun sendPrompt(text: String, onClaimed: suspend () -> Unit) = sharedChat.send(text, onClaimed)
    override suspend fun checkPrompt(pending: SharedChatPending) = sharedChat.observe(pending)
    override suspend fun recoverPrompt(pending: SharedChatPending) = sharedChat.recover(pending)
    override suspend fun reviewUnknownPrompt(pending: SharedChatPending) = sharedChat.reviewUnknown(pending)
    override suspend fun answerApproval(approval: SharedApproval, choice: String): Boolean =
        withVerifiedScope { channel.answerApproval(it, approval, choice) }

    override fun close() = channel.close()
    override fun toString() = "CanonicalSessionConnection(redacted)"
}

internal data class ScopedScheduledInboxNotice(val owner: CanonicalFeedOwner, val notice: CanonicalInboxNotice) {
    override fun toString() = "ScopedScheduledInboxNotice(redacted)"
}

internal data class ScheduledInboxMonitorCheck(
    val nextSessionKey: String?,
    val subscribed: Boolean,
    val notices: List<ScopedScheduledInboxNotice>,
    val retry: Boolean = false,
    val catchingUp: Boolean = false,
    val morePendingNotices: Boolean = false
) {
    override fun toString() = "ScheduledInboxMonitorCheck(redacted)"

    companion object {
        const val NoticeLimit = 4

        fun forSubscription(
            nextSessionKey: String?, owner: CanonicalFeedOwner, pending: List<CanonicalInboxNotice>, catchingUp: Boolean
        ) = ScheduledInboxMonitorCheck(
            nextSessionKey, true, pending.take(NoticeLimit).map { ScopedScheduledInboxNotice(owner, it) },
            catchingUp = catchingUp, morePendingNotices = pending.size > NoticeLimit
        )

        /** Remember rotation after authentication, even if the selected transcript closes its channel. */
        suspend fun scan(
            read: suspend (attempting: (nextSessionKey: String?) -> Unit) -> ScheduledInboxMonitorCheck
        ): ScheduledInboxMonitorCheck {
            var attempted: ScheduledInboxMonitorCheck? = null
            return try {
                read { nextSessionKey ->
                    attempted = ScheduledInboxMonitorCheck(nextSessionKey, true, emptyList(), retry = true)
                }
            } catch (error: Exception) {
                val failed = attempted ?: throw error
                when {
                    error is GatewayRpcException && error.code == 4001 -> failed.copy(retry = false)
                    error is GatewayRpcException && error.code != -32601 -> failed
                    error is GatewayUnavailable || error is GatewayProtocolException -> failed
                    error is HermesHttpException -> {
                        if (error.code != 408 && error.code != 429 && error.code !in 500..599) throw error
                        failed
                    }
                    error is IOException && error !is SSLException -> failed
                    else -> throw error
                }
            }
        }
    }
}

internal class ScheduledInboxMonitorPolling {
    private var backlogProgress = false

    fun reset() {
        backlogProgress = false
    }

    fun after(cycle: ScheduledInboxMonitorCheck, postedNotice: Boolean): Boolean {
        backlogProgress = backlogProgress || (cycle.morePendingNotices && postedNotice)
        val rotating = cycle.nextSessionKey != null
        val pollSoon = rotating || cycle.catchingUp || (!cycle.retry && backlogProgress)
        // Earlier conversations can warrant one prompt follow-up after the rotation wraps.
        if (!rotating) reset()
        return pollSoon
    }
}

internal class OpenedScheduledInboxAlert(
    val owner: CanonicalFeedOwner, val notice: CanonicalInboxNotice, val page: CanonicalTranscriptPage
) {
    fun exposes(offer: CanonicalCompletionMedia): Boolean =
        offer.owner == owner && offer.deliveryId == notice.deliveryId &&
            page.messages.any { message ->
                message.deliveryId == notice.deliveryId && message.completionMedia.any { it === offer }
            }

    override fun toString() = "OpenedScheduledInboxAlert(redacted)"
}

/** Explicit reviewed viewer adoption. Receipts never contain transcript/prompt content or credentials. */
internal class CanonicalSessionsRepository(
    private val dao: HermesDao,
    private val ready: Deferred<Unit>,
    private val inbox: CanonicalInboxDao? = null,
    private val withdrawInboxAlerts: suspend (List<String>) -> Unit = {}
) : CanonicalViewerRepository {
    private fun scope(target: ManagementTarget, homeId: String, api: ManagementClient, tokens: ManagementTokens) {
        GatewayCronInventory.requireProfile(target.profile)
        require(target.url == api.base.toString() && target.actor == tokens.provider + " · " + tokens.userId)
        require(homeId.matches(Regex("[a-f0-9]{64}")))
    }
    private suspend fun home(target: ManagementTarget, homeId: String, api: ManagementClient, tokens: ManagementTokens) {
        if (api.profiles(tokens).singleOrNull { it.name == target.profile }?.pluginHome?.identity() != homeId) throw CanonicalScopeChanged()
        currentCoroutineContext().ensureActive()
    }
    override suspend fun prepare(
        target: ManagementTarget, homeId: String, api: ManagementClient, tokens: ManagementTokens,
        scope: CanonicalSessionScope
    ): CanonicalSessionInventory = prepareInventory(target, homeId, api, tokens, scope)

    suspend fun prepareFileChat(
        target: ManagementTarget, homeId: String, api: ManagementClient, tokens: ManagementTokens, generation: Long
    ): NativeFileChatReview {
        ready.await()
        scope(target, homeId, api, tokens)
        if (!api.base.isHttps) throw CanonicalNotSupported()
        if (dao.unresolvedManagementOperations(target.resourceScope, target.url, homeId).isNotEmpty()) {
            throw ManagementOutcomePending()
        }
        api.identity(tokens)
        home(target, homeId, api, tokens)
        return api.canonicalGateway(tokens, target, homeId).use { channel ->
            val review = NativeFileChatReview.prepare(channel.binding, generation)
            channel.verifyFileChatReader()
            review
        }
    }

    suspend fun createFileChat(
        review: NativeFileChatReview, api: ManagementClient, tokens: ManagementTokens,
        requireCurrent: suspend () -> Unit
    ): CanonicalSessionSnapshot {
        val target = review.binding.target
        val homeId = review.binding.homeId
        ready.await()
        scope(target, homeId, api, tokens)
        requireCurrent()
        val record = review.receipt()
        var claiming = false
        try {
            val created = api.canonicalGateway(tokens, target, homeId).use { channel ->
                channel.createFileChat(review) {
                    api.identity(tokens)
                    home(target, homeId, api, tokens)
                    requireCurrent()
                    claiming = true
                    dao.claimManagementOperation(record)
                    requireCurrent()
                }
            }
            withContext(NonCancellable) {
                dao.finishManagementOperation(record.key, "acknowledged", created.receiptSummary())
            }
            return created
        } catch (error: Exception) {
            // A lost reply can follow a committed creation. Never retry the mutation.
            if (claiming) withContext(NonCancellable) {
                dao.finishManagementOperation(record.key, "unknown", "")
            }
            throw error
        }
    }

    override suspend fun prepareStoredSelection(
        target: ManagementTarget, homeId: String, api: ManagementClient, tokens: ManagementTokens, sessionId: String
    ): CanonicalSessionInventory = prepareInventory(target, homeId, api, tokens, CanonicalSessionScope.Stored, sessionId)

    private suspend fun prepareInventory(
        target: ManagementTarget, homeId: String, api: ManagementClient, tokens: ManagementTokens,
        scope: CanonicalSessionScope, exactSessionId: String? = null
    ): CanonicalSessionInventory {
        ready.await()
        scope(target, homeId, api, tokens)
        val inventory = api.canonicalGateway(tokens, target, homeId).use { it.sessionInventory(scope, exactSessionId) }
        home(target, homeId, api, tokens)
        return inventory
    }
    suspend fun discoverApprovals(
        target: ManagementTarget, homeId: String, api: ManagementClient, tokens: ManagementTokens,
        cursor: CanonicalApprovalScanCursor
    ): CanonicalApprovalInbox = readApprovalState(target, homeId, api, tokens) { it.pendingApprovalInbox(cursor) }

    suspend fun observeApprovals(
        target: ManagementTarget, homeId: String, api: ManagementClient, tokens: ManagementTokens,
        cursor: CanonicalApprovalScanCursor
    ): CanonicalApprovalScan = readApprovalState(target, homeId, api, tokens) {
        it.pendingApprovalObservations(cursor)
    }

    private suspend fun <T : Any> readApprovalState(
        target: ManagementTarget, homeId: String, api: ManagementClient, tokens: ManagementTokens,
        read: suspend (CanonicalGatewayChannel) -> T
    ): T = withContext(Dispatchers.IO) {
        ready.await()
        scope(target, homeId, api, tokens)
        withTimeoutOrNull(30_000) {
            api.canonicalGateway(tokens, target, homeId).use { channel ->
                val binding = channel.binding
                val result = read(channel)
                api.identity(tokens)
                home(target, homeId, api, tokens)
                if (channel.binding !== binding) throw CanonicalScopeChanged()
                result
            }
        } ?: throw GatewayUnavailable()
    }

    override suspend fun adopt(review: CanonicalResumeReview, api: ManagementClient, tokens: ManagementTokens, previous: CanonicalReplayCheckpoint?, requireHeartbeat:Boolean): CanonicalSessionConnection {
        ready.await()
        val target = review.expected.binding.target
        val homeId = review.expected.binding.homeId
        scope(target,homeId,api,tokens)
        if (dao.unresolvedManagementOperations(target.resourceScope,target.url,homeId).isNotEmpty()) throw ManagementOutcomePending()
        val record = ManagementOperation(UUID.randomUUID().toString(),target.resourceScope,target.apiScope,target.url,target.profile,target.actor,
            CanonicalResumeAction.Id,review.row.sessionId,review.summary(),"sending","",System.currentTimeMillis(),homeId)
        var channel: CanonicalGatewayChannel? = null
        try {
            channel = api.canonicalGateway(tokens,target,homeId)
            if(requireHeartbeat) channel.heartbeat()
            val attachment = channel.resumeReviewed(review, previous,
                beforeSend = {
                    dao.claimManagementOperation(record)
                    currentCoroutineContext().ensureActive()
                },
                acknowledged = { snapshot ->
                    // This records the valid resume ACK before the separate replay read.
                    withContext(NonCancellable) { dao.finishManagementOperation(record.key,"acknowledged",snapshot.receiptSummary()) }
                })
            home(target,homeId,api,tokens)
            withContext(NonCancellable) { dao.confirmManagementOperation(record.key,attachment.snapshot.receiptSummary()) }
            val features = channel.binding.capabilities
            return CanonicalSessionConnection(
                channel, attachment, checkNotNull(dao.managementOperation(record.key)),
                { api.identity(tokens); home(target, homeId, api, tokens) }, dao,
                scheduledInboxAvailable = inbox != null && api.base.isHttps &&
                    "session-transcript-v1" in features && CanonicalTranscriptPage.DeliveryCapability in features
            )
        } catch (error: Exception) {
            channel?.close()
            val receipt = withContext(NonCancellable) {
                // A cancelled claim may have committed. Only sending/unknown states can change here;
                // an acknowledged adoption is never rewritten as an unknown mutation by replay failure.
                // Both exact refusals precede subscription. All ambiguous outcomes stay held.
                val outcome = if (error is CanonicalOpenInUse || error is CanonicalReconnectRefused) "refused" else "unknown"
                dao.managementOperation(record.key)?.let { dao.finishManagementOperation(it.key, outcome, "") }
                dao.managementOperation(record.key)
            }
            if (receipt?.state in setOf("acknowledged","confirmed") && error !is CancellationException)
                throw CanonicalAdoptionAcknowledged(checkNotNull(receipt),error)
            throw error
        }
    }
    override suspend fun changeWorkspace(review:CanonicalWorkspaceReview,api:ManagementClient,tokens:ManagementTokens):CanonicalWorkspaceAcknowledgement {
        ready.await()
        val target=review.expected.owner.target;val homeId=review.expected.owner.homeId
        scope(target,homeId,api,tokens)
        if(dao.unresolvedManagementOperations(target.resourceScope,target.url,homeId).isNotEmpty()) throw ManagementOutcomePending()
        api.identity(tokens);home(target,homeId,api,tokens)
        val record=ManagementOperation(review.requestId,target.resourceScope,target.apiScope,target.url,target.profile,target.actor,
            CanonicalWorkspaceAction.Id,review.expected.owner.sessionId,review.summary(),"sending","",System.currentTimeMillis(),homeId)
        try {
            val result=api.canonicalGateway(tokens,target,homeId).use {channel->
                channel.changeWorkspaceReviewed(review,beforeSend={
                    // Revalidate scope before the durable claim. Every later failure preserves uncertainty.
                    api.identity(tokens);home(target,homeId,api,tokens)
                    dao.claimManagementOperation(record);currentCoroutineContext().ensureActive()
                },acknowledged={ack->withContext(NonCancellable) {dao.finishManagementOperation(record.key,"acknowledged",ack.summary())}})
            }
            api.identity(tokens);home(target,homeId,api,tokens)
            // Identity/home readback does not independently verify the directory.
            // Keep the durable result acknowledged until a separately reviewed fresh snapshot.
            return result
        } catch(error:Exception) {
            val saved=withContext(NonCancellable) {
                dao.managementOperation(record.key)?.let {dao.finishManagementOperation(record.key,"unknown","")}
                dao.managementOperation(record.key)
            }
            if(saved?.state in setOf("acknowledged","confirmed") && error !is CancellationException)
                throw CanonicalWorkspaceAcknowledged(checkNotNull(saved),error)
            throw error
        }
    }
    override suspend fun readContext(owner: CanonicalFeedOwner, api: ManagementClient, tokens: ManagementTokens): HermesContextStats {
        ready.await()
        scope(owner.target, owner.homeId, api, tokens)
        val result = api.canonicalGateway(tokens, owner.target, owner.homeId).use { it.readContext(owner) }
        api.identity(tokens)
        home(owner.target, owner.homeId, api, tokens)
        return result
    }

    override suspend fun readTranscript(
        owner: CanonicalFeedOwner, api: ManagementClient, tokens: ManagementTokens, cursor: String?
    ): CanonicalTranscriptPage = readTranscriptPage(owner, api, tokens, cursor, includeInlineMedia = true)

    override suspend fun readCompletionOffers(
        owner: CanonicalFeedOwner, api: ManagementClient, tokens: ManagementTokens, cursor: String?
    ): CanonicalTranscriptPage {
        if (!api.base.isHttps) throw CanonicalNotSupported()
        return readTranscriptPage(owner, api, tokens, cursor, includeInlineMedia = false)
    }

    private suspend fun readTranscriptPage(
        owner: CanonicalFeedOwner, api: ManagementClient, tokens: ManagementTokens, cursor: String?,
        includeInlineMedia: Boolean
    ): CanonicalTranscriptPage = withContext(Dispatchers.IO) {
        ready.await()
        scope(owner.target, owner.homeId, api, tokens)
        withTimeoutOrNull(25_000) {
            api.canonicalGateway(tokens, owner.target, owner.homeId).use {
                it.readTranscript(
                    owner, cursor, requestMedia = includeInlineMedia, requestPlayableMedia = api.base.isHttps,
                    requestPictures = api.base.isHttps
                )
            }
                .also { api.identity(tokens); home(owner.target, owner.homeId, api, tokens) }
        } ?: throw GatewayUnavailable()
    }

    override suspend fun readCompletionMedia(
        offer: CanonicalCompletionMedia, api: ManagementClient, tokens: ManagementTokens
    ): CanonicalVerifiedCompletionMedia {
        val owner = offer.owner
        if (!api.base.isHttps || offer.isReplyVoice) throw CanonicalNotSupported()
        var verified: CanonicalVerifiedCompletionMedia? = null
        try {
            val result = withContext(Dispatchers.IO) {
                ready.await()
                scope(owner.target, owner.homeId, api, tokens)
                withTimeoutOrNull(120_000) {
                    offer.readWithReconnect {
                        scope(owner.target, owner.homeId, api, tokens)
                        val channel = api.canonicalGateway(tokens, owner.target, owner.homeId)
                        object : CompletionMediaReader {
                            override suspend fun checkAccess() {
                                api.identity(tokens)
                                home(owner.target, owner.homeId, api, tokens)
                            }

                            override suspend fun read(request: CanonicalCompletionMediaRead) =
                                channel.readCompletionMedia(owner, request)

                            override fun close() = channel.close()
                        }
                    }.also { verified = it }
                } ?: throw GatewayUnavailable()
            }
            verified = null
            return result
        } finally {
            verified?.close()
        }
    }

    override fun observeInventoryUnread(inventory: CanonicalSessionInventory): Flow<Map<String, Int>> {
        val binding = inventory.binding
        if (!binding.target.url.startsWith("https://") || "session-transcript-v1" !in binding.capabilities ||
            CanonicalTranscriptPage.DeliveryCapability !in binding.capabilities) return emptyFlow()
        return inbox?.observeInventoryUnread(inventory) ?: emptyFlow()
    }

    override fun observeScheduledInboxStatus(owner: CanonicalFeedOwner): Flow<CanonicalInboxSyncStatus?> =
        inbox?.observeStatus(owner) ?: emptyFlow()

    override suspend fun syncScheduledInbox(
        owner: CanonicalFeedOwner, api: ManagementClient, tokens: ManagementTokens
    ): CanonicalInboxSyncStatus = readScheduledInbox(owner.target, owner.homeId, api, tokens) { store, channel ->
        syncInboxPages(owner, api, tokens, store, channel) ?: throw GatewayUnavailable()
    }

    private suspend fun <T : Any> readScheduledInbox(
        target: ManagementTarget, homeId: String, api: ManagementClient, tokens: ManagementTokens,
        read: suspend (CanonicalInboxDao, CanonicalGatewayChannel) -> T
    ): T = withContext(Dispatchers.IO) {
        val store = inbox ?: throw CanonicalNotSupported()
        if (!api.base.isHttps) throw CanonicalNotSupported()
        scope(target, homeId, api, tokens)
        withTimeoutOrNull(25_000) {
            ready.await()
            api.canonicalGateway(tokens, target, homeId).use { channel ->
                val binding = channel.binding
                if (CanonicalTranscriptPage.DeliveryCapability !in binding.capabilities ||
                    "session-transcript-v1" !in binding.capabilities) throw CanonicalNotSupported()
                api.identity(tokens)
                home(target, homeId, api, tokens)
                if (channel.binding !== binding) throw CanonicalScopeChanged()
                read(store, channel).also {
                    if (channel.binding !== binding) throw CanonicalScopeChanged()
                }
            }
        } ?: throw GatewayUnavailable()
    }

    private suspend fun syncInboxPages(
        owner: CanonicalFeedOwner, api: ManagementClient, tokens: ManagementTokens,
        store: CanonicalInboxDao, channel: CanonicalGatewayChannel,
        subscription: CanonicalInboxSubscription? = null, pageLimit: Int = 4,
        current: suspend () -> Unit = {}
    ): CanonicalInboxSyncStatus? {
        val binding = channel.binding
        return store.syncVerifiedInboxPages(owner, subscription, pageLimit, current, withdrawInboxAlerts) { requested ->
            val response = channel.readScheduledDeliveries(owner, requested)
            api.identity(tokens)
            home(owner.target, owner.homeId, api, tokens)
            if (channel.binding !== binding) throw CanonicalScopeChanged()
            CanonicalInboxPage(
                checkNotNull(response.nextCursor),
                response.projectedRowCount,
                response.messages.mapNotNull { it.deliveryId },
                reset = response.reset, readIds = response.readIds
            )
        }
    }

    /** No notification posting, enrollment, resume, read acknowledgement or media fetch. */
    suspend fun catchUpForegroundInbox(
        target: ManagementTarget, homeId: String, api: ManagementClient, tokens: ManagementTokens,
        profileKey: String, pass: ForegroundInboxPass, current: suspend () -> Unit
    ): ForegroundInboxPass? {
        val store = inbox ?: throw CanonicalNotSupported()
        ready.await()
        current()
        val batch = store.activeSubscriptions(profileKey, pass.after, ForegroundInboxPass.Limit + 1)
        if (batch.isEmpty()) return if (pass.after == null) null else ForegroundInboxPass(incomplete = true)
        current()
        return readScheduledInbox(target, homeId, api, tokens) { _, channel ->
            val binding = channel.binding
            if (CanonicalInboxDao.profileKey(target, homeId, binding.profileId) != profileKey)
                throw CanonicalScopeChanged()
            pass.advance(batch) { consent ->
                val owner = binding.inboxOwner(consent.sessionRef)
                val status = syncInboxPages(owner, api, tokens, store, channel, consent, pageLimit = 2, current = current)
                status?.caughtUp == true && status.consent?.subscription == consent
            }
        }.also { current() }
    }

    override suspend fun setScheduledInboxAlerts(
        owner: CanonicalFeedOwner, consent: ScheduledInboxConsent, enabled: Boolean
    ): ScheduledInboxConsent {
        val store = inbox ?: throw CanonicalNotSupported()
        val saved = if (enabled) {
            store.subscribe(owner, consent.checkpoint, consent.subscription)
        } else {
            val expected = consent.subscription ?: throw CanonicalReviewChanged()
            currentCoroutineContext().ensureActive()
            // Closing the viewer must not interrupt withdrawal after the local consent commit.
            withContext(NonCancellable + Dispatchers.IO) {
                val revoked = store.revoke(owner, expected) ?: throw CanonicalReviewChanged()
                withdrawInboxAlerts(revoked.noticeIds)
                revoked.subscription
            }
        }
        return ScheduledInboxConsent(consent.checkpoint, saved ?: throw CanonicalReviewChanged())
    }

    suspend fun observeScheduledInbox(
        target: ManagementTarget, homeId: String, api: ManagementClient, tokens: ManagementTokens,
        afterSessionKey: String?
    ): ScheduledInboxMonitorCheck = ScheduledInboxMonitorCheck.scan { attempting ->
        readScheduledInbox(target, homeId, api, tokens) { store, channel ->
            val binding = channel.binding
            val batch = store.activeSubscriptions(target, homeId, binding.profileId, afterSessionKey, limit = 2)
            val subscription = batch.firstOrNull()
                ?: return@readScheduledInbox ScheduledInboxMonitorCheck(null, false, emptyList())
            val nextSessionKey = subscription.sessionKey.takeIf { batch.size > 1 }
            attempting(nextSessionKey)
            // Limit one socket and one transcript page to each conversation's turn.
            val owner = binding.inboxOwner(subscription.sessionRef)
            val status = syncInboxPages(owner, api, tokens, store, channel, subscription, pageLimit = 1)
            val pending = if (status == null) emptyList() else
                store.pendingAlerts(owner, limit = ScheduledInboxMonitorCheck.NoticeLimit + 1)
                    .filter { it.consentRevision == subscription.consentRevision }
            ScheduledInboxMonitorCheck.forSubscription(nextSessionKey, owner, pending, catchingUp = status?.caughtUp == false)
        }
    }

    suspend fun openScheduledInboxAlert(
        target: ManagementTarget, homeId: String, api: ManagementClient, tokens: ManagementTokens,
        noticeId: String, previous: OpenedScheduledInboxAlert? = null
    ): OpenedScheduledInboxAlert = readScheduledInbox(target, homeId, api, tokens) { store, channel ->
        val binding = channel.binding
        val notice = store.findAlert(target, homeId, binding.profileId, noticeId) ?: throw CanonicalReviewChanged()
        val owner = binding.inboxOwner(notice.sessionRef)
        val cursor = previous?.let {
            if (it.owner != owner || !it.notice.sameAlert(notice)) throw CanonicalReviewChanged()
            it.page.nextCursor ?: throw CanonicalReviewChanged()
        }
        val page = channel.readTranscript(owner, cursor, requestPlayableMedia = true, requestPictures = true)
        if (cursor != null && page.reset) throw CanonicalReviewChanged()
        api.identity(tokens)
        home(target, homeId, api, tokens)
        val verified = store.findAlert(target, homeId, binding.profileId, noticeId)
        if (channel.binding !== binding || verified?.sameAlert(notice) != true) throw CanonicalReviewChanged()
        OpenedScheduledInboxAlert(owner, notice, page)
    }

    suspend fun readScheduledInboxAlertMedia(
        opened: OpenedScheduledInboxAlert, offer: CanonicalCompletionMedia,
        api: ManagementClient, tokens: ManagementTokens
    ): CanonicalVerifiedCompletionMedia {
        if (!opened.exposes(offer)) throw CanonicalReviewChanged()
        val store = inbox ?: throw CanonicalNotSupported()
        val owner = opened.owner
        suspend fun requireNotice() {
            val current = store.findAlert(owner.target, owner.homeId, owner.profileId, opened.notice.noticeId)
            if (current?.sameAlert(opened.notice) != true) throw CanonicalReviewChanged()
        }
        requireNotice()
        val media = readCompletionMedia(offer, api, tokens)
        try {
            currentCoroutineContext().ensureActive()
            requireNotice()
            return media
        } catch (error: Exception) {
            media.close()
            throw error
        }
    }

    private fun CanonicalRuntimeBinding.inboxOwner(sessionId: String) =
        CanonicalFeedOwner(target, homeId, profileId, instanceId, sessionId, authorityEpoch)

    override suspend fun markScheduledDeliverySeen(
        owner: CanonicalFeedOwner, message: CanonicalTranscriptMessage, api: ManagementClient, tokens: ManagementTokens
    ): Int {
        val id = message.deliveryId ?: throw CanonicalReviewChanged()
        if (message.role != TranscriptRole.Activity) throw CanonicalReviewChanged()
        // An older gateway has no receipt offer. Preserve its local-only read behavior.
        val read = message.deliveryRead ?: return markScheduledDeliverySeen(owner, id)
        if (read.owner != owner || read.id != id) throw CanonicalReviewChanged()
        return readScheduledInbox(owner.target, owner.homeId, api, tokens) { store, channel ->
            val binding = channel.binding
            if (!read.availableOn(binding, owner)) throw CanonicalReviewChanged()
            val presented = store.find(owner, id) ?: throw CanonicalReviewChanged()
            if (!read.seen) channel.markDeliveryRead(owner, read)
            api.identity(tokens)
            home(owner.target, owner.homeId, api, tokens)
            if (channel.binding !== binding || store.find(owner, id)?.arrival != presented.arrival)
                throw CanonicalReviewChanged()
            markScheduledDeliverySeen(owner, id)
        }
    }

    override suspend fun markScheduledDeliverySeen(owner: CanonicalFeedOwner, deliveryId: String): Int {
        val store = inbox ?: throw CanonicalNotSupported()
        val presented = store.find(owner, deliveryId) ?: throw CanonicalReviewChanged()
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable + Dispatchers.IO) {
            val seen = store.markSeen(owner, presented) ?: throw CanonicalReviewChanged()
            seen.noticeId?.let { withdrawInboxAlerts(listOf(it)) }
        }
        return store.unreadCount(owner).first()
    }

    override suspend fun lastApplied(target:ManagementTarget,homeId:String,requested:String):CanonicalReplayCheckpoint? {
        ready.await()
        val rows=dao.canonicalViewerReceipts(target.apiScope,target.url,target.profile,target.actor,homeId,requested)
        for(row in rows) CanonicalViewerCheckpoint.read(row,target,homeId,requested)?.let {return it}
        if(rows.size==50) throw CanonicalReviewChanged()
        return null
    }
    override suspend fun recordApplied(key:String,owner:CanonicalFeedOwner,cursor:CanonicalReplayCursor) {
        ready.await()
        val row=dao.managementOperation(key) ?: throw CanonicalReviewChanged()
        val result=CanonicalViewerCheckpoint.updated(row,owner,cursor)
        if(dao.updateCanonicalViewerCheckpoint(key,row.resultSummary,result)!=1) throw CanonicalReviewChanged()
    }
    /** Local acknowledgement after an explicit backend inspection; never retries a server operation. */
    suspend fun reviewUnknown(target: ManagementTarget, homeId: String, key: String, api: ManagementClient, tokens: ManagementTokens) {
        ready.await(); scope(target,homeId,api,tokens); api.identity(tokens); home(target,homeId,api,tokens)
        val row = dao.managementOperation(key) ?: throw CanonicalReviewChanged()
        require(CanonicalWorkspaceAction.receipt(row.action) && row.url == target.url && row.projectHome == homeId && row.state == "unknown")
        dao.reviewManagementOperation(key,target.resourceScope,target.url,homeId)
    }
}
