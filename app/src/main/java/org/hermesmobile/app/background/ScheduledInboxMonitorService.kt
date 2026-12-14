package org.hermesmobile.app.background

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Uri
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.hermesmobile.app.data.ManagementRenewalRequiresSignIn
import org.hermesmobile.app.BuildConfig
import org.hermesmobile.app.HermesApplication
import org.hermesmobile.app.MainActivity
import org.hermesmobile.app.R
import org.hermesmobile.app.data.AppPreferences
import org.hermesmobile.app.data.CanonicalSessionsRepository
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.data.ScheduledInboxMonitorPolling

import org.hermesmobile.app.network.CanonicalNotSupported
import org.hermesmobile.app.network.CanonicalProfileTransportUnavailable
import org.hermesmobile.app.network.CanonicalScopeChanged
import org.hermesmobile.app.network.GatewayRpcException
import org.hermesmobile.app.network.GatewayUnavailable
import org.hermesmobile.app.network.HermesHttpException
import org.hermesmobile.app.network.LocalNetworkAccess
import org.hermesmobile.app.network.ManagementClient

import org.hermesmobile.app.ui.LocalizedText
import org.hermesmobile.app.ui.ScheduledInboxWords
import org.hermesmobile.app.ui.Words
import org.hermesmobile.app.ui.localized

