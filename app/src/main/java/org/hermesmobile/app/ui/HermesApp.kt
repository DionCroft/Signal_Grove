package org.hermesmobile.app.ui

import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.core.*
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import org.hermesmobile.app.background.ApprovalAlertOpen
import org.hermesmobile.app.background.ScheduledInboxAlertOpen
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import org.hermesmobile.app.R
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.*
import kotlinx.coroutines.flow.first

data class Destination(val word: Words, val icon: ImageVector) { val route get()=word.name }
val destinations=listOf(Destination(Words.Home,Icons.Outlined.Home),Destination(Words.Chat,Icons.Outlined.ChatBubbleOutline),Destination(Words.Tasks,Icons.Outlined.CheckCircleOutline),Destination(Words.Automation,Icons.Outlined.Schedule),Destination(Words.Voice,Icons.Outlined.MicNone),Destination(Words.Settings,Icons.Outlined.Tune))
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun HermesApp(
    vm: HermesViewModel, requestedRoute: String? = null, handled: () -> Unit = {},
    sharedImages: org.hermesmobile.app.data.SharedImages? = null, shareHandled: () -> Unit = {},
    approvalAlert: ApprovalAlertOpen? = null, approvalHandled: () -> Unit = {},
    scheduledAlert: ScheduledInboxAlertOpen? = null, privateNotificationsVisible: Boolean = false,
    scheduledAlertMayPresent: () -> Boolean = { false }, scheduledAlertHandled: (ScheduledInboxAlertOpen) -> Unit = {}
) {
    val brand=stringResource(R.string.app_name)
    val nav=rememberNavController()
    val management: ManagementViewModel = viewModel()
    val back by nav.currentBackStackEntryAsState()
    val current=back?.destination?.route ?: "Home"
    val messaging = current == "Messenger"
    val error by vm.error.collectAsStateWithLifecycle()
    val connection by vm.connectionStatus.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val reduced=LocalReducedMotion.current
    // A legacy IME inset can include the system bar even when no keyboard covers the content.
    val density = androidx.compose.ui.platform.LocalDensity.current
    val keyboardOpen = WindowInsets.ime.getBottom(density) > WindowInsets.navigationBars.getBottom(density)
    DisposableEffect(nav) {
        val owner=System.identityHashCode(nav)
        UiRouteObservation.record(AppRouteEvent.CompositionEntered,owner,nav.currentDestination?.route)
        val listener=androidx.navigation.NavController.OnDestinationChangedListener {_,destination,_->
            UiRouteObservation.record(AppRouteEvent.RouteChanged,owner,destination.route)
        }
        nav.addOnDestinationChangedListener(listener)
        onDispose {
            nav.removeOnDestinationChangedListener(listener)
            UiRouteObservation.record(AppRouteEvent.CompositionDisposed,owner,nav.currentDestination?.route)
        }
    }
    // A notification can select a conversation only after the signed-in owner chooses Continue.
    // Keep the request in this composition only. A recreated Activity must verify the notice again.
    var notice by remember { mutableStateOf<MessengerNoticeRoute?>(null) }
    LaunchedEffect(current, privateNotificationsVisible, scheduledAlert, approvalAlert) {
        if (current != "Messenger" || !privateNotificationsVisible || scheduledAlert != null || approvalAlert != null)
            notice = null
    }
    val draftWarning = remember { mutableStateOf(false) }
    if (draftWarning.value) AlertDialog(
        onDismissRequest = { draftWarning.value = false },
        text = { Text(label(MessengerWords.FinishDraft)) },
        confirmButton = { TextButton({ draftWarning.value = false }) { Text(label(Words.Close)) } }
    )
    fun go(route: String) {
        if (requestedRoute == "Messenger") handled()
        if (route == "Messenger") {
            if (vm.busy.value || vm.controlBusy.value || vm.connecting.value) return
            if (vm.draft.value.isNotEmpty() || vm.imageDraft.value != null || vm.imageLoading.value ||
                vm.notebookHandoffDraft.value != null) {
                draftWarning.value = true
                return
            }
            nav.navigate("Messenger") { launchSingleTop = true }
            return
        }
        val owner=System.identityHashCode(nav)
        UiRouteObservation.record(AppRouteEvent.NavigationRequested,owner,route)
        nav.navigate(route) { launchSingleTop=true; restoreState=true; popUpTo(nav.graph.startDestinationId) { saveState=true } }
        UiRouteObservation.record(AppRouteEvent.NavigationReturned,owner,nav.currentDestination?.route)
    }
    val navigationReady = back != null
    if (navigationReady && requestedRoute == null && sharedImages == null &&
        scheduledAlert == null && approvalAlert == null && notice == null) {
        MainMessengerShareGate(vm, management, messaging) {
            if (nav.currentDestination?.route != "Messenger") go("Messenger")
            nav.currentBackStackEntry?.takeIf { it.destination.route == "Messenger" }?.let {
                ViewModelProvider(it)[MessengerOutgoingInbox::class.java]
            }
        }
    }
    LaunchedEffect(requestedRoute, navigationReady) {
        if (navigationReady && requestedRoute == "Messenger") {
            // Wait for local credentials and scope. A configured offline account may read its cache.
            // A route chosen by the user in the meantime cancels this one-shot request.
            vm.connecting.first { !it }
            val scope = vm.profileScope.value
            if (nav.currentDestination?.route == "Home" && scope.isNotBlank() &&
                scope != "demo" && scope != "unconfigured" && !vm.busy.value && !vm.controlBusy.value) {
                go("Messenger")
            } else handled()
        } else if (navigationReady && (requestedRoute == "Tasks" || requestedRoute == "Chat")) {
            go(requestedRoute)
            handled()
        }
    }
    sharedImages?.let {ImageShareReview(vm,it,shareHandled) {go("Chat")}}
    val openMessages: (CanonicalViewerSelection) -> NoticeRouteResult = open@ { selection ->
        val scope = vm.profileScope.value
        val previous = vm.selected.value
        val route = MessengerNoticeRoute.prepare(selection, scope, vm.todayConnectionGeneration.value,
            previous, vm.conversations.value)
        val controller = management.canonicalViewer
        val viewer = controller.state.value
        val active = viewer.phase != CanonicalViewerPhase.Closed
        val here = nav.currentDestination?.route == "Messenger"
        if (notice != null || !vm.canOpenNotice() || sharedImages != null || !navigationReady ||
            viewer.busy || viewer.workspaceChanging || controller.sharedChat.state.value.busy ||
            active && (!here || route == null || route.key != previous || viewer.sessionId != selection.sessionId))
            return@open NoticeRouteResult.Occupied
        if (here) {
            val currentEntry = nav.currentBackStackEntry ?: return@open NoticeRouteResult.Occupied
            val inbox = ViewModelProvider(currentEntry)[MessengerOutgoingInbox::class.java]
            if (inbox.pending != null || inbox.selection != null || inbox.prompt != null)
                return@open NoticeRouteResult.Occupied
        }
        if (route == null) return@open NoticeRouteResult.ReaderOnly
        if (!here) go("Messenger")
        if (nav.currentDestination?.route != "Messenger") return@open NoticeRouteResult.Occupied
        notice = route
        NoticeRouteResult.Open
    }
    if (privateNotificationsVisible && approvalAlert == null) {
        ScheduledInboxAlertHost(vm, management, scheduledAlert, scheduledAlertMayPresent,
            openMessages = openMessages, handled = scheduledAlertHandled)
    }
    if (privateNotificationsVisible && navigationReady && approvalAlert != null) {
        // A pending intent is only a hint. Verify it on the current screen without closing a writer.
        val scope by vm.profileScope.collectAsStateWithLifecycle()
        val generation by vm.todayConnectionGeneration.collectAsStateWithLifecycle()
        val connecting by vm.connecting.collectAsStateWithLifecycle()
        val controlling by vm.controlBusy.collectAsStateWithLifecycle()
        val now by produceState(java.time.Instant.now(), approvalAlert) {
            while (true) {
                kotlinx.coroutines.delay(15_000)
                value = java.time.Instant.now()
            }
        }
        key(approvalAlert) {
            TodayLiveApprovals(vm, scope, generation, connection == "connected", busy || connecting || controlling,
                now, java.time.format.DateTimeFormatter.ISO_INSTANT, management, approvalAlert,
                overlay = true, inMessenger = messaging, openMessages = openMessages, approvalHandled = approvalHandled)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).pixelPaper(MaterialTheme.colorScheme.onBackground)) {
        val wide=maxWidth>=840.dp
        val compactChat = current == "Chat" && maxHeight < 620.dp
        val inlineConnection = keyboardOpen || compactChat
        Row(Modifier.fillMaxSize()) {
            if(wide && !messaging) NavigationRail(
                modifier = Modifier.fillMaxHeight().width(124.dp),
                containerColor = MaterialTheme.colorScheme.surface,
                header = {
                    Image(
                        painter = painterResource(R.drawable.ic_launcher),
                        contentDescription = brand,
                        modifier = Modifier.padding(vertical = 12.dp).size(56.dp).clip(PixelPanelShape)
                    )
                }
            ) {
                Column(
                    Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    destinations.forEach { destination ->
                        NavigationRailItem(
                            selected = current == destination.route,
                            onClick = { go(destination.route) },
                            icon = { PixelNavIcon(destination.route, current == destination.route) },
                            label = { Text(label(destination.word)) },
                            colors = NavigationRailItemDefaults.colors(indicatorColor = androidx.compose.ui.graphics.Color.Transparent),
                            modifier = Modifier.padding(vertical = 4.dp).testTag("nav-${destination.route.lowercase()}")
                        )
                    }
                }
            }
            Scaffold(modifier=Modifier.weight(1f),containerColor=androidx.compose.ui.graphics.Color.Transparent,
                contentWindowInsets = if (messaging) WindowInsets(0, 0, 0, 0) else ScaffoldDefaults.contentWindowInsets,
                topBar={ if (!messaging) Column(Modifier.statusBarsPadding().fillMaxWidth().padding(horizontal=20.dp,vertical=8.dp)) {
                    FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalArrangement=Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.padding(end=12.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {PixelIcon("Home",tint=MaterialTheme.colorScheme.primary);Text(brand,style=if(compactChat) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,color=MaterialTheme.colorScheme.onBackground)}
                        if(inlineConnection) Icon(if(connection=="connected") Icons.Outlined.CloudDone else if(connection=="demo") Icons.Outlined.SmartToy else Icons.Outlined.CloudOff,label(when(connection) {"demo"->Words.Demo;"connected"->Words.Connected;else->Words.Offline}))
                        if (current == "Chat") {
                            val controlling by vm.controlBusy.collectAsStateWithLifecycle()
                            val connecting by vm.connecting.collectAsStateWithLifecycle()
                            IconButton({ go("Messenger") }, Modifier.size(48.dp).testTag("chat-messenger"),
                                enabled = !busy && !controlling && !connecting) {
                                Icon(Icons.Outlined.Forum, label(MessengerWords.Messenger))
                            }
                        } else Text(org.hermesmobile.app.BuildConfig.VERSION_NAME,style=MaterialTheme.typography.labelSmall,maxLines=1)
                    }
                    if(!inlineConnection) {
                        Spacer(Modifier.height(8.dp))
                        Text(label(when(connection) { "demo"->Words.Demo; "connected"->Words.Connected; else->Words.Offline }),style=MaterialTheme.typography.labelMedium)
                    }
                } },
                bottomBar={ if(!wide && !keyboardOpen && !messaging) NavigationBar(containerColor=MaterialTheme.colorScheme.surface) {
                    destinations.forEach { d -> NavigationBarItem(modifier=Modifier.testTag("nav-${d.route.lowercase()}"),colors=NavigationBarItemDefaults.colors(indicatorColor=androidx.compose.ui.graphics.Color.Transparent),selected=current==d.route,onClick={go(d.route)},icon={PixelNavIcon(d.route,current==d.route)},label={Text(d.word.en,maxLines=1,style=MaterialTheme.typography.labelSmall)},alwaysShowLabel=current==d.route) }
                } }) { padding ->
                Column(Modifier.padding(padding).fillMaxSize()) {
                    if(!messaging && error!=null) ErrorBanner(error.orEmpty(),vm::dismissError)
                    if(!messaging && busy && current!="Chat") TextButton({go("Chat")},Modifier.fillMaxWidth()) { Text(label(Words.Running)) }
                    NavHost(nav,"Home",Modifier.fillMaxSize(),enterTransition={if(reduced) EnterTransition.None else fadeIn(tween(180))+slideInHorizontally(tween(220)) {it/24}},exitTransition={if(reduced) ExitTransition.None else fadeOut(tween(120))},popEnterTransition={if(reduced) EnterTransition.None else fadeIn(tween(160))},popExitTransition={if(reduced) ExitTransition.None else fadeOut(tween(120))+slideOutHorizontally(tween(180)) {it/24}}) {
                        composable("Home") {
                            HomeScreen(vm, management, null, approvalHandled, privateNotificationsVisible) { go(it) }
                        }
                        composable("Chat") { ChatScreen(vm, management) }
                        composable("Messenger") {
                            // Share the Activity's authenticated view models. Picker grants and pending
                            // media reviews are confined to this navigation entry and never auto-send.
                            val inbox: MessengerOutgoingInbox = viewModel()
                            MessengerOutgoingHost(vm, management, inbox) {
                                MessengerApp(vm, management, notice = notice,
                                    noticeHandled = { if (notice === it) notice = null }) {
                                    if (nav.currentDestination?.route == "Messenger") nav.popBackStack()
                                }
                            }
                        }
                        composable("Tasks") { TasksScreen(vm) }
                        composable("Automation") { JobsScreen(vm) }
                        composable("Voice") { VoiceScreen(vm) { go("Chat") } }
                        composable("Settings") { SettingsScreen(vm, management) {go("ServerDetails")} }
                        composable("ServerDetails") { ServerDetailsScreen(vm) {go("Settings")} }
                    }
                }
            }
        }
    }
}

@Composable private fun PixelNavIcon(route:String,selected:Boolean) {
    val lift by animateFloatAsState(if(selected) -2f else 0f,if(LocalReducedMotion.current) snap() else spring(dampingRatio=.8f,stiffness=600f),label="navigation-selection")
    val description=label(Words.valueOf(route))
    Box(Modifier.size(32.dp).background(if(selected) MaterialTheme.colorScheme.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent,PixelPanelShape).semantics {contentDescription=description},contentAlignment=Alignment.Center) {PixelIcon(route,Modifier.graphicsLayer {translationY=lift*density},if(selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)}
}
