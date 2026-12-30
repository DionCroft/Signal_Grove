package org.hermesmobile.app.data

import java.io.Closeable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.hermesmobile.app.network.*

internal interface CanonicalViewerLink:Closeable {
    val attachment:CanonicalGatewayChannel.Attachment
    val receipt:ManagementOperation
    fun observations():Flow<CanonicalFeedDelivery>
    suspend fun heartbeat()
    val sharedChatAvailable: Boolean get() = false
    val privateFilesAvailable: Boolean get() = false
    suspend fun stageFiles(files: List<PrivateUpload>, progress: (Int, Int) -> Unit): UploadedBatch =
        throw CanonicalNotSupported()
    suspend fun sendFiles(text: String, batch: UploadedBatch, onClaimed: suspend () -> Unit): SharedPromptReceipt? =
        throw CanonicalNotSupported()
    val admissionActivityVersion: SharedAdmissionActivityVersion? get() = null
    val latestAdmissionActivityAvailable: Boolean get() = false
    suspend fun readLatestAdmissionActivity(): SharedAdmissionReference? = throw CanonicalNotSupported()
    val latestWaitingActivityAvailable: Boolean get() = false
    suspend fun readLatestWaitingActivity(): SharedAdmissionReference? = throw CanonicalNotSupported()
    suspend fun readAdmissionActivity(admission: SharedAdmissionReference, after: Long): SharedAdmissionActivity =
        throw CanonicalNotSupported()
    val browserTimelineAvailable: Boolean get() = false
    suspend fun readBrowserTimeline(previous: BrowserTimeline?): BrowserTimeline? = throw CanonicalNotSupported()
    suspend fun readBrowserReview(timeline: BrowserTimeline): BrowserReview? = throw CanonicalNotSupported()
    suspend fun acquireBrowserControl(
        timeline: BrowserTimeline, permitted: () -> Boolean
    ): Boolean = throw CanonicalNotSupported()
    suspend fun proposeBrowserStep(
        timeline: BrowserTimeline, permitted: () -> Boolean
    ): Boolean = throw CanonicalNotSupported()
    suspend fun controlBrowser(
        timeline: BrowserTimeline, command: BrowserControl, permitted: () -> Boolean
    ): Boolean = throw CanonicalNotSupported()
    suspend fun decideBrowserReview(
        review: BrowserReview, choice: BrowserReviewChoice, permitted: () -> Boolean
    ): Boolean = throw CanonicalNotSupported()
    val projectActionsAvailable: Boolean get() = false
    suspend fun currentProjectAction(binding: ProjectActionBinding): ProjectActionReview? = throw CanonicalNotSupported()
    suspend fun decideProjectAction(
        review: ProjectActionReview, choice: ConfirmedChoice, permitted: () -> Boolean
    ): ProjectActionReceipt = throw CanonicalNotSupported()
    suspend fun projectReceipt(
        binding: ProjectActionBinding, actionId: String, previous: ProjectActionReceipt?
    ): ProjectActionReceipt = throw CanonicalNotSupported()
    val exactQuestionAvailable: Boolean get() = false
    suspend fun reviewQuestion(q: ExactQuestion): QuestionReview? = throw CanonicalNotSupported()
    suspend fun answerQuestion(review: QuestionReview, answer: String): Boolean = throw CanonicalNotSupported()
    val approvalOutcomesAvailable: Boolean get() = false
    suspend fun readApprovalOutcomes(
        admission: SharedAdmissionReference, execution: SharedAdmissionExecution
    ): List<ConfirmedApproval> = throw CanonicalNotSupported()
    val replyPhasesAvailable: Boolean get() = false
    suspend fun readReplyPhases(
        admission: SharedAdmissionReference, execution: SharedAdmissionExecution
    ): List<SharedReplyPhase> = throw CanonicalNotSupported()
    val replyFactsAvailable: Boolean get() = false
    suspend fun readReplyFacts(admission: SharedAdmissionReference, execution: SharedAdmissionExecution): SharedReplyFacts? =
        throw CanonicalNotSupported()
    val admissionHealthAvailable: Boolean get() = false
    suspend fun readAdmissionHealth(admission: SharedAdmissionReference, claim: SharedAdmissionExecution): SharedAdmissionHealth? =
        throw CanonicalNotSupported()
    val replyVoiceAvailable: Boolean get() = false
    suspend fun readReplyVoice(admission: SharedAdmissionReference): CanonicalReplyVoice = throw CanonicalNotSupported()
    suspend fun requestReplyVoice(admission: SharedAdmissionReference): CanonicalReplyVoice = throw CanonicalNotSupported()
    suspend fun loadReplyVoice(offer: CanonicalCompletionMedia): CanonicalVerifiedCompletionMedia = throw CanonicalNotSupported()
    val scheduledInboxAvailable: Boolean get() = false
    suspend fun pendingPrompt(): SharedChatPending? = null
    suspend fun sendPrompt(text: String, onClaimed: suspend () -> Unit): SharedPromptReceipt? = throw CanonicalNotSupported()
    suspend fun checkPrompt(pending: SharedChatPending): SharedPromptReceipt = throw CanonicalNotSupported()
    suspend fun recoverPrompt(pending: SharedChatPending): SharedPromptReceipt? = throw CanonicalNotSupported()
    suspend fun reviewUnknownPrompt(pending: SharedChatPending): SharedPromptReceipt? = throw CanonicalNotSupported()
    suspend fun answerApproval(approval: SharedApproval, choice: String): Boolean = throw CanonicalNotSupported()
    suspend fun describeWorker(): AttachedWorkerProject = throw CanonicalNotSupported()
    suspend fun prepareWorker(project: AttachedWorkerProject): AttachedWorkerBinding = throw CanonicalNotSupported()
    suspend fun listWorker(binding: AttachedWorkerBinding, entry: AttachedWorkerEntry?): AttachedWorkerListing =
        throw CanonicalNotSupported()
    suspend fun previewWorker(binding: AttachedWorkerBinding, entry: AttachedWorkerEntry): AttachedWorkerPreview =
        throw CanonicalNotSupported()
}
internal class ScheduledInboxConsent(
    val checkpoint: CanonicalInboxCheckpoint, val subscription: CanonicalInboxSubscription?
) {
    val enabled get() = subscription?.enabled == true
    override fun toString() = "ScheduledInboxConsent(redacted)"
}

