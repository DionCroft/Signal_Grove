package org.hermesmobile.app

import android.provider.Settings
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.hermesmobile.app.background.BackgroundChecks
import org.hermesmobile.app.ui.AlertAccessWords
import org.hermesmobile.app.ui.AlertDeliveryAccess
import org.hermesmobile.app.ui.Words
import org.hermesmobile.app.ui.rememberAlertDeliveryAccess
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class AlertDeliveryAccessUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun returningFromAndroidSettingsRefreshesDeliveryState() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        var expected = AlertDeliveryAccess.Ready
        compose.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                val access by rememberAlertDeliveryAccess { expected }
                Text(access.monitorLabel(Words.ApprovalMonitorActive, Words.ApprovalMonitorInactive, true).en)
            }
        }
        compose.onNodeWithText(Words.ApprovalMonitorActive.en).assertExists()
        fun returningWith(access: AlertDeliveryAccess) = compose.runOnIdle {
            owner.lifecycle.currentState = Lifecycle.State.CREATED
            expected = access
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
        }
        returningWith(AlertDeliveryAccess.AppBlocked)
        compose.onNodeWithText(Words.PermissionNeeded.en).assertExists()
        returningWith(AlertDeliveryAccess.ChannelBlocked)
        compose.onNodeWithText(AlertAccessWords.ChannelBlocked.en).assertExists()
        returningWith(AlertDeliveryAccess.Ready)
        compose.onNodeWithText(Words.ApprovalMonitorActive.en).assertExists()
        compose.onNodeWithText(AlertAccessWords.ChannelBlocked.en).assertDoesNotExist()
        compose.onNodeWithText(Words.PermissionNeeded.en).assertDoesNotExist()
    }

    @Test fun repairActionTargetsTheAffectedChannelOnlyWhenBlocked() {
        val packageName = "org.example.fixture"
        val blocked = AlertDeliveryAccess.ChannelBlocked.settings(packageName)
        assertEquals(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, blocked.action)
        assertEquals(BackgroundChecks.CHANNEL, blocked.getStringExtra(Settings.EXTRA_CHANNEL_ID))
        assertEquals(packageName, blocked.getStringExtra(Settings.EXTRA_APP_PACKAGE))
        for (access in listOf(AlertDeliveryAccess.Ready, AlertDeliveryAccess.AppBlocked)) {
            val settings = access.settings(packageName)
            assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, settings.action)
            assertFalse(settings.hasExtra(Settings.EXTRA_CHANNEL_ID))
            assertEquals(packageName, settings.getStringExtra(Settings.EXTRA_APP_PACKAGE))
        }
    }
}
