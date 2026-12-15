package org.hermesmobile.app.ui

import androidx.compose.foundation.layout.width
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.hermesmobile.app.data.StoredManagementLogin
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

internal enum class MainShareWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    ProfileChanged("The connection or profile changed. Share again with the intended account.",
        "连接或配置已更改。请使用目标账户重新分享。", "Liánjiē huò pèizhì yǐ gēnggǎi. Qǐng shǐyòng mùbiāo zhànghù chóngxīn fēnxiǎng."),
    ConnectFirst("Connect to Hermes in Signal Grove, then share again.",
        "请先在 Signal Grove 中连接 Hermes，然后重新分享。", "Qǐng xiān zài Signal Grove zhōng liánjiē Hermes, ránhòu chóngxīn fēnxiǎng.")
}

internal const val MESSENGER_SHARE_ALIAS = "org.hermesmobile.app.MessengerShareTarget"

internal fun Intent.forMessengerShare(appId: String) =
    component == ComponentName(appId, MESSENGER_SHARE_ALIAS)

/** An API-only review has its own explicit owner. Absent or inconsistent proof never matches.
 * Mirror the existing monitor authority so renewal of the same login can keep a review, while a
 * new sign-in to the very same URL, account and profile cannot inherit it. No tokens are retained.
 */
@ConsistentCopyVisibility
internal data class ShareProfile private constructor(
    val scope: String, private val authority: String?, private val revision: Long?
) {
    override fun toString() = "ShareProfile(redacted)"

    companion object {
        fun from(scope: String, state: ManagementState, login: StoredManagementLogin?): ShareProfile? {
            if (scope != state.apiScope || scope.isBlank() || scope == "demo" || scope == "unconfigured") return null
            if (login == null) return if (!state.signedIn && state.identity == null) ShareProfile(scope, null, null) else null
            if (!state.signedIn || login.awaitingSignIn || login.scope != scope || login.url != state.url ||
                login.debugHttp != state.debugHttp || login.profile != state.profile) return null
            state.identity?.let { actor ->
                if (actor.provider != login.tokens.provider || actor.userId != login.tokens.userId) return null
            }
            return ShareProfile(scope, login.scheduledInboxMonitorAuthority(), login.connectionRevision)
        }
    }
}

/** Only the share alias can offer a candidate. Never retain the sender's raw Intent or persist its grants. */
internal fun mainMessengerShare(context: Context, intent: Intent): MessengerShare? {
    if (!intent.forMessengerShare(context.packageName) ||
        intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
    val share = messengerShare(intent, context.packageName) ?: return null
    if (share.files.isEmpty()) return share
    val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
    if (intent.flags and read == 0) return null
    return share.takeIf { it.readableByMessenger(context) }
}

private fun MessengerShare.readableByMessenger(context: Context): Boolean = runCatching {
    files.all { uri ->
        MessengerFilePolicy.sourceAllowed(uri.scheme, uri.authority, uri.path, uri.fragment, context.packageName) &&
            context.checkUriPermission(uri, Process.myPid(), Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
    }
}.getOrDefault(false)

internal class MainShareOffer(val share: MessengerShare?, val profile: ShareProfile?) {
    fun matches(current: ShareProfile?) = profile != null && profile == current
    override fun toString() = "MainShareOffer(redacted)"
}

/** Activity lifetime until the user explicitly chooses Messenger. No SavedStateHandle. */
internal class MainShareIntake : ViewModel() {
    var offer by mutableStateOf<MainShareOffer?>(null)
        private set
    var conflict by mutableStateOf(false)
        private set
    private var resolving = false

    fun offer(context: Context, intent: Intent, resolve: suspend () -> ShareProfile?) {
        if (resolving || offer != null) {
            conflict = true
            return
        }
        val candidate = mainMessengerShare(context, intent)
        resolving = true
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                offer = MainShareOffer(candidate, if (candidate == null) null else resolve())
            } finally {
                resolving = false
            }
        }
    }

    /** Only a fresh startup may wait for the app's initial API settings. A share during
     * a profile switch must never attach itself to whichever account happens to win. */
    fun receive(context: Context, intent: Intent, vm: HermesViewModel, management: ManagementViewModel) {
        val revision = vm.todayConnectionGeneration.value
        offer(context, intent) {
            if (revision == 0L) vm.connecting.first { !it }
            val scope = vm.profileScope.value
            fun unchanged() = !vm.connecting.value && revision == vm.todayConnectionGeneration.value &&
                scope == vm.profileScope.value
            if (!unchanged()) null else management.restoredShareProfile(scope)?.takeIf { unchanged() }
        }
    }

    /** A provider can withdraw just one item during rotation or account restoration. */
    fun stillReadable(context: Context, expected: MainShareOffer): Boolean {
        if (offer !== expected || conflict) return false
        if (expected.share?.readableByMessenger(context) == true) return true
        offer = MainShareOffer(null, null)
        return false
    }

    fun dismiss(expected: MainShareOffer) {
        if (offer !== expected) return
        if (conflict) conflict = false else offer = null
    }
}

