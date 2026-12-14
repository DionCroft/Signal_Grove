package org.hermesmobile.app.data

import org.hermesmobile.app.BuildConfig
import org.hermesmobile.app.network.*

class HermesConnectionRepository(private val context:android.content.Context) {
    fun client(config: ServerConfig): HermesApiClient = OkHttpHermesApiClient(config,BuildConfig.DEBUG) {LocalNetworkAccess.granted(context)}
    suspend fun test(api: HermesApiClient) = api.capabilities()
}
class HermesSessionRepository(val dao: HermesDao,private val images:ImageMedia?=null) {
    suspend fun importSessions(api: HermesApiClient, scope: String, offset: Int = 0): SessionPage {
        val page = api.sessionPage(offset)
        page.rows.forEachIndexed { index, remote ->
            dao.mergeRemoteSession(scope,remote,System.currentTimeMillis()-index)
        }
        return page
    }
    suspend fun importMessages(api: HermesApiClient, session: Conversation, exactSession: Boolean = false,
                               current: () -> Boolean = { true }) {
        if(session.transport=="compat") return
        if(session.status !in (RunStates.terminal+"idle")) return
        val history=api.history(session.remoteId)
        if (!current()) return
        if (exactSession && history.sessionId != session.remoteId)
            throw org.hermesmobile.app.network.HistoryReadChanged()
        val rows=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {history.rows.mapIndexed { index,m ->
            val refs=m.images.map {source -> (images ?: error("Image history storage is unavailable.")).importSource(session.scope,session.key,source)}
            ChatMessage("remote_${session.key}_${m.id.ifBlank { index.toString() }}",session.key,m.role,m.content,
                m.timestamp.takeIf { it>0 } ?: index.toLong(),imagesJson=ImageContent.encode(refs))
        }}
        if (current()) dao.replaceHistory(session,history.sessionId,rows)
    }
}
class HermesJobsRepository(private val dao: HermesDao) {
    suspend fun refresh(api: HermesApiClient,scope: String) {
        val now=System.currentTimeMillis()
        val rows=api.jobs().map {j -> CachedJob("$scope:${j.id}",scope,j.id,j.name,j.prompt,j.schedule,j.state,j.enabled,j.nextRun,j.lastRun,now) }
        dao.replaceJobs(scope,rows)
    }
    suspend fun detail(api: HermesApiClient, scope: String, id: String, online: Boolean): HermesJob {
        if(online) return api.job(id)
        return dao.cachedJob(scope,id)?.remote() ?: throw IllegalStateException("No saved job details are available.")
    }
}
