package org.hermesmobile.app

import android.app.NotificationManager
import org.hermesmobile.app.data.AppPreferences
import org.hermesmobile.app.ui.AlertAccessWords
import org.hermesmobile.app.ui.AlertDeliveryAccess
import org.hermesmobile.app.ui.ScheduledInboxWords
import org.hermesmobile.app.ui.Words
import org.junit.Assert.*
import org.junit.Test

class AlertDeliveryAccessTest {
    private val optedIn = AppPreferences(demo = false, notifications = true)

    @Test fun noChannelYetIsDifferentFromAndroidBlockingTheChannel() {
        assertEquals(AlertDeliveryAccess.Ready, AlertDeliveryAccess.resolve(true, null))
        assertEquals(AlertDeliveryAccess.Ready, AlertDeliveryAccess.resolve(true, NotificationManager.IMPORTANCE_LOW))
        assertEquals(AlertDeliveryAccess.ChannelBlocked,
            AlertDeliveryAccess.resolve(true, NotificationManager.IMPORTANCE_NONE))
        assertEquals(AlertDeliveryAccess.AppBlocked,
            AlertDeliveryAccess.resolve(false, NotificationManager.IMPORTANCE_NONE))
        assertEquals(AlertDeliveryAccess.AppBlocked, AlertDeliveryAccess.resolve(false, null))
    }

    @Test fun aStoppedMonitorRequiresConsentAndDeliveryAccessButStopAlwaysWorks() {
        for (access in AlertDeliveryAccess.entries) {
            assertEquals(access == AlertDeliveryAccess.Ready, access.canToggle(false, optedIn))
            assertFalse(access.canToggle(false, optedIn.copy(notifications = false)))
            assertFalse(access.canToggle(false, optedIn.copy(demo = true)))
            assertTrue(access.canToggle(true, optedIn))
            assertTrue(access.canToggle(true, optedIn.copy(notifications = false)))
        }
    }

    @Test fun accessRecoveryCannotStartAMonitorOrMaskASeparateSignInProblem() {
        for ((active, stopped) in listOf(
            Words.ApprovalMonitorActive to Words.ApprovalMonitorInactive,
            ScheduledInboxWords.MonitorActive to ScheduledInboxWords.MonitorInactive
        )) {
            assertEquals(AlertAccessWords.ChannelBlocked,
                AlertDeliveryAccess.ChannelBlocked.monitorLabel(active, stopped, true))
            assertEquals(Words.PermissionNeeded,
                AlertDeliveryAccess.AppBlocked.monitorLabel(active, stopped, true))
            assertEquals(Words.ManagementExpired,
                AlertDeliveryAccess.ChannelBlocked.monitorLabel(Words.ManagementExpired, stopped, true))
            assertEquals(active, AlertDeliveryAccess.Ready.monitorLabel(active, stopped, true))
            assertEquals(stopped, AlertDeliveryAccess.Ready.monitorLabel(Words.PermissionNeeded, stopped, true))
            assertEquals(AlertAccessWords.Off, AlertDeliveryAccess.Ready.monitorLabel(active, stopped, false))
        }
    }
}
