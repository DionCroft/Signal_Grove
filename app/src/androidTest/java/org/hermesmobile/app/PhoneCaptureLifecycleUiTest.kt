package org.hermesmobile.app

import android.content.Intent
import android.os.SystemClock
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.hermesmobile.app.data.CaptureSource
import org.hermesmobile.app.data.PhoneCapture
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class PhoneCaptureLifecycleUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun cancelEditAndDeleteThenManageTheSameCaptureWithoutAModel() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as HermesApplication
        val captures = app.database.phoneCaptures()
        val note = PhoneCapture(UUID.randomUUID().toString(), "Original calibration note",
            CaptureSource.NOTE.name, System.currentTimeMillis())
        val editedText = "Calibrate the offline fixture before noon"
        runBlocking { captures.save(note) }
        instrumentation.runOnMainSync {
            app.startActivity(LocalAiActivity.captureIntent(app, note.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        try {
            await("capture-content")
            assertNull(app.localAi.state.value.loaded)
            clickDetail("capture-edit")
            compose.onNodeWithTag("capture-note").performTextReplacement("Discard this local draft")
            compose.onNodeWithTag("capture-cancel-edit").performClick()
            compose.onNodeWithTag("capture-content").assertTextEquals(note.content)

            clickDetail("capture-edit")
            compose.onNodeWithTag("capture-note").performTextReplacement(editedText)
            compose.onNodeWithTag("capture-save-note").performClick()
            await("capture-content")
            compose.onNodeWithTag("capture-content").assertTextEquals(editedText)
            assertEquals(editedText, runBlocking { captures.observe(note.id).first() }?.content)

            clickDetail("capture-archive-action")
            awaitText("capture-archive-action", "Move back to captures")
            compose.onNodeWithTag("capture-back-to-inbox").performClick()
            await("capture-list")
            val search = compose.onNodeWithTag("capture-search")
            // Android 8 can deliver the initial keyboard after a fast synthetic Search.
            // Observe it first so a "hidden" sample cannot be from before it opened.
            search.performClick().assertIsFocused()
            compose.waitUntil(8_000) { focusedDialogViewport(requireKeyboard = false)?.keyboardVisible == true }
            search.performTextInput(editedText)
            search.performImeAction()
            closeDialogKeyboard()
            // The lazy list must scroll against the restored dialog viewport.
            compose.waitUntil(8_000) { focusedDialogViewport(requireKeyboard = false)?.keyboardVisible == false }
            assertTrue(runBlocking { captures.search(editedText).first().isEmpty() })
            val list = compose.onNodeWithTag("capture-list")
            list.performScrollToNode(hasText("No captures match your search.", substring = true))
            compose.onNodeWithText("No captures match your search.", substring = true).assertIsDisplayed()
            list.performScrollToIndex(0)
            compose.onNodeWithTag("capture-toggle-archive").performScrollTo().performClick()
            val rowTag = "capture-open-" + note.id
            compose.waitUntil(15_000) {
                val keyIndex = compose.onAllNodesWithTag("capture-list").fetchSemanticsNodes()
                    .singleOrNull()?.config?.getOrNull(SemanticsProperties.IndexForKey)
                (keyIndex?.invoke(note.id) ?: -1) >= 0
            }
            // The archive replaces the lazy-list rows. Position the note against the
            // new viewport, after any late keyboard and inset changes have settled.
            fun positionArchivedNote() {
                closeDialogKeyboard()
                var last: FocusedDialogViewport? = null
                var since = SystemClock.uptimeMillis()
                compose.waitUntil(8_000) {
                    val current = focusedDialogViewport(requireKeyboard = false)
                    if (current == null || current.keyboardVisible || current != last) {
                        last = current
                        since = SystemClock.uptimeMillis()
                        false
                    } else SystemClock.uptimeMillis() - since >= 250
                }
                list.performScrollToKey(note.id)
                await(rowTag)
                compose.onNodeWithTag(rowTag).performScrollTo()
            }
            positionArchivedNote()
            val archived = compose.onNodeWithTag(rowTag)
            // The search keyboard can reappear as the archive list is remeasured.
            // A displayed sample alone can be transient. Require the entire target above
            // the real keyboard boundary and a settled viewport before the single click.
            data class Frame(val viewport: FocusedDialogViewport, val list: Rect, val button: Rect)
            fun observe(): Frame? {
                val viewport = focusedDialogViewport(requireKeyboard = false) ?: return null
                if (!archived.isDisplayed()) return null
                val container = compose.onAllNodesWithTag("capture-list").fetchSemanticsNodes().singleOrNull()
                    ?: return null
                val index = container.config.getOrNull(SemanticsProperties.IndexForKey) ?: return null
                if (index(note.id) < 0) return null
                val row = compose.onAllNodesWithTag(rowTag).fetchSemanticsNodes().singleOrNull() ?: return null
                val bounds = row.boundsInWindow
                val area = container.boundsInWindow
                if (bounds.isEmpty || bounds.left < area.left || bounds.top < area.top ||
                    bounds.right > area.right || bounds.bottom > area.bottom ||
                    bounds.left + viewport.screenOffsetX < viewport.visible.left ||
                    bounds.top + viewport.screenOffsetY < viewport.visible.top ||
                    bounds.right + viewport.screenOffsetX > viewport.visible.right ||
                    bounds.bottom + viewport.screenOffsetY > viewport.visible.bottom) return null
                return Frame(viewport, area, bounds)
            }
            var previous: Frame? = null
            var stableAt = SystemClock.uptimeMillis()
            // A late resize can hide the target after scroll-to-key. Reposition
            // once if needed. Never repeat the action or accept a clipped row.
            var repositioned = false
            val deadline = stableAt + 16_000
            compose.waitUntil(16_000) {
                val current = observe()
                val now = SystemClock.uptimeMillis()
                if (current == null && !repositioned) {
                    repositioned = true
                    positionArchivedNote()
                    previous = null
                    stableAt = SystemClock.uptimeMillis()
                    false
                } else if (current == null || current != previous) {
                    previous = current
                    stableAt = now
                    false
                } else if (now - stableAt < 250) false
                else if (observe() != current) {
                    previous = null
                    false
                } else SystemClock.uptimeMillis() < deadline
            }
            archived.assertIsDisplayed().assertIsEnabled().assertHasClickAction()
                .performSemanticsAction(SemanticsActions.OnClick) {
                    assertTrue("Archived capture row accepted the click action", it())
                }
            await("capture-content")
            compose.onNodeWithTag("capture-content").assertTextEquals(editedText)

            clickDetail("capture-archive-action")
            awaitText("capture-archive-action", "Archive capture")
            clickDetail("capture-delete")
            await("capture-delete-content")
            compose.onNodeWithTag("capture-delete-content").assertTextEquals(editedText)
            compose.onNodeWithTag("capture-cancel-delete").performClick()
            compose.onNodeWithTag("capture-content").assertTextEquals(editedText)
            assertNotNull(runBlocking { captures.observe(note.id).first() })

            clickDetail("capture-delete")
            compose.onNodeWithTag("capture-confirm-delete").performClick()
            await("capture-list")
            assertNull(runBlocking { captures.observe(note.id).first() })
            assertNull(app.localAi.state.value.loaded)
        } finally {
            instrumentation.runOnMainSync {
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<LocalAiActivity>().forEach { it.finish() }
            }
            runBlocking { captures.observe(note.id).first()?.let { captures.delete(it) } }
        }
    }

    private fun await(tag: String) =
        compose.waitUntil(15_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1 }

    private fun clickDetail(tag: String) = compose.onNodeWithTag(tag).performScrollTo().performClick()

    private fun awaitText(tag: String, text: String) = compose.waitUntil(15_000) {
        compose.onAllNodes(hasTestTag(tag) and hasText(text, substring = true)).fetchSemanticsNodes().size == 1
    }
}
