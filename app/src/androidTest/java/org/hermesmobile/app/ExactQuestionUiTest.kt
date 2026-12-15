package org.hermesmobile.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ExactQuestionUiTest {
    @get:Rule val compose = createComposeRule()
    private val owner = CanonicalFeedOwner(
        ManagementTarget("a".repeat(64), "https://fixture.invalid/", "default", "fixture"),
        "b".repeat(64), "/fixture/default", "runtime", "chat", 7
    )
    private val root = File(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir,
        "question-fixture-" + UUID.randomUUID())
    private val cursor = CanonicalReplayCursor("ring", 0)
    private val text = "Which synthetic folder?"
    private val id = "fa1234abcd"
    private val row = buildJsonObject {
        put("kind", "clarify"); put("execution_generation", 3); put("prompt_id", id)
        put("question", text); put("choices", JsonArray(emptyList())); put("multi_select", false)
    }
    private val sends = AtomicInteger()
    private val opens = AtomicInteger()
    private val answer = "private test folder"

    private inner class Link(val loseAck: Boolean = false, val supported: Boolean = true) : CanonicalViewerLink {
        override val sharedChatAvailable = true
        override val exactQuestionAvailable get() = supported
        override val receipt: ManagementOperation get() = error("no operation")
        override val attachment = CanonicalGatewayChannel.Attachment(
            CanonicalSessionSnapshot(owner, "chat", "chat", "subscription", cursor, 1, 3, true, 0, true,
                approvalRows = JsonArray(listOf(row))),
            CanonicalFeedDelivery(CanonicalFeedStatus(CanonicalFeedPhase.Following, cursor, null, 0), emptyList())
        )
        override fun observations() = emptyFlow<CanonicalFeedDelivery>()
        override suspend fun heartbeat() = Unit
        override fun close() = Unit
        override suspend fun reviewQuestion(q: ExactQuestion): QuestionReview {
            opens.incrementAndGet()
            assertEquals(id, q.id)
            assertEquals(3L, q.generation)
            return QuestionReview(q, "e".repeat(32))
        }
        override suspend fun answerQuestion(review: QuestionReview, answer: String): Boolean {
            assertEquals(this@ExactQuestionUiTest.answer, answer)
            assertEquals(text, review.question.question)
            sends.incrementAndGet()
            if (loseAck) throw IOException("synthetic acknowledgement loss")
            return true
        }
    }

    private fun install(link: Link): SharedChatController {
        lateinit var c: SharedChatController
        compose.setContent {
            val scope = rememberCoroutineScope()
            c = remember { SharedChatController(scope, { _, _ -> }, decisions = SharedDecisionStore(root)) }
            LaunchedEffect(link) { c.attach(link) { true }; c.start() }
            val state by c.state.collectAsState()
            HermesAppTheme(AppPreferences(chinese = false, pinyin = false, reducedMotion = true)) {
                Column(Modifier.verticalScroll(rememberScrollState())) { ChatQuestions(state, c) { true } }
            }
        }
        compose.waitUntil(10_000) { c.state.value.available }
        return c
    }

    private fun review(c: SharedChatController) {
        compose.onNodeWithTag("question-review-" + id).performClick()
        compose.waitUntil(10_000) { c.state.value.questionReview != null }
        compose.onNodeWithText(text).assertExists()
        compose.onNodeWithTag("question-send").assertIsNotEnabled()
        compose.onNodeWithTag("question-draft").performTextInput(answer)
    }

    @Test fun cancelAndReopenRequireFreshReviewThenOneAnswer() {
        val c = install(Link())
        review(c)
        compose.onNodeWithText(Words.Cancel.en).performClick()
        compose.onNodeWithText(text).assertDoesNotExist()
        assertEquals(0, sends.get())
        review(c)
        compose.onNodeWithTag("question-send").performClick()
        compose.waitUntil(10_000) { c.state.value.questionStatus == QuestionWords.Recorded }
        compose.onNodeWithText(QuestionWords.Recorded.en).assertExists()
        assertEquals(2, opens.get())
        assertEquals(1, sends.get())
    }

    @Test fun lostAnswerAckSurvivesReopenWithoutRetryOrPlaintext() {
        val c = install(Link(loseAck = true))
        review(c)
        val old = checkNotNull(c.state.value.questionReview)
        compose.onNodeWithTag("question-send").performClick()
        compose.waitUntil(10_000) { c.state.value.questionStatus == QuestionWords.Unknown && !c.state.value.busy }
        compose.runOnIdle { c.answerQuestion(old, answer) { true } }
        assertEquals(1, sends.get())
        val marker = root.walkTopDown().filter { it.isFile }.single()
        assertEquals(1L, marker.length())
        assertTrue(Regex("[a-f0-9]{64}").matches(marker.name))
        val second = SharedChatController(CoroutineScope(Dispatchers.Main), { _, _ -> }, decisions = SharedDecisionStore(root))
        runBlocking {
            withContext(Dispatchers.Main) {
                c.close()
                second.attach(Link()) { true }
                second.start()
                second.reviewQuestion(second.state.value.questions.single()) { true }
            }
        }
        compose.waitUntil(10_000) { second.state.value.questionStatus == QuestionWords.Unknown }
        assertNull(second.state.value.questionReview)
        assertEquals(1, opens.get())
        assertEquals(1, sends.get())
        compose.runOnIdle { second.close() }
    }

    @Test fun settledEventInvalidatesTheOpenAnswerBeforeSubmit() {
        val c = install(Link())
        review(c)
        compose.runOnIdle {
            val old = checkNotNull(c.state.value.questionReview)
            val settled = CanonicalFeedEvent.parse(buildJsonObject {
                put("session_id", owner.sessionId); put("replay_epoch", cursor.epoch); put("seq", 1)
                put("type", "clarify.settled"); put("payload", row)
            }, owner, cursor, 8192)
            c.apply(listOf(settled))
            c.answerQuestion(old, answer) { true }
        }
        compose.onNodeWithText(text).assertDoesNotExist()
        compose.onNodeWithTag("question-review-" + id).assertDoesNotExist()
        assertEquals(0, sends.get())
    }

    @Test fun olderGatewayCannotCollectAnAnswer() {
        val c = install(Link(supported = false))
        assertTrue(c.state.value.questions.isEmpty())
        compose.onNodeWithTag("question-review-" + id).assertDoesNotExist()
        assertEquals(0, opens.get())
    }

    @org.junit.After fun removeFixture() {
        root.resolve("questions").listFiles()?.forEach { it.delete() }
        root.resolve("questions").delete()
        root.delete()
    }
}
