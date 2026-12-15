package org.hermesmobile.app.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import org.hermesmobile.app.data.Conversation
import org.hermesmobile.app.data.SessionOrigin
import java.text.DateFormat
import java.util.Date

internal enum class MessengerWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Messenger("Messenger", "即时消息", "Jíshí xiāoxi"),
    OpenMessenger("Open Messenger when Signal Grove starts", "启动 Signal Grove 时打开即时消息", "Qǐdòng Signal Grove shí dǎkāi jíshí xiāoxi"),
    OpenMessengerHelp("With a saved Hermes connection, start in Conversations. Turn this off to start on Home. On-device AI takes priority if you set it to open first.",
        "保存 Hermes 连接后，启动时显示对话列表。关闭后显示主页。若已设置优先打开本机 AI，则先打开本机 AI。",
        "Bǎocún Hermes liánjiē hòu, qǐdòng shí xiǎnshì duìhuà lièbiǎo. Guānbì hòu xiǎnshì zhǔyè. Ruò yǐ shèzhì yōuxiān dǎkāi běnjī AI, zé xiān dǎkāi běnjī AI."),
    BackToApp("Back to Signal Grove", "返回 Signal Grove", "Fǎnhuí Signal Grove"),
    FinishDraft("Finish your Chat draft before opening Messenger.", "请先完成聊天草稿，再打开即时消息。", "Qǐng xiān wánchéng liáotiān cǎogǎo, zài dǎkāi jíshí xiāoxi."),
    Threads("Conversations", "对话列表", "Duìhuà lièbiǎo"),
    Search("Search conversations", "搜索对话", "Sōusuǒ duìhuà"),
    New("New chat", "新对话", "Xīn duìhuà"),
    Setup("Connect to Hermes", "连接 Hermes", "Liánjiē Hermes"),
    Connect("Reconnect", "重新连接", "Chóngxīn liánjiē"),
    Checking("Connecting…", "正在连接…", "Zhèngzài liánjiē…"),
    Live("Live in Hermes", "实时连接 Hermes", "Shíshí liánjiē Hermes"),
    Sending("Sending…", "正在发送…", "Zhèngzài fāsòng…"),
    DraftError("Draft unavailable. Check device storage and reopen this chat.",
        "草稿不可用。请检查设备存储空间并重新打开对话。", "Cǎogǎo bù kěyòng. Qǐng jiǎnchá shèbèi cúnchǔ kōngjiān bìng chóngxīn dǎkāi duìhuà."),
    OpenOnce("Open this chat", "打开此对话", "Dǎkāi cǐ duìhuà"),
    ReopenReview("If you disconnect, review this chat again to reopen it.",
        "断开连接后，请再次核对此对话再打开。", "Duànkāi liánjiē hòu, qǐng zàicì héduì cǐ duìhuà zài dǎkāi."),
    Resume("Open and reconnect this chat while I stay here", "打开并在停留期间自动重连此对话", "Dǎkāi bìng zài tíngliú qījiān zìdòng chónglián cǐ duìhuà"),
    Other("This conversation can only be read here.", "此对话在这里仅可读取。", "Cǐ duìhuà zài zhèlǐ jǐn kě dúqǔ."),
    Pending("Check delivery", "检查送达状态", "Jiǎnchá sòngdá zhuàngtài"),
    ReviewOnly("This checks the original receipt once more. If it is still missing, you can write a new message. Nothing is resent or marked delivered.",
        "将再次检查原始回执。如果仍未找到，你可以写新消息。不会重发或标记为已送达。",
        "Jiāng zàicì jiǎnchá yuánshǐ huízhí. Rúguǒ réng wèi zhǎodào, nǐ kěyǐ xiě xīn xiāoxi. Bù huì chóngfā huò biāojì wéi yǐ sòngdá."),
    OpeningHere("Hermes did not confirm opening this chat. Check it in Hermes, then review the opening here. This won’t send a message.",
        "Hermes 未确认打开此对话。请先在 Hermes 中检查，再在此核查打开结果。此操作不会发送消息。",
        "Hermes wèi quèrèn dǎkāi cǐ duìhuà. Qǐng xiān zài Hermes zhōng jiǎnchá, zài zài cǐ héchá dǎkāi jiéguǒ. Cǐ cāozuò bù huì fāsòng xiāoxi."),
    OpeningElsewhere("A different chat on this profile could not be confirmed. Check the chat with the ID above in Hermes, then review its opening here. This won’t send a message.",
        "此配置的另一对话打开结果尚未确认。请在 Hermes 中检查上述 ID 的对话，再在此核查打开结果。此操作不会发送消息。",
        "Cǐ pèizhì de lìng yī duìhuà dǎkāi jiéguǒ shàngwèi quèrèn. Qǐng zài Hermes zhōng jiǎnchá shàngshù ID de duìhuà, zài zài cǐ héchá dǎkāi jiéguǒ. Cǐ cāozuò bù huì fāsòng xiāoxi."),
    Earlier("Earlier messages", "更早的消息", "Gèng zǎo de xiāoxi"),
    Latest("Latest messages", "最新消息", "Zuìxīn xiāoxi"),
    CheckIdentity("Check the chat and profile. Open to send messages and follow new activity. Earlier messages stay in this chat.", "请确认对话和配置。打开后可发送消息并关注新动态。原消息仍在此对话中。", "Qǐng quèrèn duìhuà hé pèizhì. Dǎkāi hòu kě fāsòng xiāoxi bìng guānzhù xīn dòngtài. Yuán xiāoxi réng zài cǐ duìhuà zhōng.")
}

