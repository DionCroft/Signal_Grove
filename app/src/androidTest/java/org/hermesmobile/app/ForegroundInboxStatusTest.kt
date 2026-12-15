package org.hermesmobile.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.hermesmobile.app.data.AppPreferences
import org.hermesmobile.app.ui.*
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ForegroundInboxStatusTest {
    @get:Rule val compose = createComposeRule()

    @Test fun partialPassKeepsLastSuccessAndRecompositionDoesNotTriggerAnotherRefresh() {
        val view = mutableStateOf<ForegroundInboxUi?>(null)
        val prefs = AppPreferences(chinese = true, pinyin = true, reducedMotion = true)
        var checks = 0
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                HermesAppTheme(prefs) {
                    Box(Modifier.widthIn(max = 320.dp)) { ForegroundInboxStatus(view.value) }
                }
            }
        }
        val refresh = compose.onNodeWithTag("inbox-catch-up-refresh")
        val checked = compose.onNodeWithTag("inbox-last-check")
        compose.onNodeWithTag("inbox-catch-up").assertDoesNotExist()
        compose.runOnIdle {
            view.value = ForegroundInboxUi(ScheduledInboxWords.MonitorInactive, null) { checks++ }
        }
        checked.assertDoesNotExist()
        refresh.assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(1, checks)
            view.value = ForegroundInboxUi(ScheduledInboxWords.MonitorChecking, null, null)
        }
        refresh.assertDoesNotExist()
        compose.runOnIdle {
            view.value = ForegroundInboxUi(InboxCatchUpWords.Partial, 1_700_000_000_000L) { checks++ }
        }
        compose.onNodeWithText(InboxCatchUpWords.Partial.localized(prefs)).assertIsDisplayed()
        checked.assertTextContains(InboxCatchUpWords.Checked.localized(prefs), substring = true)
        refresh.assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1, checks)
            view.value = null
        }
        checked.assertDoesNotExist()
        refresh.assertDoesNotExist()
    }
}