internal data class CanonicalInboxSyncStatus(
    val unread: Int, val caughtUp: Boolean, val consent: ScheduledInboxConsent? = null
)

internal interface CanonicalViewerRepository {
    suspend fun prepare(target:ManagementTarget,homeId:String,api:ManagementClient,tokens:ManagementTokens,
                        scope:CanonicalSessionScope=CanonicalSessionScope.Stored):CanonicalSessionInventory
    suspend fun prepareStoredSelection(
        target: ManagementTarget, homeId: String, api: ManagementClient, tokens: ManagementTokens, sessionId: String
    ): CanonicalSessionInventory = prepare(target, homeId, api, tokens, CanonicalSessionScope.Stored)
    suspend fun adopt(review:CanonicalResumeReview,api:ManagementClient,tokens:ManagementTokens,
                      previous:CanonicalReplayCheckpoint?=null,requireHeartbeat:Boolean=false):CanonicalViewerLink
    suspend fun changeWorkspace(review:CanonicalWorkspaceReview,api:ManagementClient,tokens:ManagementTokens):CanonicalWorkspaceAcknowledgement =
        throw CanonicalNotSupported()
    suspend fun readContext(owner: CanonicalFeedOwner, api: ManagementClient, tokens: ManagementTokens): HermesContextStats
    suspend fun readTranscript(owner: CanonicalFeedOwner, api: ManagementClient, tokens: ManagementTokens,
                               cursor: String?): CanonicalTranscriptPage = throw CanonicalNotSupported()
    suspend fun readCompletionOffers(
        owner: CanonicalFeedOwner, api: ManagementClient, tokens: ManagementTokens, cursor: String?
    ): CanonicalTranscriptPage = throw CanonicalNotSupported()
    suspend fun readCompletionMedia(
        offer: CanonicalCompletionMedia, api: ManagementClient, tokens: ManagementTokens
    ): CanonicalVerifiedCompletionMedia = throw CanonicalNotSupported()
    fun observeInventoryUnread(inventory: CanonicalSessionInventory): Flow<Map<String, Int>> = emptyFlow()
    fun observeScheduledInboxStatus(owner: CanonicalFeedOwner): Flow<CanonicalInboxSyncStatus?> = emptyFlow()
    suspend fun syncScheduledInbox(
        owner: CanonicalFeedOwner, api: ManagementClient, tokens: ManagementTokens
    ): CanonicalInboxSyncStatus = throw CanonicalNotSupported()
    suspend fun markScheduledDeliverySeen(
        owner: CanonicalFeedOwner, message: CanonicalTranscriptMessage, api: ManagementClient, tokens: ManagementTokens
    ): Int = markScheduledDeliverySeen(owner, checkNotNull(message.deliveryId))
    suspend fun markScheduledDeliverySeen(owner: CanonicalFeedOwner, deliveryId: String): Int =
        throw CanonicalNotSupported()
    suspend fun setScheduledInboxAlerts(
        owner: CanonicalFeedOwner, consent: ScheduledInboxConsent, enabled: Boolean
    ): ScheduledInboxConsent = throw CanonicalNotSupported()
    suspend fun lastApplied(target:ManagementTarget,homeId:String,requested:String):CanonicalReplayCheckpoint?
    suspend fun recordApplied(key:String,owner:CanonicalFeedOwner,cursor:CanonicalReplayCursor)
}
