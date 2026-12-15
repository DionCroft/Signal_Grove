package org.hermesmobile.app

import android.content.ComponentName
import android.content.Intent
import android.view.View
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.hermesmobile.app.data.LaunchTarget
import org.hermesmobile.app.data.ServerConfig
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Full-app launcher and exported share alias. Only the activity content is constrained.
 * No global density, font size, IME settings, radio changes or real account are required. */
class MainMessengerCompactTest {
    @get:Rule(order = 0) val credentials = CredentialFixtureRule()
    @get:Rule(order = 1) val updates = UpdateFixtureRule()
    @get:Rule(order = 2) val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as HermesApplication
    private val draft = "Only in Orchard"
    private val remote = "same-session"
    private val review = "main-messenger-share-confirm"
    private val cancel = "main-messenger-share-cancel"
    private val editor = "messenger-compose"

    private fun launcher() = Intent(app, MainActivity::class.java)
        .setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

    private fun share(which: String) = Intent(Intent.ACTION_SEND)
        .setComponent(ComponentName(app.packageName, MESSENGER_SHARE_ALIAS))
        .setType("text/plain").putExtra(Intent.EXTRA_TEXT, "https://example.invalid/$which")

    private fun deliver(intent: Intent) {
        instrumentation.runOnMainSync { app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        instrumentation.waitForIdleSync()
        compose.waitForIdle()
    }

    private fun ready(tag: String, nested: Boolean = false): SemanticsNodeInteraction {
        val target = hasTestTag(tag) and isEnabled()
        compose.waitUntil(15_000) {
            compose.onAllNodes(target, useUnmergedTree = nested)
                .fetchSemanticsNodes(atLeastOneRootRequired = false).singleOrNull()?.boundsInRoot?.let {
                    it.width > 0f && it.height > 0f
                } == true
        }
        return compose.onNode(target, useUnmergedTree = nested).assertIsDisplayed()
    }

    private fun awaitText(text: String) {
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes(atLeastOneRootRequired = false)
                .any { it.boundsInRoot.width > 0f && it.boundsInRoot.height > 0f }
        }
    }

    private fun compact(activity: MainActivity) {
        val content = checkNotNull(activity.findViewById<View>(android.R.id.content))
        val density = activity.resources.displayMetrics.density
        // Limit the actual launched hierarchy rather than replacing MainActivity.setContent.
        content.layoutParams = content.layoutParams.apply {
            width = (340 * density).roundToInt()
            height = (600 * density).roundToInt()
        }
    }

    private fun assertCompact(tag: String) {
        val density = app.resources.displayMetrics.density
        val root = ready(tag).fetchSemanticsNode().boundsInRoot
        assertTrue("Expected compact width", root.width / density in 260f..341f)
        assertTrue("Expected compact height", root.height / density in 300f..601f)
    }

