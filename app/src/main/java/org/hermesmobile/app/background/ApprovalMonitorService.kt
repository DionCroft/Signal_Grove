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
import org.hermesmobile.app.data.CanonicalApprovalScan
import org.hermesmobile.app.data.CanonicalApprovalScanCursor
import org.hermesmobile.app.data.CanonicalSessionsRepository
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.network.CanonicalNotSupported
import org.hermesmobile.app.network.CanonicalProfileTransportUnavailable
import org.hermesmobile.app.network.CanonicalScopeChanged
import org.hermesmobile.app.network.GatewayRpcException
import org.hermesmobile.app.network.GatewayUnavailable
import org.hermesmobile.app.network.HermesHttpException
import org.hermesmobile.app.network.LocalNetworkAccess
import org.hermesmobile.app.network.ManagementClient


import org.hermesmobile.app.ui.Words
import org.hermesmobile.app.ui.localized

/** User-started cross-device monitoring. This service never opens a viewer or answers a request. */
internal class ApprovalMonitorService : Service() {
    private val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watch: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (watch?.isActive == true) return START_NOT_STICKY
        if (intent?.action != START || !BackgroundChecks.permitted(this)) {
            mutableStatus.value = Words.PermissionNeeded
            stopSelf()
            return START_NOT_STICKY
        }
        val language = AppPreferences(chinese = intent.getBooleanExtra("chinese", false),
            pinyin = intent.getBooleanExtra("pinyin", false))
        try {
            AppNotifications.foreground(this, SERVICE_ID, monitorNotice(language),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING)
        } catch (_: RuntimeException) {
            mutableStatus.value = Words.ApprovalMonitorUnavailable
            stopSelf()
            return START_NOT_STICKY
        }
        mutableStatus.value = Words.ApprovalMonitorChecking
        watch = jobs.launch {
            try {
                mutableStatus.value = withContext(Dispatchers.IO) {
                    val app = application as HermesApplication
                    val routes = ApprovalNetworkChanges()
                    routes.listen(app.getSystemService(ConnectivityManager::class.java)).use {
                        monitor(app, routes)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                mutableStatus.value = Words.ApprovalMonitorUnavailable
            } finally {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun monitorNotice(language: AppPreferences): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, Words.ApprovalMonitorTitle.localized(language),
            NotificationManager.IMPORTANCE_LOW).apply { lockscreenVisibility = Notification.VISIBILITY_PRIVATE })
        val open = PendingIntent.getActivity(this, SERVICE_ID, Intent(this, privateNotificationActivity())
            .putExtra("destination", "Home").addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 0, Intent(this, ApprovalMonitorService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name)).setContentText(Words.ApprovalMonitorTitle.localized(language))
            .setOngoing(true).setOnlyAlertOnce(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(open).addAction(0, Words.ApprovalMonitorStop.localized(language), stop).build()
    }

    private suspend fun monitor(app: HermesApplication, routes: ApprovalNetworkChanges): Words {
        val selected = app.credentials.readConfig() ?: return Words.ApprovalMonitorSignIn
        val login = app.credentials.activeManagement(selected.scope) ?: return Words.ApprovalMonitorSignIn
        val profile = login.profile.takeIf(String::isNotBlank) ?: return Words.ApprovalMonitorSignIn
        val api = ManagementClient(login.url, login.debugHttp, BuildConfig.DEBUG) { LocalNetworkAccess.granted(app) }
        val target = ManagementTarget(selected.scope, api.base.toString(), profile,
            login.tokens.provider + " · " + login.tokens.userId)
        val repository = CanonicalSessionsRepository(app.database.dao(), app.managementReady)
        val cursor = CanonicalApprovalScanCursor()
        var profileHome: String? = null
        var retry = 0
        var clientRevision = routes.current
        val coroutine = currentCoroutineContext()
        suspend fun permitted(): Boolean = app.preferences.flow.first().let {
            it.notifications && !it.demo && BackgroundChecks.permitted(app)
        }
        while (coroutine.isActive) {
            if (!permitted()) return Words.ApprovalMonitorInactive
            val current = app.managementRenewal.current(login) ?: return Words.ApprovalMonitorSignIn
            if (current.awaitingSignIn) return Words.ManagementSignInAgain
            val tokens = current.tokens
            fun sameSignIn() = app.credentials.activeManagement(selected.scope) == current
            fun freshTokens() = tokens.expiresAt > System.currentTimeMillis() / 1_000
            val revision = routes.current
            if (clientRevision != revision) {
                api.discardIdleConnections()
                clientRevision = revision
            }
            try {
                if (!freshTokens()) {
                    if (profileHome == null || !api.base.isHttps) return Words.ManagementExpired
                    renewMonitorSignIn(app, api, current) { coroutine.isActive && routes.current == revision && permitted() }
                    continue
                }
                val observed = routes.observe(revision) {
                    withTimeoutOrNull(35_000) {
                        val home = profileHome ?: api.profiles(tokens).singleOrNull { it.name == profile }
                            ?.pluginHome?.identity() ?: throw CanonicalScopeChanged()
                        home to repository.observeApprovals(target, home, api, tokens, cursor)
                    } ?: throw GatewayUnavailable()
                }
                if (observed == null) {
                    retry = 0
                    mutableStatus.value = Words.ApprovalMonitorRetry
                    continue
                }
                if (!sameSignIn() || !freshTokens()) {
                    mutableStatus.value = Words.ApprovalMonitorRetry
                    continue
                }
                val (home, scan) = observed
                profileHome = home
                for (observation in scan.observations) {
                    ApprovalAlert.post(app, observation.owner, observation.request, current, monitorCurrent = {
                        coroutine.isActive && routes.current == revision && sameSignIn() && freshTokens()
                    })
                }
                retry = 0
                mutableStatus.value = if (routes.current == revision && sameSignIn() && freshTokens()) {
                    health(scan)
                } else Words.ApprovalMonitorRetry
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                when {
                    error is ManagementRenewalRequiresSignIn -> return Words.ManagementSignInAgain
                    error is HermesHttpException && error.code == 401 -> {
                        if (!sameSignIn() || !freshTokens()) continue
                        return Words.ManagementExpired
                    }
                    error is CanonicalScopeChanged -> {
                        if (routes.current != revision) continue
                        return Words.ApprovalMonitorSignIn
                    }
                    error is CanonicalNotSupported || error is CanonicalProfileTransportUnavailable ||
                        (error is GatewayRpcException && error.code == -32601) -> return Words.ViewerUnsupported
                    else -> {
                        mutableStatus.value = Words.ApprovalMonitorRetry
                        retry = (retry + 1).coerceAtMost(3)
                    }
                }
            }
            val interval = when (retry) { 0 -> 12_000L; 1 -> 15_000L; 2 -> 30_000L; else -> 60_000L }
            routes.waitForNextCheck(revision, interval)
        }
        return Words.ApprovalMonitorInactive
    }

    override fun onDestroy() {
        jobs.cancel()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        if (running(status.value)) mutableStatus.value = Words.ApprovalMonitorInactive
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "hermes_approval_monitor_v1"
        private const val SERVICE_ID = 0x534741
        private const val START = "org.hermesmobile.app.action.START_APPROVAL_MONITOR"
        private const val STOP = "org.hermesmobile.app.action.STOP_APPROVAL_MONITOR"
        private val mutableStatus = MutableStateFlow(Words.ApprovalMonitorInactive)
        val status = mutableStatus.asStateFlow()

        fun health(scan: CanonicalApprovalScan) =
            if (scan.incomplete) Words.TodayApprovalPartial else Words.ApprovalMonitorActive

        fun running(message: Words) = message == Words.ApprovalMonitorChecking ||
            message == Words.ApprovalMonitorActive || message == Words.ApprovalMonitorRetry ||
            message == Words.TodayApprovalPartial

        fun start(context: Context, preferences: AppPreferences) {
            if (running(status.value)) return
            mutableStatus.value = Words.ApprovalMonitorChecking
            try {
                ContextCompat.startForegroundService(context, Intent(context, ApprovalMonitorService::class.java)
                    .setAction(START).putExtra("chinese", preferences.chinese).putExtra("pinyin", preferences.pinyin))
            } catch (_: RuntimeException) {
                mutableStatus.value = Words.ApprovalMonitorUnavailable
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ApprovalMonitorService::class.java))
            mutableStatus.value = Words.ApprovalMonitorInactive
        }
    }
}
