package org.hermesmobile.app.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.hermesmobile.app.HermesApplication
import org.hermesmobile.app.local.NotebookHandoffDraft
import org.hermesmobile.app.local.NotebookHandoffReview
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import java.util.UUID

/** The same verified history gates both standalone and in-app Messenger. A local
 * conversation key alone does not establish the current server session. */
internal class MessengerHistoryIdentity {
    private val verified = MutableStateFlow("")
    val key = verified.asStateFlow()
    private var scope = ""
    private var remote = ""

    fun clear() {
        scope = ""
        remote = ""
        verified.value = ""
    }

    fun confirm(chat: Conversation) {
        if (chat.scope.isBlank() || chat.scope in setOf("demo", "unconfigured") ||
            chat.key.isBlank() || chat.remoteId.isBlank() ||
            !canSendMessengerApi(chat, chat.key, chat.scope)) return clear()
        scope = chat.scope
        remote = chat.remoteId
        verified.value = chat.key
    }

    fun accepts(chat: Conversation?, selected: String, partition: String): Boolean =
        partition.isNotBlank() && partition != "demo" && partition != "unconfigured" &&
            canSendMessengerApi(chat, selected, partition) &&
            (if (selected.isEmpty()) chat == null else chat != null && verified.value == selected &&
                scope == partition && remote == chat.remoteId)
}

/** A compatibility completion has no server session contract. Its local identity
 * must not be retargeted by an unsolicited session_id either. */
internal fun Conversation.checkTargetedEcho(returned: String) {
    if (scope != "demo" && transport != "compat" && transport != "demo")
        requireMessengerEcho(remoteId, returned)
}

