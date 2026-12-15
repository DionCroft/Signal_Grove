package org.hermesmobile.app

import androidx.compose.foundation.lazy.LazyColumn
import androidx.room.Room

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.app.ActivityOptionsCompat
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import org.hermesmobile.app.ui.*
import org.hermesmobile.app.updates.UpdateWorkGuard
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Actual Compose consent/lifecycle/installation-guard wiring; no owner data or real backend. */
class CanonicalViewerUiTest {
    @get:Rule val compose=createComposeRule()
    @get:Rule val decisionFiles = org.junit.rules.TemporaryFolder(
        InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
    )
    private val target=ManagementTarget("c".repeat(64),"https://hermes.test/dashboard/","default","fixture · owner")
    private val profile="/fixture/viewer-home"
    private val home=checkNotNull(PluginHome.project(JsonPrimitive(profile))).identity()
    private val binding=CanonicalRuntimeBinding(target,home,profile,"fixture-runtime",3)
    private val owner=CanonicalFeedOwner(target,home,profile,"fixture-runtime","fixture-history",3)
    private val cursor=CanonicalReplayCursor("fixture-ring",0)
    private val tokens=ManagementTokens("native-viewer-test-access","native-viewer-test-refresh","fixture","owner",4102444800)
    private fun inventory(scope:CanonicalSessionScope, authority:CanonicalRuntimeBinding=binding)=CanonicalSessionInventory(authority,
        listOf(CanonicalStoredSession("fixture-history","fixture-history","fixture-history","Fixture conversation","cli",null,2,1.0,false,"fingerprint")),scope)
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val guard=UpdateWorkGuard()
    private data class WorkspaceActionStyle(val shape:androidx.compose.ui.graphics.Shape,val density:Density,val direction:androidx.compose.ui.unit.LayoutDirection)
    private var workspaceActionStyle:WorkspaceActionStyle?=null
    private val lifecycleOwner=object:LifecycleOwner {
        val registry=LifecycleRegistry(this)
        override val lifecycle:Lifecycle get()=registry
    }
    private var sharedMode = false
    private var journalMode = false
    private var journalV2 = false
    private var settledActivityOnReconnect = false
    private var latestActivityReads = 0
    private var waitingActivityMode = false
    private var waitingActivityReads = 0
    private var waitingSettled = false
    private var waitingAcceptedAt = 1_700_000_000_000L
    private var waitingDuration = 500L
    private var claimedHealth: SharedAdmissionHealth? = null
    private val v2Admission = SharedAdmissionReference("observed-v2-admission", 8)
    private val replyVoiceAdmission = SharedAdmissionReference("a".repeat(32), 9)
    private val v2ToolsReturn = CompletableDeferred<Unit>()
    private val journalReads = mutableListOf<Pair<SharedAdmissionReference, Long>>()
    private var scheduledInbox: CanonicalInboxDao? = null
    private val prompt = SharedChatPending("fixture-submission", "fixture-admission", 1)
    private val sent = mutableListOf<String>()
    private var beforeLocalClaim: CompletableDeferred<Unit>? = null
    private var beforeServerReceipt: CompletableDeferred<Unit>? = null
    private val decisions = mutableListOf<Pair<String, String>>()

    private fun v2PendingRows() = buildJsonArray {
        add(buildJsonObject {
            put("admission_id", v2Admission.id)
            put("sequence", v2Admission.sequence)
            put("status", "started")
            put("steering", false)
            put("outcome", JsonNull)
            put("execution_generation", 3)
            put("authority_epoch", owner.authorityEpoch)
            put("ref", buildJsonObject { put("profile_id", owner.profileId); put("session_id", owner.sessionId) })
        })
    }

    private fun v2ToolEvent(sequence: Long, kind: SharedAdmissionEventKind, tool: SharedAdmissionTool) =
        SharedAdmissionEvent(sequence, kind, 1_700_000_000_000L + sequence,
            SharedAdmissionExecution(3, 3),
            SharedAdmissionToolStep(if (tool == SharedAdmissionTool.ReadFile) "a".repeat(32) else "b".repeat(32),
                "visible-tool-$sequence", tool))