    private fun translatedAction(tag: String, caption: String) {
        ready(tag).assertTextContains(caption)
        val text = compose.onNode(hasAnyAncestor(hasTestTag(tag)) and hasText(caption),
            useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.runOnIdle {
            assertTrue(checkNotNull(text.config[SemanticsActions.GetTextLayoutResult].action)(layouts))
            val layout = layouts.single()
            assertTrue("Expected English, Chinese and pinyin in $tag", layout.lineCount >= 3)
            // A multiline paragraph may reserve a wider layout than its painted lines.
            // Compare every rendered line with the actual, clipped node bounds on screen.
            assertFalse("Caption height overflow in $tag", layout.didOverflowHeight)
            assertEquals(caption.length,layout.getLineEnd(layout.lineCount - 1))
            for (i in 0 until layout.lineCount) {
                assertFalse("Truncated caption in $tag", layout.isLineEllipsized(i))
                val left = layout.getLineLeft(i)
                val right = layout.getLineRight(i)
                val width = text.boundsInRoot.width
                assertTrue("Line $i in $tag spans $left to $right inside $width",
                    left >= -1f && right <= width + 1f)
            }
            assertTrue("Clipped caption in $tag", text.boundsInRoot.height + 1 >= layout.size.height)
        }
    }

    private fun awaitAccount(vm: HermesViewModel, config: ServerConfig) {
        compose.waitUntil(15_000) {
            vm.profileScope.value == config.scope && vm.connectionStatus.value == "connected" &&
                !vm.connecting.value && !vm.busy.value && !vm.controlBusy.value && !vm.jobBusy.value &&
                vm.conversations.value.any { it.key == config.scope + ":" + remote }
        }
    }

    private fun selectRow(name: String) {
        val target = hasTestTag("messenger-row") and hasText(name) and isEnabled()
        compose.waitUntil(15_000) { compose.onAllNodes(target).fetchSemanticsNodes().size == 1 }
        compose.onNode(target).assertIsDisplayed().performClick()
        awaitText("$name reply")
        ready(editor)
    }

    private fun expectDraft() {
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasTestTag(editor) and hasText(draft) and isEnabled()).fetchSemanticsNodes().size == 1
        }
        assertEquals(draft, ready(editor).fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
    }