@OptIn(ExperimentalCoroutinesApi::class)
class HermesViewModel(application: Application) : AndroidViewModel(application) {
    private val graph=application as HermesApplication
    private val dao=graph.database.dao()
    private val connection=HermesConnectionRepository(application)
    private val sessionRepo=HermesSessionRepository(dao,graph.images)
    private val jobsRepo=HermesJobsRepository(dao)
    private val interactionsRepo=InteractionRepository(dao)
    val preferences=graph.preferences.flow.stateIn(viewModelScope,SharingStarted.Eagerly,AppPreferences())
    private val scope=MutableStateFlow("demo")
    val profileScope: StateFlow<String> get()=scope.asStateFlow()
    val savedConnections=MutableStateFlow<List<SavedConnection>>(emptyList())
    private suspend fun reloadConnections() {savedConnections.value=withContext(Dispatchers.IO) {graph.credentials.profiles()}}
    val jobBusy=MutableStateFlow(false)
    val serverOperations=scope.flatMapLatest {dao.serverOperations(it)}.stateIn(viewModelScope,SharingStarted.Eagerly,emptyList())
    val sessionDetailsLoading=MutableStateFlow(false)
    val jobOperations=scope.flatMapLatest {dao.jobOperations(it)}.stateIn(viewModelScope,SharingStarted.Eagerly,emptyList())
    val selected=MutableStateFlow("")
    val conversations=scope.flatMapLatest { dao.conversations(it) }.stateIn(viewModelScope,SharingStarted.Eagerly,emptyList())
    val messages=selected.flatMapLatest { if(it.isBlank()) flowOf(emptyList()) else dao.messages(it) }.stateIn(viewModelScope,SharingStarted.Eagerly,emptyList())
    val tasks=dao.tasks().stateIn(viewModelScope,SharingStarted.Eagerly,emptyList())
    internal val taskCaptureSources = graph.database.phoneCaptures().taskSources()
        .map { links -> links.associate { it.taskId to it.captureId } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())
    private val todayDao = graph.database.today()
    private val todayTerminal = (RunStates.terminal + "idle").toList()
    internal val todayUnprocessed = todayDao.unprocessedCaptures()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)
    internal val todayNotebook = graph.database.phoneNotebooks().lastOpened()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    internal val todayApprovals = scope.flatMapLatest { partition ->
        todayDao.pendingApprovals(partition, todayTerminal)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    internal val todayRuns = scope.flatMapLatest(todayDao::completedRuns)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    internal val todayRemoteSnapshot = MutableStateFlow<TodayRemoteSnapshot?>(null)
    internal val todayRefreshing = MutableStateFlow(false)
    private val todayGeneration = MutableStateFlow(0L)
    internal val todayConnectionGeneration = todayGeneration.asStateFlow()
    private var todayRefreshJob: Job? = null

    internal suspend fun todayRunDetails(row: TodayRun): TodayRunDetails? {
        val operation = context()
        if (row.scope != operation.partition || row.runId.isBlank()) return null
        return try {
            todayDao.completedRun(row)?.takeIf { current(operation) }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
    }

    internal fun todayApprovalDetails(row: TodayApproval): Flow<PendingControl?> =
        dao.controls(row.sessionKey).map { rows -> rows.singleOrNull(row::matches) }

    internal fun todayApprovalIsCurrent(row: TodayApproval, generation: Long, now: Long): Boolean {
        val snapshot = todayRemoteSnapshot.value ?: return false
        return row.scope == scope.value && snapshot.scope == row.scope &&
            generation == todayGeneration.value && snapshot.connectionGeneration == generation &&
            connectionStatus.value == "connected" &&
            snapshot.confirmed[TodayRunIdentity(row.sessionKey, row.runId)]?.let { now - it in 0..120_000L } == true
    }

    internal fun respondTodayApproval(row: TodayApproval, generation: Long, control: PendingControl, response: String) {
        if (busy.value || !row.matches(control) || !todayApprovalIsCurrent(row, generation, System.currentTimeMillis())) return
        respondControl(control, response, row, generation)
    }

    internal fun refreshTodayIfStale() {
        val cached = todayRemoteSnapshot.value
        if (cached?.scope != scope.value || cached.connectionGeneration != todayGeneration.value ||
            System.currentTimeMillis() - cached.endedAt !in 0L..120_000L) {
            refreshToday()
        }
    }

    private fun canRefreshToday() = !busy.value && !controlBusy.value && !connecting.value &&
        connectionStatus.value == "connected" && scope.value != "demo" && capabilities.value?.runs == true

    internal fun refreshToday() {
        if (todayRefreshing.value || !canRefreshToday()) return
        val operation = context()
        val generation = todayGeneration.value
        fun currentRead() = generation == todayGeneration.value && current(operation) && canRefreshToday()
        todayRefreshing.value = true
        todayRefreshJob = viewModelScope.launch {
            val confirmed = mutableMapOf<TodayRunIdentity, Long>()
            var failed = 0
            try {
                val receipts = todayDao.refreshCandidates(operation.partition, todayTerminal)
                for (receipt in receipts) {
                    if (!currentRead()) return@launch
                    val checked = withTimeoutOrNull(4_000) {
                        reconcile(receipt, operation = operation, reportErrors = false)
                    }
                    if (checked == null) failed++
                    else confirmed[TodayRunIdentity(receipt.key, receipt.runId)] = System.currentTimeMillis()
                }
                if (currentRead()) {
                    todayRemoteSnapshot.value = TodayRemoteSnapshot(
                        operation.partition, generation, System.currentTimeMillis(), confirmed, failed
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (currentRead()) {
                    todayRemoteSnapshot.value = TodayRemoteSnapshot(
                        operation.partition, generation, System.currentTimeMillis(), confirmed, failed + 1
                    )
                }
            } finally {
                if (generation == todayGeneration.value) todayRefreshing.value = false
            }
        }
    }

    private fun beginConnectionCheck() {
        connecting.value = true
        todayGeneration.value += 1
        todayRefreshJob?.cancel()
        todayRefreshing.value = false
    }

    val connectionStatus=MutableStateFlow("demo")
    val capabilities=MutableStateFlow<HermesCapabilities?>(null)
    val discovery=MutableStateFlow(DiscoveryState())
    private val cachedJobs=scope.flatMapLatest {dao.cachedJobs(it)}.stateIn(viewModelScope,SharingStarted.Eagerly,emptyList())
    val jobs=cachedJobs.map {rows -> rows.map {it.remote()}}.stateIn(viewModelScope,SharingStarted.Eagerly,emptyList())
    val jobsFetchedAt=cachedJobs.map {it.maxOfOrNull {j -> j.fetchedAt} ?: 0L}.stateIn(viewModelScope,SharingStarted.Eagerly,0L)
    val sessionsLoading=MutableStateFlow(false)
    val sessionsHasMore=MutableStateFlow(false)
    val historyLoading=MutableStateFlow(false)
    private val verifiedHistory = MessengerHistoryIdentity()
    internal val messengerHistoryKey = verifiedHistory.key

    private suspend fun readThreadHistory(operation: ConnectionContext, chat: Conversation, generation: Long) {
        if (chat.status != "idle" && chat.status !in RunStates.terminal) return
        sessionRepo.importMessages(operation.client, chat, exactSession = true,
            current = { currentHistoryRead(operation, chat.key, generation) })
        val latest = dao.conversation(chat.key) ?: return
        if (currentHistoryRead(operation, chat.key, generation) && chat.sameSubmission(latest) &&
            chat.remoteId == latest.remoteId) verifiedHistory.confirm(latest)
    }
    // A key can be selected again while an older read is still in flight.
    private var historyReadGeneration=0L
    private fun invalidateHistoryRead() {historyReadGeneration++;historyLoading.value=false;verifiedHistory.clear()}
    private fun beginHistoryRead():Long {
        error.value = null
        verifiedHistory.clear()
        historyLoading.value = true
        return ++historyReadGeneration
    }
    private fun currentHistoryRead(operation:ConnectionContext,key:String,generation:Long)=
        generation==historyReadGeneration && current(operation) && selected.value==key
    private var sessionsOffset=0
    val jobsStatus=MutableStateFlow("idle")
    val error=MutableStateFlow<String?>(null)
    val busy=MutableStateFlow(false)
    val connecting=MutableStateFlow(true)
    val runStatus=MutableStateFlow("idle")
    val activity=MutableStateFlow("")
    private val progressObservation = MutableStateFlow<ReportedRunProgress?>(null)
    internal val runProgress = progressObservation.transformLatest { observation ->
        emit(observation)
        if (observation?.tool != null) {
            delay(5_000)
            emit(observation.withoutTool())
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val controls=selected.flatMapLatest {if(it.isBlank()) flowOf(emptyList()) else dao.controls(it)}.stateIn(viewModelScope,SharingStarted.Eagerly,emptyList())
    val runReports=selected.flatMapLatest {if(it.isBlank()) flowOf(emptyList()) else dao.reports(it)}.stateIn(viewModelScope,SharingStarted.Eagerly,emptyList())
    val toolEvents=selected.flatMapLatest {if(it.isBlank()) flowOf(emptyList()) else dao.events(it)}.stateIn(viewModelScope,SharingStarted.Eagerly,emptyList())
    val controlBusy=MutableStateFlow(false)
    val selectedConversation=combine(selected,conversations) {key,rows -> rows.firstOrNull {it.key==key}}.stateIn(viewModelScope,SharingStarted.Eagerly,null)
    private val unsentDraft=org.hermesmobile.app.local.UnsentDraft()
    val draft=unsentDraft.text
    fun changeDraft(text:String) {unsentDraft.change(text)}
    private fun resetDraft() {unsentDraft.reset()}
    private fun phoneDraftAllowed(ownControl:Boolean=false):Boolean {
        if(busy.value || (!ownControl && controlBusy.value) || connecting.value || historyLoading.value || imageLoading.value || !imageDraft.value?.refs.isNullOrEmpty()) return false
        if(runStatus.value !in RunStates.authoritativeTerminal && runStatus.value!="idle") return false
        val key=selected.value
        val c=selectedConversation.value
        return key.isBlank() || (c?.key==key && c.scope==scope.value && !SessionOrigin.readOnly(c) && (c.status in RunStates.authoritativeTerminal || c.status=="idle"))
    }
    fun reviewPhoneDraft():org.hermesmobile.app.local.UnsentDraft.Review? =
        if(phoneDraftAllowed()) unsentDraft.review(scope.value,selected.value) else null
    suspend fun routePhoneDraft(review:org.hermesmobile.app.local.UnsentDraft.Review,text:String):String? {
        if(!phoneDraftAllowed() || !unsentDraft.matches(review,scope.value,selected.value) || !org.hermesmobile.app.local.UnsentDraft.valid(text)) {
            error.value=Words.PhoneDraftUnavailable.localized(preferences.value);return null
        }
        val operation=context();val key=selected.value
        controlBusy.value=true
        try {
            val stored=if(key.isBlank()) null else dao.conversation(key)
            currentCoroutineContext().ensureActive()
            if(!current(operation) || key!=selected.value || !phoneDraftAllowed(ownControl=true) || !unsentDraft.matches(review,scope.value,key) ||
                (key.isNotBlank() && (stored==null || stored.scope!=operation.partition || SessionOrigin.readOnly(stored) || (stored.status !in RunStates.authoritativeTerminal && stored.status!="idle")))) {
                error.value=Words.PhoneDraftUnavailable.localized(preferences.value);return null
            }
            val token=graph.phoneDrafts.offer(text)
            if(token==null) error.value=Words.PhoneDraftUnavailable.localized(preferences.value) else unsentDraft.invalidate()
            return token
        } catch(e:CancellationException) {throw e}
        catch(e:Exception) {error.value=Words.PhoneDraftUnavailable.localized(preferences.value);return null}
        finally {controlBusy.value=false}
    }
    fun cancelPhoneDraft(token:String) {graph.phoneDrafts.cancel(token);error.value=Words.PhoneDraftExpired.localized(preferences.value)}
    val imageDraft=MutableStateFlow<ImageDraft?>(null)
    val imageLoading=MutableStateFlow(false)
    private var imageGeneration=0L
    private var imageImport:Job?=null
    private data class DraftPayload(val refs:List<ImageRef>,val text:String?=null,val append:Boolean=false)
    private class DraftProblem(val word:Words):Exception()
    private fun discardImages(value:ImageDraft?) {value?.let {graph.discardImageDraft(it.scope,it.namespace)}}
    fun cancelImageImport() {
        if(!imageLoading.value) return
        imageGeneration++;imageImport?.cancel();imageLoading.value=false;controlBusy.value=false
    }
    fun clearDraftImages() {cancelImageImport();val previous=imageDraft.value;imageDraft.value=null;discardImages(previous)}
    fun removeDraftImage(hash:String) {
        if(busy.value || controlBusy.value || connecting.value) return
        val current=imageDraft.value ?: return
        val refs=current.refs.filterNot {it.hash.ifBlank {it.url}==hash}
        if(refs.isEmpty()) clearDraftImages() else imageDraft.value=current.copy(refs=refs)
    }
    private fun stageImages(expectedScope:String,expectedConversation:String,attemptedTurn:Boolean=false,permit:()->Boolean={true},producer:suspend (String)->DraftPayload):Boolean {
        if(busy.value || controlBusy.value || connecting.value) return false
        if(expectedScope!=scope.value || expectedConversation!=selected.value) {error.value=Words.ImageContextChanged.localized(preferences.value);return false}
        val generation=++imageGeneration;val namespace="draft_${UUID.randomUUID()}"
        imageLoading.value=true;controlBusy.value=true
        imageImport=viewModelScope.launch {
            var accepted=false
            try {
                graph.imageDraftReady.await()
                val payload=withTimeout(20_000) {withContext(Dispatchers.IO) {producer(namespace)}}
                ensureActive()
                require(payload.refs.size<=ImageContent.MAX_IMAGES)
                if(generation!=imageGeneration || expectedScope!=scope.value || expectedConversation!=selected.value || !permit()) throw DraftProblem(Words.ImageContextChanged)
                val text=payload.text?.let {if(payload.append && draft.value.isNotBlank()) draft.value+"\n"+it else it}
                if(text!=null && text.length>64000) throw DraftProblem(Words.MessageTooLong)
                val previous=imageDraft.value
                imageDraft.value=payload.refs.takeIf {it.isNotEmpty()}?.let {ImageDraft(expectedScope,expectedConversation,namespace,it)}
                text?.let {
                    val attempted=attemptedTurn || (payload.append && unsentDraft.isAttempted())
                    changeDraft(it);if(attempted) unsentDraft.markAttempted()
                };discardImages(previous);accepted=true
            } catch(e:TimeoutCancellationException) {if(generation==imageGeneration) error.value=Words.ImageImportFailed.localized(preferences.value)}
            catch(e:CancellationException) {throw e}
            catch(e:Exception) {if(generation==imageGeneration) error.value=(if(e is DraftProblem) e.word else Words.ImageImportFailed).localized(preferences.value)}
            finally {
                if(!accepted) withContext(NonCancellable+Dispatchers.IO) {runCatching {graph.imageDrafts.deleteConversation(expectedScope,namespace)}}
                if(generation==imageGeneration) {imageLoading.value=false;controlBusy.value=false}
            }
        }
        return true
    }
    fun importImages(uris:List<android.net.Uri>,expectedScope:String,expectedConversation:String,caption:String?=null,compact:Boolean=false,permit:()->Boolean={true}):Boolean {
        if(uris.isEmpty()) return false
        val distinct=uris.distinct()
        if(distinct.size>ImageContent.MAX_IMAGES) {error.value=Words.ImageInputLimit.localized(preferences.value);return false}
        return stageImages(expectedScope,expectedConversation,permit=permit) {namespace ->
            val refs=runInterruptible {distinct.map {uri ->
                require(uri.scheme=="content")
                val mime=graph.contentResolver.getType(uri);require(mime==null || mime.startsWith("image/"))
                val bytes=graph.contentResolver.openInputStream(uri)?.use(ImageCodec::readBounded) ?: error("Image access unavailable")
                val image=try { ImageCodec.normalize(bytes, compact) } finally { bytes.fill(0) }
                graph.imageDrafts.write(expectedScope,namespace,image.bytes,image.width,image.height)
            }.distinctBy {it.hash}}
            DraftPayload(refs,caption?.takeIf {it.isNotBlank()},append=true)
        }
    }
    override fun onCleared() {discardImages(imageDraft.value);super.onCleared()}

    val requestedRuntime=combine(preferences,scope) {p,partition -> RuntimeChoice.saved(p.runtimeChoices,partition)}.stateIn(viewModelScope,SharingStarted.Eagerly,RuntimeChoice.automatic())
    private var api: HermesApiClient=UnavailableHermesApiClient()
    private data class ConnectionContext(val client: HermesApiClient,val partition: String)
    private fun context()=ConnectionContext(api,scope.value)
    private fun current(context: ConnectionContext)=api===context.client && scope.value==context.partition
    private val discoveryWork=mutableMapOf<DiscoveryResource,Pair<ConnectionContext,Job>>()
    private fun switchingBlocked()=busy.value || connecting.value || jobBusy.value || controlBusy.value
    private var worker: Job?=null
    init {viewModelScope.launch {try {dao.recoverControls();dao.recoverJobOperations();dao.recoverServerOperations();activate(graph.preferences.flow.first())} finally {connecting.value=false}}}
    fun dismissError() { error.value=null }
    private suspend fun activate(p: AppPreferences) {
        invalidateHistoryRead()
        try {reloadConnections()} catch(e:Exception) {savedConnections.value=emptyList();error.value=connectionError(e)}
        resetDraft();runStatus.value="idle";activity.value=""
        clearDraftImages()
        selected.value=""; capabilities.value=null;discovery.value=DiscoveryState();sessionDetailsLoading.value=false; sessionsOffset=0; sessionsHasMore.value=false; jobsStatus.value="idle"
        if(p.demo) {
            api=FakeHermesApiClient(); scope.value="demo"; connectionStatus.value="demo"
            capabilities.value=api.capabilities(); refreshJobs()
        } else {
            connectionStatus.value="offline"; api=UnavailableHermesApiClient()
            var configured=false
            try {
                val config=withContext(Dispatchers.IO) {graph.credentials.readConfig(p)} ?: throw IllegalArgumentException("Enter your server connection again.")
                reloadConnections()
                api=connection.client(config); scope.value=config.scope;configured=true
                capabilities.value=connection.test(api)
                connectionStatus.value="connected";loadSessions();refreshJobs()
            } catch(e: Exception) {if(!configured) scope.value="unconfigured";error.value=connectionError(e)}
        }
    }
    internal val groveWeatherArea = graph.preferences.groveWeatherArea
    internal fun setGroveWeatherArea(area: GroveWeatherArea?) {
        viewModelScope.launch { graph.preferences.setGroveWeatherArea(area) }
    }

    fun updatePreferences(p: AppPreferences,base: AppPreferences=preferences.value) {viewModelScope.launch {graph.preferences.patchUserSettings(p,base)}}
    fun setDemo(enabled: Boolean) {
        if(switchingBlocked()) return
        beginConnectionCheck()
        viewModelScope.launch { try {graph.preferences.connection(demoValue=enabled);activate(graph.preferences.flow.first())} finally {connecting.value=false} }
    }
    fun configure(url: String, token: String, debugHttp: Boolean) {
        if(switchingBlocked()) return
        beginConnectionCheck()
        viewModelScope.launch {
            error.value=null
            try {
                val old=preferences.value
                val previous=withContext(Dispatchers.IO) {graph.credentials.readConfig(old)}
                val saved=if(token.isBlank() && previous?.url?.trimEnd('/')==url.trim().trimEnd('/')) previous.token else token.trim()
                val config=ServerConfig(url.trim(),saved,debugHttp)
                val candidate=connection.client(config)
                val discovered=connection.test(candidate)
                withContext(Dispatchers.IO) { graph.credentials.writeConfig(config) };reloadConnections()
                graph.preferences.connection(urlValue=config.url,demoValue=false,httpValue=debugHttp)
                clearDraftImages();resetDraft();runStatus.value="idle";activity.value=""
                api=candidate; scope.value=config.scope; selected.value=""; capabilities.value=discovered;discovery.value=DiscoveryState();sessionDetailsLoading.value=false;invalidateHistoryRead()
                connectionStatus.value="connected"; sessionsOffset=0; sessionsHasMore.value=false; jobsStatus.value="idle"; sessionsLoading.value=false; error.value=null
                loadSessions(); refreshJobs()
            } catch(e: Exception) { error.value=connectionError(e) }
            finally { connecting.value=false }
        }
    }
    fun refresh() { if(switchingBlocked()) return; beginConnectionCheck(); viewModelScope.launch {
        error.value=null
        try {
            capabilities.value=connection.test(api)
            connectionStatus.value=if(preferences.value.demo) "demo" else "connected"
            loadSessions(); refreshJobs()
        } catch(e: Exception) { connectionStatus.value="offline"; error.value=connectionError(e) }
        finally { connecting.value=false }
    } }
    private suspend fun loadSessions(reset: Boolean = true) {
        if(scope.value=="demo" || capabilities.value?.sessions!=true) return
        val partition=scope.value;val client=api
        sessionsLoading.value=true
        try {
            val page=sessionRepo.importSessions(client,partition,if(reset) 0 else sessionsOffset)
            if(scope.value==partition) {sessionsOffset=page.nextOffset;sessionsHasMore.value=page.hasMore}
        } catch(e: CancellationException) {throw e}
        catch(e: Exception) {if(scope.value==partition) error.value=connectionError(e)}
        finally {if(scope.value==partition) sessionsLoading.value=false}
    }
    fun refreshSessions(more: Boolean = false) {if(busy.value || sessionsLoading.value) return;viewModelScope.launch {loadSessions(!more)}}
    fun refreshHistory():Job? {
        if(busy.value || controlBusy.value || connecting.value || historyLoading.value) return null
        val key=selected.value;val operation=context()
        if(key.isBlank() || scope.value=="demo" || capabilities.value?.sessions!=true) return null
        val generation=beginHistoryRead()
        return viewModelScope.launch {try {
            dao.conversation(key)?.takeIf {it.scope==operation.partition}?.let {readThreadHistory(operation, it, generation)}
        } catch(e: CancellationException) {throw e}
        catch(e: Exception) {if(currentHistoryRead(operation,key,generation)) error.value=historyReadError(e,preferences.value)}
        finally {if(currentHistoryRead(operation,key,generation)) historyLoading.value=false} }
    }
    fun pinConversation(key: String) {viewModelScope.launch {
        dao.conversation(key)?.takeIf {it.scope==scope.value}?.let {dao.save(it.copy(pinned=!it.pinned))}
    }}
    fun hideConversation(key: String) {if(busy.value) return;viewModelScope.launch {
        dao.conversation(key)?.takeIf {it.scope==scope.value}?.let {dao.save(it.copy(hidden=!it.hidden))}
    }}
    fun renameConversation(key: String,title: String) {if(switchingBlocked() || title.isBlank()) return;val operation=context();controlBusy.value=true;viewModelScope.launch {
        try {
            val c=dao.conversation(key)?.takeIf {it.scope==operation.partition} ?: return@launch
            SessionOrigin.requireWritable(c,Words.ReadOnlySession.localized(preferences.value))
            if(c.scope!="demo" && c.transport!="compat" && capabilities.value?.sessions==true) {
                require(capabilities.value?.endpoints?.containsKey("session_update")==true) {"This server does not advertise session renaming."}
                operation.client.renameSession(c.remoteId,title.trim())
            }
            dao.conversation(key)?.let {dao.save(it.copy(title=title.trim()))}
        } catch(e: Exception) {error.value=connectionError(e)} finally {controlBusy.value=false}
    }}
    fun deleteConversation(key: String,server: Boolean) {if(switchingBlocked()) return;val operation=context();controlBusy.value=true;viewModelScope.launch {
        try {
            val c=dao.conversation(key)?.takeIf {it.scope==operation.partition} ?: return@launch
            require(c.status in terminal || c.status=="idle") {"Check the pending run before deleting this conversation."}
            if(server) {
                SessionOrigin.requireWritable(c,Words.ReadOnlySession.localized(preferences.value))
                require(c.transport!="compat") {"This compatibility conversation has no verified server session identity."}
                require(capabilities.value?.endpoints?.containsKey("session_delete")==true) {"Server conversation deletion is unavailable."}
                operation.client.deleteSession(c.remoteId)
            }
            withContext(Dispatchers.IO) {graph.requests.deleteConversation(c.scope,c.key);graph.images.blobs.deleteConversation(c.scope,c.key)}
            dao.deleteConversation(key)
            if(selected.value==key) {invalidateHistoryRead();selected.value="";runStatus.value="idle"}
        } catch(e: Exception) {error.value=connectionError(e)} finally {controlBusy.value=false}
    }}
    fun refreshSessionDetails(expected: Conversation) {
        if(sessionDetailsLoading.value || expected.transport=="compat" || expected.scope!=scope.value || connecting.value || capabilities.value?.endpoints?.containsKey("session")!=true) return
        val operation=context();sessionDetailsLoading.value=true
        viewModelScope.launch {
            try {
                val result=operation.client.sessionDetails(expected.remoteId)
                require(result.text("id")==expected.remoteId)
                if(current(operation)) dao.saveSessionDetails(expected,JsonObject(SessionProtocol.sessionSnapshot(result,expected.remoteId)+mapOf("_fetched_at" to JsonPrimitive(System.currentTimeMillis()))))
            } catch(e: CancellationException) {throw e}
            catch(e: Exception) {if(current(operation)) error.value=connectionError(e)}
            finally {if(current(operation)) sessionDetailsLoading.value=false}
        }
    }
    fun reviewServerOutcome(key: String) {if(controlBusy.value) return;val partition=scope.value;viewModelScope.launch {dao.reviewServerOperation(key,partition)}}
    fun sessionAction(expected: Conversation,action: SessionAction,body: JsonObject) {
        if(connecting.value || controlBusy.value || jobBusy.value || (busy.value && action!=SessionAction.Steer)) return
        if(expected.scope!=scope.value || capabilities.value?.endpoints?.containsKey(action.endpoint)!=true || capabilities.value?.has(action.endpoint)!=true) {error.value=Words.NotAdvertised.localized(preferences.value);return}
        val operation=context();controlBusy.value=true
        viewModelScope.launch {
            try {
                val c=dao.conversation(expected.key) ?: return@launch
                SessionOrigin.requireWritable(c,Words.ReadOnlySession.localized(preferences.value))
                require(c.transport!="compat") {"This compatibility conversation is stored locally; its server session identity is not verified."}
                require(c.sameSubmission(expected) && c.remoteId==expected.remoteId && c.key==selected.value) {"Select and review the current conversation first."}
                val target=if(action==SessionAction.Steer) c.runId else c.remoteId
                if(action==SessionAction.Steer) {
                    require(c.runId.isNotBlank() && operation.client.run(c.runId).text("status")=="running") {"The run no longer accepts steering."}
                    require(dao.conversation(c.key)?.sameSubmission(c)==true) {"This run changed while checking its state."}
                } else require(c.status in (RunStates.authoritativeTerminal+"idle")) {"Check the previous execution on Hermes before changing this session."}
                val ack=SessionOperationsRepository(dao).perform(operation.client,c,action,target,body)
                if(action==SessionAction.Fork) {
                    val remote=ack["session"]!!.jsonObject
                    val child=Conversation("${c.scope}:${remote.text("id")}",c.scope,remote.text("id"),remote.text("title"),
                        channelKey=if(capabilities.value?.features?.text("session_key_header")=="X-Hermes-Session-Key") "mobile_${UUID.randomUUID()}" else "",detailsJson=remote.toString())
                    dao.save(child);invalidateHistoryRead();selected.value=child.key;runStatus.value="idle"
                    try {if(c.scope=="demo") {
                        val source=dao.history(c.key)
                        val copied=withContext(Dispatchers.IO) {source.map {message ->
                            val refs=ImageContent.refs(message.imagesJson).map {ref -> if(ref.hash.isNotBlank()) graph.images.blobs.copy(c.scope,c.key,child.key,ref) else ref}
                            message.copy(id="branch_${child.key}_${message.id}",sessionKey=child.key,imagesJson=ImageContent.encode(refs))
                        }}
                        dao.saveMessages(copied)
                    } else sessionRepo.importMessages(operation.client,child,exactSession=true)} catch(e: Exception) {error.value=connectionError(e)}
                } else if(action==SessionAction.Steer) activity.value=Words.SteerDelivered.localized(preferences.value)
            } catch(e: CancellationException) {throw e}
            catch(e: Exception) {if(current(operation)) error.value=connectionError(e)}
            finally {controlBusy.value=false}
        }
    }
    fun chooseRuntime(expectedScope: String,choice: RuntimeChoice) {
        if(busy.value || connecting.value || controlBusy.value || expectedScope!=scope.value) return
        try {choice.validate()} catch(e: Exception) {error.value=connectionError(e);return}
        if(!choice.followServing && !choice.isDefault && capabilities.value?.has("model_options")!=true && capabilities.value?.endpoints?.containsKey("model_options")!=true) {error.value=Words.NotAdvertised.localized(preferences.value);return}
        controlBusy.value=true
        viewModelScope.launch {
            try {graph.preferences.runtime(expectedScope,choice)}
            catch(e: Exception) {error.value=connectionError(e)}
            finally {controlBusy.value=false}
        }
    }
    fun refreshDiscovery(resource: DiscoveryResource,force: Boolean=false,fullModelProbe: Boolean=false): Job? {
        if(connecting.value) return null
        if(resource in discovery.value.loading) return discoveryWork[resource]?.takeIf {current(it.first)}?.second
        if(!force && resource in discovery.value.results) return null
        if(capabilities.value?.supportsDiscovery(resource)!=true) return null
        val operation=context()
        discovery.value=discovery.value.copy(loading=discovery.value.loading+resource,errors=discovery.value.errors-resource,requestedAt=discovery.value.requestedAt+(resource to System.currentTimeMillis()))
        val work=viewModelScope.launch(start=CoroutineStart.LAZY) {
            try {
                val result=operation.client.discovery(resource,fullModelProbe && resource==DiscoveryResource.Models)
                if(resource==DiscoveryResource.RuntimeModels) ModelRuntimeStatus.parse(result)
                if(current(operation)) discovery.value=discovery.value.copy(results=discovery.value.results+(resource to result),fetchedAt=discovery.value.fetchedAt+(resource to System.currentTimeMillis()))
            } catch(e: CancellationException) {throw e}
            catch(e: Exception) {if(current(operation)) discovery.value=discovery.value.copy(errors=discovery.value.errors+(resource to connectionError(e)))}
            finally {
                if(current(operation)) discovery.value=discovery.value.copy(loading=discovery.value.loading-resource)
                if(discoveryWork[resource]?.second===coroutineContext[Job]) discoveryWork.remove(resource)
            }
        }
        discoveryWork[resource]=operation to work;work.start();return work
    }
    /** Foreground status refresh uses conservative discovery; never full provider probing or inference. */
    fun refreshModelStatus(force:Boolean=false,now:Long=System.currentTimeMillis()) {
        if(connecting.value || connectionStatus.value !in setOf("connected","demo")) return
        listOf(DiscoveryResource.Readiness,DiscoveryResource.Models,DiscoveryResource.RuntimeModels).forEach {resource->
            if(force || modelStatusDue(discovery.value.requestedAt[resource] ?: discovery.value.fetchedAt[resource],now)) refreshDiscovery(resource,true)
        }
    }
    fun refreshJobs() {
        if (org.hermesmobile.app.BuildConfig.MESSENGER) return
        if(jobsStatus.value=="loading") return
        val client=api;val partition=scope.value
        jobsStatus.value="loading"
        viewModelScope.launch {
            try {jobsRepo.refresh(client,partition);if(scope.value==partition) jobsStatus.value="ready"}
            catch(e: CancellationException) {throw e}
            catch(e: HermesHttpException) {if(scope.value==partition) jobsStatus.value=if(e.code in listOf(404,405,501)) "unsupported" else "error"}
            catch(e: Exception) {if(scope.value==partition) jobsStatus.value="error"}
        }
    }
    suspend fun jobDetail(id: String): HermesJob {
        val operation=context()
        val result=jobsRepo.detail(operation.client,operation.partition,id,connectionStatus.value in listOf("connected","demo") && jobsStatus.value=="ready")
        check(current(operation)) {"The connection changed. Open job details again."}
        return result
    }
    fun mutateJob(expectedScope: String,operation: String,id: String,body: JsonObject) {
        if(switchingBlocked()) return
        if(expectedScope!=scope.value || preferences.value.automationScope!=scope.value) {error.value="Enable job changes for this connection first.";return}
        val client=api;val partition=scope.value
        jobBusy.value=true
        viewModelScope.launch {
            try {
                require(connectionStatus.value in setOf("connected","demo") && jobsStatus.value=="ready") {"Refresh online job details before changing this server."}
                JobOperationsRepository(dao).perform(client,partition,operation,id,body)
                // Refresh failure does not turn a confirmed mutation into an uncertain one.
                refreshJobs()
            } catch(e: Exception) {error.value=connectionError(e)}
            finally {jobBusy.value=false}
        }
    }
    fun acknowledgeJobOperation(key: String) {if(jobBusy.value) return;viewModelScope.launch {
        if(dao.unresolvedOperations(scope.value).any {it.key==key && it.state=="unknown"}) dao.jobOperationState(key,"reviewed")
    }}
    /** Cross-check the canonical ID against this API's ordinary inventory before using
     * the existing shared thread flow. Never adopt the newest chat or infer an API origin. */
    internal suspend fun selectCreatedFileChat(
        snapshot: CanonicalSessionSnapshot, requireCurrent: suspend () -> Unit
    ): Boolean {
        val operation = context()
        val id = snapshot.owner.sessionId
        fun empty() = !switchingBlocked() && current(operation) && selected.value.isEmpty() &&
            operation.partition == snapshot.owner.target.apiScope && capabilities.value?.sessions == true
        if (!empty()) return false
        val page = operation.client.sessionPage(0, 50)
        val row = NativeFileChatReview.exactHistory(id, page.rows) ?: return false
        requireCurrent()
        if (!empty()) return false
        val key = dao.rememberCreatedFileChat(operation.partition, row) ?: return false
        requireCurrent()
        return empty() && select(key) != null
    }

    fun newChat() { if(busy.value || controlBusy.value) return; invalidateHistoryRead();error.value=null;clearDraftImages(); selected.value=""; runStatus.value="idle"; activity.value=""; resetDraft() }
    fun select(key: String):Job? {
        if(busy.value || controlBusy.value || connecting.value) return null
        val operation=context()
        val generation=beginHistoryRead()
        if(key!=selected.value) clearDraftImages()
        unsentDraft.invalidate();selected.value=key; activity.value=""
        return viewModelScope.launch {try {
            val c=dao.conversation(key)?.takeIf {it.scope==operation.partition} ?: return@launch
            if(!currentHistoryRead(operation,key,generation)) return@launch
            runStatus.value=c.status
            if(capabilities.value?.sessions == true && c.scope != "demo") try {readThreadHistory(operation, c, generation)}
            catch(e:CancellationException) {throw e}
            catch(e:Exception) {if(currentHistoryRead(operation,key,generation)) error.value=historyReadError(e,preferences.value)}
            if(currentHistoryRead(operation,key,generation) && c.runId.isNotBlank() && c.status !in terminal) reconcile(c,operation=operation)
        } finally {if(currentHistoryRead(operation,key,generation)) historyLoading.value=false}}
    }
    private val pendingNotebook = MutableStateFlow<NotebookHandoffDraft?>(null)
    internal val notebookHandoffDraft = pendingNotebook.asStateFlow()
    private var notebookReview: Pair<NotebookHandoffReview, ConnectionContext>? = null

    internal fun receiveNotebookHandoff(token: String) {
        val proposed = graph.notebookHandoffs.take(token)?.let { NotebookHandoffDraft.decode(it) } ?: return
        if (pendingNotebook.value == null) {
            pendingNotebook.value = proposed
            notebookReview = null
        }
    }

    internal fun dismissNotebookHandoff() {
        pendingNotebook.value = null
        notebookReview = null
    }

    private fun notebookEndpoint(): String? = preferences.value.url.toHttpUrlOrNull()
        ?.newBuilder()?.username("")?.password("")?.query(null)?.fragment(null)?.build()?.toString()

    private fun notebookReady(): Boolean = !preferences.value.demo && scope.value != "demo" &&
        connectionStatus.value == "connected" && !busy.value && !controlBusy.value && !connecting.value &&
        !imageLoading.value && draft.value.isBlank() && imageDraft.value?.refs.isNullOrEmpty()

    private fun notebookConnectionName(): String = savedConnections.value.firstOrNull { it.id == scope.value }
        ?.name?.takeIf { it.isNotBlank() } ?: Words.Assistant.en

    internal fun previewNotebookHandoff(proposed: NotebookHandoffDraft, instruction: String): NotebookHandoffReview? {
        if (pendingNotebook.value !== proposed || !notebookReady()) return null
        val endpoint = notebookEndpoint() ?: return null
        val text = proposed.body(instruction) ?: return null
        val operation = context()
        return NotebookHandoffReview(proposed, operation.partition, endpoint, notebookConnectionName(),
            selected.value, text).also { notebookReview = it to operation }
    }

    internal fun confirmNotebookHandoff(review: NotebookHandoffReview): Boolean {
        val approval = notebookReview ?: return false
        if (approval.first !== review || pendingNotebook.value !== review.draft || !notebookReady() ||
            !current(approval.second) || selected.value != review.previousSelection ||
            notebookEndpoint() != review.endpoint || notebookConnectionName() != review.connectionName) return false
        dismissNotebookHandoff()
        submit(review.body, review)
        return true
    }

    fun send(text: String = draft.value) = submit(text)

    internal fun sendMessengerText(text: String, expectedScope: String, expectedKey: String,
                                   regeneration: Conversation? = null, stored: () -> Unit) {
        if (scope.value != expectedScope || selected.value != expectedKey || preferences.value.demo ||
            connectionStatus.value != "connected" || historyLoading.value) return
        if (expectedKey.isNotBlank() && messengerHistoryKey.value != expectedKey) return
        if (regeneration != null && (imageLoading.value || imageDraft.value != null ||
            !canRegenerateApi(regeneration, expectedKey, expectedScope))) return
        submit(text, afterStored = stored, regeneration = regeneration)
    }

    /** A missing admission ID must never cause a POST from Messenger. Inspect only the
     * original account's text and leave its pending run and local timeline intact. */
    internal suspend fun inspectUnconfirmed(expected: Conversation): List<MessengerBubble> {
        val operation = context()
        val generation = historyReadGeneration
        suspend fun verify() {
            val row = dao.conversation(expected.key) ?: throw HistoryReadChanged()
            if (!currentHistoryRead(operation, expected.key, generation) || switchingBlocked() ||
                connectionStatus.value != "connected" || capabilities.value?.sessions != true ||
                !expected.sameSubmission(row) || row.remoteId != expected.remoteId ||
                !row.canInspectUnconfirmed(selected.value, operation.partition)) throw HistoryReadChanged()
        }
        verify()
        val snapshot = operation.client.history(expected.remoteId)
        verify()
        return expected.recentText(snapshot)
    }

    /** Read-only reconciliation. Never invoke execute() for an unacknowledged Messenger request. */
    internal fun checkMessengerReceipt(key: String): Job? {
        if (switchingBlocked() || key != selected.value || key.isBlank()) return null
        val operation = context()
        return viewModelScope.launch {
            val row = dao.conversation(key) ?: return@launch
            if (!current(operation) || selected.value != key || row.scope != operation.partition ||
                row.runId.isBlank() || row.status in RunStates.authoritativeTerminal || SessionOrigin.readOnly(row)) return@launch
            reconcile(row, operation = operation)
        }
    }

    private fun submit(text: String, notebook: NotebookHandoffReview? = null, afterStored: (() -> Unit)? = null,
                       regeneration: Conversation? = null) {
        if(text.length>64000) {error.value=Words.MessageTooLong.localized(preferences.value);return}
        if((text.isBlank() && imageDraft.value?.refs.isNullOrEmpty()) || busy.value || controlBusy.value || connecting.value) return
        if(!preferences.value.demo && connectionStatus.value!="connected") { error.value="Connect to your Hermes server in Settings first."; return }
        busy.value=true
        worker=viewModelScope.launch {
            error.value=null; activity.value=""
            var receipt:Conversation?=null
            try {
                val operation=context();val expectedSelection=selected.value
                require(dao.unresolvedServerOperations(scope.value).isEmpty()) {Words.ReviewServerOutcome.localized(preferences.value)}
                if (notebook != null) {
                    val available = notebook.draft
                    require(notebook.scope == operation.partition && notebook.previousSelection == expectedSelection &&
                        notebook.endpoint == notebookEndpoint() && connectionStatus.value == "connected" &&
                        !preferences.value.demo && dao.hasNotebookItem(available.notebookId, available.itemId)) {
                        Words.NotebookHandoffChanged.localized(preferences.value)
                    }
                }
                val pictures=if (notebook == null) imageDraft.value else null
                require(pictures==null || (pictures.scope==scope.value && pictures.conversation==selected.value)) {Words.ImageContextChanged.localized(preferences.value)}
                var c=expectedSelection.takeIf { notebook == null && it.isNotBlank() }?.let { dao.conversation(it) }
                if (regeneration != null) require(c == regeneration && pictures == null &&
                    canRegenerateApi(c, expectedSelection, operation.partition)) { Words.HistoryChanged.localized(preferences.value) }
                if (notebook == null && expectedSelection.isNotEmpty() && c == null) throw HistoryReadChanged()
                if (afterStored != null) require(verifiedHistory.accepts(c, expectedSelection, operation.partition)) {
                    Words.ReadOnlySession.localized(preferences.value)
                }
                require(c==null || c.scope==operation.partition) {"Conversation scope changed."}
                c?.let {SessionOrigin.requireWritable(it,Words.ReadOnlySession.localized(preferences.value))}
                if(c != null && c.status !in terminal && c.status != "idle") { error.value="Check the previous run status before starting another turn."; return@launch }
                val transport=when {c?.transport=="compat"->"compat";preferences.value.demo->"demo";capabilities.value?.sessions==true && capabilities.value?.runs==true->"runs";capabilities.value?.nativeStream==true->"session";else->"compat"}
                val stored=RuntimeChoice.saved(graph.preferences.flow.first().runtimeChoices,operation.partition)
                if(stored.followServing) activity.value=Words.FollowServingChecking.localized(preferences.value)
                val resolved = try {
                    val previousMessages = c?.let { dao.history(it.key) }.orEmpty()
                    val previousRuntime = conversationModelStatus(stored, c, previousMessages, operation.partition)
                    AutomaticRuntime.beforeNewTurn(stored, capabilities.value, operation.client,
                        current = { current(operation) && selected.value == expectedSelection },
                        knownLock = previousRuntime.reported.takeIf { previousRuntime.lockReported })
                } finally {
                    if (current(operation) && selected.value == expectedSelection) activity.value = ""
                }
                if(!current(operation) || selected.value!=expectedSelection) throw CancellationException("Conversation selection changed.")
                require(resolved.choice.isDefault || capabilities.value?.has("model_options")==true || capabilities.value?.endpoints?.containsKey("model_options")==true) {Words.NotAdvertised.localized(preferences.value)}
                val fetched=System.currentTimeMillis()
                resolved.runtime?.let {result->discovery.value=discovery.value.copy(results=discovery.value.results+(DiscoveryResource.RuntimeModels to result),
                    fetchedAt=discovery.value.fetchedAt+(DiscoveryResource.RuntimeModels to fetched),errors=discovery.value.errors-DiscoveryResource.RuntimeModels)}
                resolved.catalog?.let {result->discovery.value=discovery.value.copy(results=discovery.value.results+(DiscoveryResource.Models to result),
                    fetchedAt=discovery.value.fetchedAt+(DiscoveryResource.Models to fetched),errors=discovery.value.errors-DiscoveryResource.Models)}
                if(c == null) {
                    val id="api_mobile_${UUID.randomUUID().toString().replace("-","")}"
                    val title=if(transport!="compat" && transport!="demo" && capabilities.value?.sessions==true) NewSessionTitle.create(text,id,Words.ImageMessage.en) else text.take(60).ifBlank {Words.ImageMessage.en}
                    val remote=if(transport!="compat" && capabilities.value?.sessions==true) operation.client.createSession(id,title) else RemoteSession(id,title)
                    if(!current(operation) || selected.value!=expectedSelection) throw CancellationException("Conversation selection changed.")
                    c=Conversation("${operation.partition}:${remote.id}",operation.partition,remote.id,remote.title,
                        channelKey=if(capabilities.value?.features?.text("session_key_header")=="X-Hermes-Session-Key") "mobile_${UUID.randomUUID()}" else "",detailsJson=SessionOrigin.retain("",remote.source))
                    dao.save(c); selected.value=c.key
                    verifiedHistory.confirm(c)
                    if(pictures!=null) imageDraft.value=pictures.copy(conversation=c.key)
                }
                val reviewed = c
                val key=UUID.randomUUID().toString()
                c=c.copy(pendingInput=text,pendingKey=key,pendingAt=System.currentTimeMillis(),transport=transport,runId="",status="submitting",lastEventSeq=-1,admissionId="",executionGeneration=null,updatedAt=System.currentTimeMillis())
                val imageOwner=c
                val imageRefs=withContext(Dispatchers.IO) {pictures?.let {snapshot -> snapshot.refs.map {ref ->
                    if(ref.hash.isBlank()) ref else {
                        val bytes=graph.imageDrafts.read(snapshot.scope,snapshot.namespace,ref)
                        graph.images.blobs.write(imageOwner.scope,imageOwner.key,bytes,ref.width,ref.height)
                    }
                }}.orEmpty()}
                val user=ChatMessage("${key}_user",c.key,"user",text,imagesJson=ImageContent.encode(imageRefs))
                val requested=resolved.choice

                val target=c;val history=dao.history(target.key)+user;val model=capabilities.value?.model ?: "hermes-agent"
                val request=withContext(Dispatchers.IO) {TurnRequest.create(target,history,model,requested) {m -> graph.images.content(target.scope,target.key,m)}}
                val hash=withContext(Dispatchers.IO) {graph.requests.freeze(c.scope,c.key,key,request)}
                c=c.copy(pendingRequestHash=hash)
                unsentDraft.markAttempted() // From here, preserve the frozen submission rather than routing a retry.
                val assistant = ChatMessage(key + "_assistant", c.key, "assistant", "", System.currentTimeMillis()+1, "submitting")
                val link = notebook?.let {
                    NotebookHandoffReceipt(key, it.draft.notebookId, it.draft.itemId, c.scope, c.key, assistant.id,
                        it.endpoint, it.connectionName, c.pendingAt)
                }
                if (afterStored != null) {
                    // Model discovery and attachment preparation suspend. Re-read the selected
                    // receipt before admitting any new turn, including a reviewed regeneration.
                    val latest = dao.conversation(c.key)
                    if (!current(operation) || selected.value != c.key || latest == null ||
                        !reviewed.sameSubmission(latest) || !verifiedHistory.accepts(latest, c.key, operation.partition) ||
                        (regeneration != null && latest != regeneration)) throw HistoryReadChanged()
                }
                dao.beginTurn(c, user, assistant, link)
                afterStored?.invoke()
                receipt=c
                withContext(Dispatchers.IO) {runCatching {graph.requests.retainCurrent(c.scope,c.key,key)}}
                resetDraft();clearDraftImages()
                execute(c)
            } catch(e: CancellationException) { throw e }
            catch (e: Exception) {
                error.value = when (e) {
                    is AutomaticModelConflict -> Words.FollowServingLockConflict.localized(preferences.value)
                    is AutomaticModelUnavailable -> (if (e.noneReady) org.hermesmobile.app.ui.SharedSendWords.FollowServingNoneReady else Words.FollowServingUnavailable)
                        .localized(preferences.value)
                    is RequestTooLarge -> Words.RequestTooLarge.localized(preferences.value)
                    else -> connectionError(e)
                }
                receipt?.let {
                    dao.submissionUnknown(it)
                    runStatus.value = dao.conversation(it.key)?.status ?: "unknown"
                }
            }
            finally { busy.value=false }
        }
    }
    private suspend fun savedRequest(c: Conversation): TurnRequest {
        if(c.pendingRequestHash.isNotBlank()) return withContext(Dispatchers.IO) {graph.requests.read(c.scope,c.key,c.pendingKey,c.pendingRequestHash)}
        // Pre-upgrade Runs receipts had exactly these two fields and no channel header.
        require(c.transport=="runs" && c.channelKey.isBlank()) {"This older receipt cannot safely be rebuilt. Check its server status."}
        return TurnRequest("runs","v1/runs",buildJsonObject {put("session_id",c.remoteId);put("input",c.pendingInput)},"")
    }
    private suspend fun execute(initial: Conversation,resuming: Boolean = false) {
        var c=initial
        val operation=context();val client=operation.client
        require(initial.scope==operation.partition)
        SessionOrigin.requireWritable(initial,Words.ReadOnlySession.localized(preferences.value))
        val assistant=dao.history(c.key).firstOrNull {it.id=="${c.pendingKey}_assistant"}
            ?: throw IllegalArgumentException("This run has no saved response receipt. Refresh its history after it settles.")
        var text=if(resuming) assistant.content else "";var terminalSeen=false
        var telemetry=assistant.telemetryJson
        val path: String;var body: JsonObject?=null
        runStatus.value="running"
        val request=if(c.transport=="runs" && c.runId.isNotBlank()) null else savedRequest(c)
        if(request!=null) require(request.transport==c.transport && request.channelKey==c.channelKey) {"The saved request identity does not match."}
        when(c.transport) {
            "runs" -> {if(c.runId.isBlank()) {c=dao.recordAdmission(c,client.submitRun(request!!.body,c.pendingKey,request.channelKey))};path="v1/runs/${OkHttpHermesApiClient.segment(c.runId)}/events"}
            else -> {path=request!!.path;body=request.body}
        }
        var toolRevision = 0L
        val monitor=viewModelScope.launch {
            var lastReported: ReportedRunProgress? = null
            while(isActive) {
                delay(2500)
                val receipt = c
                val revision = toolRevision
                if(receipt.runId.isNotBlank() && receipt.transport!="compat") try {
                    val snapshot = client.run(receipt.runId)
                    receipt.checkTargetedEcho(snapshot.text("session_id"))
                    interactionsRepo.synchronize(receipt, snapshot)
                    if (current(operation) && selected.value == receipt.key && revision == toolRevision) {
                        val observed = ReportedRunProgress.from(c, snapshot)?.takeIf { it.follows(lastReported) }
                        if (observed != null) lastReported = observed
                        progressObservation.value = observed ?: progressObservation.value?.withoutTool()
                    }
                } catch(e: CancellationException) {throw e} catch(_: Exception) {
                    if (current(operation) && selected.value == receipt.key && revision == toolRevision) {
                        progressObservation.value = progressObservation.value?.withoutTool()
                    }
                }
            }
        }
        try {
            client.stream(path,body,c.pendingKey,if(resuming) c.lastEventSeq.takeIf {it>=0} else null,c.channelKey)
                .transformWhile {emit(it);it.status !in RunStates.authoritativeTerminal}
                .collect {update ->
                    if(update.replayGap) {c=c.copy(lastEventSeq=-2);throw IllegalArgumentException("The server's event replay expired. Check run status; this request will not be resent.")}
                    if(update.sequence!=null && update.sequence<=c.lastEventSeq) return@collect
                    val identityOnly = update.tool?.let { isRunActivityMetadata(it.category) } == true
                    if (identityOnly && (c.transport != "runs" || c.runId.isBlank() ||
                            c.executionGeneration?.let { it != update.tool?.generation } == true)) return@collect
                    c.checkTargetedEcho(update.sessionId)
                    if(update.runId.isNotBlank()) {
                        require(c.runId.isBlank() || c.runId==update.runId) {"The stream returned another run identity."}
                        c=c.copy(runId=update.runId)
                    }
                    telemetry=RunTelemetry.merge(telemetry,update.telemetry)
                    text+=update.delta;update.finalText?.let {text=it}
                    val status=update.status?.takeUnless {c.transport!="compat" && it in RunStates.responseEnded}
                        ?: "response_finished".takeIf {update.responseBoundary && c.transport=="compat" && c.status !in RunStates.responseEnded && c.status !in RunStates.authoritativeTerminal}
                    status?.let {runStatus.value=it;c=c.copy(status=it);terminalSeen=it in terminal}
                    update.sequence?.let {c=c.copy(lastEventSeq=it)}
                    val control=update.control?.copy(runId=update.control.runId.ifBlank {c.runId})?.stored(c.key)
                    val event=update.tool?.let { t ->
                        if (!identityOnly) {
                            toolRevision++
                            progressObservation.value = null
                        }
                        ToolEvent("${c.key}|${c.runId}|${update.sequence ?: java.util.UUID.randomUUID()}", c.key,
                            c.runId, t.tool, t.kind, t.preview, t.durationMs, System.currentTimeMillis(),
                            t.callId, t.category, t.details.toString(), t.generation, update.sequence)
                    }
                    dao.saveTurn(c,assistant.copy(content=text,status=c.status,telemetryJson=telemetry),control,event,update.settledRequestId,update.settledGeneration)
                }
            if(!terminalSeen) {
                c=c.copy(status=if(c.transport=="compat" && c.status=="response_finished") "response_finished" else "unknown")
                runStatus.value=c.status;dao.saveTurn(c,assistant.copy(content=text,status=c.status,telemetryJson=telemetry),null,null,"")
                if(c.runId.isNotBlank()) reconcile(c,operation=operation)
            }
        } catch(e: CancellationException) {throw e}
        catch(e: Exception) {
            if(!terminalSeen) {c=c.copy(status="unknown");dao.saveTurn(c,assistant.copy(content=text,status="unknown",telemetryJson=telemetry),null,null,"");runStatus.value="unknown";throw e}
        } finally {
            monitor.cancel()
            progressObservation.value = null
        }
    }
    fun prepareRetry() {
        val c=selectedConversation.value ?: return
        if(SessionOrigin.readOnly(c)) {error.value=Words.ReadOnlySession.localized(preferences.value);return}
        val failed=setOf("failed","cancelled","interrupted","incomplete","response_failed","response_cancelled","response_incomplete")
        if(runStatus.value !in failed) return
        stageImages(c.scope,c.key,attemptedTurn=true) {namespace ->
            val current=dao.conversation(c.key) ?: throw DraftProblem(Words.ImageContextChanged)
            if(!current.sameSubmission(c) || current.status !in failed) throw DraftProblem(Words.ImageContextChanged)
            if(c.pendingRequestHash.isBlank()) DraftPayload(emptyList(),c.pendingInput)
            else {
                val parts=ImageContent.parse(ImageContent.requestInput(savedRequest(c)))
                val refs=parts.sources.map {source ->
                    if(source.startsWith("data:image/jpeg;base64,")) {
                        val bytes=java.util.Base64.getDecoder().decode(source.substringAfter(','))
                        val bounds=android.graphics.BitmapFactory.Options().apply {inJustDecodeBounds=true}
                        android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
                        graph.imageDrafts.write(c.scope,namespace,bytes,bounds.outWidth,bounds.outHeight)
                    } else graph.images.importSource(c.scope,c.key,source).let {ref ->
                        if(ref.hash.isNotBlank()) graph.imageDrafts.write(c.scope,namespace,graph.images.blobs.read(c.scope,c.key,ref),ref.width,ref.height) else ref
                    }
                }
                DraftPayload(refs,parts.text)
            }
        }
    }
    fun retryOrRefresh() {
        if(busy.value || controlBusy.value || connecting.value) return
        busy.value=true
        worker=viewModelScope.launch {
            val c=dao.conversation(selected.value)
            try {
                if(c==null || c.scope!=scope.value) return@launch
                SessionOrigin.requireWritable(c,Words.ReadOnlySession.localized(preferences.value))
                error.value=null
                when {
                    c.runId.isNotBlank()->{
                        val fresh=reconcile(c,true)
                        if(fresh!=null && fresh.status in RunStates.active && fresh.transport=="runs" && fresh.lastEventSeq>=-1) execute(fresh,true)
                    }
                    c.transport=="runs" && System.currentTimeMillis()-c.pendingAt<23*60*60*1000L -> execute(c)
                    else->error.value="This server cannot safely replay this request. Review its history before starting a new conversation."
                }
            } catch(e: CancellationException) {throw e}
            catch(e: Exception) {error.value=connectionError(e)}
            finally {busy.value=false}
        }
    }
    private suspend fun reconcile(c: Conversation, resetUnknown: Boolean = false, operation: ConnectionContext = context(),
                                  reportErrors: Boolean = true): Conversation? {
        if(c.scope!=operation.partition) return null
        try {
            val j=operation.client.run(c.runId)
            currentCoroutineContext().ensureActive()
            if(!current(operation)) return null
            require(j.text("run_id").ifBlank {c.runId}==c.runId) {"The server returned a different run identity."}
            c.checkTargetedEcho(j.text("session_id"))
            val fresh=dao.applyRunSnapshot(c,j) ?: return null
            interactionsRepo.synchronize(fresh,j,resetUnknown)
            if(current(operation) && selected.value==c.key) runStatus.value=fresh.status
            return fresh
        } catch(e: CancellationException) {throw e}
        catch(e: Exception) {if(reportErrors && current(operation) && selected.value==c.key) error.value=connectionError(e);return null}
    }
    fun respondControl(control: PendingControl, response: String) = respondControl(control, response, null)

    private fun respondControl(
        control: PendingControl, response: String, today: TodayApproval?, generation: Long = todayGeneration.value
    ) {
        if(controlBusy.value || connecting.value) return
        val operation=context()
        controlBusy.value=true
        viewModelScope.launch {
            try {
                val c = if (today == null) dao.conversation(control.sessionKey)
                    else todayDao.visibleSession(today.scope, today.sessionKey)
                require(c != null && current(operation) && c.scope == operation.partition &&
                    (if (today == null) c.key == selected.value else
                        c.runId == today.runId && c.executionGeneration == today.generation &&
                            todayApprovalIsCurrent(today, generation, System.currentTimeMillis()))) {
                    "The reviewed conversation or run has changed."
                }
                SessionOrigin.requireWritable(c,Words.ReadOnlySession.localized(preferences.value))
                interactionsRepo.respond(operation.client,c,control,response)
                if (selected.value == c.key) {
                    activity.value="Response delivered; waiting for the server's run status."
                    runStatus.value="response_submitted"
                }
                if(!busy.value) reconcile(c,operation=operation)
            } catch(e: CancellationException) {throw e}
            catch(e: Exception) {error.value=connectionError(e)}
            finally {controlBusy.value=false}
        }
    }
    fun acknowledgeUnknown() {
        if(busy.value || connecting.value || controlBusy.value || capabilities.value?.has("run_unknown_resolution")!=true || capabilities.value?.endpoints?.containsKey("run_unknown_resolution")!=true) return
        val operation=context();val key=selected.value
        controlBusy.value=true
        viewModelScope.launch {
            try {
                val c=dao.conversation(key)?.takeIf {it.scope==scope.value} ?: return@launch
                SessionOrigin.requireWritable(c,Words.ReadOnlySession.localized(preferences.value))
                val current=reconcile(c,true,operation) ?: return@launch
                require(current.status=="unknown" && current.admissionId.isNotBlank() && current.executionGeneration!=null) {"Refresh the unknown run identity first."}
                operation.client.resolveUnknown(current.runId,current.admissionId,current.executionGeneration)
                reconcile(current,true,operation)
            } catch(e: CancellationException) {throw e}
            catch(e: Exception) {error.value=connectionError(e)}
            finally {controlBusy.value=false}
        }
    }
    fun sendDemoExercise(kind: String) {if(scope.value=="demo" && !busy.value) send(if(kind=="approval") "Demo approval exercise" else "Demo clarification exercise")}
    fun stop() {
        if(controlBusy.value || connecting.value) return
        val operation=context();val key=selected.value
        controlBusy.value=true
        viewModelScope.launch {
            try {
                val c=dao.conversation(key)?.takeIf {it.scope==operation.partition} ?: return@launch
                SessionOrigin.requireWritable(c,Words.ReadOnlySession.localized(preferences.value))
                if(c.scope=="demo") { worker?.cancelAndJoin();dao.applyRunSnapshot(c,buildJsonObject {put("status","cancelled")});dao.deleteRunControls(c.key,c.runId);runStatus.value="cancelled";busy.value=false }
                else if(c.runId.isNotBlank() && capabilities.value?.has("run_stop")==true) {operation.client.stop(c.runId);activity.value="Stop requested";reconcile(c,operation=operation)}
                else error.value="Server cancellation is unavailable. The agent may continue running."
            } catch(e: CancellationException) {throw e}
            catch(e: Exception) {if(current(operation)) error.value=connectionError(e)}
            finally {controlBusy.value=false}
        }
    }
    suspend fun taskBackup(): ByteArray=TaskTransfer.encode(dao.tasks().first())
    suspend fun importTasks(rows: List<LocalTask>) {TaskTransfer.validate(rows);dao.importTasks(rows)}
    fun saveTask(task: LocalTask) { if(task.title.isBlank()) return; viewModelScope.launch { dao.save(task.copy(title=task.title.trim())) } }
    fun deleteTask(task: LocalTask) { viewModelScope.launch { dao.delete(task) } }
    fun clearLocalChats() {if(switchingBlocked()) return;viewModelScope.launch {
        try {withContext(Dispatchers.IO) {graph.requests.clearAll();graph.images.blobs.clearAll()};dao.clearChats();newChat()}
        catch(e: Exception) {error.value=Words.LocalDataError.localized(preferences.value)}
    }}
    fun useSavedConnection(id:String) {
        if(switchingBlocked()) return
        beginConnectionCheck()
        viewModelScope.launch {try {
            val config=withContext(Dispatchers.IO) {graph.credentials.activate(id)}
            graph.preferences.connection(urlValue=config.url,demoValue=false,httpValue=config.allowDebugHttp)
            error.value=null;activate(graph.preferences.flow.first())
        } catch(e:Exception) {error.value=connectionError(e)} finally {connecting.value=false}}
    }
    fun renameConnection(id:String,name:String) {
        if(switchingBlocked()) return
        controlBusy.value=true
        viewModelScope.launch {try {withContext(Dispatchers.IO) {graph.credentials.rename(id,name)};reloadConnections()}
            catch(e:Exception) {error.value=connectionError(e)} finally {controlBusy.value=false}}
    }
    fun removeConnectionCredential(id:String) {
        if(switchingBlocked()) return
        beginConnectionCheck()
        viewModelScope.launch {try {
            val wasActive=withContext(Dispatchers.IO) {val active=graph.credentials.readConfig()?.scope==id;graph.credentials.forget(id);active}
            if(wasActive) {graph.preferences.connection(urlValue="",demoValue=true,httpValue=false);activate(graph.preferences.flow.first())} else reloadConnections()
        } catch(e:Exception) {error.value=connectionError(e)} finally {connecting.value=false}}
    }
    fun forgetServer() { if(switchingBlocked()) return; beginConnectionCheck(); viewModelScope.launch {try {
        withContext(Dispatchers.IO) { graph.credentials.forgetCurrent() }
        graph.preferences.connection(urlValue="",demoValue=true,httpValue=false);activate(graph.preferences.flow.first())
    } finally {connecting.value=false} } }
    companion object { val terminal=RunStates.terminal }
}