@Composable
internal fun MainMessengerShareGate(
    vm: HermesViewModel, management: ManagementViewModel, messaging: Boolean,
    open: () -> MessengerOutgoingInbox?
) {
    val intake: MainShareIntake = viewModel()
    val candidate = intake.offer ?: return
    val context = LocalContext.current
    val checking by vm.connecting.collectAsStateWithLifecycle()
    if (checking) return
    val scope by vm.profileScope.collectAsStateWithLifecycle()
    val account by management.state.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val controlling by vm.controlBusy.collectAsStateWithLifecycle()
    val draft by vm.draft.collectAsStateWithLifecycle()
    val images by vm.imageDraft.collectAsStateWithLifecycle()
    val loading by vm.imageLoading.collectAsStateWithLifecycle()
    val handoff by vm.notebookHandoffDraft.collectAsStateWithLifecycle()
    val generation by management.reviewGeneration.collectAsStateWithLifecycle()
    val current = remember(scope, account, generation, candidate) { management.currentShareProfile(scope) }
    val share = candidate.share
    val warning = when {
        intake.conflict -> OutgoingWords.Existing
        share == null -> OutgoingWords.Unsupported
        scope.isBlank() || scope == "demo" || scope == "unconfigured" -> MainShareWords.ConnectFirst
        !candidate.matches(current) -> MainShareWords.ProfileChanged
        busy || controlling -> Words.TodayRefreshBusy
        !messaging && (draft.isNotEmpty() || images != null || loading || handoff != null) -> MessengerWords.FinishDraft
        else -> null
    }
    fun close() = intake.dismiss(candidate)
    AlertDialog(onDismissRequest = ::close, title = { Text(label(MessengerWords.Messenger)) },
        text = { Text(label(warning ?: OutgoingWords.ChooseChat)) },
        confirmButton = {
            TextButton({
                if (intake.offer !== candidate) return@TextButton
                if (warning == null && !intake.conflict && share != null && !vm.connecting.value &&
                    !vm.busy.value && !vm.controlBusy.value && vm.profileScope.value == scope &&
                    candidate.matches(management.currentShareProfile(scope))) {
                    if (!intake.stillReadable(context, candidate)) return@TextButton
                    // Navigation may synchronously change owner. Pass the original proof, never
                    // recapture a different profile for the same incoming files.
                    open()?.offerExternal(candidate, management.currentShareProfile(vm.profileScope.value))
                }
                close()
            }, Modifier.testTag("main-messenger-share-confirm")) {
                Text(label(if (warning == null) OutgoingWords.Select else Words.Close), Modifier.width(96.dp), textAlign = TextAlign.Center)
            }
        },
        dismissButton = {
            if (warning == null) TextButton(::close, Modifier.testTag("main-messenger-share-cancel")) {
                Text(label(Words.Cancel), Modifier.width(96.dp), textAlign = TextAlign.Center)
            }
        })
}