    @Test fun compactTrilingualLaunchAndRepeatedSharesKeepTheDraftWithItsConnection() {
        val before = runBlocking { app.preferences.flow.first() }
        val phoneStartup = runBlocking { app.preferences.phoneStartup.first() }
        val writes = AtomicInteger()
        val a = credentials.uniqueToken("compact-a")
        val b = credentials.uniqueToken("compact-b")
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method != "GET") {
                        writes.incrementAndGet()
                        return MockResponse().setResponseCode(405)
                    }
                    val name = when (request.getHeader("Authorization")) {
                        "Bearer $a" -> "Orchard"
                        "Bearer $b" -> "Woodland"
                        else -> return MockResponse().setResponseCode(401)
                    }
                    val row = """{"id":"$remote","title":"$name","source":"api_server","last_active":120}"""
                    val json = when (request.requestUrl?.encodedPath) {
                        "/compact/v1/capabilities" -> """{"features":{"session_resources":true,"session_chat":true}}"""
                        "/compact/api/jobs" -> """{"jobs":[]}"""
                        "/compact/api/sessions" -> """{"data":[$row],"has_more":false}"""
                        "/compact/api/sessions/$remote" -> """{"session":$row}"""
                        "/compact/api/sessions/$remote/messages" ->
                            """{"session_id":"$remote","data":[{"id":"m1","role":"assistant","content":"$name reply","timestamp":1}]}"""
                        else -> return MockResponse().setResponseCode(404)
                    }
                    return MockResponse().setHeader("Content-Type", "application/json").setBody(json)
                }
            }
            val first = ServerConfig(server.url("compact/").toString(), a, true)
            val other = first.copy(token = b)
            val settings = before.copy(openMessenger = true, chinese = true, pinyin = true, reducedMotion = true)
            try {
                app.credentials.writeConfig(other)
                app.credentials.writeConfig(first)
                runBlocking {
                    app.preferences.setPhoneStartup(false)
                    app.preferences.patchUserSettings(settings, before)
                    app.preferences.connection(first.url, false, true)
                    assertEquals(LaunchTarget.Messenger, app.preferences.launchTarget.first())
                }
                val start = launcher().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                val scenario = ActivityScenario.launch<MainActivity>(start)
                try {
                    lateinit var vm: HermesViewModel
                    scenario.onActivity { activity ->
                        vm = ViewModelProvider(activity)[HermesViewModel::class.java]
                        compact(activity)
                    }
                    awaitAccount(vm, first)
                    assertCompact("messenger-conversations")
                    compose.onNodeWithText(MessengerWords.Threads.localized(settings)).assertIsDisplayed()
                    translatedAction("messenger-new", MessengerWords.New.localized(settings))
                    ready("messenger-open-settings").performClick()
                    ready("messenger-settings-back").performClick()
                    val search = ready("messenger-search")
                    search.performClick().performTextInput("Orchard")
                    search.assertIsFocused().performImeAction()
                    compose.waitUntil(5_000) {
                        compose.onAllNodes(hasTestTag("messenger-search") and isFocused()).fetchSemanticsNodes().isEmpty()
                    }
                    search.assertIsNotFocused()
                    selectRow("Orchard")
                    assertCompact("messenger-thread")
                    ready(editor).performClick().performTextInput(draft)
                    expectDraft()
                    ready("messenger-attach", nested = true)
                    ready("messenger-send", nested = true).assertHasClickAction()
                    deliver(launcher())
                    expectDraft()
                    scenario.recreate()
                    scenario.onActivity { activity ->
                        compact(activity)
                        vm = ViewModelProvider(activity)[HermesViewModel::class.java]
                    }
                    awaitAccount(vm, first)
                    expectDraft()
                    assertEquals(first.scope + ":" + remote, vm.selected.value)

                    // A second share must never replace or approve the first one.
                    deliver(share("first"))
                    translatedAction(cancel, Words.Cancel.localized(settings))
                    deliver(share("second"))
                    awaitText(OutgoingWords.Existing.en)
                    compose.onNodeWithTag(cancel).assertDoesNotExist()
                    ready(review).assertTextContains(Words.Close.localized(settings)).performClick()
                    ready(cancel).performClick()
                    compose.onNodeWithTag(review).assertDoesNotExist()
                    expectDraft()

                    // Switch from another surface while a review is open. Both APIs use the same URL and IDs.
                    deliver(share("old-account"))
                    ready(cancel)
                    compose.runOnUiThread { vm.useSavedConnection(other.scope) }
                    awaitAccount(vm, other)
                    awaitText(MainShareWords.ProfileChanged.en)
                    compose.onNodeWithTag(cancel).assertDoesNotExist()
                    translatedAction(review, Words.Close.localized(settings))
                    ready(review).performClick()
                    selectRow("Woodland")
                    assertEquals("", ready(editor).fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
                    compose.onNodeWithText(draft).assertDoesNotExist()
                    compose.onNodeWithText("Orchard reply").assertDoesNotExist()
                    compose.onNodeWithTag("messenger-share-review").assertDoesNotExist()
                    compose.onNodeWithTag("messenger-send", useUnmergedTree = true).assertIsNotEnabled()

                    compose.runOnUiThread { vm.useSavedConnection(first.scope) }
                    awaitAccount(vm, first)
                    selectRow("Orchard")
                    expectDraft()
                    ready(editor).performTextClearance()
                    compose.onNodeWithTag("messenger-send", useUnmergedTree = true).assertIsNotEnabled()
                    ready("messenger-back").performClick()
                    ready("messenger-conversations")
                    scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                    ready("nav-home").assertIsSelected()
                    ready("nav-chat").performClick()
                    ready("nav-chat").assertIsSelected()
                    ready("phone-ai-open").assertHasClickAction()
                    ready("chat-messenger").performClick()
                    ready("messenger-conversations")
                    assertEquals(first.scope + ":" + remote, vm.selected.value)
                } finally {
                    scenario.close()
                }
                assertEquals("No prompt, decision or upload may be sent", 0, writes.get())
            } finally {
                runBlocking {
                    val now = app.preferences.flow.first()
                    app.preferences.patchUserSettings(now.copy(openMessenger = before.openMessenger,
                        chinese = before.chinese, pinyin = before.pinyin, reducedMotion = before.reducedMotion), now)
                    app.preferences.setPhoneStartup(phoneStartup)
                    val dao = app.database.dao()
                    for (config in listOf(first, other)) dao.deleteConversation(config.scope + ":" + remote)
                }
            }
        }
    }
}
