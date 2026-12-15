package org.hermesmobile.app.ui

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.first
import org.hermesmobile.app.network.OkHttpHermesApiClient

private enum class ConnectionWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Conversations("Conversations", "对话列表", "Duìhuà lièbiǎo"),
    Reconnect("Reconnect", "重新连接", "Chóngxīn liánjiē"),
    ApiAddress("Hermes API URL", "Hermes API 地址", "Hermes API dìzhǐ"),
    WebAddress("Hermes Webapp URL", "Hermes 网页应用地址", "Hermes wǎngyè yìngyòng dìzhǐ"),
    AddressHelp("Use an HTTPS address without credentials, query or fragment.",
        "请输入不含凭据、查询参数或片段的 HTTPS 地址。", "Qǐng shūrù bù hán píngjù, cháxún cānshù huò piànduàn de HTTPS dìzhǐ."),
    SignInHelp("To continue existing chats, sign in to the private Hermes Webapp and choose the profile that owns them.",
        "要继续已有对话，请登录私有 Hermes 网页应用并选择对话所属的配置。",
        "Yào jìxù yǐyǒu duìhuà, qǐng dēnglù sīyǒu Hermes wǎngyè yìngyòng bìng xuǎnzé duìhuà suǒshǔ de pèizhì."),
    Choose("Choose a profile", "选择配置", "Xuǎnzé pèizhì")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MessengerSettings(vm: HermesViewModel, management: ManagementViewModel, onDone: () -> Unit) {
    val preferences by vm.preferences.collectAsStateWithLifecycle()
    val scope by vm.profileScope.collectAsStateWithLifecycle()
    val connection by vm.connectionStatus.collectAsStateWithLifecycle()
    val connecting by vm.connecting.collectAsStateWithLifecycle()
    val sending by vm.busy.collectAsStateWithLifecycle()
    val controlling by vm.controlBusy.collectAsStateWithLifecycle()
    val jobsBusy by vm.jobBusy.collectAsStateWithLifecycle()
    val failure by vm.error.collectAsStateWithLifecycle()
    val account by management.state.collectAsStateWithLifecycle()
    LaunchedEffect(scope) { management.bind(scope) }

    val configured = !preferences.demo && scope != "demo" && scope != "unconfigured"
    val connected = configured && connection == "connected"
    val busy = connecting || sending || controlling || jobsBusy || account.busy
    var editing by remember(scope, preferences.url) { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().testTag("messenger-settings")) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onDone, Modifier.testTag("messenger-settings-back")) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, label(ConnectionWords.Conversations))
            }
            Text(label(Words.Settings), style = MaterialTheme.typography.titleLarge)
        }
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            HermesCard {
                Word(Words.Server)
                if (connecting) QuietProgress()
                else if (configured) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(if (connected) Icons.Outlined.CloudDone else Icons.Outlined.CloudOff, null)
                        Text(label(if (connected) Words.Connected else Words.Offline),
                            Modifier.testTag("messenger-api-status"), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (!configured || editing) {
                    ApiConnectionFields(vm, preferences.url, configured, busy) { editing = false }
                } else {
                    Text(preferences.url, style = MaterialTheme.typography.bodyMedium)
                    if (!connected || account.error == Words.ManagementInterrupted) MessengerRouteHelp(vm, !busy)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(vm::refresh, Modifier.testTag("messenger-reconnect"), enabled = !busy) {
                            Text(label(ConnectionWords.Reconnect))
                        }
                        TextButton({ editing = true }, Modifier.testTag("messenger-api-edit"), enabled = !busy) {
                            Text(label(Words.Edit))
                        }
                    }
                }
                failure?.let { ErrorBanner(it, vm::dismissError) }
            }
            if (configured && !editing && account.apiScope == scope) {
                WebappAccess(management, account, busy)
                MessengerAlertSettings(vm)
                RetainedCompletionMediaSettings(vm, management)
                if (connected && account.signedIn && account.identity != null && account.profile.isNotBlank()) {
                    var schedule by remember(scope, account.url, account.profile, account.identity) { mutableStateOf(false) }
                    OutlinedButton({ schedule = true; management.loadHostCron() },
                        Modifier.fillMaxWidth().testTag("messenger-host-cron"), enabled = !busy) {
                        Text(label(Words.HostCron))
                    }
                    if (schedule) HostCronDialog(management, account) {
                        management.cancel()
                        management.closeHostCronDetail()
                        schedule = false
                    }
                    Button(onDone, Modifier.fillMaxWidth().testTag("messenger-settings-done"), enabled = !busy) {
                        Text(label(ConnectionWords.Conversations))
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun ApiConnectionFields(
    vm: HermesViewModel, saved: String, configured: Boolean, busy: Boolean, closeEditor: () -> Unit
) {
    var apiUrl by remember(saved) { mutableStateOf(saved) }
    // Never retain a key in saved instance state or carry typed credentials to a changed host.
    var token by remember(apiUrl) { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    LaunchedEffect(testing) {
        if (testing) {
            vm.connecting.first { !it }
            testing = false
            if (vm.connectionStatus.value == "connected" && vm.error.value == null) closeEditor()
        }
    }
    val keepToken = configured && apiUrl.trim().trimEnd('/') == saved.trimEnd('/')
    val valid = httpsField(apiUrl, { apiUrl = it }, ConnectionWords.ApiAddress, "messenger-api-url", busy)
    OutlinedTextField(token, { token = it }, Modifier.fillMaxWidth().testTag("messenger-api-token"),
        enabled = !busy, singleLine = true, label = { Text(label(Words.Token)) },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
    if (keepToken) Text(label(Words.TokenHint), style = MaterialTheme.typography.bodySmall)
    LocalNetworkSettings()
    Button({
        vm.configure(apiUrl, token, false)
        testing = true
        token = ""
    }, Modifier.fillMaxWidth().testTag("messenger-api-save"),
        enabled = !busy && valid && (keepToken || token.isNotBlank())) { Text(label(Words.Connect)) }
    if (configured) TextButton(closeEditor, enabled = !busy) { Text(label(Words.Cancel)) }
}

@Composable
private fun httpsField(
    value: String, update: (String) -> Unit, title: LocalizedText, tag: String, busy: Boolean
): Boolean {
    val valid = remember(value) {
        value.trim().startsWith("https://", ignoreCase = true) &&
            runCatching { OkHttpHermesApiClient.validateBaseUrl(value, false, false) }.isSuccess
    }
    val invalid = value.isNotBlank() && !valid
    OutlinedTextField(value, update, Modifier.fillMaxWidth().testTag(tag), label = { Text(label(title)) },
        singleLine = true, enabled = !busy, isError = invalid, placeholder = { Text("https://") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
    if (invalid) Text(label(ConnectionWords.AddressHelp), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error)
    return valid
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WebappAccess(vm: ManagementViewModel, account: ManagementState, busy: Boolean) {
    val context = LocalContext.current
    var address by remember(account.apiScope, account.url, account.signedIn) { mutableStateOf(account.url) }
    var editing by remember(account.apiScope, account.url, account.signedIn) { mutableStateOf(false) }
    HermesCard {
        Word(Words.Management)
        if (!account.signedIn || editing) {
            Text(label(ConnectionWords.SignInHelp), style = MaterialTheme.typography.bodySmall)
            val valid = httpsField(address, { address = it }, ConnectionWords.WebAddress, "management-url", busy)
            Button({
                vm.signIn(address, false) { url ->
                    context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
                    editing = false
                }
            }, Modifier.fillMaxWidth().testTag("management-sign-in"), enabled = !busy && valid) {
                Text(label(Words.ManagementSignIn))
            }
            if (account.signedIn) TextButton({ editing = false }, enabled = !busy) { Text(label(Words.Cancel)) }
        } else {
            Text(account.url, Modifier.testTag("management-address"), style = MaterialTheme.typography.bodyMedium)
            val identity = account.identity
            if (identity == null) Text(label(Words.ManagementVerify))
            else {
                Text(identity.displayName.ifBlank { identity.userId }, style = MaterialTheme.typography.titleMedium)
                if (account.profiles.isNotEmpty()) {
                    Text(label(if (account.profile.isBlank()) ConnectionWords.Choose else Words.ManagementProfile),
                        style = MaterialTheme.typography.labelLarge)
                    Column(Modifier.selectableGroup().testTag("management-profile")) {
                        account.profiles.forEach { profile ->
                            val selected = account.profile == profile.name
                            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                                selected = selected, enabled = !busy, role = Role.RadioButton,
                                onClick = { if (!selected) vm.chooseProfile(profile.name) }),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                RadioButton(selected, onClick = null, enabled = !busy)
                                Text(listOf(profile.displayName, profile.name).filter { it.isNotBlank() }
                                    .distinct().joinToString("\n"))
                            }
                        }
                    }
                } else if (!busy && account.error == null) Text(label(Words.EmptyInventory))
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton({ vm.refreshSharedChatAccess(account.apiScope) },
                    Modifier.testTag("messenger-profile-refresh"), enabled = !busy) { Text(label(Words.Refresh)) }
                TextButton({ vm.refresh(renew = true) }, Modifier.testTag("messenger-renew"), enabled = !busy) {
                    Text(label(Words.ManagementRenew))
                }
                TextButton({ address = account.url; editing = true },
                    Modifier.testTag("management-address-edit"), enabled = !busy) { Text(label(Words.ManagementEditAddress)) }
                TextButton(vm::disconnect, enabled = !busy) { Text(label(Words.ManagementForget)) }
            }
        }
        if (account.busy) {
            QuietProgress()
            TextButton(vm::cancel) { Text(label(Words.Cancel)) }
        }
        account.error?.let {
            Text(label(it), Modifier.testTag("messenger-management-error"), color = MaterialTheme.colorScheme.error)
        }
    }
}
