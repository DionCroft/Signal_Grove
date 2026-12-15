package org.hermesmobile.app

import android.os.SystemClock
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.ConfirmedChoice
import org.hermesmobile.app.network.SharedAdmissionExecution
import org.hermesmobile.app.network.SharedAdmissionReference
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ProjectActionPanelTest {
    @get:Rule val compose = createComposeRule()

    private val foreground = object : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
    }
    private val owner = CanonicalFeedOwner(
        ManagementTarget("1".repeat(64), "https://fixture.invalid/", "default", "owner"),
        "2".repeat(64), "profile", "runtime", "private-session", 7L
    )
    private val binding = ProjectActionBinding(owner, SharedAdmissionReference("a".repeat(32), 9),
        SharedAdmissionExecution(7L, 4L))
    private val actionId = "b".repeat(32)
    private val executionId = "c".repeat(32)
    private val scope = CronRunOnceScope("fixture-project", "fixture/workspace", "feature/review", "WORKER-A",
        "00000000-1111-4222-8333-444444444444", true, "Record the synthetic marker.\nReview all results.", "d".repeat(40))
    private val preferences = AppPreferences(chinese = true, pinyin = true, reducedMotion = true)
    private var view by mutableStateOf(ProjectActionState(binding))
    private var enabled by mutableStateOf(true)
    private var reads = 0
    private var dismissals = 0
    private val decisions = mutableListOf<Pair<ProjectActionReview, ConfirmedChoice>>()
    private fun node(name: String) = compose.onNodeWithTag("project-action-" + name)
    private fun review(expired: Boolean = false): ProjectActionReview {
        val now = SystemClock.elapsedRealtime()
        return ProjectActionReview(binding, actionId, "e".repeat(64), scope, now,
            if (expired) now else now + 180_000)
    }

    private fun install() {
        compose.runOnUiThread { foreground.lifecycle.currentState = Lifecycle.State.RESUMED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides foreground,
                LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                HermesAppTheme(preferences) {
                    LazyColumn(Modifier.heightIn(max = 400.dp)) {
                        item {
                            ProjectActionPanel(view, enabled, onRead = { reads++ },
                                onDecide = { request, choice ->
                                    decisions.add(request to choice)
                                    view = view.copy(review = null, busy = true)
                                }, onDismiss = {
                                    dismissals++
                                    view = view.copy(review = null)
                                })
                        }
                    }
                }
            }
        }
    }

    private fun open(): ProjectActionReview {
        node("read").performClick()
        val request = review()
        compose.runOnIdle { view = ProjectActionState(binding, review = request) }
        node("once").assertIsNotEnabled()
        node("deny").assertIsNotEnabled()
        node("check").performScrollTo().assertIsDisplayed().assertIsOff().performClick()
        node("once").assertIsEnabled()
        node("deny").assertIsEnabled()
        return request
    }

    @Test fun trilingualReviewScrollsToExactWorkerAndRequiresOneExplicitChoice() {
        install()
        assertEquals(0, reads)
        compose.onNodeWithText(scope.task).assertDoesNotExist()
        val request = open()
        for (value in listOf(owner.target.url, "default\nowner", owner.sessionId, binding.admission.id, "4", actionId,
            Words.HostCronRunOnceWrites.localized(preferences), scope.project!!, scope.workspace, scope.branch!!,
            scope.commit!!, scope.worker + "\n" + scope.workerInstance, scope.task)) {
            compose.onNodeWithText(value).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText(request.reviewDigest).assertDoesNotExist()
        node("once").performScrollTo().assertIsDisplayed().performClick()
        node("once").assertDoesNotExist()
        node("read").assertIsNotEnabled()
        assertEquals(1, reads)
        assertEquals(listOf(request to ConfirmedChoice.Once), decisions)
    }

    @Test fun cancelledAndBackgroundedReviewsForgetConsentBeforeDeny() {
        install()
        open()
        node("cancel").performScrollTo().performClick()
        node("once").assertDoesNotExist()
        open()
        compose.runOnIdle { foreground.lifecycle.currentState = Lifecycle.State.STARTED }
        node("once").assertDoesNotExist()
        compose.runOnIdle { foreground.lifecycle.currentState = Lifecycle.State.RESUMED }
        compose.onNodeWithText(scope.task).assertDoesNotExist()
        assertEquals(2, dismissals)
        assertTrue(decisions.isEmpty())
        val request = open()
        node("deny").performScrollTo().assertIsDisplayed().performClick()
        node("deny").assertDoesNotExist()
        assertEquals(listOf(request to ConfirmedChoice.Deny), decisions)
    }

    @Test fun revokedExpiredAndWrongChatReviewsWithdrawWithoutSending() {
        install()
        open()
        compose.runOnIdle { enabled = false }
        node("once").assertDoesNotExist()
        node("read").assertIsNotEnabled()
        compose.onNodeWithText(scope.workspace).assertDoesNotExist()
        compose.runOnIdle {
            enabled = true
            view = ProjectActionState(binding, review = review(expired = true))
        }
        compose.waitUntil(5_000) { view.review == null }
        compose.runOnIdle {
            view = ProjectActionState(binding.copy(owner = owner.copy(sessionId = "other")), review = review())
        }
        compose.waitUntil(5_000) { view.review == null }
        node("deny").assertDoesNotExist()
        assertTrue(decisions.isEmpty())
        assertEquals(3, dismissals)
        assertEquals(1, reads)
    }

    @Test fun uncertainChoiceHasOnlyReceiptLookupAndWorkerOutcomeIsSeparate() {
        view = ProjectActionState(binding, actionId = actionId, status = ProjectActionStatus.Uncertain)
        install()
        node("status").assertTextContains("Decision unconfirmed", substring = true)
        node("read").assertTextContains("Check project receipt", substring = true).performClick()
        node("once").assertDoesNotExist()
        node("deny").assertDoesNotExist()
        node("choice").assertDoesNotExist()
        node("outcome").assertDoesNotExist()
        val receipt = ProjectActionReceipt(binding, actionId, ConfirmedChoice.Once, ProjectActionExecution.Unknown, executionId)
        compose.runOnIdle { view = view.copy(receipt = receipt, status = null) }
        node("choice").assertTextContains("Hermes recorded Allow once.", substring = true)
        node("outcome").assertTextContains("Worker outcome unconfirmed.", substring = true)
        compose.onNodeWithText(executionId).assertExists()
        compose.runOnIdle { view = view.copy(status = ProjectActionStatus.Uncertain) }
        node("status").assertTextContains("last confirmed receipt", substring = true)
        compose.runOnIdle {
            view = view.copy(status = null, receipt = ProjectActionReceipt(binding, actionId,
                ConfirmedChoice.Once, ProjectActionExecution.Completed, executionId))
        }
        node("outcome").assertTextContains("Worker completed the task.", substring = true)
        compose.runOnIdle { view = view.copy(actionId = "f".repeat(32)) }
        node("read").assertIsNotEnabled()
        node("choice").assertDoesNotExist()
        compose.onNodeWithText(executionId).assertDoesNotExist()
        assertEquals(1, reads)
        assertTrue(decisions.isEmpty())
    }
}
