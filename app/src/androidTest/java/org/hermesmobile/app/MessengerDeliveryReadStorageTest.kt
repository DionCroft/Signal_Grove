package org.hermesmobile.app

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.hermesmobile.app.data.*
import org.junit.Assert.*
import org.junit.Test

class MessengerDeliveryReadStorageTest {
    @Test fun readOnAnotherDeviceSkipsNewAlertsAndWithdrawsOnlyTheMatchingOlderAlert() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext, HermesDatabase::class.java
        ).build()
        try {
            val owner = CanonicalFeedOwner(
                ManagementTarget("a".repeat(64), "https://fixture.invalid/", "default", "fixture"),
                "b".repeat(64), "/fixture/home", "runtime", "chat", 7
            )
            val first = "1".repeat(64)
            val second = "2".repeat(64)
            val third = "3".repeat(64)
            val store = db.canonicalInbox()
            val quiet = CanonicalInboxPage("initial", 0, emptyList())
            val initial = checkNotNull(store.applyPage(owner, null, null, quiet))
            val baseline = checkNotNull(store.applyPage(owner, initial, "initial", quiet))
            val consent = checkNotNull(store.subscribe(owner, baseline, null))
            val page = CanonicalInboxPage("current", 3, listOf(first, second, third), readIds = setOf(first))
            val latest = checkNotNull(store.applyPage(owner, baseline, "initial", page, consent))
            val alerts = store.pendingAlerts(owner)
            assertEquals(listOf(second, third), alerts.map { it.deliveryId })
            assertEquals(2, store.unreadCount(owner).first())
            assertTrue(checkNotNull(store.find(owner, first)).seen)
            assertNull(store.acknowledgeConfirmedReads(owner, baseline, consent, setOf(second)))
            assertNull(store.acknowledgeConfirmedReads(owner.copy(authorityEpoch = 6), latest, consent, setOf(second)))
            assertNull(store.acknowledgeConfirmedReads(owner.copy(sessionId = "other"), latest, consent, setOf(second)))
            assertEquals(2, store.unreadCount(owner).first())
            repeat(2) {
                val retracted = store.acknowledgeConfirmedReads(owner, latest, consent, setOf(second))
                assertEquals(listOf(alerts.first().noticeId), retracted)
            }
            assertEquals(1, store.unreadCount(owner).first())
            assertEquals(third, store.pendingAlerts(owner).single().deliveryId)
        } finally {
            db.close()
        }
    }
}