private enum class MessengerPage { Conversations, Chat, Settings, Alerts }

internal data class MessengerNetwork(val online: Boolean, val generation: Int)

/** A new route is a signal to reverify Hermes. It is never proof of server reachability. */
@Composable
internal fun rememberMessengerNetwork(): MessengerNetwork {
    val context = LocalContext.current.applicationContext
    val manager = remember(context) { context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager }
    var route by remember { mutableStateOf(MessengerNetwork(manager.activeNetwork != null, 0)) }
    var active by remember { mutableStateOf(manager.activeNetwork) }
    var generation by remember { mutableIntStateOf(0) }
    LifecycleStartEffect(manager) {
        var observing = true
        fun update(network: Network?, force: Boolean = false) {
            if (!observing || (!force && active == network)) return
            active = network
            route = MessengerNetwork(network != null, generation++)
        }
        val listener = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = update(network)
            override fun onLost(network: Network) { if (active == network) update(manager.activeNetwork) }
        }
        manager.registerDefaultNetworkCallback(listener, Handler(Looper.getMainLooper()))
        update(manager.activeNetwork, force = true)
        onStopOrDispose {
            observing = false
            manager.unregisterNetworkCallback(listener)
        }
    }
    return route
}

@Composable
internal fun MessengerApp(
    vm: HermesViewModel, management: ManagementViewModel,
    notice: MessengerNoticeRoute? = null, noticeHandled: (MessengerNoticeRoute) -> Unit = {},
    exit: (() -> Unit)? = null
) {
    val scope by vm.profileScope.collectAsStateWithLifecycle()
    val checking by vm.connecting.collectAsStateWithLifecycle()
    val account by management.state.collectAsStateWithLifecycle()
    val status by vm.connectionStatus.collectAsStateWithLifecycle()
    val network = rememberMessengerNetwork()
    val configured = scope != "demo" && scope != "unconfigured"
    var page by rememberSaveable { mutableStateOf(MessengerPage.Conversations) }
    var initial by rememberSaveable { mutableStateOf(true) }
    var boundThread by rememberSaveable { mutableStateOf(false) }
    var previous by rememberSaveable { mutableStateOf(MessengerPage.Conversations) }
    val selected by vm.selected.collectAsStateWithLifecycle()
    val rows by vm.conversations.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val controlBusy by vm.controlBusy.collectAsStateWithLifecycle()

    // Do not turn a restored existing thread into the new-chat composer if the process died.
    LaunchedEffect(page, selected) {
        if (page == MessengerPage.Chat && selected.isNotBlank()) boundThread = true
        if (page == MessengerPage.Chat && boundThread && selected.isBlank()) page = MessengerPage.Conversations
    }
    LaunchedEffect(checking) {
        if (initial && !checking) {
            if (!configured) page = MessengerPage.Settings
            initial = false
        }
    }
    LaunchedEffect(scope) { management.bind(scope) }
    LaunchedEffect(scope, account.signedIn, account.apiScope, account.profile, network, page) {
        if (!configured || account.apiScope != scope || !account.signedIn ||
            !network.online || page == MessengerPage.Settings || account.identity != null) return@LaunchedEffect
        val current = management.state.first { !it.busy }
        if (current.apiScope == scope && current.signedIn && current.identity == null)
            management.refreshSharedChatAccess(scope)
    }
    LaunchedEffect(network, scope) {
        if (!configured || !network.online || network.generation == 0) return@LaunchedEffect
        delay(350)
        vm.busy.first { !it }
        vm.connecting.first { !it }
        if (scope == vm.profileScope.value) vm.refresh()
    }
    val catchUp = rememberForegroundInboxCatchUp(vm, management, network,
        enabled = !initial && !checking && page != MessengerPage.Settings)
    val inbox = LocalOutgoingHost.current?.inbox
    var noticeRejected by remember { mutableStateOf(false) }
    LaunchedEffect(initial, notice) {
        if (initial || notice == null) return@LaunchedEffect
        val actual = vm.profileScope.value
        val key = vm.selected.value
        val verified = management.sharedChatSelection(actual, notice.selection.sessionId)
        if (vm.canOpenNotice() && inbox?.pending == null && inbox?.selection == null &&
            notice.current(actual, vm.todayConnectionGeneration.value, verified, key, vm.conversations.value) &&
            (key == notice.key || vm.select(notice.key) != null)) {
            boundThread = true
            page = MessengerPage.Chat
        } else noticeRejected = true
        noticeHandled(notice)
    }
    if (noticeRejected) AlertDialog(
        onDismissRequest = { noticeRejected = false },
        text = { Text(label(ScheduledInboxAlertWords.Unavailable)) },
        confirmButton = { TextButton({ noticeRejected = false }) { Text(label(Words.Close)) } }
    )
    val openSettings: () -> Unit = { vm.clearDraftImages(); previous = page; page = MessengerPage.Settings }
    val closeSettings: () -> Unit = {
        page = if (previous == MessengerPage.Chat && selected.isNotBlank() && configured)
            MessengerPage.Chat else MessengerPage.Conversations
    }
    val closeThread: () -> Unit = { vm.clearDraftImages(); page = MessengerPage.Conversations }
    BackHandler(page == MessengerPage.Settings || page == MessengerPage.Chat) {
        if (page == MessengerPage.Settings) closeSettings() else closeThread()
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
            val connection = when {
                !configured -> MessengerWords.Setup
                !network.online -> Words.Offline
                checking -> MessengerWords.Checking
                status == "connected" -> Words.Connected
                else -> Words.Offline
            }
            val scoped = rows.filter { it.scope == scope }
            MessengerAlertRoute(!initial && !checking, page == MessengerPage.Alerts, vm, management, scope,
                configured && network.online && status == "connected", busy || controlBusy || checking,
                { vm.clearDraftImages(); page = MessengerPage.Alerts }, closeThread, openSettings)
            when {
                initial -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                page == MessengerPage.Alerts -> Unit
                page == MessengerPage.Settings -> MessengerSettings(vm, management, closeSettings)
                page == MessengerPage.Chat && configured && (!boundThread || selected.isNotBlank()) -> key(scope) {
                    MessengerThread(vm, management, scoped.firstOrNull { it.key == selected }, scope, selected,
                        network, connection, closeThread, openSettings)
                }
                else -> MessengerConversations(vm, scoped, connection, configured, catchUp,
                    enabled = !checking && !busy && !controlBusy,
                    settings = openSettings, alerts = { page = MessengerPage.Alerts }, exit = exit,
                    open = { if (vm.select(it) != null) { boundThread = true; page = MessengerPage.Chat } },
                    create = {
                        vm.newChat()
                        if (vm.selected.value.isEmpty()) { boundThread = false; page = MessengerPage.Chat }
                    })
            }
        }
    }
}

