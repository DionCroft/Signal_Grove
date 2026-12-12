package org.hermesmobile.app

import android.app.KeyguardManager
import android.os.Bundle
import android.content.Intent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.withResumed
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.hermesmobile.app.background.ApprovalAlert
import org.hermesmobile.app.background.ApprovalAlertKey
import org.hermesmobile.app.background.ApprovalAlertOpen
import org.hermesmobile.app.background.ScheduledInboxAlert
import org.hermesmobile.app.background.ScheduledInboxAlertKey
import org.hermesmobile.app.background.ScheduledInboxAlertOpen
import org.hermesmobile.app.data.AppPreferences
import org.hermesmobile.app.ui.*

class MainActivity : ComponentActivity() {
    private val destination=mutableStateOf<String?>(null)
    private val notebookToken = mutableStateOf<String?>(null)
    private val approvalAlert = mutableStateOf<ApprovalAlertOpen?>(null)
    private val scheduledInboxAlert = mutableStateOf<ScheduledInboxAlertOpen?>(null)
    private val scheduledInboxVisible = mutableStateOf(false)

    companion object {
        private const val PENDING_SCHEDULED_INBOX_ALERT = "pending_scheduled_inbox_alert"
        private const val SCHEDULED_INBOX_VISIBILITY_CHECK_MILLIS = 250L

        internal const val NOTEBOOK_HANDOFF_TOKEN = "notebook_handoff_token"
    }
    private val sharedImages=mutableStateOf<org.hermesmobile.app.data.SharedImages?>(null)
    private var shareConsumed=false
    private var launcherRouting: Job? = null
    private var hermesOpened = false

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.isLauncherEntry()) return
        ScheduledInboxAlert.read(intent)?.let { hint ->
            approvalAlert.value = null
            scheduledInboxAlert.value = hint
            destination.value = null
            launcherRouting?.cancel()
            checkScheduledInboxVisibility()
            openHermes()
            return
        }
        ApprovalAlert.read(intent)?.let { hint ->
            scheduledInboxAlert.value = null
            approvalAlert.value = hint
            destination.value = null
            launcherRouting?.cancel()
            openHermes()
            return
        }
        intent.getStringExtra(NOTEBOOK_HANDOFF_TOKEN)?.let { notebookToken.value = it }
        // A delivered request updates saved review state and leaves the activity launch identity intact.
        launcherRouting?.cancel()
        destination.value=intent.getStringExtra("destination")?.takeIf {it in setOf("Tasks","Chat")}
        org.hermesmobile.app.data.SharedImages.parse(intent)?.let {shareConsumed=false;sharedImages.value=it}
        openHermes()
    }

    override fun onSaveInstanceState(outState:Bundle) {
        outState.putBoolean("hermes_opened", hermesOpened)
        outState.putBoolean("image_share_consumed",shareConsumed)
        outState.putString("requested_destination",destination.value)
        outState.putString("pending_approval_alert", approvalAlert.value?.key?.value)
        outState.putString(PENDING_SCHEDULED_INBOX_ALERT, scheduledInboxAlert.value?.key?.value)
        sharedImages.value?.let {pending ->
            outState.putParcelableArrayList("pending_image_uris",ArrayList(pending.uris))
            outState.putString("pending_image_caption",pending.caption)
            outState.putBoolean("pending_image_invalid",pending.invalid)
        }
        super.onSaveInstanceState(outState)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val incomingScheduled = if (savedInstanceState == null) ScheduledInboxAlert.read(intent) else null
        scheduledInboxAlert.value = incomingScheduled
            ?: ScheduledInboxAlertKey.parse(savedInstanceState?.getString(PENDING_SCHEDULED_INBOX_ALERT))
                ?.let(::ScheduledInboxAlertOpen)
        if (savedInstanceState == null && incomingScheduled == null) {
            notebookToken.value = intent.getStringExtra(NOTEBOOK_HANDOFF_TOKEN)
            approvalAlert.value = ApprovalAlert.read(intent)
        } else if (scheduledInboxAlert.value == null && savedInstanceState != null) {
            approvalAlert.value = ApprovalAlertKey.parse(savedInstanceState.getString("pending_approval_alert"))?.let(::ApprovalAlertOpen)
        }
        lifecycle.addObserver(LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> checkScheduledInboxVisibility()
                Lifecycle.Event.ON_PAUSE -> scheduledInboxVisible.value = false
                else -> Unit
            }
        })
        lifecycleScope.launch {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                snapshotFlow { scheduledInboxAlert.value }.collectLatest { pending ->
                    if (pending == null) return@collectLatest
                    // Keyguard can change while this activity stays resumed and focused.
                    while (scheduledInboxAlert.value === pending) {
                        checkScheduledInboxVisibility()
                        delay(SCHEDULED_INBOX_VISIBILITY_CHECK_MILLIS)
                    }
                }
            }
        }
        shareConsumed=savedInstanceState?.getBoolean("image_share_consumed") ?: false
        if(!shareConsumed && incomingScheduled == null) {
            if(savedInstanceState?.containsKey("pending_image_uris")==true) {
                @Suppress("DEPRECATION")
                val uris=if(android.os.Build.VERSION.SDK_INT>=33) savedInstanceState.getParcelableArrayList("pending_image_uris",android.net.Uri::class.java) else savedInstanceState.getParcelableArrayList<android.net.Uri>("pending_image_uris")
                sharedImages.value=org.hermesmobile.app.data.SharedImages(uris.orEmpty(),savedInstanceState.getString("pending_image_caption").orEmpty(),savedInstanceState.getBoolean("pending_image_invalid"))
            } else sharedImages.value=org.hermesmobile.app.data.SharedImages.parse(intent)
        }
        if (incomingScheduled == null) destination.value=(if(savedInstanceState?.containsKey("requested_destination")==true) savedInstanceState.getString("requested_destination") else intent.getStringExtra("destination"))?.takeIf {it in setOf("Tasks","Chat")}
        WindowCompat.enableEdgeToEdge(window)
        if (scheduledInboxAlert.value == null && savedInstanceState?.getBoolean("hermes_opened") != true && intent.isLauncherEntry()) {
            routeLauncher()
        } else {
            openHermes()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        checkScheduledInboxVisibility()
    }

    private fun scheduledInboxMayPresent(): Boolean {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return false
        val keyguard = getSystemService(KeyguardManager::class.java) ?: return false
        return !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked
    }

    private fun checkScheduledInboxVisibility() {
        scheduledInboxVisible.value = scheduledInboxMayPresent()
    }

    private fun Intent.isLauncherEntry(): Boolean =
        action == Intent.ACTION_MAIN && hasCategory(Intent.CATEGORY_LAUNCHER) &&
            data == null && type == null && clipData == null &&
            !hasExtra("destination") && !hasExtra(Intent.EXTRA_STREAM)

    private fun routeLauncher() {
        launcherRouting = lifecycleScope.launch {
            val preferences = (application as HermesApplication).preferences
            val startOnPhone = try {
                withTimeoutOrNull(5_000) { preferences.phoneStartup.first() }
            } catch (_: IOException) {
                null
            }
            lifecycle.withResumed {
                when (startOnPhone) {
                    true -> openPhone()
                    false -> openHermes()
                    null -> setContent {
                        HermesAppTheme(AppPreferences(), window) { PhoneStartupUnavailable(::openPhone, ::openHermes) }
                    }
                }
            }
        }
    }

    private fun openPhone() {
        startActivity(Intent(this, LocalAiActivity::class.java)
            .putExtra(LocalAiActivity.FROM_LAUNCHER, true)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }

    private fun openHermes() {
        if (hermesOpened) return
        hermesOpened = true
        setContent {
            val vm: HermesViewModel=viewModel()
            val p by vm.preferences.collectAsStateWithLifecycle()
            val updates:org.hermesmobile.app.updates.AppUpdateViewModel=viewModel()
            val connecting by vm.connecting.collectAsStateWithLifecycle()
            val activeRun by vm.busy.collectAsStateWithLifecycle()
            val activeControl by vm.controlBusy.collectAsStateWithLifecycle()
            val activeJob by vm.jobBusy.collectAsStateWithLifecycle()
            val transfer by vm.notebookHandoffDraft.collectAsStateWithLifecycle()
            val intake = notebookToken.value
            val openedApproval = approvalAlert.value
            LaunchedEffect(intake) {
                if (intake != null) {
                    vm.receiveNotebookHandoff(intake)
                    notebookToken.value = null
                }
            }
            HermesAppTheme(p, window) {
                AppUpdateHost(updates,activeRun || activeControl || activeJob || connecting) {
                    HermesApp(vm,destination.value,handled={destination.value=null},sharedImages=sharedImages.value,
                        shareHandled={shareConsumed=true;sharedImages.value=null},
                        approvalAlert = openedApproval, approvalHandled = {
                            if (approvalAlert.value === openedApproval) approvalAlert.value = null
                        },
                        scheduledAlert = scheduledInboxAlert.value, scheduledAlertVisible = scheduledInboxVisible.value,
                        scheduledAlertMayPresent = ::scheduledInboxMayPresent,
                        scheduledAlertHandled = { hint ->
                            if (scheduledInboxAlert.value === hint) scheduledInboxAlert.value = null
                        })
                    transfer?.let { NotebookHandoffDialog(vm, it) { destination.value = "Chat" } }
                }
            }
        }
    }
}