    private inner class Link(
        private val discoverV2: Boolean = false,
        override val latestAdmissionActivityAvailable: Boolean = false,
        override val replyVoiceAvailable: Boolean = false,
        private val replyVoiceBytes: ByteArray? = null
    ):CanonicalViewerLink {
        val replyVoiceOperations = CopyOnWriteArrayList<String>()
        var replyVoiceDeliveryId = "b".repeat(64)
        var verifiedReplyVoice: CanonicalVerifiedCompletionMedia? = null
            private set
        private var replyVoiceRequested = false
        private val latestAdmission get() = if (replyVoiceAvailable) replyVoiceAdmission else v2Admission

        override val sharedChatAvailable get() = sharedMode
        override val latestWaitingActivityAvailable get() = waitingActivityMode
        override val admissionHealthAvailable get() = claimedHealth != null
        override suspend fun readAdmissionHealth(
            admission: SharedAdmissionReference, claim: SharedAdmissionExecution
        ): SharedAdmissionHealth? {
            assertEquals(v2Admission, admission)
            assertEquals(SharedAdmissionExecution(3, 3), claim)
            return claimedHealth
        }
        override val admissionActivityVersion get() = when {
            journalV2 || latestAdmissionActivityAvailable || waitingActivityMode -> SharedAdmissionActivityVersion.V2
            journalMode -> SharedAdmissionActivityVersion.V1
            else -> null
        }
        override suspend fun readLatestWaitingActivity(): SharedAdmissionReference {
            check(waitingActivityMode)
            waitingActivityReads++
            return v2Admission
        }

        override suspend fun readLatestAdmissionActivity(): SharedAdmissionReference {
            check(latestAdmissionActivityAvailable)
            latestActivityReads++
            return latestAdmission
        }

        override suspend fun readReplyVoice(admission: SharedAdmissionReference): CanonicalReplyVoice {
            assertTrue(replyVoiceAvailable)
            assertEquals(replyVoiceAdmission, admission)
            replyVoiceOperations += CanonicalReplyVoiceProtocol.Status
            val status = if (replyVoiceRequested) CanonicalReplyVoiceStatus.Ready else CanonicalReplyVoiceStatus.Absent
            return CanonicalReplyVoiceProtocol.parse(owner, admission, buildJsonObject {
                put("ref", buildJsonObject {
                    put("session_id", owner.sessionId)
                    put("profile_id", owner.profileId)
                })
                put("admission_id", admission.id)
                put("sequence", status.sequence)
                put("status", status.wire)
                put("delivery", if (status == CanonicalReplyVoiceStatus.Ready) buildJsonObject {
                    put("kind", "reply_voice")
                    put("id", replyVoiceDeliveryId)
                    put("attachment", buildJsonObject {
                        put("kind", "audio")
                        put("id", "c".repeat(64))
                        put("mime_type", "audio/wav")
                        put("size_bytes", replyVoiceBytes?.size ?: 48)
                        put("sha256", replyVoiceBytes?.let { fixtureMediaDigest(it) } ?: "d".repeat(64))
                    })
                } else JsonNull)
            })
        }

        override suspend fun requestReplyVoice(admission: SharedAdmissionReference): CanonicalReplyVoice {
            assertTrue(replyVoiceAvailable)
            assertEquals(replyVoiceAdmission, admission)
            assertFalse(replyVoiceRequested)
            replyVoiceOperations += CanonicalReplyVoiceProtocol.Request
            replyVoiceRequested = true
            // The server accepted the request before the response became unavailable.
            throw GatewayUnavailable()
        }

        override suspend fun loadReplyVoice(offer: CanonicalCompletionMedia): CanonicalVerifiedCompletionMedia {
            assertEquals(owner, offer.owner)
            assertEquals(replyVoiceAdmission.id, offer.replyVoiceAdmissionId)
            assertEquals(replyVoiceDeliveryId, offer.deliveryId)
            replyVoiceOperations += CanonicalReplyVoiceProtocol.Read
            return fixtureVerifiedMedia(offer, checkNotNull(replyVoiceBytes)).also { verifiedReplyVoice = it }
        }

        override suspend fun readAdmissionActivity(admission: SharedAdmissionReference, after: Long): SharedAdmissionActivity {
            if (waitingActivityMode) {
                assertEquals(v2Admission, admission)
                journalReads += admission to after
                val accepted = SharedAdmissionEvent(128, SharedAdmissionEventKind.Admitted, waitingAcceptedAt,
                    SharedAdmissionExecution(3, null))
                val execution = SharedAdmissionExecution(3, 3)
                val events = if (waitingSettled) listOf(
                    accepted,
                    SharedAdmissionEvent(256, SharedAdmissionEventKind.Claimed, waitingAcceptedAt + 1, execution),
                    v2ToolEvent(257, SharedAdmissionEventKind.ToolStarted, SharedAdmissionTool.ReadFile)
                        .copy(recordedAtMs = waitingAcceptedAt + 2),
                    v2ToolEvent(258, SharedAdmissionEventKind.ToolCompleted, SharedAdmissionTool.ReadFile)
                        .copy(recordedAtMs = waitingAcceptedAt + 3),
                    SharedAdmissionEvent(384, SharedAdmissionEventKind.Terminal, waitingAcceptedAt + waitingDuration, execution)
                ) else if (claimedHealth != null) listOf(accepted,
                    SharedAdmissionEvent(256, SharedAdmissionEventKind.Claimed, waitingAcceptedAt + 1, execution))
                else listOf(accepted)
                val status = when {
                    waitingSettled -> SharedPromptStatus.Terminal
                    claimedHealth != null -> SharedPromptStatus.Started
                    else -> SharedPromptStatus.Queued
                }
                return SharedAdmissionActivity(status, events.filter { it.sequence > after },
                    SharedAdmissionActivityVersion.V2, execution.takeIf { status == SharedPromptStatus.Started })
            }
            if (latestAdmissionActivityAvailable) {
                assertEquals(latestAdmission, admission)
                assertEquals(0L, after)
                journalReads += admission to after
                val execution = SharedAdmissionExecution(3, 3)
                return SharedAdmissionActivity(SharedPromptStatus.Terminal, listOf(
                    SharedAdmissionEvent(256, SharedAdmissionEventKind.Claimed, 1_700_000_000_000L, execution),
                    v2ToolEvent(257, SharedAdmissionEventKind.ToolStarted, SharedAdmissionTool.ReadFile),
                    v2ToolEvent(258, SharedAdmissionEventKind.ToolCompleted, SharedAdmissionTool.ReadFile),
                    SharedAdmissionEvent(384, SharedAdmissionEventKind.Terminal, 1_700_000_000_500L, execution)
                ), SharedAdmissionActivityVersion.V2, completedReply = replyVoiceAvailable)
            }
            if (journalV2) {
                assertEquals(v2Admission, admission)
                journalReads += admission to after
                val version = SharedAdmissionActivityVersion.V2
                if (after == 0L) return SharedAdmissionActivity(SharedPromptStatus.Started, listOf(
                    SharedAdmissionEvent(256, SharedAdmissionEventKind.Claimed, 1_700_000_000_000L, SharedAdmissionExecution(3, 3)),
                    v2ToolEvent(257, SharedAdmissionEventKind.ToolStarted, SharedAdmissionTool.ReadFile),
                    v2ToolEvent(258, SharedAdmissionEventKind.ToolStarted, SharedAdmissionTool.SearchFiles)
                ), version)
                assertEquals(258L, after)
                if (!discoverV2) return SharedAdmissionActivity(SharedPromptStatus.Started, emptyList(), version)
                v2ToolsReturn.await()
                return SharedAdmissionActivity(SharedPromptStatus.Terminal, listOf(
                    v2ToolEvent(259, SharedAdmissionEventKind.ToolCompleted, SharedAdmissionTool.ReadFile),
                    v2ToolEvent(260, SharedAdmissionEventKind.ToolCompleted, SharedAdmissionTool.SearchFiles),
                    SharedAdmissionEvent(384, SharedAdmissionEventKind.Terminal, 1_700_000_000_500L, SharedAdmissionExecution(3, 3))
                ), version)
            }
            journalReads += admission to after
            val events = if (after == 0L) listOf(SharedAdmissionEvent(1, SharedAdmissionEventKind.Claimed, 1_700_000_000_000L))
                else emptyList()
            return SharedAdmissionActivity(SharedPromptStatus.Started, events)
        }
        override val scheduledInboxAvailable get() = scheduledInbox != null
        private val phonePrompt get() = if (journalV2)
            SharedChatPending(prompt.key, v2Admission.id, v2Admission.sequence) else prompt
        override suspend fun pendingPrompt() = phonePrompt.takeIf { sent.isNotEmpty() && !discoverV2 }
        override suspend fun sendPrompt(text: String, onClaimed: suspend () -> Unit): SharedPromptReceipt {
            beforeLocalClaim?.await()
            onClaimed()
            beforeServerReceipt?.await()
            sent += text
            val pending = phonePrompt
            return SharedPromptReceipt(checkNotNull(pending.admissionId), checkNotNull(pending.sequence), SharedPromptStatus.Queued, null)
        }
        override suspend fun checkPrompt(pending: SharedChatPending): SharedPromptReceipt {
            assertEquals(phonePrompt.key, pending.key)
            assertEquals(phonePrompt.admissionId, pending.admissionId)
            assertEquals(phonePrompt.sequence, pending.sequence)
            return SharedPromptReceipt(checkNotNull(pending.admissionId), checkNotNull(pending.sequence),
                SharedPromptStatus.Terminal, "completed", "Same conversation reply")
        }
        override suspend fun answerApproval(approval: SharedApproval, choice: String): Boolean {
            assertEquals(3L, approval.generation)
            decisions += approval.id to choice
            return true
        }
        val events=Channel<CanonicalFeedDelivery>(Channel.UNLIMITED)
        val initial=CanonicalFeedDelivery(CanonicalFeedStatus(CanonicalFeedPhase.Following,cursor,null,0),emptyList())
        val snapshot=CanonicalSessionSnapshot(owner,"fixture-history","fixture-history","fixture-subscription",cursor,2,3,discoverV2,2,true,CanonicalWorkspaceDirectory.Reported("/fixture/private-project"),
            if (sharedMode) JsonArray(listOf(approval("fixture-read"), approval("fixture-skip"))) else JsonArray(emptyList()),
            pendingPromptRows = when {
                discoverV2 -> v2PendingRows()
                waitingActivityMode -> buildJsonArray { add(buildJsonObject { put("status", "queued") }) }
                else -> JsonArray(emptyList())
            })
        override val attachment=CanonicalGatewayChannel.Attachment(snapshot,initial)
        override val receipt=ManagementOperation("native-viewer-receipt",target.resourceScope,target.apiScope,target.url,target.profile,target.actor,
            CanonicalResumeAction.Id,"fixture-history",inventory(CanonicalSessionScope.Live).review("fixture-history").summary(),"confirmed",snapshot.receiptSummary(),1,home)
        var closes=0;var beats=0
        var workerDescribes = 0
        var workerPrepares = 0
        var workerPreviews = 0
        private val project = AttachedWorkerProject("fixture-project", "FIXTURE-WORKER",
            "E:\\fixture\\project", "11111111-2222-4333-8444-555555555555")
        override suspend fun describeWorker(): AttachedWorkerProject {
            workerDescribes++
            return project
        }
        override suspend fun prepareWorker(project: AttachedWorkerProject): AttachedWorkerBinding {
            assertSame(this.project, project)
            workerPrepares++
            return AttachedWorkerBinding(project, "a".repeat(64))
        }
        override suspend fun listWorker(binding: AttachedWorkerBinding, entry: AttachedWorkerEntry?): AttachedWorkerListing {
            assertNull(entry)
            return AttachedWorkerListing("", listOf(AttachedWorkerEntry("note.txt", "note.txt", false, "b".repeat(64))), false, 0)
        }
        override suspend fun previewWorker(binding: AttachedWorkerBinding, entry: AttachedWorkerEntry): AttachedWorkerPreview {
            workerPreviews++
            assertEquals("note.txt", entry.path)
            return AttachedWorkerPreview(entry.path, "Verified fixture text", false)
        }
        override fun observations()=events.receiveAsFlow()
        override suspend fun heartbeat() {beats++}
        override fun close() {if(closes==0) {closes++;events.close()}}
    }
    private inner class Repo:CanonicalViewerRepository {
        var link=Link()
        val reads=mutableListOf<CanonicalSessionScope>()
        val inventoryTargets = mutableListOf<ManagementTarget>()
        var alternateAuthority: CanonicalRuntimeBinding? = null
        var workspaceChanges=0
        var contextReads = 0
        var scheduledInboxSyncs = 0
        var completionBytes: ByteArray? = null
        var completionKind = CanonicalCompletionMediaKind.Audio
        var completionReads = 0
        var completionAttachmentId = "d".repeat(64)
        var completionOfferVisible = true
        val completionOfferCursors = mutableListOf<String?>()
        var holdCompletionRead = false
        val completionCancelled = CompletableDeferred<Unit>()
        var verifiedCompletion: CanonicalVerifiedCompletionMedia? = null
        var transcriptFixture = false
        var workspaceError:Exception?=null
        var adoptions=0;var requireHeartbeat=false;var saves=0;var previousReads=0
        var expectedApplied=cursor
        var adoptError:Exception?=null
        override suspend fun prepare(target:ManagementTarget,homeId:String,api:ManagementClient,tokens:ManagementTokens,scope:CanonicalSessionScope):CanonicalSessionInventory {
            inventoryTargets += target
            val authority = alternateAuthority?.takeIf { it.target == target } ?: binding
            assertEquals(authority.target, target)
            assertEquals(authority.homeId, homeId)
            reads += scope
            return inventory(scope, authority)
        }
        override suspend fun adopt(review:CanonicalResumeReview,api:ManagementClient,tokens:ManagementTokens,previous:CanonicalReplayCheckpoint?,requireHeartbeat:Boolean):CanonicalViewerLink {
            adoptions++;this.requireHeartbeat=requireHeartbeat;review.consume(review.expected);adoptError?.let {throw it}
            if (journalV2 && link.closes == 1) link = Link(discoverV2 = true)
            if (settledActivityOnReconnect && link.closes == 1) link = Link(latestAdmissionActivityAvailable = true)
            return link
        }
        override suspend fun changeWorkspace(review:CanonicalWorkspaceReview,api:ManagementClient,tokens:ManagementTokens):CanonicalWorkspaceAcknowledgement {
            workspaceChanges++;review.consume(review.expected);workspaceError?.let {throw it}
            return CanonicalWorkspaceAcknowledgement.parse(buildJsonObject {
                put("session_id",owner.sessionId);put("operation","workspace");put("revision",3);put("execution_generation",4);put("cwd",review.requestedDirectory)
            },review)
        }
        override suspend fun readContext(owner: CanonicalFeedOwner, api: ManagementClient, tokens: ManagementTokens): HermesContextStats {
            assertEquals(this@CanonicalViewerUiTest.owner, owner)
            contextReads++
            return HermesContextStats(8192, 12288, 1024, 1050, 3)
        }
        override fun observeInventoryUnread(inventory: CanonicalSessionInventory) =
            scheduledInbox?.observeInventoryUnread(inventory) ?: emptyFlow()

        override fun observeScheduledInboxStatus(owner: CanonicalFeedOwner) =
            checkNotNull(scheduledInbox).observeStatus(owner)

        override suspend fun syncScheduledInbox(
            owner: CanonicalFeedOwner, api: ManagementClient, tokens: ManagementTokens
        ): CanonicalInboxSyncStatus {
            scheduledInboxSyncs++
            return checkNotNull(checkNotNull(scheduledInbox).observeStatus(owner).first())
        }

        override suspend fun readTranscript(
            owner: CanonicalFeedOwner, api: ManagementClient, tokens: ManagementTokens, cursor: String?
        ): CanonicalTranscriptPage {
            assertEquals(this@CanonicalViewerUiTest.owner, owner)
            val bytes = completionBytes
            if (bytes != null && cursor == null) {
                val delivery = "c".repeat(64)
                val row = buildJsonObject {
                    put("row_kind", "message")
                    put("role", "user")
                    put("display_kind", HermesInternalNotificationKind)
                    put("row_id", 17)
                    put("delivery", buildJsonObject {
                        put("kind", "scheduled")
                        put("id", delivery)
                    })
                    val field = when {
                        completionKind.isDocument -> "scheduled_documents"
                        completionKind.isPicture -> "scheduled_images"
                        else -> "playable_media"
                    }
                    put(field, buildJsonArray { add(buildJsonObject {
                        put("kind", completionKind.wire)
                        put("id", completionAttachmentId)
                        put("mime_type", completionKind.mimeType)
                        put("size_bytes", bytes.size)
                        put("sha256", fixtureMediaDigest(bytes))
                    }) })
                }
                val offers = CanonicalCompletionMedia.offersForRow(owner, row, delivery,
                    includePictures = completionKind.isPicture, includeDocuments = completionKind.isDocument)
                assertEquals(1, offers.size)
                return CanonicalTranscriptPage(listOf(CanonicalTranscriptMessage(
                    TranscriptRole.Activity, "Scheduled fixture arrived", false, delivery, completionMedia = offers
                )), null, false)
            }
            if (!transcriptFixture) throw CanonicalNotSupported()
            return CanonicalTranscriptPage(listOf(CanonicalTranscriptMessage(TranscriptRole.Assistant,
                if (cursor == null) "Newest fixture message" else "Earlier fixture message", false)),
                if (cursor == null) "earlier-cursor" else null, false)
        }
        override suspend fun readCompletionOffers(
            owner: CanonicalFeedOwner, api: ManagementClient, tokens: ManagementTokens, cursor: String?
        ): CanonicalTranscriptPage {
            assertEquals(this@CanonicalViewerUiTest.owner, owner)
            assertSame(this@CanonicalViewerUiTest.tokens, tokens)
            completionOfferCursors += cursor
            return if (completionOfferVisible) readTranscript(owner, api, tokens, cursor)
            else CanonicalTranscriptPage(emptyList(), null, false)
        }

        override suspend fun readCompletionMedia(
            offer: CanonicalCompletionMedia, api: ManagementClient, tokens: ManagementTokens
        ): CanonicalVerifiedCompletionMedia {
            assertEquals(owner, offer.owner)
            assertSame(this@CanonicalViewerUiTest.tokens, tokens)
            completionReads++
            if (holdCompletionRead) {
                try {
                    awaitCancellation()
                } finally {
                    completionCancelled.complete(Unit)
                }
            }
            return fixtureVerifiedMedia(offer, checkNotNull(completionBytes)).also { verifiedCompletion = it }
        }
        override suspend fun lastApplied(target:ManagementTarget,homeId:String,requested:String):CanonicalReplayCheckpoint? {previousReads++;return null}
        override suspend fun recordApplied(key:String,owner:CanonicalFeedOwner,cursor:CanonicalReplayCursor) {
            assertEquals(link.receipt.key,key);assertEquals(this@CanonicalViewerUiTest.owner,owner);assertEquals(expectedApplied,cursor);saves++
        }
    }
    private fun fixtureMediaDigest(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun fixtureVerifiedMedia(offer: CanonicalCompletionMedia, bytes: ByteArray): CanonicalVerifiedCompletionMedia =
        offer.startTransfer(owner).use { transfer ->
            while (true) {
                val request = transfer.nextRequest(owner) ?: break
                val end = request.offset + request.limit
                transfer.accept(owner, request, buildJsonObject {
                    put("session_id", owner.sessionId)
                    put("delivery_id", offer.deliveryId)
                    put("attachment_id", offer.id)
                    put("offset", request.offset)
                    put("next_offset", end)
                    put("total_bytes", bytes.size)
                    put("content_base64", Base64.getEncoder().encodeToString(bytes.copyOfRange(request.offset, end)))
                    put("done", end == bytes.size)
                })
            }
            checkNotNull(transfer.takeVerified(owner))
        }

    private fun approval(id: String) = buildJsonObject {
        put("kind", "approval")
        put("prompt_id", id)
        put("execution_generation", 3)
        put("command", "read fixture")
        put("description", "Inspect a fixture")
        put("choices", buildJsonArray { add("once"); add("deny"); add("always") })
    }

    private val repo by lazy { Repo() }
    private var access:CanonicalViewerAccess?=null
    private val grantRevision = MutableStateFlow(1L)
    private val viewer by lazy {
        CanonicalViewerController(scope, repo, { access }, guard::set,
            heartbeatDelay = if (journalV2) 250 else 15_000, managementGrantRevision = grantRevision,
            decisions = SharedDecisionStore(decisionFiles.root))
    }
    private var shown by mutableStateOf(true)
    private var available by mutableStateOf(true)
    private fun render(pending:Boolean=false,large:Boolean=false,selection:CanonicalViewerSelection?=null) {
        compose.runOnUiThread {
            access=CanonicalViewerAccess(target,home,1,ManagementClient(target.url,false),tokens)
            lifecycleOwner.registry.currentState=Lifecycle.State.RESUMED
        }
        compose.setContent {
            HermesAppTheme(AppPreferences(chinese=large,pinyin=large,reducedMotion=true)) {
                val density=LocalDensity.current
                CompositionLocalProvider(androidx.lifecycle.compose.LocalLifecycleOwner provides lifecycleOwner,
                    LocalDensity provides if(large) Density(density.density,1.8f) else density) {
                    val actionStyle=WorkspaceActionStyle(androidx.compose.material3.MaterialTheme.shapes.small,
                        LocalDensity.current,androidx.compose.ui.platform.LocalLayoutDirection.current)
                    SideEffect {workspaceActionStyle=actionStyle}
                    if(shown) CanonicalSessionsDialog(viewer,available,pending,selection,continuing=sharedMode) {viewer.close();shown=false}
                }
            }
        }
        compose.waitUntil(5000) {viewer.state.value.phase==CanonicalViewerPhase.Inventory}
        compose.waitForIdle()
    }
    private fun renderSavedChatContinuation(selection: State<CanonicalViewerSelection?>) {
        compose.runOnUiThread {
            access = CanonicalViewerAccess(target, home, 1, ManagementClient(target.url, false), tokens)
            lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED
        }
        compose.setContent {
            HermesAppTheme(AppPreferences(chinese = false, pinyin = false, reducedMotion = true)) {
                CompositionLocalProvider(androidx.lifecycle.compose.LocalLifecycleOwner provides lifecycleOwner) {
                    if (shown) SharedChatContinuation(selection.value, { viewer }, busy = false, signedIn = true,
                        problem = null, verify = {}) { shown = false }
                }
            }
        }
        compose.waitUntil(5000) { viewer.state.value.review != null }
    }

    private fun scroll(container:String,tag:String):SemanticsNodeInteraction {
        compose.onNodeWithTag(container).performScrollToNode(hasTestTag(tag))
        return compose.onNodeWithTag(tag).assertIsDisplayed()
    }
    private fun review() {
        scroll("canonical-viewer-list","canonical-review-fixture-history").performClick()
        compose.onNodeWithTag("canonical-open-confirm").assertIsNotEnabled()
    }
    private fun consent() {
        compose.onNodeWithTag("canonical-consent").assertIsDisplayed().assertIsOff().performClick()
    }
    private fun capture(tag:String,name:String) {
        compose.onNodeWithTag(tag).assertIsDisplayed()
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val file=File(checkNotNull(context.getExternalFilesDir(null)),"qa/"+name+".png")
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        val bitmap=InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            ?: error("The native screenshot was unavailable.")
        try {file.outputStream().use {check(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))}}
        finally {bitmap.recycle()}
    }
    private fun open() {
        review();consent();compose.onNodeWithTag("canonical-open-confirm").assertIsEnabled().performClick()
        compose.waitUntil(5000) {viewer.state.value.phase==CanonicalViewerPhase.Following}
        scroll("canonical-viewer-list","canonical-following").assertIsDisplayed()
    }
    @Test fun sendShowsPhoneAcknowledgementAndAwaitingHermesBeforeReadingTheReply() {
        val allowClaim = CompletableDeferred<Unit>().also { beforeLocalClaim = it }
        val allowReceipt = CompletableDeferred<Unit>().also { beforeServerReceipt = it }
        sharedMode = true
        render(selection = CanonicalViewerSelection(target, home, 1, owner.sessionId))
        consent()
        compose.onNodeWithTag("canonical-open-confirm").performClick()
        compose.waitUntil(5000) { viewer.state.value.phase == CanonicalViewerPhase.Following }
        compose.onNodeWithTag("shared-chat-draft").performTextInput("Send one fixture message")
        compose.onNodeWithTag("shared-chat-send").performClick()

        val list = "canonical-viewer-list"
        val status = "shared-chat-status"
        scroll(list, "shared-chat-request-activity").assertIsDisplayed()
        scroll(list, status).assertTextEquals(SharedSendWords.Preparing.en)
        scroll(list, "shared-chat-elapsed").assertIsDisplayed()
        compose.onNodeWithTag("shared-chat-send").assertIsNotEnabled()
        assertTrue(sent.isEmpty())

        allowClaim.complete(Unit)
        compose.waitUntil(5000) { viewer.sharedChat.state.value.status == SharedSendWords.AwaitingConfirmation }
        scroll(list, status).assertTextEquals(SharedSendWords.AwaitingConfirmation.en)
        assertTrue(sent.isEmpty())

        allowReceipt.complete(Unit)
        compose.waitUntil(5000) { viewer.sharedChat.state.value.reply == "Same conversation reply" }
        scroll(list, status).assertTextEquals(Words.SharedPromptCompleted.en)
        assertEquals(listOf("Send one fixture message"), sent)
    }

