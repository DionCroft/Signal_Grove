package org.hermesmobile.app

import org.hermesmobile.app.background.ScheduledInboxAlert
import org.hermesmobile.app.background.ScheduledInboxAlertKey
import org.junit.Assert.*
import org.junit.Test

class ScheduledInboxAlertTest {
    private val opaque = "0123456789abcdef".repeat(4)
    private val key = checkNotNull(ScheduledInboxAlertKey.parse(opaque))
    private val action = ScheduledInboxAlert.Action
    private val prefix = "signal-grove-inbox://delivery/"

    @Test fun theKeyAndLinkRequireTheExactCanonicalEncoding() {
        val encoded = ScheduledInboxAlert.uri(key)
        assertEquals(prefix + opaque, encoded)
        assertEquals(key, ScheduledInboxAlert.read(action, encoded))
        assertFalse(key.toString().contains(opaque))
        assertNull(ScheduledInboxAlert.read(null, encoded))
        assertNull(ScheduledInboxAlert.read("android.intent.action.VIEW", encoded))
        assertNull(ScheduledInboxAlert.read(action, null))
        for (malformed in listOf(
            "",
            opaque.dropLast(1),
            opaque + "0",
            opaque.uppercase(),
            opaque.dropLast(1) + "\uD800",
            opaque.dropLast(1) + "\u0000"
        )) {
            assertNull(ScheduledInboxAlertKey.parse(malformed))
            assertNull(ScheduledInboxAlert.read(action, prefix + malformed))
        }
    }

    @Test fun alternateOriginsPathsAndEncodedFormsAreRejected() {
        for (malformed in listOf(
            "https://delivery/$opaque",
            "SIGNAL-GROVE-INBOX://delivery/$opaque",
            "signal-grove-inbox://DELIVERY/$opaque",
            "signal-grove-inbox://review/$opaque",
            "signal-grove-inbox://delivery.evil.invalid/$opaque",
            "signal-grove-inbox://owner@delivery/$opaque",
            "signal-grove-inbox://delivery:443/$opaque",
            "signal-grove-inbox://delivery\\/$opaque",
            "$prefix/$opaque",
            "$prefix../$opaque",
            "$prefix%30" + opaque.drop(1),
            "$prefix%2F" + opaque.drop(1),
            "$prefix$opaque/",
            "$prefix$opaque?",
            "$prefix$opaque?profile=other",
            "$prefix$opaque#"
        )) {
            assertNull(ScheduledInboxAlert.read(action, malformed))
        }
    }

    @Test fun fullTagsAndDataUrisRemainDistinctEvenForJavaHashCollisions() {
        val left = checkNotNull(ScheduledInboxAlertKey.parse(
            "11bd05afb9147000000000000000000000000000000000000000000000000000"
        ))
        val right = checkNotNull(ScheduledInboxAlertKey.parse(
            "11f8b3e7c3fd4000000000000000000000000000000000000000000000000000"
        ))
        assertEquals(left.value.hashCode(), right.value.hashCode())
        assertNotEquals(left.notificationTag, right.notificationTag)
        assertNotEquals(ScheduledInboxAlert.uri(left), ScheduledInboxAlert.uri(right))
        val retry = checkNotNull(ScheduledInboxAlert.read(action, ScheduledInboxAlert.uri(left)))
        assertEquals(left.notificationTag, retry.notificationTag)
        assertEquals(ScheduledInboxAlert.uri(left), ScheduledInboxAlert.uri(retry))
    }
}