@Composable
private fun MessengerConversations(
    vm: HermesViewModel, rows: List<Conversation>, connection: LocalizedText,
    configured: Boolean, catchUp: ForegroundInboxUi?, enabled: Boolean, settings: () -> Unit, alerts: () -> Unit, exit: (() -> Unit)?,
    open: (String) -> Unit, create: () -> Unit
) {
    val loading by vm.sessionsLoading.collectAsStateWithLifecycle()
    val more by vm.sessionsHasMore.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    var query by remember { mutableStateOf("") }
    val resultsFocus = remember { FocusRequester() }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val colors = MaterialTheme.colorScheme
    val (labels, toggle) = rememberPhoneLabels()
    var archived by remember { mutableStateOf(false) }
    val shown = remember(rows, query, labels, archived) {
        labels.ordered(messengerSearch(rows, query), archived)
    }
    val archiveCount = remember(rows, labels) { labels.ordered(rows, archive = true).size }
    val dates = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    Column(Modifier.fillMaxSize().testTag("messenger-conversations")) {
        // Four icon targets can leave too little width for a translated title. Extra lines then
        // consume the list and clip New chat. Give the heading the full width on narrow screens.
        val title = label(MessengerWords.Threads)
        val status = label(connection)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val scale = androidx.compose.ui.platform.LocalDensity.current.fontScale
            val stack = maxWidth < 216.dp + 156.dp * scale && ('\n' in title || scale > 1.1f)
            val heading: @Composable (Modifier) -> Unit = { modifier ->
                Column(modifier) {
                    Text(title, style = MaterialTheme.typography.titleLarge)
                    Text(status, color = colors.primary, style = MaterialTheme.typography.bodySmall)
                }
            }
            Column(Modifier.fillMaxWidth().padding(start = 18.dp, end = 6.dp,
                top = if (stack) 4.dp else 12.dp, bottom = if (stack) 8.dp else 14.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (exit == null) {
                        PixelIcon("Home", Modifier.size(30.dp), colors.primary)
                        Spacer(Modifier.width(12.dp))
                    } else IconButton(exit, Modifier.testTag("messenger-exit")) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, label(MessengerWords.BackToApp))
                    }
                    if (stack) Spacer(Modifier.weight(1f)) else heading(Modifier.weight(1f))
                    if (configured) IconButton(alerts, Modifier.testTag("messenger-inbox")) {
                        Icon(Icons.Outlined.Notifications, label(AlertWords.Inbox))
                    }
                    if (configured) IconButton(vm::refresh, Modifier.testTag("messenger-refresh"), enabled && !loading) {
                        Icon(Icons.Outlined.Refresh, label(Words.Refresh))
                    }
                    IconButton(settings, Modifier.testTag("messenger-open-settings")) {
                        Icon(Icons.Outlined.Settings, label(Words.Settings))
                    }
                }
                if (stack) heading(Modifier.fillMaxWidth().padding(end = 12.dp))
            }
        }
        error?.let { ErrorBanner(it, vm::dismissError) }
        if (configured && connection == Words.Offline) MessengerRouteHelp(vm, enabled && !loading)
        if (!configured) {
            Button(settings, Modifier.align(Alignment.CenterHorizontally).padding(top = 24.dp)) {
                Text(label(MessengerWords.Setup))
            }
            return@Column
        }
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp)
            .testTag("messenger-search"), singleLine = true,
            placeholder = { Text(label(MessengerWords.Search)) },
            leadingIcon = { Icon(Icons.Outlined.Search, null) },
            trailingIcon = { if (query.isNotEmpty()) IconButton({ query = "" }) { Icon(Icons.Outlined.Close, label(Words.Close)) } },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = {
                keyboard?.hide()
                resultsFocus.requestFocus()
            }))
        if (archived || archiveCount > 0) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!archived, { archived = false }, { Text(label(MessengerWords.Threads)) })
            FilterChip(archived, { archived = true }, { Text("${label(ThreadWords.Archived)} ($archiveCount)") },
                Modifier.testTag("messenger-archived"))
        }
        Spacer(Modifier.height(10.dp))
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(Modifier.weight(1f).fillMaxWidth().focusRequester(resultsFocus).focusable(),
            contentPadding = PaddingValues(bottom = 12.dp)) {
            if (catchUp != null) item { ForegroundInboxStatus(catchUp) }
            items(shown, key = { it.key }) { chat ->
                val readOnly = SessionOrigin.readOnly(chat)
                val origin = SessionOrigin.source(chat)
                val date = if (chat.updatedAt > 0) dates.format(Date(chat.updatedAt)) else ""
                Row(Modifier.fillMaxWidth().testTag("messenger-row")
                    .clickable(enabled = enabled) { open(chat.key) }
                    .padding(horizontal = 16.dp, vertical = 15.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(40.dp).background(colors.primaryContainer, MaterialTheme.shapes.medium),
                        contentAlignment = Alignment.Center) {
                        PixelIcon(if (readOnly) "Home" else "Chat", Modifier.size(19.dp), colors.onPrimaryContainer)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(chat.title.ifBlank { label(MessengerWords.New) }, style = MaterialTheme.typography.titleMedium,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(listOf(origin.takeUnless { it.isBlank() || it == SessionOrigin.Api } ?: "Hermes", date)
                            .filter(String::isNotBlank).joinToString("  ·  "), style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant)
                    }
                    if (readOnly && !canContinueShared(chat)) Icon(Icons.Outlined.Lock, label(Words.ReadOnlyHistory))
                    PhoneConversationActions(chat, labels, toggle)
                }
                HorizontalDivider(Modifier.padding(start = 68.dp), color = colors.outlineVariant)
            }
            if (!loading && shown.isEmpty()) item {
                Text(label(if (query.isBlank()) Words.NoChats else Words.NoMatches),
                    Modifier.padding(20.dp), style = MaterialTheme.typography.bodyLarge)
            }
            if (more) item {
                TextButton({ vm.refreshSessions(more = true) }, Modifier.fillMaxWidth(), enabled && !loading) {
                    Text(label(Words.LoadMore))
                }
            }
        }
        Button(create, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)
            .heightIn(min = 52.dp).testTag("messenger-new"), enabled = enabled) {
            Icon(Icons.Outlined.Add, null)
            Spacer(Modifier.width(8.dp))
            Text(label(MessengerWords.New), Modifier.weight(1f),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            Spacer(Modifier.width(32.dp))
        }
    }
}
