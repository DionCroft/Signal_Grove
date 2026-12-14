package org.hermesmobile.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.hermesmobile.app.data.*
import java.text.DateFormat
import java.util.Date

private enum class DetailWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Shared("Hermes controls the model for this conversation. The serving model can differ from the saved selection.",
        "此对话的模型由 Hermes 管理。正在服务的模型可能与已保存的选择不同。",
        "Cǐ duìhuà de móxíng yóu Hermes guǎnlǐ. Zhèngzài fúwù de móxíng kěnéng yǔ yǐ bǎocún de xuǎnzé bùtóng."),
    Unverified("Worker and working copy have not been verified for this session.",
        "尚未验证此会话的工作设备和工作副本。", "Shàng wèi yànzhèng cǐ huìhuà de gōngzuò shèbèi hé gōngzuò fùběn.")
}

@Composable
internal fun MessengerModels(vm: HermesViewModel, shared: Boolean, selected: String) {
    var open by remember(selected) { mutableStateOf(false) }
    var choosing by remember(selected) { mutableStateOf(false) }
    IconButton({ open = true }, Modifier.testTag("messenger-models")) {
        Icon(Icons.Outlined.Info, label(Words.ModelStatus))
    }
    if (choosing && !shared) RuntimePicker(vm) { choosing = false }
    if (!open) return
    AlertDialog(onDismissRequest = { open = false },
        title = { Text(label(Words.ModelStatus)) },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!shared) ModelStatusOverview(vm) { open = false; choosing = true }
                else {
                    val discovery by vm.discovery.collectAsStateWithLifecycle()
                    val caps by vm.capabilities.collectAsStateWithLifecycle()
                    val connection by vm.connectionStatus.collectAsStateWithLifecycle()
                    val scope by vm.profileScope.collectAsStateWithLifecycle()
                    val current by vm.selectedConversation.collectAsStateWithLifecycle()
                    val messages by vm.messages.collectAsStateWithLifecycle()
                    val choice by vm.requestedRuntime.collectAsStateWithLifecycle()
                    val tick = StatusRefresh(vm)
                    val resource = DiscoveryResource.RuntimeModels
                    val chat = current?.takeIf { it.key == selected && it.scope == scope }
                    val reported = conversationModelStatus(choice, chat, messages, scope).reported
                    Text(label(DetailWords.Shared))
                    Text(label(Words.ModelLastReported), style = MaterialTheme.typography.titleSmall)
                    Text(reported?.model?.takeIf { it.isNotBlank() } ?: label(Words.Unknown))
                    reported?.provider?.takeIf { it.isNotBlank() }?.let { Text(it) }
                    if (caps?.supportsDiscovery(resource) == true) {
                        RuntimeModelsPanel(discovery.results[resource], discovery.fetchedAt[resource],
                            discovery.errors.containsKey(resource) || connection != "connected", tick)
                    } else Text(label(Words.ModelRuntimeNotSupported))
                    TextButton({ vm.refreshModelStatus(true) }, enabled = connection == "connected" &&
                        resource !in discovery.loading) { Text(label(Words.Refresh)) }
                }
            }
        }, confirmButton = { TextButton({ open = false }) { Text(label(Words.Close)) } })
}

@Composable
internal fun MessengerWorkspace(controller: CanonicalViewerController, state: CanonicalViewerState,
    owner: CanonicalViewerSelection, pending: Boolean) {
    var open by remember(owner) { mutableStateOf(false) }
    var editing by remember(state.workspaceSnapshot) { mutableStateOf(false) }
    val snapshot = state.workspaceSnapshot?.takeIf {
        it.owner.sessionId == owner.sessionId && it.owner.homeId == owner.home && it.owner.target == owner.target
    }
    IconButton({ open = true }, Modifier.testTag("messenger-workspace")) {
        Icon(Icons.Outlined.Folder, label(Words.ViewerWorkspace))
    }
    if (!open) return
    val project = state.projectFiles
    if (project != null && snapshot != null) {
        CanonicalProjectFilesDialog(project, controller)
        return
    }
    if (editing && snapshot != null && controller.workspaceCurrent(snapshot)) {
        CanonicalWorkspaceForm(snapshot, pending, { !pending && controller.workspaceCurrent(snapshot) },
            { editing = false }) { review ->
            editing = false
            if (!pending && controller.workspaceCurrent(snapshot)) controller.changeWorkspace(review)
        }
        return
    }
    AlertDialog(onDismissRequest = { open = false }, title = { Text(label(Words.ViewerWorkspace)) },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(label(Words.ViewerWorkspaceSnapshot), style = MaterialTheme.typography.titleSmall)
                val directory = snapshot?.workspace as? CanonicalWorkspaceDirectory.Reported
                SelectionContainer { Text(directory?.path?.ifBlank { label(Words.ViewerWorkspaceUnset) }
                    ?: label(Words.ViewerWorkspaceUnavailable)) }
                state.workspaceObservedAt?.let { Text(DateFormat.getDateTimeInstance().format(Date(it))) }
                Text(label(Words.ViewerWorkspaceBoundary), style = MaterialTheme.typography.bodySmall)
                val worker = state.verifiedWorkspace?.takeIf { snapshot != null }
                if (worker == null) Text(label(DetailWords.Unverified)) else {
                    Text(label(Words.ViewerVerifiedWorkspace).replace("{time}",
                        DateFormat.getDateTimeInstance().format(Date(worker.observedAt))))
                    Text(worker.project.device + " · " + worker.project.projectId)
                    SelectionContainer { Text(worker.project.root) }
                }
                TextButton(controller::reviewProjectFiles, enabled = snapshot != null && !state.projectReading &&
                    !state.workspaceChanging) { Text(label(Words.ViewerFilesBrowse)) }
                state.workspaceNotice?.let { Text(label(it)) }
                if (pending) Text(label(Words.ManagementOutcomePending))
                if (snapshot != null && controller.workspaceCurrent(snapshot))
                    TextButton({ editing = true }, enabled = !pending) { Text(label(Words.WorkspaceChange)) }
            }
        }, confirmButton = { TextButton({ open = false }) { Text(label(Words.Close)) } })
}
