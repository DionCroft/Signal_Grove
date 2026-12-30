package org.hermesmobile.app.ui

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.hermesmobile.app.background.ApprovalAlertKey
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import kotlinx.serialization.json.*
import java.util.Locale

internal class CanonicalViewerAccess(
    val target:ManagementTarget,val home:String,val generation:Long,
    val api:ManagementClient,val tokens:ManagementTokens
) {
    fun same(other:CanonicalViewerAccess?) = other!=null && target==other.target && home==other.home &&
        generation==other.generation && tokens===other.tokens
    override fun toString()="CanonicalViewerAccess(redacted)"
}
internal data class CanonicalViewerSelection(
    val target: ManagementTarget,
    val home: String,
    val contextGeneration: Long,
    val sessionId: String,
    val approval: CanonicalApprovalNotice? = null,
    val sourceProject: HostProjectInfo? = null
) {
    override fun toString() = "CanonicalViewerSelection(redacted)"
}
internal enum class CanonicalViewerPhase { Closed, Loading, Inventory, Opening, Following, Held }
internal class CanonicalViewerReview(val approval:CanonicalResumeReview,val generation:Long) {
    override fun toString()="CanonicalViewerReview(redacted)"
}
internal class CanonicalActivity(val sequence:Long,val kind:Words,val text:String,val truncated:Boolean=false) {
    override fun toString()="CanonicalActivity(redacted)"
}
internal sealed interface HermesContextRead {
    data object Loading : HermesContextRead
    data class Report(val stats: HermesContextStats, val observedAt: Long) : HermesContextRead
    data class Unavailable(val message: Words) : HermesContextRead
}

internal sealed interface CanonicalProjectFiles {
    data object Loading : CanonicalProjectFiles
    class Review(val project: AttachedWorkerProject) : CanonicalProjectFiles
    class Folder(val binding: AttachedWorkerBinding, val pages: List<AttachedWorkerListing>) : CanonicalProjectFiles {
        val current get() = pages.last()
    }
    class Preview(val folder: Folder, val preview: AttachedWorkerPreview) : CanonicalProjectFiles
    class Unavailable(val message: Words) : CanonicalProjectFiles
}

internal class VerifiedWorkerWorkspace(val project: AttachedWorkerProject, val observedAt: Long) {
    override fun toString() = "VerifiedWorkerWorkspace(redacted)"
}

internal data class CanonicalTranscriptRead(
    val page: CanonicalTranscriptPage? = null,
    val older: Boolean = false,
    val reading: Boolean = false,
    val problem: Words? = null,
    val returnedToLatest: Boolean = false,
    val requestedCursor: String? = null
)

internal class CanonicalCompletionPlaybackRequest(
    val offer: CanonicalCompletionMedia,
    val access: CanonicalViewerAccess,
    val link: CanonicalViewerLink,
    val viewerGeneration: Long,
    val transcriptCursor: String?
) {
    override fun toString() = "CanonicalCompletionPlaybackRequest(redacted)"
}

internal class CanonicalReplyVoiceReview(
    val admission: SharedAdmissionReference,
    val owner: CanonicalFeedOwner,
    val access: CanonicalViewerAccess,
    val link: CanonicalViewerLink,
    val viewerGeneration: Long
) {
    override fun toString() = "CanonicalReplyVoiceReview(redacted)"
}

internal data class CanonicalScheduledInboxRead(
    val refreshedStatus: CanonicalInboxSyncStatus? = null,
    val busy: Boolean = false,
    val problem: LocalizedText? = null,
    val markedRead: Set<String> = emptySet(),
    val observedStatus: CanonicalInboxSyncStatus? = null
) {
    val status: CanonicalInboxSyncStatus?
        get() {
            val refreshed = refreshedStatus ?: return null
            val observed = observedStatus ?: return refreshed
            val localConsent = observed.consent ?: return refreshed
            val refreshedConsent = refreshed.consent ?: return observed
            val newest = if (refreshedConsent.checkpoint.revision > localConsent.checkpoint.revision) refreshed else observed
            val newestSubscription = if ((refreshedConsent.subscription?.consentRevision ?: 0) >
                (localConsent.subscription?.consentRevision ?: 0)
            ) refreshedConsent.subscription else localConsent.subscription
            val consent = checkNotNull(newest.consent)
            return if (consent.subscription == newestSubscription) newest
            else newest.copy(consent = ScheduledInboxConsent(consent.checkpoint, newestSubscription))
        }

    val unreadCount get() = status?.unread ?: 0
    override fun toString() = "CanonicalScheduledInboxRead(redacted)"
}

internal object ChatInUse : LocalizedText {
    override val en = "Hermes couldn’t take over this chat. Save any draft and close the chat on the other device, then reconnect here. Keep the chat history."
    override val zh = "Hermes 无法接管此对话。请保存草稿，在另一台设备上关闭此对话，然后在这里重新连接。请保留对话记录。"
    override val pin = "Hermes wúfǎ jiēguǎn cǐ duìhuà. Qǐng bǎocún cǎogǎo, zài lìng yī tái shèbèi shàng guānbì cǐ duìhuà, ránhòu zài zhèlǐ chóngxīn liánjiē. Qǐng bǎoliú duìhuà jìlù."
}

internal data class CanonicalViewerState(
    val phase:CanonicalViewerPhase=CanonicalViewerPhase.Closed,
    val scope:CanonicalSessionScope=CanonicalSessionScope.Live,
    val inventory:CanonicalSessionInventory?=null,val review:CanonicalViewerReview?=null,
    val inventoryUnread: Map<String, Int> = emptyMap(),
    val title:String="",val sessionId:String="",val receiptKey:String="",
    val cursor:CanonicalReplayCursor?=null,val observed:Long=0,
    val lastSyncedAt: Long? = null,
    val activities:List<CanonicalActivity> = emptyList(),val heartbeatAt:Long?=null,val error:LocalizedText?=null,
    val workspace:CanonicalWorkspaceDirectory?=null,val workspaceObservedAt:Long?=null,
    val workspaceSnapshot:CanonicalSessionSnapshot?=null,val workspaceChanging:Boolean=false,val workspaceNotice:Words?=null,
    val hermesContext: HermesContextRead? = null,
    val transcript: CanonicalTranscriptRead = CanonicalTranscriptRead(),
    val scheduledInbox: CanonicalScheduledInboxRead? = null,
    val projectFiles: CanonicalProjectFiles? = null, val projectReading: Boolean = false,
    val verifiedWorkspace: VerifiedWorkerWorkspace? = null,
    val browserTimeline: ObservedBrowserTimeline? = null,
    val browserReview: BrowserReview? = null,
    val browserDecisionId: String? = null,
    val browserDecision: BrowserDecisionFeedback? = null,
    val browserControlFeedback: BrowserDecisionFeedback? = null
) {
    val busy get()=phase in setOf(CanonicalViewerPhase.Loading,CanonicalViewerPhase.Opening)
    override fun toString()="CanonicalViewerState("+phase+")"
}

