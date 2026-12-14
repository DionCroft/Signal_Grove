package org.hermesmobile.app.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.hermesmobile.app.background.ApprovalAlertOpen

@Composable internal fun HomeScreen(vm: HermesViewModel, management: ManagementViewModel, approvalAlert: ApprovalAlertOpen? = null,
    approvalHandled: () -> Unit = {}, approvalControlsVisible: Boolean = false, go: (String)->Unit) {
    val allConversations by vm.conversations.collectAsStateWithLifecycle()
    val conversations=allConversations.filterNot {it.hidden}
    val tasks by vm.tasks.collectAsStateWithLifecycle()
    val jobs by vm.jobs.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val t=LocalHermesTheme.current
    var modelPicker by remember {mutableStateOf(false)}
    var modelOverview by remember {mutableStateOf(false)}
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp).widthIn(max=1100.dp),verticalArrangement=Arrangement.spacedBy(20.dp)) {
        Surface(shape=PixelPanelShape,color=t.surface,border=BorderStroke(1.5.dp,t.ink.copy(alpha=.3f))) {
            Column(verticalArrangement=Arrangement.spacedBy(0.dp)) {
                GroveHomeArt(vm)
                Column(Modifier.padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Text(label(Words.OrbitalHomestead),style=MaterialTheme.typography.labelSmall,color=t.button)
                Word(Words.Greeting,heading=true)
                Text(label(Words.GreetingBody),style=MaterialTheme.typography.bodyLarge)
                Row(horizontalArrangement=Arrangement.spacedBy(12.dp),verticalAlignment=Alignment.CenterVertically) {
                    PixelPrimaryButton({UiRouteObservation.record(AppRouteEvent.HomeNewChat,0,"Chat");vm.newChat();UiRouteObservation.record(AppRouteEvent.HomeNewChatCleared,0,"Chat");go("Chat")},enabled=!busy,modifier=Modifier.weight(1f,fill=false).testTag("home-new-chat")) { Icon(Icons.Outlined.Add,null); Spacer(Modifier.width(8.dp));Text(Words.NewChat.en) }
                    IconButton({go("Voice")},Modifier.size(48.dp).testTag("home-voice-action")) { Icon(Icons.Outlined.MicNone,label(Words.Voice)) }
                }
                val connecting by vm.connecting.collectAsStateWithLifecycle()
                val controlling by vm.controlBusy.collectAsStateWithLifecycle()
                FilledTonalButton(
                    onClick = { go("Messenger") },
                    modifier = Modifier.fillMaxWidth().testTag("home-messenger"),
                    enabled = !busy && !connecting && !controlling,
                    shape = PixelPanelShape
                ) {
                    Icon(Icons.Outlined.Forum, null)
                    Spacer(Modifier.width(8.dp))
                    Text(label(MessengerWords.Messenger))
                }
            }
            }
        }
        TodayOverview(vm, management, tasks, go, approvalAlert, approvalHandled, approvalControlsVisible)
        HermesCard {
            TextButton({modelOverview=true},Modifier.testTag("home-model-status")) {Text(label(Words.ModelStatus))}
            ModelStatusOverview(vm,compact=true,onOpen={modelOverview=true},onChoose={modelPicker=true})
        }
        BoxWithConstraints {
            if(maxWidth>=650.dp) Row(horizontalArrangement=Arrangement.spacedBy(16.dp)) {
                HermesCard(Modifier.weight(1f)) { Word(Words.LocalTasks); Text("${tasks.count { it.completed }} / ${tasks.size}",style=MaterialTheme.typography.displaySmall); Text(label(Words.Completed)); TextButton({go("Tasks")}) { Text(label(Words.Tasks)) } }
                HermesCard(Modifier.weight(1f)) { Word(Words.Jobs); Text(jobs.size.toString(),style=MaterialTheme.typography.displaySmall); TextButton({go("Automation")}) { Text(label(Words.Automation)) } }
            } else HermesCard { Word(Words.LocalTasks); Text("${tasks.count { it.completed }} / ${tasks.size} · ${label(Words.Completed)}"); TextButton({go("Tasks")}) { Text(label(Words.Tasks)) } }
        }
        Word(Words.Recent)
        if(conversations.isEmpty()) HermesCard { Text(label(Words.NoChats)) }
        conversations.take(5).forEach { c -> HermesCard {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Text(c.title.ifBlank { Words.NewChat.en },style=MaterialTheme.typography.titleMedium); Text(label(statusWord(c.status)),style=MaterialTheme.typography.labelSmall) }
                IconButton({vm.select(c.key);go("Chat")},enabled=!busy) { Icon(Icons.AutoMirrored.Outlined.ArrowForward,label(Words.Chat)) }
            }
        } }
        if(modelOverview) AlertDialog(onDismissRequest={modelOverview=false},title={Text(label(Words.ModelStatus))},text={Box(Modifier.heightIn(max=480.dp).testTag("model-status-dialog-viewport")) {Column(Modifier.verticalScroll(rememberScrollState())) {
            ModelStatusOverview(vm,onChoose={modelOverview=false;modelPicker=true})
        }}},confirmButton={TextButton({modelOverview=false}) {Text(label(Words.Close))}})
        if(modelPicker) RuntimePicker(vm) {modelPicker=false}
        AppUpdateHint {go("Settings")}
        Text(label(Words.Assistant),style=MaterialTheme.typography.labelLarge,modifier=Modifier.padding(vertical=8.dp))
    }
}
