package org.hermesmobile.app

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Process
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.hermesmobile.app.background.ScheduledInboxAlert
import org.hermesmobile.app.background.ScheduledInboxAlertKey
import org.hermesmobile.app.background.ScheduledInboxAlertOpen
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.ManagementClient
import org.hermesmobile.app.network.ManagementTokens
import org.hermesmobile.app.ui.CanonicalViewerAccess
import org.hermesmobile.app.ui.HermesAppTheme
import org.hermesmobile.app.ui.ScheduledInboxAlertPreview
import org.hermesmobile.app.ui.ScheduledInboxAlertView
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** In CI, close and reopen a private fixture DB. A driven seed/verify pair also requires a new process. */
class MainMessengerPendingNotificationTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val owner = CanonicalFeedOwner(
        ManagementTarget("a".repeat(64), "https://fixture.invalid/", "default", "fixture · owner"),
        "b".repeat(64), "/fixture/default", "runtime", "same-chat", 1
    )
    private val other = owner.copy(target = owner.target.copy(profile = "other"), profileId = "/fixture/other")
    private val unrelated = owner.copy(sessionId = "unrelated")
    private val delivery = "c".repeat(64)

    @Test fun restoredNoticeNeedsFreshProfileMatchOnEveryTap() {
        val args = InstrumentationRegistry.getArguments()
        val split = listOf("pendingProfileFixture", "pendingProfilePhase", "pendingProfileRun").any(args::containsKey)
        val phase = if (split) {
            check(args.getString("pendingProfileFixture") == "true" && BuildConfig.DEBUG &&
                context.packageName == "org.hermesmobile.app.debug" && Build.HARDWARE in setOf("ranchu", "goldfish") &&
                Build.VERSION.SDK_INT in setOf(26, 37))
            checkNotNull(args.getString("pendingProfilePhase")).also { require(it == "seed" || it == "verify") }
        } else "local"
        val run = if (split) checkNotNull(args.getString("pendingProfileRun")).also {
            require(it.matches(Regex("[0-9a-f]{32}")))
        } else UUID.randomUUID().toString()
        val name = "sg-pending-profile-" + run
        val handoff = File(context.noBackupFilesDir, name)
        fun database() = Room.databaseBuilder(context, HermesDatabase::class.java, name).build()
        if (phase != "verify") {
            check(!context.getDatabasePath(name).exists() && handoff.createNewFile())
            val db = database()
            try {
                val notices = runBlocking {
                    listOf(owner, other, unrelated).map { enroll(db.canonicalInbox(), it) }
                }
                check(notices.distinct().size == 3)
                // The only app state handed across processes is the opaque notification routing data.
                handoff.writeText((listOf(Process.myPid().toString()) + notices).joinToString("\n"))
            } finally {
                db.close()
            }
            if (phase == "seed") return
        }

        check(handoff.isFile && handoff.length() in 1L..256L && context.getDatabasePath(name).isFile)
        val saved = handoff.readLines()
        check(saved.size == 4)
        if (phase == "verify") check(saved.first().toInt() != Process.myPid())
        val keys = saved.drop(1).map { checkNotNull(ScheduledInboxAlertKey.parse(it)) }
        val reopened = database()
        try {
            exercise(reopened.canonicalInbox(), keys)
        } finally {
            reopened.close()
            context.deleteDatabase(name)
            handoff.delete()
        }
    }

    private suspend fun enroll(dao: CanonicalInboxDao, scope: CanonicalFeedOwner): String {
        val quiet = CanonicalInboxPage("start", 0, emptyList())
        val first = checkNotNull(dao.applyPage(scope, null, null, quiet))
        val baseline = checkNotNull(dao.applyPage(scope, first, "start", quiet))
        val consent = checkNotNull(dao.subscribe(scope, baseline, null))
        val arrival = CanonicalInboxPage("arrival", 1, listOf(delivery))
        checkNotNull(dao.applyPage(scope, baseline, "start", arrival, consent))
        val notice = dao.pendingAlerts(scope).single()
        check(dao.markAlertPosted(scope, notice))
        return notice.noticeId
    }

    private fun exercise(dao: CanonicalInboxDao, keys: List<ScheduledInboxAlertKey>) {
        val original = keys.first()
        fun tap() = checkNotNull(ScheduledInboxAlert.read(
            Intent(ScheduledInboxAlert.Action).setData(Uri.parse(ScheduledInboxAlert.uri(original)))
        ))
        fun access(scope: CanonicalFeedOwner, generation: Long) = CanonicalViewerAccess(
            scope.target, scope.homeId, generation, ManagementClient(scope.target.url, debugHttp = false),
            ManagementTokens("fixture", "fixture", "fixture", "owner", 4102444800L)
        )
        val restored = mutableStateOf<ScheduledInboxAlertOpen?>(tap())
        val current = mutableStateOf(access(other, 1))
        val lookups = CopyOnWriteArrayList<ScheduledInboxAlertKey>()
        val matched = CopyOnWriteArrayList<CanonicalFeedOwner>()
        val resumed = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val text = "Original profile fixture"
        compose.setContent {
            HermesAppTheme(AppPreferences(chinese = false, pinyin = false, reducedMotion = true)) {
                restored.value?.let { open ->
                    ScheduledInboxAlertPreview(open, connecting = false, mayPresent = { true },
                        read = { key ->
                            val requested = current.value
                            val scope = if (requested.target == owner.target) owner else other
                            lookups += key
                            val notice = dao.findAlert(requested.target, requested.home, scope.profileId, key.value)
                                ?: throw CanonicalReviewChanged()
                            matched += scope
                            check(scope == owner && notice.deliveryId == delivery && notice.posted && !notice.seen)
                            if (started.complete(Unit)) release.await()
                            val page = CanonicalTranscriptPage(listOf(
                                CanonicalTranscriptMessage(TranscriptRole.Activity, text, false, delivery)
                            ), null, false)
                            ScheduledInboxAlertView.verify(key, requested, current.value,
                                OpenedScheduledInboxAlert(scope, notice, page))
                        },
                        viewCurrent = { it.current(current.value.target.apiScope, current.value) },
                        continueConversation = { resumed.incrementAndGet() },
                        close = { restored.value = null }
                    )
                }
            }
        }
        fun unavailable(count: Int) {
            compose.waitUntil(10_000) {
                lookups.size == count &&
                    compose.onAllNodesWithTag("scheduled-inbox-alert-unavailable").fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithText(text).assertDoesNotExist()
            compose.onNodeWithTag("scheduled-inbox-alert-continue").assertDoesNotExist()
            compose.onNodeWithTag("scheduled-inbox-alert-retry").assertDoesNotExist()
        }
        fun retap() = compose.runOnIdle { restored.value = tap() }
        fun close() {
            compose.onNodeWithText("Close").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("scheduled-inbox-alert").fetchSemanticsNodes().isEmpty() }
        }

        // Same API, actor, home, session and delivery ID. The changed profile must never substitute its row.
        unavailable(1)
        retap()
        unavailable(2)
        assertTrue(matched.isEmpty())
        assertFalse(started.isCompleted)
        close()
        compose.runOnIdle { current.value = access(owner, 2) }
        retap()
        compose.waitUntil(10_000) { started.isCompleted }
        // A delayed result must be discarded even if the user switches away and back to the original profile.
        compose.runOnIdle { current.value = access(other, 3) }
        compose.runOnIdle { current.value = access(owner, 4) }
        release.complete(Unit)
        unavailable(3)

        retap()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("scheduled-inbox-alert-continue").assertIsEnabled()
        compose.runOnIdle { current.value = access(other, 5) }
        unavailable(4)
        close()
        assertEquals(List(4) { original }, lookups.toList())
        assertEquals(listOf(owner, owner), matched.toList())
        assertEquals(0, resumed.get())
        runBlocking {
            for ((scope, key) in listOf(owner, other, unrelated).zip(keys)) {
                val row = checkNotNull(dao.findAlert(scope.target, scope.homeId, scope.profileId, key.value))
                assertTrue(row.posted && !row.seen)
                assertFalse(checkNotNull(dao.find(scope, delivery)).seen)
            }
            assertNull(dao.findAlert(other.target, owner.homeId, owner.profileId, original.value))
            assertNull(dao.findAlert(owner.target, owner.homeId, other.profileId, original.value))
        }
    }
}
