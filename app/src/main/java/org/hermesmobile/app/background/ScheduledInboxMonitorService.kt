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

import org.hermesmobile.app.network.CanonicalNotSupported
import org.hermesmobile.app.network.CanonicalProfileTransportUnavailable
import org.hermesmobile.app.network.CanonicalScopeChanged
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

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == Stop) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (watch?.isActive == true) return START_NOT_STICKY
        if (intent?.action != Start || !BackgroundChecks.permitted(this)) {
            statusValue.value = Words.PermissionNeeded
            stopSelf()
            return START_NOT_STICKY
        }
        val language = AppPreferences(chinese = intent.getBooleanExtra("chinese", false),
            pinyin = intent.getBooleanExtra("pinyin", false))
        try {
            ServiceCompat.startForeground(this, ServiceId, notice(language),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING)
        } catch (_: RuntimeException) {
            statusValue.value = ScheduledInboxWords.MonitorUnavailable
            stopSelf()
            return START_NOT_STICKY
        }
        statusValue.value = ScheduledInboxWords.MonitorChecking
        watch = scope.launch {
            try {
                statusValue.value = withContext(Dispatchers.IO) {
                    val app = application as HermesApplication
                    val routes = ApprovalNetworkChanges()
                    routes.listen(app.getSystemService(ConnectivityManager::class.java)).use {
                        monitor(app, routes)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                statusValue.value = ScheduledInboxWords.MonitorUnavailable
            } finally {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun notice(language: AppPreferences): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(Channel, ScheduledInboxWords.MonitorTitle.localized(language),
            NotificationManager.IMPORTANCE_LOW).apply { lockscreenVisibility = Notification.VISIBILITY_PRIVATE })
        val open = PendingIntent.getActivity(this, ServiceId, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, ServiceId,
            Intent(this, ScheduledInboxMonitorService::class.java).setAction(Stop), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, Channel).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(ScheduledInboxWords.MonitorTitle.localized(language)).setOngoing(true)
            .setOnlyAlertOnce(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setContentIntent(open)
            .addAction(0, ScheduledInboxWords.MonitorStop.localized(language), stop).build()
    }

    private suspend fun monitor(app: HermesApplication, routes: ApprovalNetworkChanges): LocalizedText {
        val selected = app.credentials.readConfig() ?: return ScheduledInboxWords.MonitorSignIn
        val login = app.credentials.activeManagement(selected.scope) ?: return ScheduledInboxWords.MonitorSignIn
        val profile = login.profile.takeIf(String::isNotBlank) ?: return ScheduledInboxWords.MonitorSignIn
        val api = ManagementClient(login.url, login.debugHttp, BuildConfig.DEBUG) { LocalNetworkAccess.granted(app) }
        if (!api.base.isHttps) return ScheduledInboxWords.MonitorUnavailable
        val target = ManagementTarget(selected.scope, api.base.toString(), profile,
            login.tokens.provider + " · " + login.tokens.userId)
        val store = app.database.canonicalInbox()
        val repository = CanonicalSessionsRepository(app.database.dao(), app.managementReady, store)
        val job = currentCoroutineContext()
        var afterSessionKey: String? = null
        var revision = routes.current
        var failures = 0
        var verifiedHome: String? = null
        suspend fun permitted(): Boolean = app.preferences.flow.first().let {
            it.notifications && !it.demo && BackgroundChecks.permitted(app)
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
            }
            try {
                if (!unexpired()) {
                    if (verifiedHome == null) return Words.ManagementExpired
                    renewMonitorSignIn(app, api, current) { job.isActive && routes.current == route && permitted() }
                    continue
                }
                val end = afterSessionKey
                val observed = routes.observe(route) {
                    withTimeoutOrNull(35_000) {
                        val home = api.profiles(tokens).singleOrNull { it.name == profile }?.pluginHome?.identity()
                            ?: throw CanonicalScopeChanged()
                        if (verifiedHome != null && home != verifiedHome) throw CanonicalScopeChanged()
                        home to repository.observeScheduledInbox(target, home, api, tokens, end)
                    } ?: throw GatewayUnavailable()
                }
                if (observed == null) {
                    statusValue.value = ScheduledInboxWords.MonitorRetry
                    continue
                }
                if (!matchesLogin() || !unexpired()) continue
                val (home, cycle) = observed
                verifiedHome = home
                if (!cycle.subscribed && end == null) return ScheduledInboxWords.MonitorNoChats
                afterSessionKey = cycle.nextSessionKey
                for ((owner, pending) in cycle.notices) {
                    val key = ScheduledInboxAlertKey.parse(pending.noticeId) ?: continue
                    val current: suspend () -> Boolean = {
                        job.isActive && routes.current == route && matchesLogin() && unexpired() &&
                            store.isCurrentAlert(owner, pending)
                    }
                    if (ScheduledInboxAlert.post(app, key, current) &&
                        (!current() || !store.markAlertPosted(owner, pending))) {
                        ScheduledInboxAlert.cancel(app, key)
                    }
                }
                failures = 0
                statusValue.value = ScheduledInboxWords.MonitorActive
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
                    error is CanonicalNotSupported || error is CanonicalProfileTransportUnavailable ->
                        return ScheduledInboxWords.MonitorUnsupported
                    else -> {
                        failures = (failures + 1).coerceAtMost(3)
                        statusValue.value = ScheduledInboxWords.MonitorRetry
                    }
                }
            }
            val interval = when (failures) {
                0 -> if (afterSessionKey == null) 15_000L else 1_000L
                1 -> 20_000L
                2 -> 35_000L
                else -> 60_000L
            }
            routes.waitForNextCheck(route, interval)
        }
        return ScheduledInboxWords.MonitorInactive
    }

    override fun onDestroy() {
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
        private val statusValue = MutableStateFlow<LocalizedText>(ScheduledInboxWords.MonitorInactive)
        val status = statusValue.asStateFlow()

        fun running(label: LocalizedText) = label == ScheduledInboxWords.MonitorChecking ||
            label == ScheduledInboxWords.MonitorActive || label == ScheduledInboxWords.MonitorRetry

        fun start(context: Context, preferences: AppPreferences) {
            if (running(status.value)) return
            statusValue.value = ScheduledInboxWords.MonitorChecking
            try {
                ContextCompat.startForegroundService(context, Intent(context, ScheduledInboxMonitorService::class.java)
                    .setAction(Start).putExtra("chinese", preferences.chinese).putExtra("pinyin", preferences.pinyin))
            } catch (_: RuntimeException) {
                statusValue.value = ScheduledInboxWords.MonitorUnavailable
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScheduledInboxMonitorService::class.java))
            statusValue.value = ScheduledInboxWords.MonitorInactive
        }
    }
}