/** User-started self-hosted monitoring for explicitly subscribed conversations. */
internal class ScheduledInboxMonitorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watch: Job? = null
    private var activeGrantId: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as HermesApplication
        val grants = app.scheduledInboxMonitorGrants
        val requestId = intent?.getStringExtra(GrantId)
        if (intent?.action == Stop) {
            if (requestId != null && (grants.retire(requestId) || activeGrantId == requestId)) {
                statusValue.value = ScheduledInboxWords.MonitorInactive
                return stopMonitor()
            }
            return keepCurrentOrStop()
        }
        val grant = when {
            intent == null -> grants.forReclaim()
            intent.action == Start -> grants.forStart(requestId)
            else -> null
        } ?: return keepCurrentOrStop()
        if (!BackgroundChecks.permitted(this)) {
            grants.retire(grant.id)
            statusValue.value = Words.PermissionNeeded
            return stopMonitor()
        }
        if (activeGrantId == grant.id && watch?.isActive == true) return START_STICKY
        activeGrantId = grant.id
        watch?.cancel()
        try {
            AppNotifications.foreground(this, ServiceId, notice(grant),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING)
        } catch (_: RuntimeException) {
            grants.retire(grant.id)
            statusValue.value = ScheduledInboxWords.MonitorUnavailable
            return stopMonitor()
        }
        statusValue.value = ScheduledInboxWords.MonitorChecking
        watch = scope.launch {
            fun publish(status: LocalizedText) {
                if (activeGrantId == grant.id && grants.forStart(grant.id) != null) statusValue.value = status
            }
            try {
                val result = withContext(Dispatchers.IO) {
                    val routes = ApprovalNetworkChanges()
                    routes.listen(app.getSystemService(ConnectivityManager::class.java)).use {
                        monitor(app, routes, grant)
                    }
                }
                publish(result)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                publish(ScheduledInboxWords.MonitorUnavailable)
            } finally {
                if (activeGrantId == grant.id) {
                    activeGrantId = null
                    grants.retire(grant.id)
                    stopSelf()
                }
            }
        }
        return START_STICKY
    }

    private fun keepCurrentOrStop(): Int = if (watch?.isActive == true) START_STICKY else stopMonitor()

    private fun stopMonitor(): Int {
        activeGrantId = null
        watch?.cancel()
        stopSelf()
        return START_NOT_STICKY
    }

    private fun notice(grant: ScheduledInboxMonitorGrant): Notification {
        val language = AppPreferences(chinese = grant.chinese, pinyin = grant.pinyin)
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(Channel, ScheduledInboxWords.MonitorTitle.localized(language),
            NotificationManager.IMPORTANCE_LOW).apply { lockscreenVisibility = Notification.VISIBILITY_PRIVATE })
        val open = PendingIntent.getActivity(this, ServiceId, Intent(this, privateNotificationActivity())
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val stopIntent = Intent(this, ScheduledInboxMonitorService::class.java).setAction(Stop)
            .setData(Uri.parse("signal-grove-monitor://stop/${grant.id}")).putExtra(GrantId, grant.id)
        val stop = PendingIntent.getService(this, ServiceId, stopIntent, PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, Channel).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(ScheduledInboxWords.MonitorTitle.localized(language)).setOngoing(true)
            .setOnlyAlertOnce(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setContentIntent(open)
            .addAction(0, ScheduledInboxWords.MonitorStop.localized(language), stop).build()
    }

    private suspend fun monitor(
        app: HermesApplication, routes: ApprovalNetworkChanges, grant: ScheduledInboxMonitorGrant
    ): LocalizedText {
        val grants = app.scheduledInboxMonitorGrants
        val selected = app.credentials.readConfig() ?: return ScheduledInboxWords.MonitorSignIn
        val login = app.credentials.activeManagement(selected.scope) ?: return ScheduledInboxWords.MonitorSignIn
        if (login.scheduledInboxMonitorAuthority() != grant.authority) return ScheduledInboxWords.MonitorSignIn
        val profile = login.profile.takeIf(String::isNotBlank) ?: return ScheduledInboxWords.MonitorSignIn
        val api = ManagementClient(login.url, login.debugHttp, BuildConfig.DEBUG) { LocalNetworkAccess.granted(app) }
        if (!api.base.isHttps) return ScheduledInboxWords.MonitorUnavailable
        val target = ManagementTarget(selected.scope, api.base.toString(), profile,
            login.tokens.provider + " · " + login.tokens.userId)
        val store = app.database.canonicalInbox()
        val repository = CanonicalSessionsRepository(app.database.dao(), app.managementReady, store)
        val job = currentCoroutineContext()
        val polling = ScheduledInboxMonitorPolling()
        var afterSessionKey: String? = null
        var revision = routes.current
        var failures = 0
        var verifiedHome = grant.home
        suspend fun permitted(): Boolean = app.preferences.flow.first().let {
            it.notifications && !it.demo && BackgroundChecks.permitted(app) && grants.forStart(grant.id) != null
        }
        suspend fun publish(status: LocalizedText) = withContext(Dispatchers.Main.immediate) {
            if (activeGrantId == grant.id && grants.forStart(grant.id) != null) statusValue.value = status
        }
        while (job.isActive) {
            if (!permitted()) return ScheduledInboxWords.MonitorInactive
            val current = app.managementRenewal.current(login) ?: return ScheduledInboxWords.MonitorSignIn
            if (current.awaitingSignIn) return Words.ManagementSignInAgain
            val tokens = current.tokens
            fun matchesLogin() = app.credentials.activeManagement(selected.scope) == current
            fun unexpired() = tokens.expiresAt > System.currentTimeMillis() / 1_000
            val route = routes.current
            if (route != revision) {
                api.discardIdleConnections()
                revision = route
                afterSessionKey = null
                polling.reset()
            }
            var pollSoon = false
            try {
                if (!unexpired()) {
                    if (verifiedHome == null) return Words.ManagementExpired
                    renewMonitorSignIn(app, api, current) { job.isActive && routes.current == route && permitted() }
                    continue
                }
                val end = afterSessionKey
                val observed = routes.observe(route) {
                    val home = withTimeoutOrNull(10_000) {
                        api.profiles(tokens).singleOrNull { it.name == profile }?.pluginHome?.identity()
                            ?: throw CanonicalScopeChanged()
                    } ?: throw GatewayUnavailable()
                    if (verifiedHome != null && home != verifiedHome) throw CanonicalScopeChanged()
                    if (!permitted() || !matchesLogin()) throw CanonicalScopeChanged()
                    home to repository.observeScheduledInbox(target, home, api, tokens, end)
                }
                if (observed == null) {
                    publish(ScheduledInboxWords.MonitorRetry)
                    continue
                }
                if (!matchesLogin() || !unexpired()) continue
                val (home, cycle) = observed
                if (!cycle.subscribed && end == null) return ScheduledInboxWords.MonitorNoChats
                if (verifiedHome == null && !grants.verifyHome(grant.id, home)) return ScheduledInboxWords.MonitorInactive
                verifiedHome = home
                afterSessionKey = cycle.nextSessionKey
                var postedNotice = false
                for ((owner, pending) in cycle.notices) {
                    val key = ScheduledInboxAlertKey.parse(pending.noticeId) ?: continue
                    val current: suspend () -> Boolean = {
                        job.isActive && routes.current == route && matchesLogin() && unexpired() &&
                            messengerCanNotify(app, owner) && grants.forStart(grant.id) != null && store.isCurrentAlert(owner, pending)
                    }
                    if (!ScheduledInboxAlert.post(app, key, current)) continue
                    if (current() && store.markAlertPosted(owner, pending)) {
                        postedNotice = true
                    } else {
                        ScheduledInboxAlert.cancel(app, key)
                    }
                }
                pollSoon = polling.after(cycle, postedNotice)
                failures = if (cycle.retry) (failures + 1).coerceAtMost(3) else 0
                publish(if (cycle.retry) ScheduledInboxWords.MonitorRetry else ScheduledInboxWords.MonitorActive)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                when {
                    error is ManagementRenewalRequiresSignIn -> return Words.ManagementSignInAgain
                    error is HermesHttpException && error.code == 401 -> {
                        if (!matchesLogin() || !unexpired()) continue
                        return Words.ManagementExpired
                    }
                    error is CanonicalScopeChanged -> {
                        if (routes.current != route) continue
                        return ScheduledInboxWords.MonitorSignIn
                    }
                    error is CanonicalNotSupported || error is CanonicalProfileTransportUnavailable ||
                        (error is GatewayRpcException && error.code == -32601) ->
                        return ScheduledInboxWords.MonitorUnsupported
                    else -> {
                        polling.reset()
                        pollSoon = false
                        failures = (failures + 1).coerceAtMost(3)
                        publish(ScheduledInboxWords.MonitorRetry)
                    }
                }
            }
            val interval = when {
                pollSoon -> 1_000L
                failures == 0 -> 15_000L
                failures == 1 -> 20_000L
                failures == 2 -> 35_000L
                else -> 60_000L
            }
            routes.waitForNextCheck(route, interval)
        }
        return ScheduledInboxWords.MonitorInactive
    }

    override fun onDestroy() {
        activeGrantId = null
        scope.cancel()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        if (running(status.value)) statusValue.value = ScheduledInboxWords.MonitorInactive
        super.onDestroy()
    }

    companion object {
        private const val Channel = "signal_grove_scheduled_inbox_monitor_v1"
        private const val ServiceId = 0x534749
        private const val Start = "org.hermesmobile.app.action.START_SCHEDULED_INBOX"
        private const val Stop = "org.hermesmobile.app.action.STOP_SCHEDULED_INBOX"
        private const val GrantId = "scheduled_inbox_monitor_grant"
        private val statusValue = MutableStateFlow<LocalizedText>(ScheduledInboxWords.MonitorInactive)
        val status = statusValue.asStateFlow()

        fun running(label: LocalizedText) = label == ScheduledInboxWords.MonitorChecking ||
            label == ScheduledInboxWords.MonitorActive || label == ScheduledInboxWords.MonitorRetry

        fun start(context: Context, preferences: AppPreferences) {
            if (running(status.value) || preferences.demo || !preferences.notifications || !BackgroundChecks.permitted(context)) return
            val app = context.applicationContext as HermesApplication
            val grants = app.scheduledInboxMonitorGrants
            val login = runCatching {
                app.credentials.readConfig()?.let { app.credentials.activeManagement(it.scope) }
            }.getOrNull()
            if (login == null || login.profile.isBlank()) {
                statusValue.value = ScheduledInboxWords.MonitorSignIn
                return
            }
            val grant = grants.begin(login.scheduledInboxMonitorAuthority(), preferences.chinese, preferences.pinyin)
            if (grant == null) {
                statusValue.value = ScheduledInboxWords.MonitorUnavailable
                return
            }
            statusValue.value = ScheduledInboxWords.MonitorChecking
            try {
                ContextCompat.startForegroundService(context, Intent(context, ScheduledInboxMonitorService::class.java)
                    .setAction(Start).putExtra(GrantId, grant.id))
            } catch (_: RuntimeException) {
                grants.retire(grant.id)
                statusValue.value = ScheduledInboxWords.MonitorUnavailable
            }
        }

        fun stop(context: Context) {
            (context.applicationContext as HermesApplication).scheduledInboxMonitorGrants.stop()
            context.stopService(Intent(context, ScheduledInboxMonitorService::class.java))
            statusValue.value = ScheduledInboxWords.MonitorInactive
        }
    }
}
