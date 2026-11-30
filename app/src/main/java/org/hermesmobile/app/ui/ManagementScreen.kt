package org.hermesmobile.app.ui

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import org.hermesmobile.app.BuildConfig
import org.hermesmobile.app.data.*

@Composable fun ManagementEntry(api: HermesViewModel, vm: ManagementViewModel = viewModel()) {
    var open by remember { mutableStateOf(false) }
    ManagementEntry(api, vm, open) { open = it }
}

@Composable internal fun ManagementEntry(
    api: HermesViewModel, vm: ManagementViewModel, open: Boolean, onOpenChange: (Boolean) -> Unit
) {
    val scope by api.profileScope.collectAsStateWithLifecycle()
    val apiPreferences by api.preferences.collectAsStateWithLifecycle()
    val s by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(scope) {vm.bind(scope)}
    TextButton({ onOpenChange(true) }, Modifier.testTag("management-open")) { Text(label(Words.Management)) }
    if (open) {
        ManagementDialog(vm, s, apiPreferences.url, scope == "demo" || scope == "unconfigured") {
            vm.cancel()
            onOpenChange(false)
        }
        ProviderOAuthInspector(vm,s)
    }
}
@Composable private fun ManagementDialog(vm:ManagementViewModel,s:ManagementState,apiUrl:String,unconfigured:Boolean,close:()->Unit) {
    val context=LocalContext.current.applicationContext
    var url by remember(s.apiScope,s.url,s.signedIn) {mutableStateOf(s.url)}
    var http by remember(s.apiScope,s.url,s.debugHttp,s.signedIn) {mutableStateOf(s.debugHttp)}
    var editingAddress by remember(s.apiScope,s.url,s.signedIn) {mutableStateOf(!s.signedIn)}
    var profiles by remember {mutableStateOf(false)}
    var endpoints by remember(s.apiScope,s.url,s.profile,s.identity?.provider,s.identity?.userId) {mutableStateOf(false)}
    var fallback by remember(s.apiScope,s.url,s.profile,s.identity?.provider,s.identity?.userId) {mutableStateOf(false)}
    var credentialPool by remember(s.apiScope,s.url,s.profile,s.identity?.provider,s.identity?.userId) {mutableStateOf(false)}
    var providerAccounts by remember(s.apiScope,s.url,s.profile) {mutableStateOf(false)}
    var hostModels by remember(s.apiScope,s.url,s.profile) {mutableStateOf(false)}
    var environment by remember(s.apiScope,s.url,s.profile) {mutableStateOf(false)}
    var relayReceipt by remember(s.apiScope,s.url,s.profile,s.identity?.provider,s.identity?.userId) {mutableStateOf<String?>(null)}
    var relay by remember(s.apiScope,s.url,s.profile,s.identity?.provider,s.identity?.userId) {mutableStateOf(false)}
    var channels by remember(s.apiScope,s.url,s.profile) {mutableStateOf(false)}
    var kanban by remember(s.apiScope,s.url,s.profile,s.identity?.provider,s.identity?.userId) {mutableStateOf(false)}
    var projects by remember(s.apiScope,s.url,s.profile,s.identity?.provider,s.identity?.userId) {mutableStateOf(false)}
    var canonical by remember(s.apiScope,s.url,s.profile,s.identity?.provider,s.identity?.userId) {mutableStateOf(false)}
    var rooms by remember(s.apiScope,s.url,s.profile,s.identity?.provider,s.identity?.userId) {mutableStateOf(false)}
    var plugins by remember(s.apiScope,s.url,s.profile) {mutableStateOf(false)}
    var hub by remember(s.apiScope,s.url,s.profile) {mutableStateOf(false)}
    var gateway by remember(s.apiScope,s.url,s.profile) {mutableStateOf(false)}
    var hostSkills by remember(s.apiScope,s.url,s.profile) {mutableStateOf(false)}
    var hostCron by remember(s.apiScope,s.url,s.profile) {mutableStateOf(false)}
    var oauth by remember(s.apiScope,s.url,s.profile) {mutableStateOf<ReviewedMcpOAuth?>(null)}
    var catalog by remember {mutableStateOf(false)}
    var create by remember {mutableStateOf(false)}
    val allReceipts by vm.receipts.collectAsStateWithLifecycle()
    val receipts=vm.visibleReceipts(s,allReceipts)
    val pending=receipts.any {it.state in setOf("sending","unknown")}
    var review by remember {mutableStateOf<ReviewedMcpAction?>(null)}
    var sharedReview by remember(s.apiScope,s.url,s.profile,s.identity,vm.projectReceiptHome(s)) {mutableStateOf<ReviewedManagementUncertainty?>(null)}
    var projectReceipt by remember(s.apiScope,s.url,s.profile,s.identity,vm.projectReceiptHome(s)) {mutableStateOf<ManagementOperation?>(null)}
    AlertDialog(onDismissRequest=close,title={Text(label(Words.Management),style=MaterialTheme.typography.titleMedium)},text={
        LazyColumn(Modifier.heightIn(max=520.dp).testTag("management-list"),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            item(key=1001) {Text(label(Words.ManagementBoundary),style=MaterialTheme.typography.bodySmall);Text(apiUrl,style=MaterialTheme.typography.labelSmall)}
            if(unconfigured) item(key=1002) {Text(label(Words.ManagementNeedsConnection))}
            else {
                item(key=1003) {
                    if(editingAddress) {
                        OutlinedTextField(url,{url=it},Modifier.fillMaxWidth().testTag("management-url"),label={Text(label(Words.ManagementUrl))},singleLine=true,enabled=!s.busy)
                        if(BuildConfig.DEBUG) Row {Checkbox(http,{http=it},enabled=!s.busy,modifier=Modifier.testTag("management-http"));Text(label(Words.DebugHttp))}
                        Button({vm.signIn(url,http) {link->if(s.signedIn) editingAddress=false;context.startActivity(Intent(Intent.ACTION_VIEW,android.net.Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))}},enabled=!s.busy && url.isNotBlank(),modifier=Modifier.testTag("management-sign-in")) {Text(label(Words.ManagementSignIn))}
                        if(s.signedIn) {
                            Text(label(Words.ManagementAddressEditing))
                        }
                    } else {
                        Text(label(Words.ManagementUrl),style=MaterialTheme.typography.labelMedium)
                        SelectionContainer {Text(s.url,Modifier.testTag("management-address"))}
                        if(BuildConfig.DEBUG && s.debugHttp) Text(label(Words.DebugHttp),style=MaterialTheme.typography.bodySmall)
                        TextButton({editingAddress=true},enabled=!s.busy,modifier=Modifier.heightIn(min=48.dp).testTag("management-address-edit")) {Text(label(Words.ManagementEditAddress))}
                    }
                }
                if(s.busy) item(key=1004) {QuietProgress();Text(label(Words.Loading));TextButton(vm::cancel) {Text(label(Words.Cancel))}}
                if(s.signedIn && !editingAddress) {
                    item(key=1005) {
                        if(s.identity!=null && s.profiles.isEmpty() && !s.busy) Text(label(Words.EmptyInventory))
                        Text(s.identity?.let {it.displayName.ifBlank {it.userId}+" · "+it.provider} ?: label(Words.ManagementVerify))
                        TextButton({vm.refresh()},enabled=!s.busy) {Text(label(Words.Refresh))}
                        TextButton({vm.refresh(renew=true)},enabled=!s.busy) {Text(label(Words.ManagementRenew))}
                        TextButton({profiles=true},enabled=!s.busy && s.identity!=null && s.profiles.isNotEmpty(),modifier=Modifier.testTag("management-profile")) {Text(label(Words.ManagementProfile)+s.profile.takeIf {it.isNotBlank()}?.let {"\n$it"}.orEmpty())}
                        TextButton(vm::disconnect,enabled=!s.busy) {Text(label(Words.ManagementForget))}
                    }
                    if(s.profile.isNotBlank()) item(key=1006) {Text(s.profile,style=MaterialTheme.typography.titleMedium);Text(label(Words.ManagementReadOnly),style=MaterialTheme.typography.bodySmall)}
                    if(s.profile.isNotBlank()) item(key=1007) {TextButton({create=true},enabled=!s.busy && !pending && s.identity!=null && s.loaded,modifier=Modifier.testTag("mcp-add")) {Text(label(Words.McpAdd))}}
                    if(s.profile.isNotBlank()) item(key=1008) {TextButton({catalog=true;vm.loadCatalog()},enabled=!s.busy && s.identity!=null,modifier=Modifier.testTag("mcp-catalog-open")) {Text(label(Words.McpCatalog))}}
                    if(s.profile.isNotBlank()) item(key=1025) {TextButton({endpoints=true},enabled=!s.busy && s.identity!=null,modifier=Modifier.testTag("endpoint-open")) {Text(label(Words.CustomEndpoints))}}
                    if(s.profile.isNotBlank()) item(key=1024) {TextButton({fallback=true},enabled=!s.busy && s.identity!=null,modifier=Modifier.testTag("fallback-open")) {Text(label(Words.HostFallback))}}
                    if(s.profile.isNotBlank()) item(key=1023) {TextButton({credentialPool=true},enabled=!s.busy && s.identity!=null,modifier=Modifier.testTag("credential-pool-open")) {Text(label(Words.CredentialPool))}}
                    if(s.profile.isNotBlank()) item(key=1022) {TextButton({providerAccounts=true},enabled=!s.busy && s.identity!=null,modifier=Modifier.testTag("provider-accounts-open")) {Text(label(Words.ProviderAccounts))}}
                    if(s.profile.isNotBlank()) item(key=1021) {TextButton({hostModels=true},enabled=!s.busy && s.identity!=null,modifier=Modifier.testTag("host-models-open")) {Text(label(Words.HostModels))}}
                    if(s.profile.isNotBlank()) item(key="host-relay") {TextButton({relayReceipt=null;relay=true},enabled=!s.busy && s.identity!=null,modifier=Modifier.testTag("host-relay-open")) {Text(label(Words.RelayAccounts))}}
                    if(s.profile.isNotBlank()) item(key="host-channels") {TextButton({channels=true},enabled=!s.busy && s.identity!=null,modifier=Modifier.testTag("host-channels-open")) {Text(label(Words.Channels))}}
                    if(s.profile.isNotBlank()) item(key=1020) {TextButton({environment=true},enabled=!s.busy && s.identity!=null,modifier=Modifier.testTag("host-env-open")) {Text(label(Words.HostEnvironment))}}
                    if(s.profile.isNotBlank()) item(key="host-kanban") {TextButton({kanban=true},enabled=!s.busy && s.identity!=null,modifier=Modifier.heightIn(min=48.dp).testTag("host-kanban-open")) {Text(label(Words.HostKanban))}}
                    if(s.profile.isNotBlank()) item(key="canonical-sessions") {TextButton({canonical=true},enabled=vm.canonicalAvailable(),modifier=Modifier.heightIn(min=48.dp).testTag("canonical-sessions-open")) {Text(label(Words.ViewerTitle))}}
                    if(s.profile.isNotBlank()) item(key="hosted-rooms") {TextButton({rooms=true},enabled=vm.roomsAvailable(),modifier=Modifier.heightIn(min=48.dp).testTag("hosted-rooms-open")) {Text(label(Words.RoomsTitle))};vm.roomUnavailableReason()?.let {Text(label(it))}}
                    if(s.profile.isNotBlank()) item(key="host-projects") {TextButton({projects=true},enabled=!s.busy && s.identity!=null,modifier=Modifier.heightIn(min=48.dp).testTag("host-projects-open")) {Text(label(Words.HostProjects))}}
                    if(s.profile.isNotBlank()) item(key=1009) {TextButton({plugins=true},enabled=!s.busy && s.identity!=null,modifier=Modifier.testTag("plugins-open")) {Text(label(Words.HostPlugins))}}
                    if(s.profile.isNotBlank()) item(key=1010) {TextButton({hub=true;vm.loadSkillHub()},enabled=!s.busy && s.identity!=null,modifier=Modifier.testTag("skill-hub-open")) {Text(label(Words.SkillHub))}}
                    if(s.profile.isNotBlank()) item(key=1011) {TextButton({gateway=true},enabled=!s.busy && s.identity!=null,modifier=Modifier.testTag("gateway-cron-open")) {Text(label(Words.GatewayAutomation))}}
                    if(s.profile.isNotBlank()) item(key=1012) {TextButton({hostSkills=true;vm.loadHostSkills()},enabled=!s.busy && s.identity!=null,modifier=Modifier.testTag("host-skills-open")) {Text(label(Words.HostSkills))}}
                    if(s.profile.isNotBlank()) item(key=1013) {TextButton({hostCron=true;vm.loadHostCron()},enabled=!s.busy && s.identity!=null,modifier=Modifier.testTag("host-cron-open")) {Text(label(Words.HostCron))}}
                    if(s.loaded && s.servers.isEmpty()) item(key=1014) {Text(label(Words.EmptyInventory))}
                    if(pending) item(key=1015) {Text(label(Words.ManagementOutcomePending),color=MaterialTheme.colorScheme.error)}
                    s.notice?.let {word->item(key=1016) {Text(label(word))}}
                    s.observation?.let {observation->item(key=1017) {
                        Text(observation.name)
                        Text(label(if(!observation.exists) Words.McpAbsent else if(observation.enabled==true) Words.Enabled else Words.Disabled))
                        Text(label(Words.ManagementObservationOnly),style=MaterialTheme.typography.bodySmall)
                    }}
                    items(s.servers,key={"server:${it.name}"}) {server ->Column {
                        Text(server.name,style=MaterialTheme.typography.titleMedium)
                        Text(listOf(server.transport,server.auth,server.source).filter {it.isNotBlank()}.joinToString(" · "))
                        Text(label(if(server.enabled) Words.Enabled else Words.Disabled))
                        if(server.tools.isNotEmpty()) Text(server.tools.joinToString("\n"),style=MaterialTheme.typography.bodySmall)
                        val addressable=McpProtocol.addressable(server.name)
                        val ready=!s.busy && !pending && s.identity!=null && s.loaded && addressable
                        if(!addressable) Text(label(Words.McpUnsupportedName),style=MaterialTheme.typography.bodySmall)
                        if(server.source!="config") Text(label(Words.McpPluginManaged),style=MaterialTheme.typography.bodySmall)
                        if(McpOAuthSnapshot.eligible(server)) TextButton({oauth=vm.prepareOAuth(server)},enabled=ready,modifier=Modifier.testTag("mcp-oauth-start-${server.name}")) {Text(label(Words.McpOAuthStart))}
                        TextButton({review=vm.prepareMcp(server,McpAction.Probe)},enabled=ready,modifier=Modifier.testTag("mcp-probe-${server.name}")) {Text(label(Words.McpProbe))}
                        TextButton({review=vm.prepareMcp(server,McpAction.Toggle)},enabled=ready && server.source=="config",modifier=Modifier.testTag("mcp-toggle-${server.name}")) {Text(label(if(server.enabled) Words.McpDisable else Words.McpEnable))}
                        TextButton({review=vm.prepareMcp(server,McpAction.Delete)},enabled=ready && server.source=="config",modifier=Modifier.testTag("mcp-delete-${server.name}")) {Text(label(Words.McpRemove))}
                    }}
                }
                if(receipts.isNotEmpty()) item(key=1018) {Text(label(Words.ManagementReceipts),style=MaterialTheme.typography.titleMedium)}
                items(receipts,key={"receipt:${it.key}"}) {receipt ->ManagementReceiptCard(receipt,vm,s,openCredentialPool={credentialPool=true},openFallback={fallback=true},openCustomEndpoints={endpoints=true},openChannels={channels=true},openRelay={key->relayReceipt=key;relay=true},reviewShared={key,target->sharedReview=vm.prepareManagementUncertainty(key)?.takeIf {it.target==target}},openProjects={projects=true},openKanban={kanban=true},inspectProject={key->projectReceipt=vm.projectReceipt(key)})}
                s.error?.let {message->item(key=1019) {Text(label(message),color=MaterialTheme.colorScheme.error)}}
            }
        }
    },confirmButton={TextButton(close,Modifier.heightIn(min=48.dp).testTag("management-close")) {Text(label(Words.Close))}},dismissButton={if(s.signedIn && editingAddress) TextButton({url=s.url;http=s.debugHttp;editingAddress=false},enabled=!s.busy,modifier=Modifier.heightIn(min=48.dp).testTag("management-address-cancel")) {Text(label(Words.Cancel))}})
    if(endpoints) CustomEndpointsDialog(vm,s) {vm.closeCustomEndpoints();endpoints=false}
    if(fallback) HostFallbackDialog(vm,s) {vm.closeHostFallback();fallback=false}
    if(credentialPool) CredentialPoolDialog(vm,s) {vm.closeCredentialPool();credentialPool=false}
    if(providerAccounts) ProviderAccountsDialog(vm,s) {vm.closeProviderAccounts();providerAccounts=false}
    if(hostModels) HostModelsDialog(vm,s) {vm.closeHostModels();hostModels=false}
    if(relay) HostRelayDialog(vm,s,receiptKey=relayReceipt) {vm.closeHostRelay();relay=false;relayReceipt=null}
    if(channels) HostChannelsDialog(vm,s) {vm.closeHostChannels();channels=false}
    if(environment) HostEnvironmentDialog(vm,s) {vm.closeHostEnvironment();environment=false}
    if(kanban) HostKanbanDialog(vm,s) {vm.closeHostKanban();kanban=false}
    if(canonical) CanonicalSessionsDialog(vm.canonicalViewer,vm.canonicalAvailable(),pending) {vm.canonicalViewer.close();canonical=false}
    if(rooms) HostedRoomsDialog(vm.roomBrowser,vm.roomsAvailable()) {vm.roomBrowser.close();rooms=false}
    if(projects) HostProjectsDialog(vm,s) {vm.closeHostProjects();projects=false}
    if(plugins) PluginInventoryDialog(vm,s) {vm.cancel();plugins=false}
    if(hub) SkillHubDialog(vm,s) {vm.cancel();hub=false}
    if(gateway) GatewayAutomationDialog(vm,s) {vm.cancel();gateway=false}
    if(hostSkills) HostSkillsDialog(vm,s) {vm.cancel();vm.closeSkillContent();hostSkills=false}
    if(hostCron) HostCronDialog(vm,s) {vm.cancel();vm.closeHostCronDetail();hostCron=false}
    oauth?.let {frozen ->McpOAuthStartReview(frozen,!s.busy,{oauth=null}) {vm.startOAuth(frozen);oauth=null}}
    if(catalog) McpCatalogDialog(vm,s,pending) {catalog=false}
    if(create) McpCreationForm(vm,!s.busy) {create=false}
    review?.let {frozen ->McpActionReview(frozen,!s.busy,{review=null}) {vm.performMcp(frozen);review=null}}
    projectReceipt?.takeIf {vm.projectReceipt(it.key)==it}?.let {row->ProjectReceiptDetailsDialog(row) {projectReceipt=null}}
    sharedReview?.let {frozen ->SharedManagementUncertaintyReview(frozen,!s.busy && vm.managementUncertaintyCurrent(frozen),{sharedReview=null}) {
        vm.reviewReceipt(frozen.key,frozen.target,frozen.projectHome);sharedReview=null
    }}
    if(profiles) AlertDialog(onDismissRequest={profiles=false},title={Text(label(Words.ManagementProfile))},text={
        LazyColumn(Modifier.heightIn(max=400.dp)) {items(s.profiles,key={it.name}) {row ->TextButton({vm.chooseProfile(row.name);profiles=false},enabled=!s.busy) {Text(row.displayName.takeIf {it.isNotBlank()}?.let {"$it\n${row.name}"} ?: row.name)}}}
    },confirmButton={TextButton({profiles=false}) {Text(label(Words.Cancel))}})
}