    @Test fun observedHermesActivityStaysSeparateFromAPreviousPhoneSend() {
        sharedMode = true
        journalMode = true
        render(selection = CanonicalViewerSelection(target, home, 1, owner.sessionId))
        consent()
        compose.onNodeWithTag("canonical-open-confirm").performClick()
        compose.waitUntil(5000) { viewer.state.value.phase == CanonicalViewerPhase.Following }
        compose.onNodeWithTag("shared-chat-draft").performTextInput("Single phone prompt")
        compose.onNodeWithTag("shared-chat-send").performClick()
        compose.waitUntil(5000) { viewer.sharedChat.state.value.reply == "Same conversation reply" }

        val event = CanonicalFeedEvent.parse(buildJsonObject {
            put("type", "session.info"); put("session_id", owner.sessionId)
            put("replay_epoch", cursor.epoch); put("seq", 1)
            put("payload", buildJsonObject {
                put("stored_session_id", owner.sessionId); put("desktop_protocol", "hermes-gateway-v1")
                put("running", true); put("authority_epoch", owner.authorityEpoch); put("execution_generation", 3)
                put("pending", buildJsonArray { add(buildJsonObject {
                    put("admission_id", "other-device-admission"); put("sequence", 8); put("status", "started")
                    put("steering", false); put("outcome", JsonNull)
                    put("execution_generation", 3); put("authority_epoch", owner.authorityEpoch)
                    put("ref", buildJsonObject { put("profile_id", owner.profileId); put("session_id", owner.sessionId) })
                }) })
            })
        }, owner, cursor, 65_536)
        compose.runOnUiThread {
            repo.expectedApplied = cursor.copy(sequence = 1)
            check(repo.link.events.trySend(CanonicalFeedDelivery(
                CanonicalFeedStatus(CanonicalFeedPhase.Following, repo.expectedApplied, null, 0), listOf(event)
            )).isSuccess)
        }
        compose.waitUntil(5000) { viewer.sharedChat.state.value.activity?.checkedAt != null }
        scroll("canonical-viewer-list", "shared-chat-observed-activity").assertIsDisplayed()
        scroll("canonical-viewer-list", "shared-chat-activity-stage").assertIsDisplayed()
        scroll("canonical-viewer-list", "shared-chat-activity-check").performClick()
        compose.waitUntil(5000) { journalReads.size == 2 }
        scroll("canonical-viewer-list", "shared-chat-request-activity").assertIsDisplayed()
        val observed = SharedAdmissionReference("other-device-admission", 8)
        assertEquals(listOf("Single phone prompt"), sent)
        assertEquals(listOf(observed to 0L, observed to 1L), journalReads)
        assertEquals(1, viewer.sharedChat.state.value.activity?.events?.size)
    }

    @Test fun idleReconnectShowsSettledToolActivityWithoutSendingAMessage() {
        sharedMode = true
        settledActivityOnReconnect = true
        render(selection = CanonicalViewerSelection(target, home, 1, owner.sessionId))
        consent()
        compose.onNodeWithTag("canonical-open-confirm").performClick()
        compose.waitUntil(5000) { viewer.state.value.phase == CanonicalViewerPhase.Following }
        assertNull(viewer.sharedChat.state.value.activity)
        assertEquals(0, latestActivityReads)

        val previous = repo.link
        compose.runOnUiThread { lifecycleOwner.registry.currentState = Lifecycle.State.CREATED }
        compose.waitUntil(5000) { !guard.active.value && previous.closes == 1 }
        compose.runOnUiThread { lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED }
        scroll("canonical-viewer-list", "canonical-reconnect").performClick()
        compose.waitUntil(5000) { viewer.state.value.review != null }
        consent()
        compose.onNodeWithTag("canonical-open-confirm").performClick()
        compose.waitUntil(5000) { viewer.sharedChat.state.value.activity?.checkedAt != null }

        scroll("canonical-viewer-list", "shared-chat-observed-activity")
        compose.onNodeWithText(SharedActivityWords.ReceiptFinal.en).assertIsDisplayed()
        compose.onNodeWithText("read_file · File read step returned", substring = true).assertIsDisplayed()
        assertEquals(listOf(v2Admission to 0L), journalReads)
        assertEquals(1, latestActivityReads)
        assertEquals(2, repo.adoptions)
        assertTrue(sent.isEmpty())
    }

