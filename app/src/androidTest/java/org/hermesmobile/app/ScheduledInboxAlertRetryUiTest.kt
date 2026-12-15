package org.hermesmobile.app

import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.hermesmobile.app.background.ScheduledInboxAlert
import org.hermesmobile.app.background.ScheduledInboxAlertKey
import org.hermesmobile.app.data.AppPreferences
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.data.CanonicalInboxPage
import org.hermesmobile.app.data.CanonicalTranscriptMessage
import org.hermesmobile.app.data.CanonicalTranscriptPage
import org.hermesmobile.app.data.Conversation
import org.hermesmobile.app.data.SessionOrigin
import org.hermesmobile.app.ui.MessengerNoticeRoute
import org.hermesmobile.app.data.HermesDatabase
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.data.OpenedScheduledInboxAlert
import org.hermesmobile.app.data.TranscriptRole
import org.hermesmobile.app.network.GatewayUnavailable
import org.hermesmobile.app.network.ManagementClient
import org.hermesmobile.app.network.ManagementTokens
import org.hermesmobile.app.ui.CanonicalViewerAccess
import org.hermesmobile.app.ui.HermesAppTheme
import org.hermesmobile.app.ui.ScheduledInboxAlertPreview
import org.hermesmobile.app.ui.ScheduledInboxAlertView
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ScheduledInboxAlertRetryUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun transportFailureRetriesTheExactDeliveryWithoutMarkingItReadOrResuming() = exercise(false)

    @Test fun onlyReviewedCurrentNoticeCanSelectTheMatchingSharedThread() = exercise(true)

    private fun exercise(continueToMessages: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, HermesDatabase::class.java).build()
        try {
            val inbox = database.canonicalInbox()
            val target = ManagementTarget("a".repeat(64), "https://fixture.test/dashboard/", "default", "fixture · owner")
            val owner = CanonicalFeedOwner(target, "b".repeat(64), "/fixture/profile", "runtime-fixture", "scheduled-chat", 7)
            val access = CanonicalViewerAccess(target, owner.homeId, 2, ManagementClient(target.url, debugHttp = false),
                ManagementTokens("access-fixture", "refresh-fixture", "fixture", "owner", 4102444800))
            val delivery = "c".repeat(64)
            val receipt = runBlocking {
                val quiet = CanonicalInboxPage("baseline", 0, emptyList())
                val start = checkNotNull(inbox.applyPage(owner, null, null, quiet))
                val baseline = checkNotNull(inbox.applyPage(owner, start, "baseline", quiet))
                val consent = checkNotNull(inbox.subscribe(owner, baseline, null))
                checkNotNull(inbox.applyPage(owner, baseline, "baseline",
                    CanonicalInboxPage("arrival", 1, listOf(delivery)), consent))
                val notice = inbox.pendingAlerts(owner).single()
                assertTrue(inbox.markAlertPosted(owner, notice))
                notice
            }
            val key = checkNotNull(ScheduledInboxAlertKey.parse(receipt.noticeId))
            val intent = Intent(ScheduledInboxAlert.Action).setData(Uri.parse(ScheduledInboxAlert.uri(key)))
            val firstOpen = checkNotNull(ScheduledInboxAlert.read(intent))
            val open = mutableStateOf(firstOpen)
            val text = "Exact scheduled delivery fixture"
            val page = CanonicalTranscriptPage(
                listOf(CanonicalTranscriptMessage(TranscriptRole.Activity, text, false, delivery)), null, false
            )
            val reads = CopyOnWriteArrayList<ScheduledInboxAlertKey>()
            val continuations = AtomicInteger()
            val row = Conversation("fixture-key", target.apiScope, owner.sessionId,
                detailsJson = SessionOrigin.retain("", "cli"))
            val rows = listOf(row.copy(key = "another", remoteId = "neighbor"), row)
            val routes = CopyOnWriteArrayList<MessengerNoticeRoute>()
            val closes = AtomicInteger()

            compose.setContent {
                HermesAppTheme(AppPreferences(chinese = false, pinyin = false, reducedMotion = true)) {
                    ScheduledInboxAlertPreview(
                        open.value,
                        connecting = false,
                        mayPresent = { true },
                        read = { requested ->
                            reads += requested
                            if (reads.size == 1) throw GatewayUnavailable()
                            val notice = checkNotNull(inbox.findAlert(target, owner.homeId, owner.profileId, requested.value))
                            ScheduledInboxAlertView.verify(requested, access, access, OpenedScheduledInboxAlert(owner, notice, page))
                        },
                        viewCurrent = { it.current(target.apiScope, access) },
                        continueConversation = { view ->
                            val verified = checkNotNull(view.selection(target.apiScope, access))
                            routes.add(checkNotNull(MessengerNoticeRoute.prepare(verified, target.apiScope, 4, "", rows)))
                            continuations.incrementAndGet()
                        },
                        close = { closes.incrementAndGet() }
                    )
                }
            }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag("scheduled-inbox-alert-retry").fetchSemanticsNodes().size == 1
            }
            assertEquals(listOf(key), reads.toList())
            compose.onNodeWithText(text).assertDoesNotExist()
            compose.onNodeWithTag("scheduled-inbox-alert-continue").assertDoesNotExist()
            compose.onNodeWithTag("scheduled-inbox-alert-retry").assertIsEnabled().performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().size == 1 }
            compose.onNodeWithText(text).assertIsDisplayed()
            compose.onNodeWithTag("scheduled-inbox-alert-continue").assertIsEnabled()
            compose.onNodeWithTag("scheduled-inbox-alert-retry").assertDoesNotExist()
            assertEquals(listOf(key, key), reads.toList())

            // A new tap of the same notification starts its own lookup while the first preview is open.
            compose.runOnIdle { open.value = checkNotNull(ScheduledInboxAlert.read(intent)) }
            compose.waitUntil(5_000) { reads.size == 3 && compose.onAllNodesWithText(text).fetchSemanticsNodes().size == 1 }
            assertEquals(listOf(key, key, key), reads.toList())
            assertEquals(0, continuations.get())
            assertTrue(routes.isEmpty())
            if (continueToMessages) {
                compose.onNodeWithTag("scheduled-inbox-alert-continue").performClick()
                compose.waitUntil(5_000) { routes.size == 1 }
                val route = routes.single()
                assertEquals(1, continuations.get())
                assertEquals(owner.sessionId, route.selection.sessionId)
                assertEquals(row.key, route.key)
                assertTrue(route.current(target.apiScope, 4, route.selection, "", rows))
                assertFalse(route.current(target.apiScope, 4, route.selection.copy(contextGeneration = 3), "", rows))
                assertEquals(3, reads.size)
            }
            assertEquals(0, closes.get())
            runBlocking {
                assertFalse(checkNotNull(inbox.find(owner, delivery)).seen)
                assertFalse(checkNotNull(inbox.findAlert(target, owner.homeId, owner.profileId, key.value)).seen)
            }
        } finally {
            database.close()
        }
    }
}
