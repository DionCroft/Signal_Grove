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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import org.hermesmobile.app.network.GatewayRpcException
import org.hermesmobile.app.network.GatewayUnavailable
import org.hermesmobile.app.network.HermesHttpException
import org.hermesmobile.app.network.LocalNetworkAccess
import org.hermesmobile.app.network.ManagementClient
import org.hermesmobile.app.network.ManagementTokens
import org.hermesmobile.app.data.text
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
            ServiceCompat.startForeground(this, SERVICE_ID, monitorNotice(language),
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
        val open = PendingIntent.getActivity(this, SERVICE_ID, Intent(this, MainActivity::class.java)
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
        val login = app.credentials.management(selected.scope) ?: return Words.ApprovalMonitorSignIn
        val profile = login.text("profile").takeIf(String::isNotBlank) ?: return Words.ApprovalMonitorSignIn
        val tokens = ManagementTokens.parse(login.getValue("tokens").jsonObject)
        val api = ManagementClient(login.text("url"), login["debugHttp"]?.jsonPrimitive?.booleanOrNull == true,
            BuildConfig.DEBUG) { LocalNetworkAccess.granted(app) }
        val target = ManagementTarget(selected.scope, api.base.toString(), profile, tokens.provider + " · " + tokens.userId)
        val repository = CanonicalSessionsRepository(app.database.dao(), app.managementReady)
        var profileHome: String? = null
        var retry = 0
        var clientRevision = routes.current
        val coroutine = currentCoroutineContext()
        fun sameSignIn() = app.credentials.readConfig() == selected && app.credentials.management(selected.scope) == login
        fun freshTokens() = tokens.expiresAt > System.currentTimeMillis() / 1000
        while (coroutine.isActive) {
            val prefs = app.preferences.flow.first()
            if (!prefs.notifications || prefs.demo || !BackgroundChecks.permitted(app)) return Words.ApprovalMonitorInactive
            if (!sameSignIn()) return Words.ApprovalMonitorSignIn
            if (!freshTokens()) return Words.ManagementExpired
            val revision = routes.current
            if (clientRevision != revision) {
                api.discardIdleConnections()
                clientRevision = revision
            }
            try {
                val observed = routes.observe(revision) {
                    withTimeoutOrNull(35_000) {
                        val home = profileHome ?: api.profiles(tokens).singleOrNull { it.name == profile }
                            ?.pluginHome?.identity()?.also { profileHome = it } ?: throw CanonicalScopeChanged()
                        repository.observeApprovals(target, home, api, tokens)
                    } ?: throw GatewayUnavailable()
                }
                if (observed == null) {
                    retry = 0
                    mutableStatus.value = Words.ApprovalMonitorRetry
                    continue
                }
                if (!sameSignIn()) return Words.ApprovalMonitorSignIn
                if (!freshTokens()) return Words.ManagementExpired
                for (observation in observed) {
                    ApprovalAlert.post(app, observation.owner, observation.request, monitorCurrent = {
                        coroutine.isActive && routes.current == revision && sameSignIn() && freshTokens()
                    })
                }
                retry = 0
                mutableStatus.value = Words.ApprovalMonitorActive
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                when {
                    error is HermesHttpException && error.code == 401 -> return Words.ManagementExpired
                    error is CanonicalScopeChanged -> return Words.ApprovalMonitorSignIn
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

        fun running(message: Words) = message == Words.ApprovalMonitorChecking ||
            message == Words.ApprovalMonitorActive || message == Words.ApprovalMonitorRetry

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