    @Test fun replyVoiceRecoversAnUnconfirmedRequestWithoutGeneratingAgain() {
        sharedMode = true
        val link = Link(latestAdmissionActivityAvailable = true, replyVoiceAvailable = true)
        repo.link = link
        render(selection = CanonicalViewerSelection(target, home, 1, owner.sessionId))
        consent()
        compose.onNodeWithTag("canonical-open-confirm").performClick()
        compose.waitUntil(5000) { viewer.sharedChat.state.value.activity?.completedReply == true }
        compose.runOnIdle { assertTrue(link.replyVoiceOperations.isEmpty()) }

        val status = CanonicalReplyVoiceProtocol.Status
        val request = CanonicalReplyVoiceProtocol.Request
        val generateTag = "canonical-reply-voice-generate"
        val playTag = "canonical-reply-voice-play"
        scroll("canonical-viewer-list", "canonical-reply-voice").performClick()
        compose.onNodeWithTag(generateTag).assertIsDisplayed().assertIsEnabled()
        compose.runOnIdle { assertEquals(listOf(status), link.replyVoiceOperations) }
        compose.onNodeWithTag(generateTag).performClick()

        compose.onNodeWithText(ReplyVoiceWords.Unconfirmed.en).assertIsDisplayed()
        compose.onNodeWithTag(generateTag).assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(status, request), link.replyVoiceOperations) }
        compose.onNodeWithTag("canonical-reply-voice-check").assertIsDisplayed().assertIsEnabled().performClick()
        compose.onNodeWithText(ReplyVoiceWords.Ready.en).assertIsDisplayed()
        compose.onNodeWithTag(playTag).assertIsDisplayed().assertIsEnabled()
        compose.runOnIdle { assertEquals(listOf(status, request, status), link.replyVoiceOperations) }

        compose.onNode(hasText(Words.Close.en) and hasClickAction() and !hasTestTag("canonical-close")).performClick()
        compose.onNodeWithTag(playTag).assertDoesNotExist()
        scroll("canonical-viewer-list", "canonical-reply-voice").performClick()
        compose.onNodeWithTag(playTag).assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag(generateTag).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf(status, request, status, status), link.replyVoiceOperations)
            assertTrue(sent.isEmpty())
        }
    }

    @Test fun replyVoiceRetentionRechecksReadyAndRemoveAllowsFreshDownload() {
        sharedMode = true
        val deliveryId = java.util.UUID.randomUUID().toString().replace("-", "").repeat(2)
        val link = Link(latestAdmissionActivityAvailable = true, replyVoiceAvailable = true, replyVoiceBytes = fixtureWav())
        link.replyVoiceDeliveryId = deliveryId
        repo.link = link
        render(selection = CanonicalViewerSelection(target, home, 1, owner.sessionId))
        consent()
        compose.onNodeWithTag("canonical-open-confirm").performClick()
        compose.waitUntil(5_000) { viewer.sharedChat.state.value.activity?.completedReply == true }

        val status = CanonicalReplyVoiceProtocol.Status
        val request = CanonicalReplyVoiceProtocol.Request
        val read = CanonicalReplyVoiceProtocol.Read
        val play = "canonical-reply-voice-play"
        val close = "canonical-completion-close"
        val keep = "canonical-completion-keep"
        val remove = "canonical-completion-remove"
        try {
            scroll("canonical-viewer-list", "canonical-reply-voice").performClick()
            compose.onNodeWithTag("canonical-reply-voice-generate").assertIsEnabled().performClick()
            compose.onNodeWithTag("canonical-reply-voice-check").assertIsEnabled().performClick()
            compose.runOnIdle { assertEquals(listOf(status, request, status), link.replyVoiceOperations) }

            val firstPlay = link.replyVoiceOperations.size
            compose.onNodeWithTag(play).assertIsEnabled().performClick()
            awaitReplyVoicePlayback()
            val firstAsset = checkNotNull(link.verifiedReplyVoice)
            assertTrue(link.replyVoiceOperations.drop(firstPlay).takeWhile { it != read }.contains(status))
            assertEquals(1, link.replyVoiceOperations.count { it == read })

            val beforeKeep = link.replyVoiceOperations.size
            compose.onNodeWithTag(keep).performScrollTo().assertIsEnabled().performClick()
            awaitCompletionControl(remove)
            assertEquals(listOf(status), link.replyVoiceOperations.drop(beforeKeep))
            compose.onNodeWithTag(close).performClick()
            compose.onNodeWithTag(play).assertIsDisplayed()
            assertEquals(-1, firstAsset.readAt(0, ByteArray(1), 0, 1))

            // The old descriptor remains on the dialog. Hermes now reports a different Ready receipt.
            compose.runOnIdle { link.replyVoiceDeliveryId = "e".repeat(64) }
            val changedPlay = link.replyVoiceOperations.size
            compose.onNodeWithTag(play).assertIsEnabled().performClick()
            compose.onNodeWithText("This attachment could not be played.").assertIsDisplayed()
            assertEquals(listOf(status), link.replyVoiceOperations.drop(changedPlay))
            compose.onNodeWithText("Playing").assertDoesNotExist()
            compose.onNodeWithTag(close).performClick()

            compose.runOnIdle { link.replyVoiceDeliveryId = deliveryId }
            val savedPlay = link.replyVoiceOperations.size
            compose.onNodeWithTag(play).assertIsEnabled().performClick()
            awaitReplyVoicePlayback()
            assertEquals(listOf(status), link.replyVoiceOperations.drop(savedPlay))
            compose.onNodeWithTag(remove).performScrollTo().assertIsEnabled().performClick()
            awaitCompletionControl(keep)
            compose.onNodeWithTag(close).performClick()

            val afterRemove = link.replyVoiceOperations.size
            compose.onNodeWithTag(play).assertIsEnabled().performClick()
            awaitReplyVoicePlayback()
            assertTrue(link.replyVoiceOperations.drop(afterRemove).takeWhile { it != read }.contains(status))
            assertEquals(2, link.replyVoiceOperations.count { it == read })
            assertEquals(1, link.replyVoiceOperations.count { it == request })
            assertTrue(sent.isEmpty())
            compose.onNodeWithTag(close).performClick()
        } finally {
            link.verifiedReplyVoice?.offer?.let { offer ->
                val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as HermesApplication
                val grant = CanonicalRetainedMediaGrant(owner, 1, tokens.expiresAt, offer.replyVoiceAdmissionId)
                runBlocking(Dispatchers.IO) {
                    app.retainedCompletionMedia.remove(offer, grant) { it === grant }
                }
            }
        }
    }

    private fun awaitReplyVoicePlayback() {
        val settled = listOf("Playing", "Playback finished", "This attachment could not be played.")
        var visible: String? = null
        compose.waitUntil(10_000) {
            visible = settled.firstOrNull { compose.onAllNodesWithText(it).fetchSemanticsNodes().isNotEmpty() }
            visible != null
        }
        assertTrue("Observed reply voice playback state: $visible", visible in settled.take(2))
    }

    @Test fun waitingCardFollowsAnExistingRequestToItsFinalEvent() {
        sharedMode = true
        waitingActivityMode = true
        waitingDuration = 17 * 60_000L
        waitingAcceptedAt = System.currentTimeMillis() - waitingDuration
        render(selection = CanonicalViewerSelection(target, home, 1, owner.sessionId))
        consent()
        compose.onNodeWithTag("canonical-open-confirm").performClick()
        compose.waitUntil(5000) { viewer.sharedChat.state.value.activity?.cursor == 128L }

        scroll("canonical-viewer-list", "shared-chat-observed-activity")
        compose.onNodeWithText(SharedActivityWords.ReceiptQueued.en).assertIsDisplayed()
        scroll("canonical-viewer-list", "shared-chat-recorded-elapsed")
            .assertTextContains("Time in Hermes · about 17:", substring = true)
        assertEquals(1, waitingActivityReads)
        assertTrue(sent.isEmpty())

        compose.runOnUiThread {
            waitingSettled = true
            viewer.sharedChat.refreshActivityAfterHeartbeat()
        }
        compose.waitUntil(5000) { viewer.sharedChat.state.value.activity?.cursor == 384L }
        scroll("canonical-viewer-list", "shared-chat-observed-activity")
        compose.onNodeWithText(SharedActivityWords.ReceiptFinal.en).assertIsDisplayed()
        scroll("canonical-viewer-list", "shared-chat-recorded-elapsed").assertTextEquals("Time in Hermes · 17:00")
        assertEquals(v2Admission to 0L, journalReads.first())
        assertTrue(journalReads.drop(1).all { it == (v2Admission to 128L) })
        assertEquals(1, waitingActivityReads)
        assertTrue(sent.isEmpty())
    }

    private fun checkRunHealth(
        source: SharedAdmissionHealthSource, delayLabel: String, recoveryLabel: String, device: String? = null
    ) {
        sharedMode = true
        waitingActivityMode = true
        val initial = SharedAdmissionHealth(source, 1, 1_700_000_000_000L, 60_000, null, device)
        claimedHealth = initial
        render(selection = CanonicalViewerSelection(target, home, 1, owner.sessionId))
        consent()
        compose.onNodeWithTag("canonical-open-confirm").performClick()
        compose.waitUntil(5000) { viewer.sharedChat.state.value.activity?.health?.sample == initial }

        scroll("canonical-viewer-list", "shared-chat-observed-activity")
        compose.onNodeWithTag("shared-chat-run-health").assertTextContains(delayLabel, substring = true)
        assertTrue(sent.isEmpty())

        val recovered = initial.copy(observation = 2, observedAtMs = 1_700_000_001_000L,
            ageMs = 0, recoveredAtMs = 1_700_000_001_000L)
        compose.runOnUiThread {
            claimedHealth = recovered
            viewer.sharedChat.refreshActivityAfterHeartbeat()
        }
        compose.waitUntil(5000) { viewer.sharedChat.state.value.activity?.health?.sample == recovered }
        scroll("canonical-viewer-list", "shared-chat-observed-activity")
        compose.onNodeWithTag("shared-chat-run-recovered").assertTextContains(recoveryLabel, substring = true)
        assertEquals(listOf(v2Admission to 0L, v2Admission to 256L), journalReads)
        assertTrue(sent.isEmpty())
    }

    @Test fun providerQuietAndRecoveryUseModelOutputWording() =
        checkRunHealth(SharedAdmissionHealthSource.ProviderOutput, "No recent model output", "Model output resumed")

    @Test fun delayedAndRecoveredWorkerHeartbeatKeepsTheExactActivityCursor() =
        checkRunHealth(SharedAdmissionHealthSource.WorkerControl, "Worker heartbeat delayed", "Worker responding again")

    @Test fun delegatedWorkerHeartbeatNamesTheEnrolledDeviceAcrossRecovery() =
        checkRunHealth(SharedAdmissionHealthSource.ExternalWorkerControl, "Worker WORKER-LAB heartbeat delayed",
            "Worker WORKER-LAB responding again", "WORKER-LAB")

    @Test fun delegatedProviderOutputNamesTheReportingDeviceAcrossRecovery() =
        checkRunHealth(SharedAdmissionHealthSource.ExternalProviderOutput, "No recent model output reported by WORKER-LAB",
            "WORKER-LAB reported resumed model output", "WORKER-LAB")

    @Test fun reconnectReadsExactV2ToolActivityWithoutSendingThePhonePromptAgain() {
        sharedMode = true
        journalV2 = true
        render(selection = CanonicalViewerSelection(target, home, 1, owner.sessionId))
        consent()
        compose.onNodeWithTag("canonical-open-confirm").performClick()
        compose.waitUntil(5000) { viewer.state.value.phase == CanonicalViewerPhase.Following }
        compose.onNodeWithTag("shared-chat-draft").performTextInput("Send this fixture once")
        compose.onNodeWithTag("shared-chat-send").performClick()
        compose.waitUntil(5000) {
            viewer.sharedChat.state.value.activity?.cursor == 258L &&
                viewer.sharedChat.state.value.reply == "Same conversation reply"
        }
        val initialStep = "read_file · Started reading a file"
        compose.onNodeWithTag("canonical-viewer-list").performScrollToNode(hasText(initialStep, substring = true))
        compose.onNodeWithText(initialStep, substring = true).assertIsDisplayed()
        val first = repo.link
        compose.runOnUiThread { lifecycleOwner.registry.currentState = Lifecycle.State.CREATED }
        compose.waitUntil(5000) { !guard.active.value && first.closes == 1 }
        val readsBeforeReconnect = journalReads.size
        assertEquals(v2Admission to 0L, journalReads.first())
        assertTrue(journalReads.drop(1).all { it == (v2Admission to 258L) })
        compose.runOnUiThread { lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        compose.runOnUiThread { lifecycleOwner.registry.currentState = Lifecycle.State.CREATED }
        compose.waitForIdle()
        compose.runOnUiThread { lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED }
        scroll("canonical-viewer-list", "canonical-reconnect").performClick()
        compose.waitUntil(5000) { viewer.state.value.review != null }
        consent()
        compose.onNodeWithTag("canonical-open-confirm").performClick()
        compose.waitUntil(5000) { viewer.sharedChat.state.value.activity?.status == SharedPromptStatus.Started }

        fun checkVisibleTool(text: String) {
            compose.onNodeWithTag("canonical-viewer-list").performScrollToNode(hasText(text, substring = true))
            compose.onNodeWithText(text, substring = true).assertIsDisplayed()
        }
        checkVisibleTool("read_file · Started reading a file")
        checkVisibleTool("search_files · Started searching files")
        v2ToolsReturn.complete(Unit)
        compose.waitUntil(5000) { viewer.sharedChat.state.value.activity?.status == SharedPromptStatus.Terminal }
        checkVisibleTool("read_file · File read step returned")
        checkVisibleTool("search_files · File search step returned")
        assertEquals(2, repo.adoptions)
        assertTrue(first !== repo.link)
        assertEquals(listOf("Send this fixture once"), sent)
        assertEquals(listOf(v2Admission to 258L), journalReads.drop(readsBeforeReconnect))
        assertEquals(listOf(256L, 257L, 258L, 259L, 260L, 384L),
            viewer.sharedChat.state.value.activity?.events?.map { it.sequence })
    }

    @Test fun continueExistingChatAndApproveOrDenyIndividually() {
        sharedMode = true
        render(selection = CanonicalViewerSelection(target, home, 1, owner.sessionId))
        val confirm = compose.onNodeWithTag("canonical-open-confirm")
        val consentRow = compose.onNodeWithTag("canonical-consent")
        confirm.assertIsDisplayed().assertIsNotEnabled().assertTextEquals(Words.ViewerContinueChat.en)
        compose.onNodeWithTag("shared-chat-draft").assertDoesNotExist()
        val consentLabel = compose.onNodeWithText(Words.ViewerConsent.en, useUnmergedTree = true)
        consentLabel.assertIsDisplayed().performTouchInput { click() }
        consentRow.assertIsOn()
        confirm.assertIsEnabled()
        consentLabel.performTouchInput { click() }
        consentRow.assertIsOff()
        confirm.assertIsNotEnabled()
        assertEquals(0, repo.adoptions)
        assertTrue(sent.isEmpty())
        consent()
        confirm.performClick()
        compose.waitUntil(5000) { viewer.state.value.phase == CanonicalViewerPhase.Following }
        compose.onNodeWithTag("shared-chat-send").assertIsNotEnabled()
        compose.onNodeWithTag("shared-chat-draft").performTextInput("Continue this exact conversation")
        compose.onNodeWithTag("shared-chat-send").assertIsEnabled().performClick()
        compose.waitUntil(5000) { viewer.sharedChat.state.value.reply == "Same conversation reply" }
        scroll("canonical-viewer-list", "shared-chat-reply").assertIsDisplayed()
        scroll("canonical-viewer-list", "shared-chat-approval-fixture-read").performClick()
        compose.onNodeWithText("read fixture").assertIsDisplayed()
        compose.onNodeWithTag("shared-approval-once").performClick()
        compose.waitUntil(5000) { decisions.size == 1 }
        scroll("canonical-viewer-list", "shared-chat-approval-fixture-skip").performClick()
        compose.onNodeWithTag("shared-approval-deny").performClick()
        compose.waitUntil(5000) { decisions.size == 2 }
        assertEquals(listOf("Continue this exact conversation"), sent)
        assertEquals(listOf("fixture-read" to "once", "fixture-skip" to "deny"), decisions)
        assertEquals(1, repo.adoptions)
        assertEquals(listOf(CanonicalSessionScope.Stored), repo.reads)
    }
    @Test fun verifiedInventoryShowsReactiveUnreadAndHidesItWhenGrantChanges() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, HermesDatabase::class.java).build()
        val inbox = db.canonicalInbox()
        try {
            val baseline = runBlocking {
                checkNotNull(inbox.applyPage(owner, null, null, CanonicalInboxPage("baseline", 0, emptyList())))
            }
            scheduledInbox = inbox
            render()
            val badgeTag = "canonical-inventory-unread-" + owner.sessionId
            compose.waitUntil(5000) { viewer.state.value.inventoryUnread[owner.sessionId] == 0 }
            compose.onNodeWithTag(badgeTag).assertDoesNotExist()

            val first = "1".repeat(64)
            val next = runBlocking {
                checkNotNull(inbox.applyPage(owner, baseline, baseline.cursor, CanonicalInboxPage("next", 1, listOf(first))))
            }
            compose.waitUntil(5000) { viewer.state.value.inventoryUnread[owner.sessionId] == 1 }
            scroll("canonical-viewer-list", badgeTag).assertTextEquals(ScheduledInboxWords.Unread.en.replace("{count}", "1"))
            runBlocking { checkNotNull(inbox.markSeen(owner, checkNotNull(inbox.find(owner, first)))) }
            compose.waitUntil(5000) { viewer.state.value.inventoryUnread[owner.sessionId] == 0 }
            compose.onNodeWithTag(badgeTag).assertDoesNotExist()

            val latest = runBlocking {
                checkNotNull(inbox.applyPage(owner, next, next.cursor, CanonicalInboxPage("latest", 1, listOf("2".repeat(64)))))
            }
            compose.waitUntil(5000) { viewer.state.value.inventoryUnread[owner.sessionId] == 1 }
            scroll("canonical-viewer-list", badgeTag)
            compose.runOnIdle { grantRevision.value = 2L }
            compose.waitUntil(5000) { viewer.state.value.inventoryUnread.isEmpty() }

            runBlocking {
                checkNotNull(inbox.applyPage(owner, latest, latest.cursor,
                    CanonicalInboxPage("after-grant", 1, listOf("3".repeat(64)))))
            }
            compose.onNodeWithTag(badgeTag).assertDoesNotExist()
            assertEquals(listOf(CanonicalSessionScope.Live), repo.reads)
            assertEquals(0, repo.adoptions)
            assertEquals(0, repo.scheduledInboxSyncs)
        } finally {
            compose.runOnIdle { viewer.close() }
            db.close()
        }
    }

    @Test fun openConversationTracksUnreadAndCatchUpFromItsRoomInbox() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, HermesDatabase::class.java).build()
        val inbox = db.canonicalInbox()
        try {
            val baseline = runBlocking {
                val first = checkNotNull(inbox.applyPage(owner, null, null, CanonicalInboxPage("baseline", 0, emptyList())))
                checkNotNull(inbox.applyPage(owner, first, first.cursor, CanonicalInboxPage(first.cursor, 0, emptyList())))
            }
            val subscription = runBlocking { checkNotNull(inbox.subscribe(owner, baseline, null)) }
            scheduledInbox = inbox
            sharedMode = true
            render(selection = CanonicalViewerSelection(target, home, 1, owner.sessionId))
            val list = "canonical-viewer-list"
            val badgeTag = "canonical-scheduled-inbox-unread"
            val statusTag = "canonical-scheduled-inbox-status"
            compose.onNodeWithTag(badgeTag).assertDoesNotExist()
            compose.onNodeWithTag(statusTag).assertDoesNotExist()
            consent()
            compose.onNodeWithTag("canonical-open-confirm").performClick()
            compose.waitUntil(5000) { viewer.state.value.scheduledInbox?.status?.caughtUp == true }
            scroll(list, badgeTag).assertTextEquals(ScheduledInboxWords.Unread.en.replace("{count}", "0"))
            scroll(list, statusTag).assertTextEquals(ScheduledInboxWords.CaughtUp.en)

            val page = CanonicalInboxPage("first-delivery", 1, listOf("1".repeat(64)))
            runBlocking {
                checkNotNull(inbox.applyPage(owner.copy(sessionId = "other-conversation"), null, null, page))
                val observed = checkNotNull(inbox.observeStatus(owner).first())
                assertTrue(observed.caughtUp)
                assertEquals(0, observed.unread)
                assertEquals(subscription, observed.consent?.subscription)
            }
            val catchUp = runBlocking { checkNotNull(inbox.applyPage(owner, baseline, baseline.cursor, page, subscription)) }
            compose.waitUntil(5000) {
                viewer.state.value.scheduledInbox?.let { it.unreadCount == 1 && it.status?.caughtUp == false } == true
            }
            scroll(list, badgeTag).assertTextEquals(ScheduledInboxWords.Unread.en.replace("{count}", "1"))
            scroll(list, statusTag).assertTextEquals(ScheduledInboxWords.More.en)

            runBlocking {
                checkNotNull(inbox.applyPage(owner, catchUp, catchUp.cursor,
                    CanonicalInboxPage(catchUp.cursor, 0, emptyList()), subscription))
            }
            compose.waitUntil(5000) { viewer.state.value.scheduledInbox?.status?.caughtUp == true }
            scroll(list, statusTag).assertTextEquals(ScheduledInboxWords.CaughtUp.en)
            scroll(list, badgeTag).assertTextEquals(ScheduledInboxWords.Unread.en.replace("{count}", "1"))
            assertEquals(1, repo.scheduledInboxSyncs)
            assertEquals(1, runBlocking { inbox.unreadCount(owner).first() })
            compose.onNodeWithTag("canonical-close").performClick()
            compose.onNodeWithTag(badgeTag).assertDoesNotExist()
            compose.onNodeWithTag(statusTag).assertDoesNotExist()
        } finally {
            compose.runOnIdle { viewer.close() }
            db.close()
        }
    }

    @Test fun inboxAttachmentShowsOnlyTheSelectedApprovalWithoutAComposer() {
        sharedMode = true
        val request = SharedChatProtocol.pendingApprovals(Json.parseToJsonElement(
            """{"approvals":[{"request_id":"fixture-skip","command":"read fixture","description":"Inspect a fixture","choices":["once","deny","always"],"allow_permanent":true}]}"""
        ).jsonObject).single()
        assertTrue(request.reviewable)
        val row = inventory(CanonicalSessionScope.Live).rows.single()
        val selection = CanonicalViewerSelection(target, home, 1, row.sessionId,
            CanonicalApprovalNotice(binding, row, request))

        render(selection = selection)
        compose.onNodeWithTag("canonical-open-confirm").assertIsNotEnabled()
        assertEquals(0, repo.adoptions)
        consent()
        compose.onNodeWithTag("canonical-open-confirm").assertIsEnabled().performClick()
        compose.waitUntil(5000) { viewer.state.value.phase == CanonicalViewerPhase.Following }
        compose.onNodeWithTag("shared-chat-draft").assertDoesNotExist()
        compose.onNodeWithTag("shared-chat-send").assertDoesNotExist()
        compose.onNodeWithTag("shared-chat-approval-fixture-read").assertDoesNotExist()
        scroll("canonical-viewer-list", "shared-chat-approval-fixture-skip").performClick()
        compose.onNodeWithText("fixture-skip").assertIsDisplayed()
        compose.onNodeWithTag("shared-decision-conversation").assertTextEquals(owner.sessionId)
        compose.onNodeWithTag("shared-decision-profile").assertTextEquals(target.profile + " · " + target.actor)
        compose.onNodeWithTag("shared-approval-deny").performClick()
        compose.waitUntil(5000) { decisions.size == 1 }
        assertEquals(listOf("fixture-skip" to "deny"), decisions)
        assertTrue(sent.isEmpty())
        assertEquals(1, repo.adoptions)
        assertEquals(listOf(CanonicalSessionScope.Live), repo.reads)
    }

    @After fun stop() {
        compose.runOnUiThread {viewer.close();shown=false;scope.cancel()}
        compose.waitForIdle();assertFalse(guard.active.value)
    }
    @Test fun reviewedProjectFilesKeepTheChatOpenAndShowTheSelectedPreviewAtLargeCaptions() {
        render(large = true)
        open()
        assertEquals(0, repo.link.workerDescribes)
        scroll("canonical-viewer-list", "canonical-project-files").performClick()
        scroll("project-files-dialog", "project-files-reviewed-root").assertTextEquals("E:\\fixture\\project")
        assertEquals(1, repo.link.workerDescribes)
        assertEquals(0, repo.link.workerPrepares)
        compose.onNodeWithTag("project-files-confirm").assertIsDisplayed().performClick()
        scroll("project-files-dialog", "project-files-entry").performClick()
        scroll("project-files-dialog", "project-files-preview").assertTextEquals("Verified fixture text")
        assertEquals(1, repo.link.workerPreviews)
        compose.onNodeWithTag("project-files-close").assertIsDisplayed().performClick()
        compose.onNodeWithTag("project-files-preview").assertDoesNotExist()
        scroll("canonical-viewer-list", "canonical-following").assertIsDisplayed()
        assertEquals(1, repo.adoptions)
        assertEquals(0, repo.link.closes)
    }

    @Test fun explicitHermesContextReadShowsWindowAndCompressionsAtLargeCaptions() {
        render(large = true)
        open()
        assertEquals(0, repo.contextReads)
        scroll("canonical-viewer-list", "canonical-read-context").performClick()
        scroll("canonical-viewer-list", "canonical-context-window")
            .assertTextContains("Effective window · 8192 tokens", substring = true)
        scroll("canonical-viewer-list", "canonical-context-used")
            .assertTextContains("Context in use · 1024 tokens", substring = true)
        scroll("canonical-viewer-list", "canonical-context-compressions")
            .assertTextContains("Compressions · 3", substring = true)
        assertEquals(1, repo.contextReads)
        assertEquals(1, repo.adoptions)
        compose.onNodeWithTag("canonical-close").assertIsDisplayed()
    }

    @Test fun projectConversationSelectionShowsConsentBeforeOpeningAtLargeCaptions() {
        render(large=true,selection=CanonicalViewerSelection(target,home,1,"fixture-history"))
        assertEquals(listOf(CanonicalSessionScope.Stored),repo.reads);assertEquals(0,repo.adoptions);assertEquals(0,repo.previousReads)
        compose.onNodeWithTag("canonical-open-confirm").assertIsNotEnabled()
        compose.onNodeWithTag("canonical-open-cancel").assertIsDisplayed().performClick();assertEquals(0,repo.adoptions)
        review();consent();compose.onNodeWithTag("canonical-open-confirm").assertIsEnabled().performClick()
        compose.waitUntil(5000) {viewer.state.value.phase==CanonicalViewerPhase.Following};assertEquals(1,repo.adoptions);assertTrue(repo.requireHeartbeat);assertEquals(0,repo.workspaceChanges)
    }

    @Test fun workspaceDetailsArePrivateUntilOpenedAndClearedOnClose() {
        render();open()
        compose.onNodeWithTag("canonical-workspace-path").assertDoesNotExist()
        scroll("canonical-viewer-list","canonical-workspace-open").performClick()
        scroll("canonical-viewer-list","canonical-workspace-path").assertTextEquals("/fixture/private-project")
        assertNotNull(viewer.state.value.workspaceObservedAt)
        compose.onNodeWithTag("canonical-viewer-list").performScrollToNode(hasText(Words.ViewerWorkspaceBoundary.en))
        compose.onNodeWithText(Words.ViewerWorkspaceBoundary.en).assertIsDisplayed()
        capture("canonical-viewer-list","canonical-workspace-details")
        compose.onNodeWithTag("canonical-close").performClick()
        compose.waitUntil(5000) {viewer.state.value.phase==CanonicalViewerPhase.Closed}
        assertNull(viewer.state.value.workspace);assertNull(viewer.state.value.workspaceObservedAt)
        assertEquals(1,repo.adoptions);assertEquals(1,repo.link.closes)
    }

    private fun editWorkspace() {
        scroll("canonical-viewer-list","canonical-workspace-open").performClick()
        scroll("canonical-viewer-list","workspace-edit").performClick()
        compose.onNodeWithTag("workspace-directory").performScrollTo().performTextReplacement("/fixture/new project")
    }
    private fun grantWorkspaceConsent() {
        val checkbox=compose.onNodeWithTag("workspace-consent").performScrollTo().assertIsOff()
        compose.waitUntil(5000) {!focusedDialogKeyboardVisible()}
        var previous:androidx.compose.ui.geometry.Rect?=null;var stableAt=0L
        compose.waitUntil(5000) {
            val bounds=checkbox.fetchSemanticsNode().boundsInWindow;val now=android.os.SystemClock.uptimeMillis()
            if(bounds!=previous) {previous=bounds;stableAt=now;false} else now-stableAt>=250
        }
        // One tap only. Require the checkbox itself to change before inspecting Confirm.
        checkbox.performClick().assertIsOn()
    }
    private fun assertWorkspaceActionCaption(tag:String) {
        val bounds=compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val style=checkNotNull(workspaceActionStyle)
        compose.assertDialogActionCaptionVisible(tag,style.shape.createOutline(
            androidx.compose.ui.geometry.Size(bounds.width,bounds.height),style.direction,style.density))
    }
    private data class WorkspaceReviewGeometry(val viewport:FocusedDialogViewport,val control:androidx.compose.ui.geometry.Rect)
    private fun reviewWorkspace(large:Boolean=false,keyboardExpected:Boolean?=null,beforePreTapObservation:(()->Unit)?=null) {
        val control=compose.onNodeWithTag("workspace-review").assertIsDisplayed().assertIsEnabled()
        val id=java.util.UUID.randomUUID().toString();val samples=mutableListOf<JsonObject>()
        var ready:WorkspaceReviewGeometry?=null;var previous:WorkspaceReviewGeometry?=null;var stableAt=0L
        var dispatched=false;var primary:Throwable?=null
        var preTapResamples=0;var preTapHookUsed=false;var checkedBeforeTap:WorkspaceReviewGeometry?=null
        val began=android.os.SystemClock.uptimeMillis();val deadline=began+5000
        val imeDisagreements=mutableListOf<JsonObject>();var imeDisagreementCount=0;var viewportPhase="readiness"
        fun observeImeDisagreement(value:DialogImeDisagreement) {
            imeDisagreementCount=(imeDisagreementCount+1).coerceAtMost(1000)
            if(imeDisagreements.size<16) imeDisagreements+=buildJsonObject {
                put("phase",viewportPhase);put("atomic",false)
                put("nativeImePresent",value.nativeImePresent);put("nativeImeTopPx",value.nativeImeTopPx)
                put("deliveredImeVisible",value.deliveredImeVisible);put("deliveredImeBottomPx",value.deliveredImeBottomPx)
                put("readSeparationMs",value.readSeparationMs);put("readSeparationCapped",value.readSeparationCapped)
            }
        }
        fun observation(value:WorkspaceReviewGeometry?)=buildJsonObject {
            put("nativeViewportReady",value!=null)
            value?.let {
                put("keyboardVisible",it.viewport.keyboardVisible)
                put("control",JsonArray(listOf(it.control.left,it.control.top,it.control.right,it.control.bottom).map(::JsonPrimitive)))
                val frame=it.viewport.visible
                put("visible",JsonArray(listOf(frame.left,frame.top,frame.right,frame.bottom).map(::JsonPrimitive)))
                put("screenOffsetX",it.viewport.screenOffsetX);put("screenOffsetY",it.viewport.screenOffsetY)
            }
        }
        fun geometry(phase:String):WorkspaceReviewGeometry? {
            viewportPhase=phase
            val viewport=focusedDialogViewport(requireKeyboard=false,onIncoherentIme=::observeImeDisagreement)
            val value=viewport?.let {WorkspaceReviewGeometry(it,control.fetchSemanticsNode().boundsInWindow)}
            val sample=observation(value);if(samples.lastOrNull()!=sample && samples.size<16) samples+=sample
            return value
        }
        try {
            compose.waitUntil(5000) {
                if(android.os.SystemClock.uptimeMillis()>=deadline) return@waitUntil false
                val value=geometry("readiness")
                val now=android.os.SystemClock.uptimeMillis()
                val contained=value?.let {g->val v=g.viewport;val b=g.control
                    b.left+v.screenOffsetX>=v.visible.left && b.right+v.screenOffsetX<=v.visible.right &&
                    b.top+v.screenOffsetY>=v.visible.top && b.bottom+v.screenOffsetY<=v.visible.bottom &&
                    (keyboardExpected==null || v.keyboardVisible==keyboardExpected)}==true
                if(!contained || value!=previous) {previous=value;stableAt=now;false}
                else if(now-stableAt<250) false
                else {
                    val candidate=checkNotNull(value)
                    assertWorkspaceActionCaption("workspace-review")
                    val caption=Words.WorkspaceReview.localized(AppPreferences(chinese=large,pinyin=large))
                    val native=focusedDialogCaptionScreenBounds(caption,caption)
                    if(!preTapHookUsed) {preTapHookUsed=true;beforePreTapObservation?.invoke()}
                    // Native windows and delivered insets are sequential reads.
                    // A changed/incoherent pre-input sample invalidates readiness;
                    // observe again inside the original deadline, without a tap.
                    val fresh=geometry("preTap")
                    if(fresh!=candidate) {
                        preTapResamples=(preTapResamples+1).coerceAtMost(1000)
                        previous=fresh;stableAt=android.os.SystemClock.uptimeMillis();false
                    } else {
                        assertTrue("The complete native Review caption must fit the observed viewport",candidate.viewport.visible.contains(native))
                        (android.os.SystemClock.uptimeMillis()<deadline).also {if(it) {ready=candidate;checkedBeforeTap=fresh}}
                    }
                }
            }
            val settled=checkNotNull(ready)
            assertEquals("Review geometry changed before its only tap",settled,checkedBeforeTap)
            check(android.os.SystemClock.uptimeMillis()<deadline) {"Original Review observation deadline expired before input"}
            val center=settled.control.center;dispatched=true
            tapFocusedDialogWindowPoint(center.x,center.y,NativeDialogTapAction.WorkspaceReview,id)
            compose.onNodeWithTag("workspace-confirm").assertIsNotEnabled()
            compose.onNodeWithTag("workspace-consent").performScrollTo().assertIsOff()
        } catch(error:Throwable) {primary=error;throw error}
        finally {
            val consentPresent=runCatching {compose.onAllNodesWithTag("workspace-consent").fetchSemanticsNodes().isNotEmpty()}.getOrNull()
            try {writeNativeTapDiagnostic("workspace-review-observation-$id",buildJsonObject {
                put("schema",3);put("id",id);put("action","workspace-review");put("nativeTapAttempted",dispatched)
                put("preTapResamples",preTapResamples);put("observationElapsedMs",android.os.SystemClock.uptimeMillis()-began)
                put("imeDisagreements",JsonArray(imeDisagreements));put("imeDisagreementCount",imeDisagreementCount)
                put("imeDisagreementsCapped",imeDisagreementCount>imeDisagreements.size)
                put("samples",JsonArray(samples));put("ready",observation(ready))
                put("consentPresent",consentPresent?.let(::JsonPrimitive) ?: JsonNull)
                put("failureType",primary?.javaClass?.simpleName?.let(::JsonPrimitive) ?: JsonNull)
            })} catch(diagnostic:Throwable) {if(primary!=null) primary.addSuppressed(diagnostic) else throw diagnostic}
        }
    }

    @Test fun nativeWorkspaceReviewRequiresFreshConsentWithAndWithoutKeyboard() {
        render(large=true);open()
        for((index,keyboard) in listOf(true,false).withIndex()) {
            if(index==0) editWorkspace() else {
                scroll("canonical-viewer-list","workspace-edit").performClick()
                compose.onNodeWithTag("workspace-directory").performScrollTo().performTextReplacement("/fixture/new project")
            }
            if(keyboard) {
                compose.onNodeWithTag("workspace-directory").performScrollTo().performClick()
                compose.waitUntil(5000) {focusedDialogKeyboardVisible()}
            } else {
                closeDialogKeyboard();compose.waitUntil(5000) {!focusedDialogKeyboardVisible()}
            }
            reviewWorkspace(large=true,keyboardExpected=keyboard)
            compose.onNodeWithTag("workspace-confirm").assertIsNotEnabled()
            grantWorkspaceConsent()
            compose.onNodeWithTag("workspace-confirm").assertIsEnabled()
            assertWorkspaceActionCaption("workspace-cancel")
            val caption=Words.Cancel.localized(AppPreferences(chinese=true,pinyin=true))
            val viewport=checkNotNull(focusedDialogViewport(requireKeyboard=false))
            assertTrue(viewport.visible.contains(focusedDialogCaptionScreenBounds(caption,caption)))
            val cancel=compose.onNodeWithTag("workspace-cancel").assertIsDisplayed().fetchSemanticsNode().boundsInWindow.center
            tapFocusedDialogWindowPoint(cancel.x,cancel.y,NativeDialogTapAction.WorkspaceCancel)
            compose.waitUntil(5000) {compose.onAllNodesWithTag("workspace-cancel").fetchSemanticsNodes().isEmpty()}
            assertEquals(0,repo.workspaceChanges);assertEquals(CanonicalViewerPhase.Following,viewer.state.value.phase)
            assertTrue(guard.active.value);assertNotNull(viewer.state.value.workspaceSnapshot)
            compose.onAllNodesWithText(Words.WorkspaceAcknowledged.en).assertCountEquals(0)
        }
    }

    @Test fun workspaceCancelFromCheckedReviewNeverChangesTheSession() {
        render();open();editWorkspace()
        reviewWorkspace()
        compose.onNodeWithTag("workspace-confirm").assertIsNotEnabled()
        grantWorkspaceConsent()
        compose.onNodeWithTag("workspace-confirm").assertIsEnabled()
        compose.onNodeWithTag("workspace-cancel").performClick()
        assertEquals(0,repo.workspaceChanges);assertEquals(CanonicalViewerPhase.Following,viewer.state.value.phase)
    }
    @Test fun workspaceRefusalAdviceDoesNotClaimAcknowledgementOrRetry() {
        render();open()
        val cases=listOf("session_busy" to Words.WorkspaceBusy,"compression" to Words.WorkspaceCompressing,"permission_denied" to Words.WorkspacePermission)
        for((index,pair) in cases.withIndex()) {
            val (reason,word)=pair
            repo.workspaceError=CanonicalWorkspaceRefused.parse(4001,buildJsonObject {
                put("message",if(reason=="compression") "session_busy" else reason)
                put("data",buildJsonObject {put("reason",if(reason=="compression") "session_busy" else reason);if(reason=="compression") put("field","compression");put("detail","private-fixture-detail")})
            })
            assertNotNull(repo.workspaceError)
            if(index==0) editWorkspace() else {
                scroll("canonical-viewer-list","workspace-edit").performClick()
                compose.onNodeWithTag("workspace-directory").performScrollTo().performTextReplacement("/fixture/new project")
            }
            reviewWorkspace()
            // This checks advice/uncertainty state. Other consent tests exercise physical taps.
            val consent=compose.onNodeWithTag("workspace-consent").performScrollTo().assertIsOff()
            consent.performSemanticsAction(SemanticsActions.OnClick) {it()}
            consent.assertIsOn()
            compose.onNodeWithTag("workspace-confirm").performClick()
            compose.waitUntil(5000) {viewer.state.value.workspaceNotice==word && !viewer.state.value.workspaceChanging}
            scroll("canonical-viewer-list","workspace-result").assertTextEquals(word.en)
            assertEquals(index+1,repo.workspaceChanges);assertEquals(CanonicalViewerPhase.Following,viewer.state.value.phase)
            assertNotNull(viewer.state.value.workspaceSnapshot);assertTrue("An attached viewer retains its installation guard",guard.active.value)
            compose.onAllNodesWithText(Words.WorkspaceAcknowledged.en).assertCountEquals(0)
            compose.onAllNodesWithText("private-fixture-detail",substring=true).assertCountEquals(0)
            capture("workspace-result","workspace-refusal-"+reason)
        }
        compose.onNodeWithTag("canonical-close").performClick()
        compose.waitUntil(5000) {viewer.state.value.phase==CanonicalViewerPhase.Closed}
        assertFalse(guard.active.value)
    }

    @Test fun lateKeyboardBeforeWorkspaceReviewIsObservedBeforeItsOnlyNativeTap() {
        render();open();editWorkspace()
        val editor=compose.onNodeWithTag("workspace-directory")
        editor.performScrollTo().performClick().assertIsFocused()
        compose.waitUntil(5000) {focusedDialogKeyboardVisible()}
        closeDialogKeyboard();compose.waitUntil(5000) {!focusedDialogKeyboardVisible()}
        var keyboardRequests=0
        reviewWorkspace(beforePreTapObservation={
            // Hiding the IME keeps the editor focused. A second click need not reopen it.
            editor.assertIsFocused()
            assertFalse(focusedDialogKeyboardVisible())
            keyboardRequests++
            showFocusedDialogKeyboard()
            compose.waitUntil(5000) {focusedDialogKeyboardVisible()}
        })
        assertEquals(1,keyboardRequests)
        compose.onNodeWithTag("workspace-confirm").assertIsNotEnabled()
        compose.onNodeWithTag("workspace-consent").performScrollTo().assertIsOff()
        assertEquals(0,repo.workspaceChanges)
        grantWorkspaceConsent()
        compose.onNodeWithTag("workspace-confirm").assertIsEnabled().performClick()
        compose.waitUntil(5000) {viewer.state.value.phase==CanonicalViewerPhase.Closed}
        assertEquals(1,repo.workspaceChanges);assertEquals(1,repo.link.closes)
        assertNull(viewer.state.value.workspaceSnapshot)
    }

    @Test fun checkedWorkspaceReviewSendsOnceAndRequiresAFreshAttachmentAfterAcknowledgement() {
        render();open();editWorkspace()
        reviewWorkspace()
        compose.onNodeWithTag("workspace-reviewed-directory").performScrollTo().assertTextEquals("/fixture/new project")
        grantWorkspaceConsent()
        capture("workspace-confirm","workspace-review-checked")
        compose.onNodeWithTag("workspace-confirm").performClick()
        compose.waitUntil(5000) {viewer.state.value.phase==CanonicalViewerPhase.Closed}
        assertEquals(1,repo.workspaceChanges);assertNull(viewer.state.value.workspaceSnapshot)
        scroll("canonical-viewer-list","workspace-result").assertTextEquals(Words.WorkspaceAcknowledged.en)
        assertEquals(1,repo.link.closes)
    }
    @Test fun largeBilingualWorkspaceFormKeepsKeyboardActionsReachableAndCancelHasNoEffect() {
        render(large=true);open();editWorkspace()
        compose.onNodeWithTag("workspace-directory").performScrollTo().performClick()
        compose.waitUntil(5000) {focusedDialogKeyboardVisible()}
        var previous:FocusedDialogViewport?=null;var stableAt=0L
        compose.waitUntil(5000) {
            val current=focusedDialogViewport();val now=android.os.SystemClock.uptimeMillis()
            if(current==null || previous!=current) {previous=current;stableAt=now;false} else now-stableAt>=250
        }
        val viewport=checkNotNull(previous)
        try {
            for((tag,word) in listOf("workspace-review" to Words.WorkspaceReview,"workspace-cancel" to Words.Cancel)) {
                val control=compose.onNodeWithTag(tag).assertIsDisplayed().assertIsEnabled().fetchSemanticsNode().boundsInWindow
                val bounds="tag=$tag control=$control viewport=$viewport"
                assertTrue("Complete workspace action above native IME: "+bounds,control.left+viewport.screenOffsetX>=viewport.visible.left && control.right+viewport.screenOffsetX<=viewport.visible.right && control.top+viewport.screenOffsetY>=viewport.visible.top && control.bottom+viewport.screenOffsetY<=viewport.visible.bottom)
                val text=word.localized(AppPreferences(chinese=true,pinyin=true))
                val native=focusedDialogCaptionScreenBounds(text,text)
                assertTrue("Complete workspace caption above IME: $bounds native=$native",viewport.visible.contains(native))
            }
        } catch(failure:Throwable) {
            runCatching {capture("workspace-review","workspace-form-large-failed")}
            throw failure
        }
        capture("workspace-review","workspace-form-large")
        reviewWorkspace(large=true,keyboardExpected=true)
        compose.waitUntil(5000) {!focusedDialogKeyboardVisible()}
        var lastCancel:android.graphics.Rect?=null;var cancelStableAt=0L
        compose.waitUntil(5000) {
            val text=Words.Cancel.localized(AppPreferences(chinese=true,pinyin=true))
            val bounds=focusedDialogCaptionScreenBounds(text,text);val now=android.os.SystemClock.uptimeMillis()
            if(lastCancel!=bounds) {lastCancel=bounds;cancelStableAt=now;false} else now-cancelStableAt>=250
        }
        grantWorkspaceConsent()
        compose.onNodeWithTag("workspace-confirm").assertIsDisplayed().assertIsEnabled()
        val cancel=compose.onNodeWithTag("workspace-cancel").assertIsDisplayed().fetchSemanticsNode().boundsInWindow.center
        val tapId=java.util.UUID.randomUUID().toString();var primary:Throwable?=null
        try {
            tapFocusedDialogWindowPoint(cancel.x,cancel.y,NativeDialogTapAction.WorkspaceCancel,tapId)
            compose.waitUntil(5000) {compose.onAllNodesWithTag("workspace-cancel").fetchSemanticsNodes().isEmpty()}
            assertEquals(0,repo.workspaceChanges)
        } catch(error:Throwable) {primary=error;throw error}
        finally {
            // One read-only observation even if dispatch reports WARNING/failure. It cannot accept the test or tap again.
            val present=runCatching {compose.onAllNodesWithTag("workspace-cancel").fetchSemanticsNodes().isNotEmpty()}
            try {writeNativeTapDiagnostic("workspace-cancel-observation-$tapId",buildJsonObject {
                put("schema",1);put("id",tapId);put("api",android.os.Build.VERSION.SDK_INT)
                put("cancelControlPresent",present.getOrNull()?.let(::JsonPrimitive) ?: JsonNull)
                put("observationAvailable",present.isSuccess);put("workspaceChanges",repo.workspaceChanges)
                put("viewerPhase",viewer.state.value.phase.name);put("readOnly",true)
            })} catch(diagnostic:Throwable) {if(primary!=null) primary.addSuppressed(diagnostic) else throw diagnostic}
        }
    }

    @Test fun workspaceReceiptShowsExactRequestIdAndAcknowledgementWithoutLeakingPrivateDetails() {
        val row=repo.link.receipt.copy(action=CanonicalWorkspaceAction.Id,state="acknowledged",requestSummary="private-directory-sentinel")
        var receipt by mutableStateOf(row)
        compose.setContent {HermesAppTheme(AppPreferences(chinese=false,pinyin=false,reducedMotion=true)) {CanonicalViewerReceiptCard(receipt,null,null)}}
        compose.onNodeWithTag("workspace-receipt-request-id").assertTextEquals(row.key)
        compose.onNodeWithText(Words.ManagementAcknowledged.en).assertIsDisplayed()
        compose.onAllNodesWithText("private-directory-sentinel",substring=true).assertCountEquals(0)
        compose.runOnUiThread {receipt=row.copy(state="confirmed")}
        compose.onNodeWithText(Words.ManagementAcknowledged.en).assertIsDisplayed()
        compose.onAllNodesWithText(Words.ManagementVerified.en).assertCountEquals(0)
    }

    @Test fun unknownWorkspaceReceiptExplainsExactHostInspectionWithoutInventingSuccess() {
        var row by mutableStateOf(repo.link.receipt.copy(action=CanonicalWorkspaceAction.Id,state="unknown"))
        compose.setContent {HermesAppTheme(AppPreferences(chinese=false,pinyin=false,reducedMotion=true)) {
            LazyColumn {item {CanonicalViewerReceiptCard(row,null,null)}}
        }}
        compose.onNodeWithTag("workspace-receipt-request-id").assertTextEquals(row.key)
        compose.onNodeWithTag("canonical-receipt-unknown-note").assertTextEquals(Words.WorkspaceUncertain.en).assertIsDisplayed()
        compose.onAllNodesWithText(Words.ManagementAcknowledged.en).assertCountEquals(0)
        compose.onAllNodesWithText(Words.ManagementVerified.en).assertCountEquals(0)
        compose.onAllNodesWithTag("canonical-receipt-review").assertCountEquals(0)
        compose.runOnUiThread {row=row.copy(state="acknowledged")}
        compose.onAllNodesWithTag("canonical-receipt-unknown-note").assertCountEquals(0)
        compose.onNodeWithText(Words.ManagementAcknowledged.en).assertIsDisplayed()
    }

    @Test fun privateReasoningAdvancesTheCursorWithoutEnteringVisibleActivity() {
        render();open()
        val secret="fixture-private-reasoning-sentinel"
        fun event(sequence:Long,type:String,text:String)=CanonicalFeedEvent.parse(buildJsonObject {
            put("type",type);put("session_id",owner.sessionId);put("replay_epoch",cursor.epoch);put("seq",sequence)
            put("payload",buildJsonObject {put("text",text);if(type=="status.update") put("kind","status")})
        },owner,cursor,65536)
        compose.runOnUiThread {
            repo.expectedApplied=cursor.copy(sequence=3)
            val events=listOf(event(1,"status.update","Fixture public activity"),event(2,"reasoning.delta",secret),event(3,"subagent.thinking",secret))
            check(repo.link.events.trySend(CanonicalFeedDelivery(CanonicalFeedStatus(CanonicalFeedPhase.Following,repo.expectedApplied,null,0),events)).isSuccess)
        }
        compose.waitUntil(5000) {viewer.state.value.cursor?.sequence==3L && repo.saves==2}
        val activity=viewer.state.value.activities
        assertEquals(3L,viewer.state.value.observed);assertEquals(listOf(1L,2L,3L),activity.map {it.sequence})
        assertEquals(listOf("Fixture public activity","",""),activity.map {it.text})
        assertEquals(listOf(Words.ViewerPrivateActivity,Words.ViewerPrivateActivity),activity.drop(1).map {it.kind})
        compose.onNodeWithTag("canonical-viewer-list").performScrollToNode(hasText(Words.ViewerPrivateActivity.en))
        compose.onAllNodesWithText(Words.ViewerPrivateActivity.en).onFirst().assertIsDisplayed()
        compose.onAllNodesWithText(secret,substring=true,useUnmergedTree=true).assertCountEquals(0)
        assertTrue(guard.active.value)
        capture("canonical-viewer-list","canonical-viewer-private-activity")
    }

    @Test fun readingAndCancellingAnUncheckedReviewCannotAdopt() {
        render();assertEquals(listOf(CanonicalSessionScope.Live),repo.reads);assertFalse(guard.active.value)
        review();assertEquals(0,repo.adoptions)
        compose.onNodeWithTag("canonical-open-cancel").performClick()
        compose.onNodeWithTag("canonical-open-confirm").assertDoesNotExist()
        assertEquals(0,repo.adoptions);assertEquals(0,repo.previousReads);assertFalse(guard.active.value)
    }
    @Test fun explicitConsentOpensOnceAndCloseReleasesTheActualInstallationGuard() {
        render();open();capture("canonical-following","canonical-viewer-following")
        assertEquals(1,repo.adoptions);assertTrue(repo.requireHeartbeat)
        assertTrue(guard.active.value);assertEquals(1,repo.saves);assertEquals(1,repo.link.beats)
        compose.onNodeWithTag("canonical-close").performClick()
        compose.waitUntil(5000) {!guard.active.value}
        assertEquals(1,repo.link.closes);assertEquals(CanonicalViewerPhase.Closed,viewer.state.value.phase)
        compose.onNodeWithTag("canonical-viewer-list").assertDoesNotExist()
    }
    @Test fun lifecycleStopClosesTheLinkAndResumeNeverReopensIt() {
        render();open()
        compose.runOnUiThread {lifecycleOwner.registry.currentState=Lifecycle.State.CREATED}
        compose.waitUntil(5000) {!guard.active.value && repo.link.closes==1}
        compose.runOnUiThread {lifecycleOwner.registry.currentState=Lifecycle.State.RESUMED}
        compose.waitForIdle();assertEquals(CanonicalViewerPhase.Closed,viewer.state.value.phase)
        assertEquals(1,repo.adoptions);assertEquals(1,repo.reads.size)
        compose.onNodeWithTag("canonical-following").assertDoesNotExist()
    }
    @Test fun continuedChatLoadsEarlierSavedMessagesAndReturnsToNewest() {
        sharedMode = true
        repo.transcriptFixture = true
        val project = HostProjectInfo("project-fixture", "fixture-project", "Fixture project", null, null, null,
            null, "/fixture/catalog-path", false, 1, emptyList())
        render(selection = CanonicalViewerSelection(target, home, 1, owner.sessionId, sourceProject = project))
        consent()
        compose.onNodeWithTag("canonical-open-confirm").performClick()
        compose.waitUntil(5000) { viewer.state.value.transcript.page != null }
        scroll("canonical-viewer-list", "canonical-profile").assertTextEquals(target.profile)
        scroll("canonical-viewer-list", "canonical-source-project").assertTextEquals(project.name)
        scroll("canonical-viewer-list", "canonical-workspace-open").performClick()
        scroll("canonical-viewer-list", "canonical-workspace-path").assertTextEquals("/fixture/private-project")
        compose.onNodeWithTag("workspace-edit").assertDoesNotExist()
        val list = compose.onNodeWithTag("canonical-viewer-list")
        list.performScrollToNode(hasText("Newest fixture message"))
        compose.onNodeWithText("Newest fixture message").assertIsDisplayed()
        scroll("canonical-viewer-list", "canonical-transcript-older").performClick()
        list.performScrollToNode(hasText("Earlier fixture message"))
        compose.onNodeWithText("Earlier fixture message").assertIsDisplayed()
        scroll("canonical-viewer-list", "canonical-transcript-latest").performClick()
        list.performScrollToNode(hasText("Newest fixture message"))
        compose.onNodeWithText("Newest fixture message").assertIsDisplayed()
        assertTrue(sent.isEmpty())
        assertEquals(1, repo.adoptions)
    }

    private fun fixtureWav(): ByteArray {
        val sampleRate = 16_000
        val dataBytes = 10 * sampleRate * Short.SIZE_BYTES
        return ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(36 + dataBytes).put("WAVE".toByteArray())
            put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            putInt(sampleRate).putInt(2 * sampleRate).putShort(2).putShort(16)
            put("data".toByteArray()).putInt(dataBytes)
        }.array()
    }

    /** Replaces only the system picker. The URI, cross-UID permission, descriptor and app writer are real. */
    private inner class DocumentPicker : ActivityResultRegistry(), ActivityResultRegistryOwner, AutoCloseable {
        override val activityResultRegistry: ActivityResultRegistry get() = this
        private val context = InstrumentationRegistry.getInstrumentation().targetContext
        private val controls = Uri.parse("content://org.hermesmobile.app.test.images")
        private val resolver = context.contentResolver
        private val uri = Uri.parse(checkNotNull(resolver.call(controls, "document-create", null, null)?.getString("uri")))
        private var request: Int? = null

        override fun <I, O> onLaunch(
            requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?
        ) {
            assertNull(request)
            val intent = contract.createIntent(context, input)
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
            assertEquals("text/plain", intent.type)
            assertEquals("Signal-Grove.txt", intent.getStringExtra(Intent.EXTRA_TITLE))
            assertNull(intent.data)
            assertNull(intent.clipData)
            request = requestCode
        }

        private fun control(method: String) =
            checkNotNull(resolver.call(controls, method, DocumentsContract.getDocumentId(uri), null))

        fun deliver() = compose.runOnIdle {
            assertTrue(dispatchResult(checkNotNull(request), Activity.RESULT_OK, Intent().setData(uri)))
        }
        fun revoke() { control("document-revoke") }
        fun checkEmpty() {
            val info = control("document-check")
            assertEquals(0, info.getInt("writes", -1))
            assertEquals(0L, info.getLong("length", -1))
        }
        fun checkOneWrite(expected: ByteArray) {
            val info = control("document-check")
            assertEquals(1, info.getInt("writes", -1))
            assertEquals(expected.size.toLong(), info.getLong("length", -1))
            assertArrayEquals(expected, checkNotNull(resolver.openInputStream(uri)).use { it.readBytes() })
        }
        override fun close() { control("document-close") }
    }

    private fun chooseReceivedDocument(picker: DocumentPicker?): CanonicalViewerSelection {
        sharedMode = true
        repo.completionKind = CanonicalCompletionMediaKind.Text
        repo.completionBytes = "Synthetic export • line one\nline two\n".toByteArray()
        val selection = CanonicalViewerSelection(target, home, 1, owner.sessionId)
        compose.runOnUiThread {
            access = CanonicalViewerAccess(target, home, 1, ManagementClient(target.url, false), tokens)
            lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED
            viewer.loadSelection(selection, continueChat = true)
        }
        compose.waitUntil(5_000) { viewer.state.value.review != null }
        compose.setContent {
            HermesAppTheme(AppPreferences(chinese = false, pinyin = false, reducedMotion = true)) {
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides (picker ?: checkNotNull(LocalActivityResultRegistryOwner.current)),
                    androidx.lifecycle.compose.LocalLifecycleOwner provides
                        (if (picker == null) androidx.lifecycle.compose.LocalLifecycleOwner.current else lifecycleOwner)
                ) {
                    val state by viewer.state.collectAsState()
                    MessengerMediaHost(viewer, selection) {
                        state.transcript.page?.messages?.singleOrNull()?.let { message ->
                            androidx.compose.foundation.layout.Column {
                                MessengerIncomingContent(
                                    MessengerBubble(false, message.text, null, incoming = messengerLiveIncoming(message)),
                                    target.apiScope + ":" + owner.sessionId
                                )
                            }
                        }
                    }
                }
            }
        }
        compose.runOnIdle { viewer.approve(checkNotNull(viewer.state.value.review), fresh = false) }
        awaitCompletionControl("canonical-completion-document-review")
        compose.runOnIdle { assertEquals(0, repo.completionReads) }
        compose.onNodeWithTag("canonical-completion-document-review").assertIsEnabled().performClick()
        awaitCompletionControl("messenger-document-review-export")
        compose.onNodeWithTag("messenger-document-review-export").performScrollTo().assertIsEnabled().performClick()
        awaitCompletionControl("messenger-document-choose")
        compose.runOnIdle {
            assertEquals(1, repo.completionReads)
            assertEquals(-1, checkNotNull(repo.verifiedCompletion).readAt(0L, ByteArray(1), 0, 1))
        }
        compose.onNodeWithTag("messenger-document-choose").performClick()
        compose.waitForIdle()
        picker?.checkEmpty()
        return selection
    }

    @Test fun messengerDocumentPickerRequiresExactReattachmentAndOneExplicitExport() {
        // The extra run uses Android's real picker on a disposable emulator. The driver must
        // explicitly choose an empty file in Downloads and compare its bytes after the test.
        if (InstrumentationRegistry.getArguments().getString("systemDocumentPicker") == "downloads") {
            check(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk"))
            chooseReceivedDocument(null)
            compose.waitUntil(90_000) {
                // DocumentsUI owns the window until the user has selected a destination.
                compose.onAllNodesWithTag("messenger-document-confirm")
                    .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            compose.runOnIdle { assertEquals(1, repo.completionReads) }
            compose.onNodeWithTag("messenger-document-confirm").assertIsEnabled().performClick()
            awaitCompletionControl("messenger-document-export-result")
            compose.onNodeWithTag("messenger-document-export-result").assertTextEquals(DocumentExportWords.Saved.en)
            compose.runOnIdle {
                assertEquals(2, repo.completionReads)
                assertTrue(sent.isEmpty())
            }
            return
        }
        DocumentPicker().use { picker ->
            val selection = chooseReceivedDocument(picker)
            compose.runOnIdle {
                lifecycleOwner.registry.currentState = Lifecycle.State.CREATED
                viewer.suspendForReconnect()
            }
            picker.deliver()
            compose.runOnIdle { lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED }
            compose.waitUntil(5_000) { compose.onAllNodesWithText(DocumentExportWords.Wait.en).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("messenger-document-confirm").assertDoesNotExist()
            picker.checkEmpty()
            compose.runOnIdle {
                assertEquals(1, repo.completionReads)
                assertTrue(repo.completionOfferCursors.isEmpty())
                repo.link = Link()
                viewer.reconnect(selection)
            }
            compose.waitUntil(5_000) { viewer.state.value.review != null }
            compose.runOnIdle { viewer.approve(checkNotNull(viewer.state.value.review), fresh = false) }
            awaitCompletionControl("messenger-document-confirm")
            picker.checkEmpty()
            val confirm = checkNotNull(compose.onNodeWithTag("messenger-document-confirm")
                .assertIsEnabled().fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            // Simulate two rapid activations before recomposition. Only the first owns the result.
            compose.runOnIdle { confirm(); confirm() }
            awaitCompletionControl("messenger-document-export-result")
            compose.onNodeWithTag("messenger-document-export-result").assertTextEquals(DocumentExportWords.Saved.en)
            compose.runOnIdle {
                assertEquals(2, repo.completionReads)
                assertEquals(listOf<String?>(null, null), repo.completionOfferCursors)
                assertEquals(-1, checkNotNull(repo.verifiedCompletion).readAt(0L, ByteArray(1), 0, 1))
                assertTrue(sent.isEmpty())
            }
            // The confirmed action is gone. Never invoke semantics on a detached Compose node.
            compose.onNodeWithTag("messenger-document-confirm").assertDoesNotExist()
            picker.checkOneWrite(checkNotNull(repo.completionBytes))
        }
    }

    @Test fun messengerDocumentExportRefusesStaleGrantAtTheLastTap() {
        DocumentPicker().use { picker ->
            chooseReceivedDocument(picker)
            picker.deliver()
            awaitCompletionControl("messenger-document-confirm")
            picker.checkEmpty()
            val confirm = checkNotNull(compose.onNodeWithTag("messenger-document-confirm")
                .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            compose.runOnIdle {
                grantRevision.value = 2L
                confirm()
            }
            awaitCompletionControl("messenger-document-export-result")
            compose.onNodeWithTag("messenger-document-export-result").assertTextEquals(DocumentExportWords.Failed.en)
            picker.checkEmpty()
            compose.runOnIdle {
                assertEquals(1, repo.completionReads)
                assertTrue(repo.completionOfferCursors.isEmpty())
            }
        }
    }

    @Test fun messengerDocumentExportRejectsRevokedDestinationWithoutFallback() {
        DocumentPicker().use { picker ->
            chooseReceivedDocument(picker)
            picker.deliver()
            awaitCompletionControl("messenger-document-confirm")
            picker.checkEmpty()
            picker.revoke()
            compose.onNodeWithTag("messenger-document-confirm").performClick()
            awaitCompletionControl("messenger-document-export-result")
            compose.onNodeWithTag("messenger-document-export-result").assertTextEquals(DocumentExportWords.Failed.en)
            picker.checkEmpty()
            compose.runOnIdle {
                assertEquals(2, repo.completionReads)
                assertEquals(-1, checkNotNull(repo.verifiedCompletion).readAt(0L, ByteArray(1), 0, 1))
            }
        }
    }

    @Test fun scheduledVoiceNoteReadsOnlyOnTapAndReleasesOnGrantChange() {
        repo.completionBytes = fixtureWav()
        sharedMode = true
        render(large = true, selection = CanonicalViewerSelection(target, home, 1, owner.sessionId))
        consent()
        compose.onNodeWithTag("canonical-open-confirm").performClick()
        compose.waitUntil(5_000) { viewer.state.value.transcript.page != null }
        val play = scroll("canonical-viewer-list", "canonical-completion-play")
        compose.runOnIdle { assertEquals(0, repo.completionReads) }

        // Keep normal frame scheduling while Android prepares and plays the real WAV.
        // Freezing the Compose clock across scroll and retention actions can prevent layout progress.
        play.assertIsEnabled().performClick()
        val settledStates = listOf("Playing", "Playback finished", "This attachment could not be played.")
        var observed: String? = null
        compose.waitUntil(10_000) {
            observed = settledStates.firstOrNull { compose.onAllNodesWithText(it, substring = true).fetchSemanticsNodes().isNotEmpty() }
            observed != null
        }
        assertEquals("Observed preview state", "Playing", observed)
        val keep = "canonical-completion-keep"
        val remove = "canonical-completion-remove"
        compose.onNodeWithTag(keep).performScrollTo().assertIsEnabled().performClick()
        awaitCompletionControl(remove)
        compose.onNodeWithTag(remove).performScrollTo().assertIsEnabled().performClick()
        awaitCompletionControl(keep)
        compose.runOnIdle {
            assertEquals("Keep and Remove must reuse the verified bytes", 1, repo.completionReads)
            val asset = checkNotNull(repo.verifiedCompletion)
            assertEquals(1, asset.readAt(0L, ByteArray(1), 0, 1))
            access = CanonicalViewerAccess(target, home, 2, ManagementClient(target.url, false), tokens)
            grantRevision.value = 2L
        }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Playing", substring = true).fetchSemanticsNodes().isEmpty() &&
                compose.onAllNodesWithTag("canonical-completion-close").fetchSemanticsNodes().isEmpty()
        }
        compose.runOnIdle {
            assertEquals(1, repo.completionReads)
            assertEquals(-1, checkNotNull(repo.verifiedCompletion).readAt(0L, ByteArray(1), 0, 1))
        }
    }

    private fun scheduledPicture(): ByteArray {
        val png = Bitmap.createBitmap(24, 12, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use { output ->
                png.eraseColor(android.graphics.Color.DKGRAY)
                check(png.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally {
            png.recycle()
        }
    }

    @Test fun scheduledPictureIsFetchedOnTapAndCanBeKeptOrRemovedFromThePreview() {
        repo.completionBytes = scheduledPicture()
        repo.completionKind = CanonicalCompletionMediaKind.Png
        sharedMode = true
        render(selection = CanonicalViewerSelection(target, home, 1, owner.sessionId))
        consent()
        compose.onNodeWithTag("canonical-open-confirm").performClick()
        compose.waitUntil(5_000) { viewer.state.value.transcript.page != null }
        val open = scroll("canonical-viewer-list", "canonical-completion-picture-open")
        compose.onNodeWithTag("canonical-completion-picture").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, repo.completionReads) }
        open.performClick()
        awaitCompletionControl("canonical-completion-picture")
        compose.onNodeWithTag("canonical-completion-picture").assertIsDisplayed()
        awaitCompletionControl("canonical-completion-keep")
        compose.onNodeWithTag("canonical-completion-keep").performScrollTo().assertIsEnabled().performClick()
        awaitCompletionControl("canonical-completion-remove")
        compose.onNodeWithTag("canonical-completion-close").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("canonical-completion-picture").fetchSemanticsNodes().isEmpty()
        }
        compose.runOnIdle { assertEquals(-1, checkNotNull(repo.verifiedCompletion).readAt(0, ByteArray(1), 0, 1)) }
        scroll("canonical-viewer-list", "canonical-completion-picture-open").performClick()
        awaitCompletionControl("canonical-completion-picture")
        compose.onNodeWithTag("canonical-completion-picture").assertIsDisplayed()
        compose.runOnIdle { assertEquals("Saved picture opens without a second range request", 1, repo.completionReads) }
        compose.onNodeWithTag("canonical-completion-remove").performScrollTo().assertIsEnabled().performClick()
        awaitCompletionControl("canonical-completion-keep")
        compose.runOnIdle { assertEquals(1, repo.completionReads) }
        compose.runOnIdle {
            access = CanonicalViewerAccess(target, home, 2, ManagementClient(target.url, false), tokens)
            grantRevision.value = 2L
        }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("canonical-completion-picture").fetchSemanticsNodes().isEmpty()
        }
        compose.runOnIdle { assertEquals(-1, checkNotNull(repo.verifiedCompletion).readAt(0, ByteArray(1), 0, 1)) }
    }

    @Test fun savedScheduledPictureRequiresFreshReceiptToKeepAndToPlay() {
        repo.completionBytes = scheduledPicture()
        repo.completionKind = CanonicalCompletionMediaKind.Png
        repo.completionAttachmentId = "f".repeat(64)
        sharedMode = true
        render(selection = CanonicalViewerSelection(target, home, 1, owner.sessionId))
        consent()
        compose.onNodeWithTag("canonical-open-confirm").performClick()
        compose.waitUntil(5_000) { viewer.state.value.transcript.page != null }
        val picture = "canonical-completion-picture"
        val keep = "canonical-completion-keep"
        val remove = "canonical-completion-remove"

        scroll("canonical-viewer-list", "canonical-completion-picture-open").performClick()
        awaitCompletionControl(picture)
        awaitCompletionControl(keep)
        compose.runOnIdle {
            assertEquals(1, repo.completionReads)
            assertTrue("No metadata request before uncached playback", repo.completionOfferCursors.isEmpty())
            repo.completionOfferVisible = false
        }
        compose.onNodeWithTag(keep).performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText(RetainedMediaWords.ChangeFailed.en).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(remove).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf<String?>(null), repo.completionOfferCursors)
            assertEquals(1, repo.completionReads)
            repo.completionOfferVisible = true
        }
        compose.onNodeWithTag(keep).performScrollTo().assertIsEnabled().performClick()
        awaitCompletionControl(remove)
        compose.onNodeWithTag("canonical-completion-close").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(picture).fetchSemanticsNodes().isEmpty() }

        scroll("canonical-viewer-list", "canonical-completion-picture-open").performClick()
        awaitCompletionControl(picture)
        compose.runOnIdle {
            assertEquals(listOf<String?>(null, null, null), repo.completionOfferCursors)
            assertEquals("The checked cache hit uses no additional media range", 1, repo.completionReads)
        }
        compose.onNodeWithTag("canonical-completion-close").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(picture).fetchSemanticsNodes().isEmpty() }
        compose.runOnIdle { repo.completionOfferVisible = false }

        scroll("canonical-viewer-list", "canonical-completion-picture-open").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("This picture could not be opened.").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(picture).assertDoesNotExist()
        compose.onNodeWithTag(remove).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf<String?>(null, null, null, null), repo.completionOfferCursors)
            assertEquals("Stale retained media may not fall through to a range load", 1, repo.completionReads)
            repo.completionOfferVisible = true
        }

        compose.onNodeWithTag("canonical-completion-close").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("canonical-completion-close").fetchSemanticsNodes().isEmpty()
        }
        scroll("canonical-viewer-list", "canonical-completion-picture-open").performClick()
        awaitCompletionControl(picture)
        awaitCompletionControl(remove)
        compose.onNodeWithTag(remove).performScrollTo().assertIsEnabled().performClick()
        awaitCompletionControl(keep)
        compose.runOnIdle { assertEquals(1, repo.completionReads) }
    }

    @Test fun pausingScheduledPictureCancelsItsPendingReadBeforeAnotherFrame() {
        repo.completionBytes = scheduledPicture()
        repo.completionKind = CanonicalCompletionMediaKind.Png
        repo.holdCompletionRead = true
        sharedMode = true
        render(selection = CanonicalViewerSelection(target, home, 1, owner.sessionId))
        consent()
        compose.onNodeWithTag("canonical-open-confirm").performClick()
        compose.waitUntil(5_000) { viewer.state.value.transcript.page != null }
        scroll("canonical-viewer-list", "canonical-completion-picture-open").performClick()
        compose.waitUntil(5_000) { repo.completionReads == 1 }

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnUiThread { lifecycleOwner.registry.currentState = Lifecycle.State.STARTED }
            compose.waitUntil(5_000) { repo.completionCancelled.isCompleted }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithTag("canonical-completion-picture").assertDoesNotExist()
    }

    private fun awaitCompletionControl(tag: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1 }
    }

    @Test fun continuedProjectChatShowsVerifiedWorkspaceOnlyAfterOpeningTheReviewedRoot() {
        sharedMode = true
        val project = HostProjectInfo("project-fixture", "fixture-project", "Fixture project", null, null, null,
            null, "/fixture/catalog-path", false, 1, emptyList())
        render(selection = CanonicalViewerSelection(target, home, 1, owner.sessionId, sourceProject = project))
        consent()
        compose.onNodeWithTag("canonical-open-confirm").performClick()
        compose.waitUntil(5000) { viewer.state.value.phase == CanonicalViewerPhase.Following }

        scroll("canonical-viewer-list", "canonical-project-files").assertTextContains("Verify worker workspace").performClick()
        scroll("project-files-dialog", "project-files-reviewed-root").assertTextEquals("E:\\fixture\\project")
        assertNull(viewer.state.value.verifiedWorkspace)
        assertEquals(0, repo.link.workerPrepares)
        compose.onNodeWithTag("project-files-close").performClick()
        compose.onNodeWithTag("canonical-verified-workspace").assertDoesNotExist()

        scroll("canonical-viewer-list", "canonical-project-files").performClick()
        scroll("project-files-dialog", "project-files-reviewed-root").assertTextEquals("E:\\fixture\\project")
        compose.onNodeWithTag("project-files-confirm").performClick()
        scroll("project-files-dialog", "project-files-entry").assertIsDisplayed()
        compose.onNodeWithTag("project-files-close").performClick()
        scroll("canonical-viewer-list", "canonical-verified-workspace")
            .assertTextContains("Worker workspace verified at", substring = true)
        scroll("canonical-viewer-list", "canonical-verified-root").assertTextEquals("E:\\fixture\\project")
        compose.onNodeWithText("FIXTURE-WORKER · fixture-project").assertIsDisplayed()
        assertEquals(1, repo.link.workerPrepares)
        assertEquals(1, repo.adoptions)
        assertTrue(sent.isEmpty())

        compose.runOnUiThread { lifecycleOwner.registry.currentState = Lifecycle.State.CREATED }
        compose.waitUntil(5000) { viewer.state.value.phase == CanonicalViewerPhase.Closed }
        assertNull(viewer.state.value.verifiedWorkspace)
    }

    @Test fun savedChatContinuationCannotRetargetAHeldViewToMatchingIdInAnotherProfile() {
        sharedMode = true
        repo.transcriptFixture = true
        val original = CanonicalViewerSelection(target, home, 1, owner.sessionId)
        val selection = mutableStateOf<CanonicalViewerSelection?>(original)
        renderSavedChatContinuation(selection)
        consent()
        compose.onNodeWithTag("canonical-open-confirm").performClick()
        compose.waitUntil(5000) { viewer.state.value.transcript.page != null }
        compose.onNodeWithTag("canonical-viewer-list").performScrollToNode(hasText("Newest fixture message"))
        compose.onNodeWithText("Newest fixture message").assertIsDisplayed()
        compose.runOnUiThread { repo.link.events.close() }
        compose.waitUntil(5000) { viewer.state.value.phase == CanonicalViewerPhase.Held }

        val replacement = target.copy(profile = "field")
        val replacementProfile = "/fixture/field-home"
        val replacementHome = checkNotNull(PluginHome.project(JsonPrimitive(replacementProfile))).identity()
        repo.alternateAuthority = CanonicalRuntimeBinding(replacement, replacementHome, replacementProfile, "field-runtime", 1)
        compose.runOnUiThread {
            viewer.close()
            selection.value = null
            access = null
        }
        compose.waitForIdle()
        compose.runOnUiThread {
            access = CanonicalViewerAccess(replacement, replacementHome, 2, ManagementClient(target.url, false), tokens)
            grantRevision.value = 2
            selection.value = CanonicalViewerSelection(replacement, replacementHome, 2, original.sessionId)
        }
        compose.onNodeWithText(Words.ManagementReviewChanged.en).assertIsDisplayed()
        compose.onNodeWithText("Newest fixture message").assertDoesNotExist()
        compose.onNodeWithTag("canonical-open-confirm").assertDoesNotExist()
        compose.onNodeWithTag("shared-chat-draft").assertDoesNotExist()
        compose.onNodeWithTag("shared-chat-verify").assertDoesNotExist()
        compose.runOnUiThread {
            access = CanonicalViewerAccess(target, home, 3, ManagementClient(target.url, false), tokens)
            grantRevision.value = 3
            selection.value = original.copy(contextGeneration = 3)
        }
        compose.onNodeWithText(Words.ManagementReviewChanged.en).assertIsDisplayed()
        assertEquals(listOf(target), repo.inventoryTargets)
        assertEquals(1, repo.adoptions)
        assertTrue(sent.isEmpty())

        compose.onNodeWithText(Words.Close.en).performClick()
        compose.onNodeWithText(Words.ManagementReviewChanged.en).assertDoesNotExist()
        compose.runOnUiThread { shown = true }
        compose.waitUntil(5000) { viewer.state.value.review != null }
        compose.onNodeWithTag("canonical-open-confirm").assertIsNotEnabled()
        assertEquals(listOf(target, target), repo.inventoryTargets)
        assertEquals(1, repo.adoptions)
    }

    @Test fun savedChatContinuationRejectsChangedActorOnTheSameProfileAndHome() {
        sharedMode = true
        val original = CanonicalViewerSelection(target, home, 1, owner.sessionId)
        val selection = mutableStateOf<CanonicalViewerSelection?>(original)
        val replacement = target.copy(actor = "fixture · other-owner")
        repo.alternateAuthority = CanonicalRuntimeBinding(replacement, home, profile, binding.instanceId, binding.authorityEpoch)
        renderSavedChatContinuation(selection)
        consent()
        compose.onNodeWithTag("canonical-open-confirm").assertIsEnabled()

        compose.runOnUiThread {
            viewer.close()
            val otherLogin = ManagementTokens("fixture-other-access", "fixture-other-refresh",
                tokens.provider, "other-owner", tokens.expiresAt)
            access = CanonicalViewerAccess(replacement, home, 2, ManagementClient(target.url, false), otherLogin)
            grantRevision.value = 2
            selection.value = original.copy(target = replacement, contextGeneration = 2)
        }

        compose.onNodeWithText(Words.ManagementReviewChanged.en).assertIsDisplayed()
        compose.onNodeWithTag("canonical-open-confirm").assertDoesNotExist()
        assertEquals(listOf(target), repo.inventoryTargets)
        assertEquals(0, repo.adoptions)
        assertTrue(sent.isEmpty())

        compose.onNodeWithText(Words.Close.en).performClick()
        compose.onNodeWithText(Words.ManagementReviewChanged.en).assertDoesNotExist()
        compose.runOnUiThread { shown = true }
        compose.waitUntil(5000) { viewer.state.value.review != null }
        compose.onNodeWithTag("canonical-open-confirm").assertIsNotEnabled()
        assertEquals(listOf(target, replacement), repo.inventoryTargets)
    }

    @Test fun savedChatContinuationKeepsSameAuthorityRenewalBehindFreshReview() {
        sharedMode = true
        val original = CanonicalViewerSelection(target, home, 1, owner.sessionId)
        val selection = mutableStateOf<CanonicalViewerSelection?>(original)
        renderSavedChatContinuation(selection)
        consent()
        compose.onNodeWithTag("canonical-open-confirm").assertIsEnabled()

        compose.runOnUiThread {
            viewer.close()
            val renewed = ManagementTokens("fixture-renewed-access", "fixture-renewed-refresh",
                tokens.provider, tokens.userId, tokens.expiresAt)
            access = CanonicalViewerAccess(target, home, 2, ManagementClient(target.url, false), renewed)
            grantRevision.value = 2
            selection.value = original.copy(contextGeneration = 2)
        }
        compose.waitUntil(5000) { repo.inventoryTargets.size == 2 && viewer.state.value.review != null }
        compose.onNodeWithTag("canonical-open-confirm").assertIsNotEnabled()
        compose.onNodeWithTag("canonical-consent").assertIsOff()
        compose.onNodeWithText(Words.ManagementReviewChanged.en).assertDoesNotExist()
        assertEquals(listOf(target, target), repo.inventoryTargets)
        assertEquals(0, repo.adoptions)
        assertTrue(sent.isEmpty())
    }

    @Test fun continuingChatShowsLastSyncAndOffersANewReviewAfterReturning() {
        sharedMode = true
        render(selection = CanonicalViewerSelection(target, home, 1, owner.sessionId))
        consent()
        compose.onNodeWithTag("canonical-open-confirm").performClick()
        compose.waitUntil(5000) { viewer.state.value.phase == CanonicalViewerPhase.Following }
        scroll("canonical-viewer-list", "canonical-last-sync")
            .assertTextContains("Last conversation sync:", substring = true)
        compose.runOnUiThread { lifecycleOwner.registry.currentState = Lifecycle.State.CREATED }
        compose.waitUntil(5000) { !guard.active.value && repo.link.closes == 1 }
        compose.runOnUiThread { lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED }
        scroll("canonical-viewer-list", "canonical-reconnect").performClick()
        compose.waitUntil(5000) { viewer.state.value.review != null }
        compose.onNodeWithTag("canonical-open-confirm").assertIsNotEnabled()
        assertEquals(1, repo.adoptions)
        assertEquals(listOf(CanonicalSessionScope.Stored, CanonicalSessionScope.Stored), repo.reads)
    }

    @Test fun removingTheDialogFromCompositionClosesItsLink() {
        render();open();compose.runOnUiThread {shown=false}
        compose.waitUntil(5000) {!guard.active.value && repo.link.closes==1}
        assertEquals(CanonicalViewerPhase.Closed,viewer.state.value.phase);assertEquals(1,repo.adoptions)
    }
    @Test fun changedAuthenticatedContextCannotReuseACheckedConsent() {
        render();review();consent();compose.onNodeWithTag("canonical-open-confirm").assertIsEnabled()
        compose.runOnUiThread {access=null;available=false}
        compose.waitForIdle();compose.onNodeWithTag("canonical-open-confirm").assertDoesNotExist()
        assertEquals(0,repo.adoptions);assertEquals(0,repo.previousReads);assertFalse(guard.active.value)
    }
    @Test fun anUncertainReceiptDisablesResumeAndReturnsToReceiptInspection() {
        render(pending=true)
        scroll("canonical-viewer-list","canonical-review-fixture-history").assertIsNotEnabled()
        scroll("canonical-viewer-list","canonical-return-receipts").performClick()
        compose.onNodeWithTag("canonical-viewer-list").assertDoesNotExist()
        assertEquals(0,repo.adoptions);assertFalse(guard.active.value)
    }
    @Test fun storedInventoryStillNeedsFreshConsentAndCanSkipOnlyTheSavedCursor() {
        render();scroll("canonical-viewer-list","canonical-stored").performClick()
        compose.waitUntil(5000) {viewer.state.value.scope==CanonicalSessionScope.Stored && !viewer.state.value.busy}
        assertEquals(listOf(CanonicalSessionScope.Live,CanonicalSessionScope.Stored),repo.reads)
        review();scroll("canonical-open-review","canonical-fresh").performClick();consent()
        compose.onNodeWithTag("canonical-open-confirm").performClick()
        compose.waitUntil(5000) {viewer.state.value.phase==CanonicalViewerPhase.Following}
        assertEquals(0,repo.previousReads);assertEquals(1,repo.adoptions);assertTrue(repo.requireHeartbeat)
    }
    @Test fun largeBilingualConsentAndBothDecisionsStayReachable() {
        render(large=true);review();consent()
        compose.onNodeWithTag("canonical-open-confirm").assertIsDisplayed().assertIsEnabled()
        capture("canonical-open-confirm","canonical-viewer-large-review")
        compose.onNodeWithTag("canonical-open-cancel").assertIsDisplayed().performClick()
        assertEquals(0,repo.adoptions);assertFalse(guard.active.value)
    }
    @Test fun unavailableProfileTransportExplainsTheWebappAddressInAllEnabledLanguages() {
        repo.adoptError=CanonicalProfileTransportUnavailable();render(large=true);review();consent()
        compose.onNodeWithTag("canonical-open-confirm").performClick()
        compose.waitUntil(5000) {viewer.state.value.phase==CanonicalViewerPhase.Held && !guard.active.value}
        scroll("canonical-viewer-list","canonical-error").assertTextEquals(Words.ViewerProfileTransportUnavailable.localized(AppPreferences(chinese=true,pinyin=true)))
        compose.waitForIdle();assertEquals(1,repo.adoptions);assertEquals(0,repo.saves)
        capture("canonical-error","profile-ticket-unavailable-large")
    }
    @Test fun unsupportedHeartbeatShowsAnExplainedHoldWithoutAutomaticRetry() {
        repo.adoptError=CanonicalNotSupported();render();review();consent()
        compose.onNodeWithTag("canonical-open-confirm").performClick()
        compose.waitUntil(5000) {viewer.state.value.phase==CanonicalViewerPhase.Held && !guard.active.value}
        scroll("canonical-viewer-list","canonical-error").assertTextEquals(Words.ViewerUnsupported.en)
        compose.waitForIdle();assertEquals(1,repo.adoptions);assertEquals(0,repo.saves)
    }
}