/** Foreground viewer only. Never retries adoption/work or turns observations into execution status. */
internal class CanonicalViewerController(
    private val scope:CoroutineScope,
    private val repository:CanonicalViewerRepository,
    private val context:()->CanonicalViewerAccess?,
    private val guard:(Any,Boolean)->Unit,
    private val now:()->Long=System::currentTimeMillis,
    private val heartbeatDelay:Long=15_000,
    private val heartbeatDeadline:Long=20_000,
    private val alertApproval: (CanonicalFeedOwner, SharedApproval) -> Unit = { _, _ -> },
    private val managementGrantRevision: StateFlow<Long>? = null,
    decisions: SharedDecisionStore? = null,
    private val browserElapsed: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    withdrawApproval: (CanonicalFeedOwner, ApprovalAlertKey) -> Unit = { _, _ -> }
) {
    val state=MutableStateFlow(CanonicalViewerState())
    val sharedChat = SharedChatController(scope, guard, decisions = decisions, withdrawApproval = withdrawApproval, decisionFresh = {
        val viewer = state.value
        val beat = viewer.heartbeatAt
        viewer.phase == CanonicalViewerPhase.Following && !viewer.workspaceChanging &&
            beat != null && now() - beat in 0L until MessengerWaitMs
    })
    private var continuing = false
    private var approvalNotice: CanonicalApprovalNotice? = null
    @Volatile private var generation=0L
    private var task:Job?=null
    private var workspaceTask:Job?=null
    private var contextTask: Job? = null
    private var transcriptTask: Job? = null
    private var transcriptRefreshQueued = false
    private var scheduledInboxTask: Job? = null
    private var scheduledInboxStatusTask: Job? = null
    private var inventoryUnreadTask: Job? = null
    private var projectTask: Job? = null
    private var projectReadGeneration = 0L
    @Volatile private var connection:CanonicalViewerLink?=null
    private var acceptedContext:CanonicalViewerAccess?=null
    private fun current(id:Long,access:CanonicalViewerAccess) = id==generation && access.same(context())
    private fun requireCurrent(id:Long,access:CanonicalViewerAccess) {
        if(!current(id,access)) {
            if(id==generation) {close();state.value=state.value.copy(error=Words.ManagementReviewChanged)}
            throw CancellationException("Viewer scope changed.")
        }
    }
    private fun error(error:Throwable):LocalizedText=when(error) {
        is CanonicalReviewChanged,is CanonicalReconnectRefused,is CanonicalScopeChanged,is CanonicalApprovalUsed->Words.ManagementReviewChanged
        is CanonicalProfileTransportUnavailable->Words.ViewerProfileTransportUnavailable
        is CanonicalNotSupported->Words.ViewerUnsupported
        is ManagementOutcomePending->Words.ManagementOutcomePending
        is CanonicalOpenInUse->ChatInUse
        is CanonicalAdoptionAcknowledged->Words.ViewerAdoptionKnown
        is HermesHttpException->if(error.code==401) Words.ManagementExpired else Words.ViewerHeld
        else->Words.ViewerHeld
    }
    private fun launch(id:Long,access:CanonicalViewerAccess,block:suspend ()->Unit) {
        val owner=Any();guard(owner,true)
        task=scope.launch {
            try {requireCurrent(id,access);block()}
            catch(e:CancellationException) {throw e}
            catch(e:Exception) {
                if (current(id, access)) {
                    if (e !is GatewayUnavailable) sharedChat.discardRetainedActivity()
                    state.value = state.value.copy(phase = CanonicalViewerPhase.Held, review = null, error = error(e))
                }
            }
        }.also {it.invokeOnCompletion {guard(owner,false)}}
    }
    fun load(selected:CanonicalSessionScope)=load(selected,null)
    internal fun loadSelection(selection: CanonicalViewerSelection, continueChat: Boolean = false) =
        load(if (selection.approval != null) CanonicalSessionScope.Live else CanonicalSessionScope.Stored, selection, continueChat)
    internal fun reconnect(selection: CanonicalViewerSelection) {
        if (selection.approval == null) load(CanonicalSessionScope.Stored, selection, continueChat = true, reconnecting = true)
    }

    private fun load(
        selected: CanonicalSessionScope, selection: CanonicalViewerSelection?, continueChat: Boolean = false,
        reconnecting: Boolean = false
    ) {
        if(state.value.busy || state.value.phase==CanonicalViewerPhase.Following) return
        val access = context()
        val matchingSelection = selection == null || access != null && selection.target == access.target &&
            selection.home == access.home && selection.contextGeneration == access.generation
        close(retainActivity = reconnecting && matchingSelection && access != null)
        if (access == null) {
            state.value = CanonicalViewerState(error = Words.ManagementVerify)
            return
        }
        if (!matchingSelection) {
            state.value=CanonicalViewerState(error=Words.ManagementReviewChanged);return
        }
        val notice = selection?.approval
        if (notice != null && (!continueChat || notice.binding.target != access.target ||
                notice.binding.homeId != access.home || notice.session.sessionId != selection.sessionId ||
                !notice.request.reviewable)) {
            state.value = CanonicalViewerState(error = Words.ManagementReviewChanged)
            return
        }
        val id=generation;acceptedContext=access;continuing=continueChat
        approvalNotice = notice
        state.value=CanonicalViewerState(phase=CanonicalViewerPhase.Loading,scope=selected)
        launch(id,access) {
            val first = if (selection != null && selected == CanonicalSessionScope.Stored) {
                repository.prepareStoredSelection(access.target, access.home, access.api, access.tokens, selection.sessionId)
            } else repository.prepare(access.target, access.home, access.api, access.tokens, selected)
            requireCurrent(id, access)
            val inventory = if (continueChat && selection != null && selected == CanonicalSessionScope.Stored &&
                first.rows.none { it.sessionId == selection.sessionId }) {
                // Some owners expose recent CLI sessions only in the Live inventory.
                val live = repository.prepare(access.target, access.home, access.api, access.tokens, CanonicalSessionScope.Live)
                requireCurrent(id, access)
                if (!first.binding.sameAuthority(live.binding)) throw CanonicalReviewChanged()
                live
            } else first
            if (notice != null && !notice.matches(inventory)) throw CanonicalReviewChanged()
            state.value=state.value.copy(phase=CanonicalViewerPhase.Inventory,scope=inventory.scope,inventory=inventory)
            if (selection == null) observeInventoryUnread(id, access, inventory)
            if(selection!=null) {
                if (inventory.rows.any { it.sessionId == selection.sessionId }) {
                    review(selection.sessionId)
                } else {
                    val problem = when {
                        first.mayHaveUnsearchedRows || inventory.mayHaveUnsearchedRows -> Words.StoredSelectionLimited
                        continuing -> Words.SharedChatUnavailable
                        else -> Words.ProjectConversationNotListed
                    }
                    state.value = state.value.copy(error = problem)
                }
            }
        }
    }
    private fun observeInventoryUnread(id: Long, access: CanonicalViewerAccess, inventory: CanonicalSessionInventory) {
        val grants = managementGrantRevision ?: flowOf(access.generation)
        val expiry = access.tokens.expiresAt.coerceIn(0L, Long.MAX_VALUE / 1000) * 1000
        fun isInventory(state: CanonicalViewerState) =
            id == generation && state.inventory === inventory && state.phase == CanonicalViewerPhase.Inventory
        inventoryUnreadTask = scope.launch {
            try {
                withTimeoutOrNull((expiry - now().coerceAtLeast(0L)).coerceAtLeast(0L)) {
                    repository.observeInventoryUnread(inventory)
                        .combine(grants) { counts, revision -> counts.takeIf { revision == access.generation } }
                        .takeWhile { it != null && current(id, access) && isInventory(state.value) }
                        .collect { counts ->
                            state.update { if (isInventory(it)) it.copy(inventoryUnread = counts.orEmpty()) else it }
                        }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // The verified inventory remains usable if its local unread counts are unavailable.
            } finally {
                state.update { if (isInventory(it)) it.copy(inventoryUnread = emptyMap()) else it }
            }
        }
    }

    fun review(sessionId:String) {
        val value=state.value;val access=acceptedContext ?: return
        if(value.phase!=CanonicalViewerPhase.Inventory || !access.same(context())) return
        val inventory=value.inventory ?: return
        if (approvalNotice?.session?.sessionId?.let { it != sessionId } == true) return
        val approval=try {inventory.review(sessionId)} catch(_:CanonicalReviewChanged) {
            state.value=value.copy(review=null,error=Words.ManagementReviewChanged);return
        }
        state.value=value.copy(review=CanonicalViewerReview(approval,generation),error=null)
    }
    fun cancelReview() {state.value=state.value.copy(review=null)}
    fun reviewCurrent(review:CanonicalViewerReview) = state.value.review===review && review.generation==generation &&
        acceptedContext?.same(context())==true && state.value.phase==CanonicalViewerPhase.Inventory
    fun approve(review: CanonicalViewerReview, fresh: Boolean, reconnect: MessengerResume? = null) {
        if(!reviewCurrent(review)) return
        val access=checkNotNull(acceptedContext);val id=generation
        val notice = approvalNotice
        if (fresh) sharedChat.discardRetainedActivity()
        // Remove this one-use UI approval before launching any asynchronous work.
        inventoryUnreadTask?.cancel()
        inventoryUnreadTask = null
        state.value=state.value.copy(phase=CanonicalViewerPhase.Opening,review=null,title=review.approval.row.title,
            sessionId=review.approval.row.sessionId,error=null,inventoryUnread=emptyMap())
        launch(id,access) {
            val previous=if(fresh || notice != null) null else repository.lastApplied(access.target,access.home,review.approval.row.sessionId)
            requireCurrent(id,access)
            val approval = if (reconnect == null) review.approval else {
                // A missing checkpoint cannot turn an automatic recovery into a fresh opening.
                if (!continuing || notice != null || fresh || previous == null ||
                    !reconnect.matches(review.approval)) throw CanonicalReviewChanged()
                review.approval.forLiveReconnect()
            }
            var link:CanonicalViewerLink?=null
            var reconnectable = false
            try {
                val attached=repository.adopt(approval,access.api,access.tokens,previous,requireHeartbeat=true)
                link=attached
                requireCurrent(id,access)
                connection=attached
                state.value=state.value.copy(receiptKey=attached.receipt.key,sessionId=attached.attachment.snapshot.owner.sessionId,
                    workspace=attached.attachment.snapshot.workspace,workspaceObservedAt=now(),workspaceSnapshot=attached.attachment.snapshot)
                beat(attached)
                requireCurrent(id,access)
                if (continuing) sharedChat.attach(attached, notice) { current(id, access) && connection === attached }
                apply(id,access,attached,attached.attachment.initial)
                state.value=state.value.copy(phase=CanonicalViewerPhase.Following,heartbeatAt=now())
                if (continuing) sharedChat.start()
                if (continuing && notice == null) {
                    readTranscript()
                    if (attached.scheduledInboxAvailable) {
                        state.update { it.copy(scheduledInbox = CanonicalScheduledInboxRead()) }
                        observeScheduledInboxStatus(id, access, attached)
                        refreshScheduledInbox()
                    }
                }
                coroutineScope {
                    launch {
                        while(isActive) {
                            delay(heartbeatDelay)
                            requireCurrent(id,access)
                            // The native socket serializes RPCs. Do not start a heartbeat timeout
                            // while a bounded worker read is already checking that same scope.
                            if (projectTask?.isActive == true || sharedChat.activityReadInFlight ||
                                sharedChat.state.value.let { it.busy || it.checking }) continue
                            beat(attached)
                            requireCurrent(id,access)
                            state.value=state.value.copy(heartbeatAt=now())
                            if (continuing && approvalNotice == null) sharedChat.refreshActivityAfterHeartbeat()
                        }
                    }
                    if (continuing && notice == null && attached.browserTimelineAvailable) {
                        launch { followBrowserTimeline(id, access, attached) }
                    }
                    attached.observations().collect {delivery->apply(id,access,attached,delivery)}
                    throw GatewayUnavailable()
                }
            } catch (error: Exception) {
                reconnectable = error is GatewayUnavailable
                throw error
            } finally {
                val attachedHere = connection === link
                if (attachedHere) {
                    connection = null
                    // Discard the live offer and its image before socket cleanup can block or fail.
                    disconnectBrowser(id, null)
                }
                try {
                    link?.close()
                } finally {
                    if (attachedHere && id == generation && connection == null) {
                        sharedChat.hold(retainActivity = reconnectable && current(id, access))
                        stopTranscriptRead()
                        stopScheduledInbox()
                        clearContextRead()
                        clearProjectRead()
                    }
                }
            }
        }
    }
    private fun disconnectBrowser(id: Long, expected: CanonicalViewerLink?) {
        state.update {
            if (id != generation || connection !== expected) it
            else it.copy(browserTimeline = it.browserTimeline?.copy(connected = false), browserReview = null)
        }
    }

    private suspend fun followBrowserTimeline(id: Long, access: CanonicalViewerAccess, link: CanonicalViewerLink) {
        val owner = link.attachment.snapshot.owner
        var last: BrowserTimeline? = null
        var readReviews = true
        while (current(id, access) && connection === link) {
            val timeline = try {
                link.readBrowserTimeline(last)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                disconnectBrowser(id, link)
                return
            }
            requireCurrent(id, access)
            if (connection !== link) return
            if (timeline != null) {
                last = timeline
                val observed = ObservedBrowserTimeline(owner, timeline, browserElapsed())
                val review = if (!readReviews || !observed.writable(observed.readAt) ||
                    timeline.latest?.step != BrowserStep.Review) null else try {
                    link.readBrowserReview(timeline)
                } catch (_: CanonicalNotSupported) {
                    readReviews = false
                    null
                }
                requireCurrent(id, access)
                if (connection !== link) return
                state.update {
                    if (observed.sameBoundary(it.browserTimeline)) {
                        // A pending Allow disappears from the inbox before the second, same-socket seal.
                        // Keep its exact identity until the write finishes. The UI hides submitted offers.
                        val pending = timeline.lease != null && it.browserDecision == BrowserDecisionFeedback.Sending
                        it.copy(browserTimeline = observed, browserReview = if (pending && review == null) it.browserReview else review)
                    } else it.copy(browserTimeline = observed, browserReview = review,
                        browserDecisionId = null, browserDecision = null, browserControlFeedback = null)
                }
                if (timeline.latest?.step?.finished == true) return
            }
            delay(if (timeline?.lease != null) 1_000L else 2_000L)
        }
    }

    fun acquireBrowserControl(observed: ObservedBrowserTimeline, foregroundUnlocked: () -> Boolean) {
        if (!observed.claimable(browserElapsed())) return
        requestBrowserControl(observed, foregroundUnlocked, { it.claimable(browserElapsed()) }) { link, permitted ->
            link.acquireBrowserControl(observed.timeline, permitted)
        }
    }

    // Only the local socket preflight can establish that the request was never sent.
    private class PhoneStepNotSent : Exception()

    fun proposeBrowserStep(observed: ObservedBrowserTimeline, foregroundUnlocked: () -> Boolean) {
        if (!observed.canPropose(browserElapsed())) return
        requestBrowserControl(observed, foregroundUnlocked, { it.canPropose(browserElapsed()) }) { link, permitted ->
            link.proposeBrowserStep(observed.timeline) {
                if (!permitted()) throw PhoneStepNotSent()
                true
            }
        }
    }

    fun controlBrowser(observed: ObservedBrowserTimeline, command: BrowserControl, foregroundUnlocked: () -> Boolean) {
        if (!observed.permits(command, browserElapsed())) return
        requestBrowserControl(observed, foregroundUnlocked, { it.permits(command, browserElapsed()) }) { link, permitted ->
            link.controlBrowser(observed.timeline, command, permitted)
        }
    }

    private fun requestBrowserControl(
        observed: ObservedBrowserTimeline, foregroundUnlocked: () -> Boolean,
        available: (ObservedBrowserTimeline) -> Boolean,
        request: suspend (CanonicalViewerLink, () -> Boolean) -> Boolean
    ) {
        val id = generation
        val access = acceptedContext ?: return
        val link = connection ?: return
        fun permitted(): Boolean {
            val view = state.value
            val latest = view.browserTimeline ?: return false
            return current(id, access) && connection === link && view.phase == CanonicalViewerPhase.Following &&
                observed.sameBoundary(latest) && available(latest) &&
                observed.owner == link.attachment.snapshot.owner && foregroundUnlocked()
        }
        if (!permitted()) return
        val before = state.value
        if (before.browserControlFeedback != null || !observed.sameBoundary(before.browserTimeline) ||
            !state.compareAndSet(before, before.copy(browserControlFeedback = BrowserDecisionFeedback.Sending))) return
        scope.launch {
            val result = try {
                if (request(link, ::permitted)) BrowserDecisionFeedback.Recorded
                else BrowserDecisionFeedback.Refused
            } catch (_: PhoneStepNotSent) {
                // A fresh tap is possible after unlock while the original verified page is still current.
                null
            } catch (error: CancellationException) {
                throw error
            } catch (_: CanonicalReviewChanged) {
                BrowserDecisionFeedback.Refused
            } catch (_: Exception) {
                BrowserDecisionFeedback.Unknown
            }
            // Acknowledgement alone never grants control or establishes a terminal browser result.
            if (current(id, access) && connection === link) state.update {
                if (observed.sameBoundary(it.browserTimeline)) it.copy(browserControlFeedback = result) else it
            }
        }
    }

    fun decideBrowserReview(review: BrowserReview, choice: BrowserReviewChoice, foregroundUnlocked: () -> Boolean) {
        val id = generation
        val access = acceptedContext ?: return
        val link = connection ?: return
        fun permitted(): Boolean {
            val view = state.value
            val observed = view.browserTimeline ?: return false
            return current(id, access) && connection === link && view.phase == CanonicalViewerPhase.Following &&
                view.browserControlFeedback == null && observed.writable(browserElapsed()) &&
                review.matches(observed.owner, observed.timeline) && foregroundUnlocked()
        }

        val before = state.value
        if (!permitted() || !review.same(before.browserReview) || before.browserDecisionId == review.id ||
            !review.fresh(browserElapsed())) return
        if (!state.compareAndSet(before, before.copy(browserDecisionId = review.id,
                browserDecision = BrowserDecisionFeedback.Sending))) return
        scope.launch {
            val result = try {
                if (link.decideBrowserReview(review, choice) { permitted() && review.same(state.value.browserReview) }) {
                    BrowserDecisionFeedback.Recorded
                } else BrowserDecisionFeedback.Refused
            } catch (error: CancellationException) {
                throw error
            } catch (_: CanonicalReviewChanged) {
                BrowserDecisionFeedback.Refused
            } catch (_: Exception) {
                BrowserDecisionFeedback.Unknown
            }
            if (current(id, access) && state.value.browserDecisionId == review.id) {
                state.update { it.copy(browserDecision = result) }
            }
        }
    }

    private suspend fun beat(link:CanonicalViewerLink) {
        if(withTimeoutOrNull(heartbeatDeadline) {link.heartbeat();true}!=true) throw GatewayUnavailable()
    }
    private suspend fun apply(id:Long,access:CanonicalViewerAccess,link:CanonicalViewerLink,delivery:CanonicalFeedDelivery) {
        requireCurrent(id,access)
        if(delivery.status.phase!=CanonicalFeedPhase.Following) throw GatewayProtocolException()
        val before=state.value
        if(before.cursor?.let {it.epoch!=delivery.status.cursor.epoch || it.sequence>delivery.status.cursor.sequence}==true)
            throw GatewayProtocolException()
        if (continuing) {
            val previouslyPending = sharedChat.state.value.approvals
            sharedChat.apply(delivery.events)
            if (approvalNotice == null && before.phase == CanonicalViewerPhase.Following) {
                val owner = link.attachment.snapshot.owner
                sharedChat.state.value.approvals.filterNot(previouslyPending::contains).forEach { approval ->
                    alertApproval(owner, approval)
                }
            }
        }
        val activities=delivery.events.map(::activity)
        require(delivery.events.size.toLong()<=Long.MAX_VALUE-before.observed)
        // "Applied" means committed to this viewer's projection, not merely queued by the socket.
        state.update { it.copy(cursor=delivery.status.cursor, observed=before.observed+activities.size,
            activities=(before.activities+activities).takeLast(40)) }
        withContext(NonCancellable) {repository.recordApplied(link.receipt.key,link.attachment.snapshot.owner,delivery.status.cursor)}
        requireCurrent(id,access)
        state.update { it.copy(lastSyncedAt = now()) }
        if (continuing && approvalNotice == null && before.phase == CanonicalViewerPhase.Following &&
            delivery.events.any { it.type == "message.complete" } && !state.value.transcript.older &&
            state.value.transcript.problem != Words.ViewerTranscriptUnsupported) {
            if (state.value.transcript.reading) transcriptRefreshQueued = true else readTranscript()
        }
    }
    private fun activity(event:CanonicalFeedEvent):CanonicalActivity {
        val type=event.type
        val privateType=type.lowercase(Locale.ROOT).split('.').any {it=="reasoning" || it=="thinking"}
        val statusKind=(event.payload["kind"] as? JsonPrimitive)?.takeIf {it.isString}?.content?.lowercase(Locale.ROOT)
        if(privateType || (type=="status.update" && statusKind in setOf("reasoning","thinking")))
            return CanonicalActivity(event.sequence,Words.ViewerPrivateActivity,"")
        val replies=setOf("message.delta","message.interim","message.complete")
        val publicSubagents=setOf("subagent.spawn_requested","subagent.start","subagent.progress","subagent.tool","subagent.complete")
        val kind=when {
            type in replies->Words.ViewerReplyActivity
            type.startsWith("tool.")->Words.ViewerToolActivity
            type in publicSubagents->Words.ViewerSubagentActivity
            type.startsWith("approval.") || type.startsWith("clarify.")->Words.ViewerDecisionActivity
            else->Words.ViewerOtherActivity
        }
        // Only schema-reviewed public fields become previews. Unknown/private payloads still
        // apply their sequence, with no generic text/content/message fallback.
        val fields=when(type) {
            "message.delta","message.interim","message.complete","status.update"->listOf("text")
            "tool.start","tool.complete","tool.generating","tool.progress","tool.output_risk"->listOf("name","tool_name")
            "subagent.spawn_requested","subagent.start","subagent.progress","subagent.tool","subagent.complete"->listOf("summary","tool_name")
            else->emptyList()
        }
        val raw=fields.firstNotNullOfOrNull {key->
            (event.payload[key] as? JsonPrimitive)?.takeIf {it.isString}?.content?.takeIf {it.isNotBlank()}
        }.orEmpty()
        val clean=raw.filter {it=='\n' || it=='\t' || !it.isISOControl()}
        val end=clean.offsetByCodePoints(0,minOf(512,clean.codePointCount(0,clean.length)))
        return CanonicalActivity(event.sequence,kind,clean.substring(0,end),end<clean.length)
    }
    /** A completed receipt can arrive while a pre-completion GET is still in flight. Coalesce one fresh read. */
    fun refreshMessengerReceipt(selection: CanonicalViewerSelection, admission: SharedAdmissionReference) {
        val access = acceptedContext ?: return
        val view = state.value
        if (!continuing || approvalNotice != null || view.phase != CanonicalViewerPhase.Following ||
            view.sessionId != selection.sessionId || access.target != selection.target || access.home != selection.home ||
            access.generation != selection.contextGeneration || !current(generation, access) ||
            sharedChat.state.value.terminalAdmission != admission || view.transcript.older ||
            view.transcript.problem == Words.ViewerTranscriptUnsupported) return
        if (view.transcript.reading) transcriptRefreshQueued = true else readTranscript()
    }

    fun readTranscript(older: Boolean = false) {
        val access = acceptedContext ?: return
        val link = connection ?: return
        val id = generation
        val view = state.value
        if (!continuing || approvalNotice != null || view.phase != CanonicalViewerPhase.Following ||
            view.transcript.reading || !current(id, access)) return
        val requested = if (older) view.transcript.page?.nextCursor ?: return else null
        state.update { it.copy(transcript = it.transcript.copy(reading = true, problem = null, returnedToLatest = false)) }
        transcriptTask = scope.launch {
            var cursor = requested
            try {
                do {
                    transcriptRefreshQueued = false
                    val page = repository.readTranscript(link.attachment.snapshot.owner, access.api, access.tokens, cursor)
                    currentCoroutineContext().ensureActive()
                    requireCurrent(id, access)
                    if (connection !== link) return@launch
                    val isOlder = cursor != null && !page.reset
                    val repeatLatest = transcriptRefreshQueued && !isOlder
                    state.update {
                        it.copy(
                            transcript = CanonicalTranscriptRead(
                                page = page, older = isOlder, reading = repeatLatest,
                                returnedToLatest = cursor != null && page.reset,
                                requestedCursor = cursor.takeIf { isOlder }
                            ),
                            scheduledInbox = it.scheduledInbox?.retainVisibleMarks(page)
                        )
                    }
                    cursor = null
                } while (repeatLatest)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                requireCurrent(id, access)
                if (connection !== link) return@launch
                val problem = when {
                    error is CanonicalNotSupported || (error is GatewayRpcException && error.code == -32601) ->
                        Words.ViewerTranscriptUnsupported
                    error is CanonicalScopeChanged || error is CanonicalReviewChanged -> Words.ManagementReviewChanged
                    error is HermesHttpException && error.code == 401 -> Words.ManagementExpired
                    else -> Words.ViewerTranscriptUnavailable
                }
                state.update {
                    val result = if (problem == Words.ManagementReviewChanged || problem == Words.ManagementExpired)
                        CanonicalTranscriptRead(problem = problem)
                    else it.transcript.copy(reading = false, problem = problem)
                    it.copy(transcript = result)
                }
            }
        }
    }

    fun reviewCompletionPlayback(offer: CanonicalCompletionMedia): CanonicalCompletionPlaybackRequest? {
        val access = acceptedContext ?: return null
        val link = connection ?: return null
        if (offer.isReplyVoice) return null
        return CanonicalCompletionPlaybackRequest(offer, access, link, generation, state.value.transcript.requestedCursor)
            .takeIf(::completionPlaybackCurrent)
    }

    fun completionPlaybackCurrent(request: CanonicalCompletionPlaybackRequest): Boolean =
        continuing && approvalNotice == null && completionStorageCurrent(request) && current(request.viewerGeneration, request.access)

    /** Reads the published viewer state and identity fences without consulting the main-thread access callback. */
    fun completionStorageCurrent(request: CanonicalCompletionPlaybackRequest): Boolean {
        val view = state.value
        val offer = request.offer
        return view.phase == CanonicalViewerPhase.Following &&
            request.viewerGeneration == generation && connection === request.link &&
            completionGrantRevisionCurrent(request.access.generation) &&
            request.link.attachment.snapshot.owner == offer.owner &&
            view.transcript.requestedCursor == request.transcriptCursor && view.transcript.page.exposesScheduledOffer(offer)
    }

    private fun CanonicalTranscriptPage?.exposesScheduledOffer(offer: CanonicalCompletionMedia): Boolean =
        this?.messages?.any { message ->
            message.deliveryId == offer.deliveryId && message.completionMedia.any {
                !it.isReplyVoice && it.owner == offer.owner && it.deliveryId == offer.deliveryId && it.id == offer.id &&
                    it.kind == offer.kind && it.sizeBytes == offer.sizeBytes && it.sha256 == offer.sha256
            }
        } == true

    suspend fun verifyRetainedCompletion(request: CanonicalCompletionPlaybackRequest) {
        if (!completionPlaybackCurrent(request)) throw CanonicalReviewChanged()
        val page = repository.readCompletionOffers(
            request.offer.owner, request.access.api, request.access.tokens, request.transcriptCursor
        )
        currentCoroutineContext().ensureActive()
        if (!completionPlaybackCurrent(request) || (request.transcriptCursor != null && page.reset) ||
            !page.exposesScheduledOffer(request.offer)
        ) throw CanonicalReviewChanged()
    }

    fun completionGrantRevisionCurrent(revision: Long): Boolean =
        (managementGrantRevision?.value ?: revision) == revision

    suspend fun awaitCompletionPlaybackInvalidation(request: CanonicalCompletionPlaybackRequest) {
        val grants = managementGrantRevision ?: flowOf(request.access.generation)
        combine(state, grants) { _, _ -> completionPlaybackCurrent(request) }.first { !it }
    }

    suspend fun loadCompletionPlayback(request: CanonicalCompletionPlaybackRequest): CanonicalVerifiedCompletionMedia {
        if (!completionPlaybackCurrent(request)) throw CanonicalReviewChanged()
        val media = repository.readCompletionMedia(request.offer, request.access.api, request.access.tokens)
        try {
            currentCoroutineContext().ensureActive()
            if (!completionPlaybackCurrent(request) || media.offer !== request.offer) throw CanonicalReviewChanged()
            return media
        } catch (error: Exception) {
            media.close()
            throw error
        }
    }

    fun reviewReplyVoice(): CanonicalReplyVoiceReview? {
        val access = acceptedContext ?: return null
        val link = connection ?: return null
        val activity = sharedChat.state.value.activity ?: return null
        return CanonicalReplyVoiceReview(activity.admission, link.attachment.snapshot.owner, access, link, generation)
            .takeIf(::replyVoiceCurrent)
    }

    fun replyVoiceCurrent(review: CanonicalReplyVoiceReview): Boolean =
        continuing && approvalNotice == null && replyVoiceStorageCurrent(review) &&
            current(review.viewerGeneration, review.access)

    /** Vault I/O uses the published attachment and grant without the UI access callback. */
    fun replyVoiceStorageCurrent(review: CanonicalReplyVoiceReview): Boolean {
        val chat = sharedChat.state.value
        val activity = chat.activity ?: return false
        return state.value.phase == CanonicalViewerPhase.Following && review.viewerGeneration == generation &&
            chat.available && !chat.busy && chat.pending == null &&
            activity.admission == review.admission && activity.status == SharedPromptStatus.Terminal &&
            activity.completedReply && !activity.unavailable && CanonicalReplyVoiceProtocol.supports(review.admission) &&
            connection === review.link && review.link.replyVoiceAvailable &&
            review.link.attachment.snapshot.owner == review.owner &&
            review.access.tokens.expiresAt > now() / 1_000 && completionGrantRevisionCurrent(review.access.generation)
    }

    suspend fun awaitReplyVoiceInvalidation(review: CanonicalReplyVoiceReview) {
        val grants = managementGrantRevision ?: flowOf(review.access.generation)
        combine(state, sharedChat.state, grants) { _, _, _ -> replyVoiceCurrent(review) }.first { !it }
    }

    suspend fun checkReplyVoice(review: CanonicalReplyVoiceReview, generate: Boolean): CanonicalReplyVoice {
        if (!replyVoiceCurrent(review)) throw CanonicalReviewChanged()
        val status = if (generate) review.link.requestReplyVoice(review.admission)
            else review.link.readReplyVoice(review.admission)
        currentCoroutineContext().ensureActive()
        if (!replyVoiceCurrent(review) || status.admission != review.admission ||
            status.offer?.let { it.owner != review.owner || it.replyVoiceAdmissionId != review.admission.id } == true
        ) throw CanonicalReviewChanged()
        return status
    }

    suspend fun verifyRetainedReplyVoice(review: CanonicalReplyVoiceReview, voice: CanonicalReplyVoice) {
        val offer = voice.offer ?: throw CanonicalReviewChanged()
        if (voice.admission != review.admission || offer.replyVoiceAdmissionId != review.admission.id ||
            offer.owner != review.owner
        ) throw CanonicalReviewChanged()
        val current = checkReplyVoice(review, generate = false).offer ?: throw CanonicalReviewChanged()
        if (current.replyVoiceAdmissionId != offer.replyVoiceAdmissionId || current.owner != offer.owner ||
            current.deliveryId != offer.deliveryId || current.id != offer.id || current.kind != offer.kind ||
            current.sizeBytes != offer.sizeBytes || current.sha256 != offer.sha256
        ) throw CanonicalReviewChanged()
    }

    suspend fun loadReplyVoice(review: CanonicalReplyVoiceReview, voice: CanonicalReplyVoice): CanonicalVerifiedCompletionMedia {
        val offer = voice.offer ?: throw CanonicalReviewChanged()
        if (!replyVoiceCurrent(review) || voice.admission != review.admission ||
            offer.replyVoiceAdmissionId != review.admission.id || offer.owner != review.owner
        ) throw CanonicalReviewChanged()
        val media = review.link.loadReplyVoice(offer)
        try {
            currentCoroutineContext().ensureActive()
            if (!replyVoiceCurrent(review) || media.offer !== offer) throw CanonicalReviewChanged()
            return media
        } catch (error: Exception) {
            media.close()
            throw error
        }
    }

    private fun stopTranscriptRead() {
        transcriptTask?.cancel()
        transcriptTask = null
        transcriptRefreshQueued = false
        state.update { it.copy(transcript = it.transcript.copy(reading = false)) }
    }

    private fun observeScheduledInboxStatus(id: Long, access: CanonicalViewerAccess, link: CanonicalViewerLink) {
        fun showStatus(status: CanonicalInboxSyncStatus?) {
            requireCurrent(id, access)
            if (connection !== link) return
            state.update {
                val inbox = it.scheduledInbox ?: return@update it
                val next = if (status == null && inbox.observedStatus != null) {
                    inbox.copy(refreshedStatus = null, observedStatus = null)
                } else inbox.copy(observedStatus = status)
                it.copy(scheduledInbox = next)
            }
        }
        scheduledInboxStatusTask = scope.launch {
            repository.observeScheduledInboxStatus(link.attachment.snapshot.owner)
                .catch { showStatus(null) }
                .collect { showStatus(it) }
        }
    }

    fun refreshScheduledInbox() {
        runScheduledInbox(ScheduledInboxWords.RefreshFailed) { owner, access, inbox ->
            inbox.copy(refreshedStatus = repository.syncScheduledInbox(owner, access.api, access.tokens))
        }
    }

    fun setScheduledInboxAlerts(enabled: Boolean) {
        runScheduledInbox(ScheduledInboxWords.ConsentFailed) { owner, _, inbox ->
            val status = inbox.status ?: return@runScheduledInbox inbox
            val consent = status.consent ?: return@runScheduledInbox inbox
            if (consent.enabled == enabled || (enabled && !status.caughtUp)) return@runScheduledInbox inbox
            inbox.copy(refreshedStatus = status.copy(consent = repository.setScheduledInboxAlerts(owner, consent, enabled)))
        }
    }

    fun markScheduledMessageRead(message: CanonicalTranscriptMessage) {
        val deliveryId = message.deliveryId ?: return
        val view = state.value
        val page = view.transcript.page ?: return
        val inbox = view.scheduledInbox ?: return
        if (message.role != TranscriptRole.Activity || view.transcript.reading ||
            inbox.status?.caughtUp != true || page.messages.none { it === message } ||
            deliveryId in inbox.markedRead
        ) return
        runScheduledInbox(ScheduledInboxWords.MarkFailed) { owner, access, inbox ->
            // A queued tap must still identify the card that is displayed when the write begins.
            if (state.value.transcript.page !== page || state.value.transcript.reading) return@runScheduledInbox inbox
            val unread = repository.markScheduledDeliverySeen(owner, message, access.api, access.tokens)
            inbox.copy(refreshedStatus = checkNotNull(inbox.status).copy(unread = unread),
                markedRead = inbox.markedRead + deliveryId)
        }
    }

    private fun runScheduledInbox(
        failure: ScheduledInboxWords,
        operation: suspend (CanonicalFeedOwner, CanonicalViewerAccess, CanonicalScheduledInboxRead) -> CanonicalScheduledInboxRead
    ) {
        val access = acceptedContext ?: return
        val link = connection ?: return
        val id = generation
        val view = state.value
        val inbox = view.scheduledInbox ?: return
        if (!continuing || approvalNotice != null || view.phase != CanonicalViewerPhase.Following ||
            !link.scheduledInboxAvailable || !current(id, access) || inbox.busy
        ) return
        val owner = link.attachment.snapshot.owner
        val working = inbox.copy(busy = true, problem = null)
        state.update { it.copy(scheduledInbox = working) }
        scheduledInboxTask = scope.launch {
            try {
                requireCurrent(id, access)
                if (connection !== link) return@launch
                val result = operation(owner, access, working)
                currentCoroutineContext().ensureActive()
                requireCurrent(id, access)
                if (connection === link) state.update {
                    // The background monitor may have advanced the inbox while this request was in flight.
                    val previous = it.scheduledInbox ?: return@update it
                    val updated = result.copy(busy = false, observedStatus = previous.observedStatus)
                    it.copy(scheduledInbox = updated.retainVisibleMarks(it.transcript.page))
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                requireCurrent(id, access)
                if (connection !== link) return@launch
                val problem: LocalizedText = when {
                    error is CanonicalScopeChanged -> Words.ManagementReviewChanged
                    error is CanonicalReviewChanged && failure == ScheduledInboxWords.RefreshFailed ->
                        Words.ManagementReviewChanged
                    error is HermesHttpException && error.code == 401 -> Words.ManagementExpired
                    else -> failure
                }
                val unsupported = error is CanonicalNotSupported || error is GatewayRpcException && error.code == -32601
                if (unsupported) scheduledInboxStatusTask?.cancel()
                state.update {
                    val previous = it.scheduledInbox ?: return@update it
                    val next = when {
                        unsupported -> null
                        problem != failure -> CanonicalScheduledInboxRead(problem = problem)
                        else -> previous.copy(busy = false, problem = problem)
                    }
                    it.copy(scheduledInbox = next)
                }
            }
        }
    }

    private fun CanonicalScheduledInboxRead.retainVisibleMarks(page: CanonicalTranscriptPage?): CanonicalScheduledInboxRead {
        if (markedRead.isEmpty()) return this
        return copy(markedRead = markedRead.intersect(page?.messages.orEmpty().mapNotNull { it.deliveryId }.toSet()))
    }

    private fun stopScheduledInbox() {
        scheduledInboxTask?.cancel()
        scheduledInboxTask = null
        scheduledInboxStatusTask?.cancel()
        scheduledInboxStatusTask = null
        state.update { it.copy(scheduledInbox = null) }
    }

    fun readContext() {
        val access = acceptedContext ?: return
        val link = connection ?: return
        val id = generation
        fun currentViewer() = current(id, access) && connection === link &&
            state.value.phase == CanonicalViewerPhase.Following && !state.value.workspaceChanging
        if (!currentViewer() || state.value.hermesContext == HermesContextRead.Loading) return
        state.update { it.copy(hermesContext = HermesContextRead.Loading) }
        contextTask = scope.launch {
            try {
                requireCurrent(id, access)
                val report = repository.readContext(link.attachment.snapshot.owner, access.api, access.tokens)
                currentCoroutineContext().ensureActive()
                requireCurrent(id, access)
                if (currentViewer()) state.update { it.copy(hermesContext = HermesContextRead.Report(report, now())) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                requireCurrent(id, access)
                if (currentViewer()) {
                    val message = when {
                        error is GatewayRpcException && error.code == -32601 -> Words.ViewerContextUnsupported
                        error is CanonicalNotSupported -> Words.ViewerContextUnsupported
                        error is CanonicalScopeChanged || error is CanonicalReviewChanged -> Words.ManagementReviewChanged
                        error is HermesHttpException && error.code == 401 -> Words.ManagementExpired
                        else -> Words.ViewerContextUnavailable
                    }
                    state.update { it.copy(hermesContext = HermesContextRead.Unavailable(message)) }
                }
            }
        }
    }

    private fun clearContextRead() {
        contextTask?.cancel()
        contextTask = null
        state.update { it.copy(hermesContext = null) }
    }

    fun reviewProjectFiles() {
        if (state.value.projectFiles != null) return
        readProjectFiles { link -> CanonicalProjectFiles.Review(link.describeWorker()) }
    }

    fun openProjectFiles(review: CanonicalProjectFiles.Review) {
        if (state.value.projectFiles !== review || review.project.instance == null) return
        readProjectFiles { link ->
            val binding = link.prepareWorker(review.project)
            ensureCurrentProjectRead()
            val root = link.listWorker(binding, null)
            CanonicalProjectFiles.Folder(binding, listOf(root))
        }
    }

    fun openProjectEntry(folder: CanonicalProjectFiles.Folder, entry: AttachedWorkerEntry) {
        if (state.value.projectFiles !== folder || folder.current.entries.none { it === entry }) return
        readProjectFiles { link ->
            if (entry.directory) {
                CanonicalProjectFiles.Folder(folder.binding, folder.pages + link.listWorker(folder.binding, entry))
            } else {
                CanonicalProjectFiles.Preview(folder, link.previewWorker(folder.binding, entry))
            }
        }
    }

    fun backInProjectFiles() {
        when (val view = state.value.projectFiles) {
            is CanonicalProjectFiles.Preview -> state.update { it.copy(projectFiles = view.folder) }
            is CanonicalProjectFiles.Folder -> {
                if (view.pages.size > 1) state.update {
                    it.copy(projectFiles = CanonicalProjectFiles.Folder(view.binding, view.pages.dropLast(1)))
                }
            }
            else -> Unit
        }
    }

    fun closeProjectFiles() {
        projectReadGeneration++
        state.update { it.copy(projectFiles = null) }
    }

    private fun readProjectFiles(block: suspend ProjectRead.(CanonicalViewerLink) -> CanonicalProjectFiles) {
        val link = connection ?: return
        val access = acceptedContext ?: return
        val viewer = generation
        if (!current(viewer, access) || state.value.phase != CanonicalViewerPhase.Following ||
            state.value.workspaceChanging || projectTask?.isActive == true) return
        val read = ++projectReadGeneration
        fun holdsScope() = read == projectReadGeneration && current(viewer, access) && connection === link &&
            state.value.phase == CanonicalViewerPhase.Following && !state.value.workspaceChanging
        state.update { it.copy(projectFiles = CanonicalProjectFiles.Loading, projectReading = true) }
        projectTask = scope.launch {
            val request = ProjectRead(::holdsScope)
            try {
                request.ensureCurrentProjectRead()
                val result = request.block(link)
                request.ensureCurrentProjectRead()
                state.update {
                    val verified = when {
                        result is CanonicalProjectFiles.Folder && result.pages.size == 1 && result.current.path.isEmpty() ->
                            VerifiedWorkerWorkspace(result.binding.project, now())
                        result is CanonicalProjectFiles.Review -> null
                        else -> it.verifiedWorkspace
                    }
                    it.copy(projectFiles = result, verifiedWorkspace = verified)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (holdsScope()) state.update {
                    it.copy(projectFiles = CanonicalProjectFiles.Unavailable(projectReadError(error)),
                        verifiedWorkspace = null)
                }
            } finally {
                if (generation == viewer && connection === link) state.update { it.copy(projectReading = false) }
            }
        }
    }

    private class ProjectRead(private val holdsScope: () -> Boolean) {
        fun ensureCurrentProjectRead() {
            if (!holdsScope()) throw CancellationException("Project browser closed.")
        }
    }

    private fun projectReadError(error: Exception): Words = when (error) {
        is CanonicalNotSupported -> Words.ViewerFilesUnsupported
        is CanonicalReviewChanged, is CanonicalScopeChanged -> Words.ManagementReviewChanged
        is HermesHttpException -> if (error.code == 401) Words.ManagementExpired else Words.ViewerFilesUnavailable
        is AttachedWorkerRefused -> when (error.code) {
            "DENIED" -> Words.ViewerFilesNotAttached
            "CHANGED" -> Words.ViewerFilesChanged
            "EXPIRED" -> Words.ViewerFilesExpired
            "TOO_LARGE" -> Words.ViewerFileTooLarge
            else -> Words.ViewerFilesUnavailable
        }
        else -> Words.ViewerFilesUnavailable
    }

    private fun clearProjectRead() {
        closeProjectFiles()
        projectTask?.cancel()
        projectTask = null
        state.update { it.copy(projectReading = false, verifiedWorkspace = null) }
    }

    fun workspaceCurrent(snapshot:CanonicalSessionSnapshot)=state.value.workspaceSnapshot===snapshot &&
        state.value.phase==CanonicalViewerPhase.Following && !state.value.workspaceChanging &&
        acceptedContext?.same(context())==true && projectTask?.isActive != true && CanonicalWorkspaceReview.eligible(snapshot)
    fun changeWorkspace(review:CanonicalWorkspaceReview) {
        if(!workspaceCurrent(review.expected)) return
        val access=checkNotNull(acceptedContext);val id=generation;val owner=Any()
        clearContextRead()
        closeProjectFiles()
        state.value=state.value.copy(workspaceChanging=true,workspaceNotice=null,verifiedWorkspace=null);guard(owner,true)
        workspaceTask=scope.launch {
            try {
                requireCurrent(id,access)
                repository.changeWorkspace(review,access.api,access.tokens)
                requireCurrent(id,access)
                // The old attachment is now stale. A fresh one needs a new explicit review.
                generation++
                disconnectBrowser(generation, connection)
                task?.cancel();task=null;connection?.close();connection=null;acceptedContext=null
                stopScheduledInbox()
                state.value=CanonicalViewerState(workspaceNotice=Words.WorkspaceAcknowledged)
            } catch(e:CancellationException) {throw e}
            catch(e:Exception) {
                if(current(id,access)) state.value=state.value.copy(workspaceChanging=false,
                    workspaceSnapshot=if(e is CanonicalWorkspaceAcknowledged) null else state.value.workspaceSnapshot,workspaceNotice=when(e) {
                        is CanonicalWorkspaceAcknowledged->Words.WorkspaceAcknowledged
                        is CanonicalReviewChanged,is CanonicalApprovalUsed,is CanonicalScopeChanged->Words.ManagementReviewChanged
                        is ManagementOutcomePending->Words.ManagementOutcomePending
                        is CanonicalWorkspaceRefused->when(e.refusal) {
                            CanonicalWorkspaceRefusal.Busy->Words.WorkspaceBusy
                            CanonicalWorkspaceRefusal.Compressing->Words.WorkspaceCompressing
                            CanonicalWorkspaceRefusal.Permission->Words.WorkspacePermission
                        }
                        else->Words.WorkspaceUncertain
                    })
            } finally {guard(owner,false)}
        }
    }
    fun suspendForReconnect() {
        if (state.value.phase == CanonicalViewerPhase.Closed) return
        close(retainActivity = continuing && approvalNotice == null && acceptedContext?.same(context()) == true)
    }

    fun close() = close(retainActivity = false)

    private fun close(retainActivity: Boolean) {
        generation++
        disconnectBrowser(generation, connection)
        continuing = false
        approvalNotice = null
        sharedChat.close(retainActivity)
        task?.cancel();task=null;workspaceTask?.cancel();workspaceTask=null;connection?.close();connection=null;acceptedContext=null
        stopTranscriptRead()
        stopScheduledInbox()
        inventoryUnreadTask?.cancel()
        inventoryUnreadTask = null
        clearContextRead()
        clearProjectRead()
        state.value=CanonicalViewerState()
    }
}
