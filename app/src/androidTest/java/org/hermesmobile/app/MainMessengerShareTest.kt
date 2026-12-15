package org.hermesmobile.app

import android.content.ClipData
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.hermesmobile.app.ui.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.hermesmobile.app.data.StoredManagementLogin
import org.hermesmobile.app.network.ManagementIdentity
import org.hermesmobile.app.network.ManagementTokens
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Exercise the real chooser alias in the main app, with synthetic payloads and a read-only fixture. */
class MainMessengerShareTest {
    @get:Rule(order = 0) val credentials = CredentialFixtureRule()
    @get:Rule(order = 1) val updates = UpdateFixtureRule()
    @get:Rule(order = 2) val compose = createAndroidComposeRule<MainActivity>()
    private val vm get() = ViewModelProvider(compose.activity)[HermesViewModel::class.java]
    private val link = "https://example.invalid/review"
    private val appId get() = compose.activity.packageName

    private fun text() = Intent(Intent.ACTION_SEND)
        .setComponent(ComponentName(appId, MESSENGER_SHARE_ALIAS))
        .setType("text/plain").putExtra(Intent.EXTRA_TEXT, link)

    private fun launch(value: Intent) {
        compose.runOnUiThread { compose.activity.startActivity(value.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    private fun ready(tag: String): SemanticsNodeInteraction {
        val target = hasTestTag(tag) and isEnabled()
        compose.waitUntil(15_000) {
            compose.onAllNodes(target).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
        return compose.onNode(target)
    }

    @Suppress("DEPRECATION")
    @Test fun separateChooserTargetPreservesClassicPhotosAndLocalWriting() {
        val context = compose.activity
        fun targets(action: String, type: String) =
            context.packageManager.queryIntentActivities(Intent(action).setType(type).setPackage(appId),
                PackageManager.MATCH_DEFAULT_ONLY).map { it.activityInfo.name }
        for (action in listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) {
            for (type in listOf("application/pdf", "application/json", "text/markdown", "image/png",
                "video/mp4", "audio/mp4", "application/vnd.openxmlformats-officedocument.wordprocessingml.document")) {
                assertEquals("$action $type", 1, targets(action, type).count { it == MESSENGER_SHARE_ALIAS })
            }
            assertTrue(MainActivity::class.java.name in targets(action, "image/jpeg"))
        }
        val textTargets = targets(Intent.ACTION_SEND, "text/plain")
        assertTrue(PhoneTextReceiveActivity::class.java.name in textTargets)
        assertTrue(MESSENGER_SHARE_ALIAS in textTargets)
        assertFalse(MESSENGER_SHARE_ALIAS in targets(Intent.ACTION_PROCESS_TEXT, "text/plain"))
        assertFalse(MESSENGER_SHARE_ALIAS in targets(Intent.ACTION_SEND, "application/zip"))
    }

    @Test fun aliasesCannotReplayHistoryReadOwnUrisOrUseMissingGrants() {
        val context = compose.activity
        val candidate = checkNotNull(mainMessengerShare(context, text()))
        assertEquals(link, candidate.text)
        assertNull(candidate.destination)
        assertFalse(candidate.toString().contains(link))
        assertNull(mainMessengerShare(context, text().setClass(context, MainActivity::class.java)))
        assertNull(mainMessengerShare(context, text().addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)))
        assertNull(mainMessengerShare(context, text().putExtra(Intent.EXTRA_TEXT, "a".repeat(16_385))))
        val one = Uri.parse("content://org.example.source/files/one")
        val two = Uri.withAppendedPath(one, "two")
        val files = text().setType("application/pdf").putExtra(Intent.EXTRA_STREAM, one)
        assertNull(mainMessengerShare(context, files))
        files.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertNull(mainMessengerShare(context, files.apply { clipData = ClipData.newRawUri("wrong", two) }))
        assertNull(mainMessengerShare(context, text().setType("image/png").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .putExtra(Intent.EXTRA_STREAM, Uri.parse("content://$appId.camera/private"))))
        val multi = Intent(Intent.ACTION_SEND_MULTIPLE).setType("video/mp4")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(one, two))
        assertEquals(listOf(one, two), checkNotNull(messengerShare(multi, appId)).files)
    }

    @Test fun mixedStreamListRequiresReadAccessForEveryItemBeforeChoosingAChat() {
        val photo = Uri.parse("content://org.example.source/files/photo")
        val doc = Uri.parse("content://org.example.source/files/report")
        val mixed = Intent(Intent.ACTION_SEND_MULTIPLE)
            .setComponent(ComponentName(appId, MESSENGER_SHARE_ALIAS))
            .setType("*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(photo, doc))
        val granted = mutableSetOf(photo)
        val context = object : ContextWrapper(compose.activity) {
            override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, modeFlags: Int) =
                if (uri in granted && modeFlags == Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        }
        assertNull(mainMessengerShare(context, mixed))
        granted.add(doc)
        val candidate = checkNotNull(mainMessengerShare(context, mixed))
        assertEquals(listOf(photo, doc), candidate.files)
        assertTrue(candidate.pictures.isEmpty())
        assertNull(candidate.destination)
        assertFalse(candidate.fromPicker)
    }

    private fun login(
        scope: String = "scope", profile: String = "first", actor: String = "user-one", provider: String = "owner",
        loginId: String = "original", revision: Long = 4L, token: String = "first"
    ) = StoredManagementLogin(scope, revision, buildJsonObject {
        put("profile", profile)
        put("url", "https://fixture.invalid")
        put("native_login_id", loginId)
        put("tokens", ManagementTokens("synthetic-$token", "renewal-$token", provider, actor, 4_000_000_000L).json())
    })

    private fun bound(stored: StoredManagementLogin = login()): ShareProfile {
        val state = ManagementState(apiScope = stored.scope, url = stored.url, signedIn = true, profile = stored.profile,
            identity = ManagementIdentity(stored.tokens.userId, "Fixture", stored.tokens.provider))
        return checkNotNull(ShareProfile.from(stored.scope, state, stored))
    }

    @Test fun anotherProfileOrApiAccountCannotInheritAPendingShare() {
        val owner = bound()
        val intake = MainShareIntake()
        intake.offer(compose.activity, text()) { owner }
        val first = checkNotNull(intake.offer)
        intake.offer(compose.activity, text().putExtra(Intent.EXTRA_TEXT, "different")) { owner }
        assertSame(first, intake.offer)
        assertTrue(intake.conflict)
        assertFalse(first.matches(bound(login(profile = "second"))))
        assertFalse(first.matches(bound(login(scope = "other"))))
        assertFalse(first.matches(ShareProfile.from("scope", ManagementState(apiScope = "scope"), null)))
        val inbox = MessengerOutgoingInbox()
        inbox.offerExternal(first, owner)
        inbox.bind("scope", "chosen-chat", owner)
        assertSame(checkNotNull(first.share), inbox.pending)
        inbox.bind("scope", "chosen-chat", bound(login(profile = "second")))
        assertNull(inbox.pending)
        inbox.offerExternal(first, owner)
        inbox.bind("other", "chosen-chat", owner)
        assertNull(inbox.pending)
    }

    @Test fun returningToTheOriginalProfileDoesNotReviveAnOutstandingCameraOrFileGrant() {
        val owner = bound()
        val replacement = bound(login(loginId = "another-login"))
        val dest = OutgoingDestination(owner.scope, "same-thread", null, "")
        for (source in OutgoingSource.entries) {
            val inbox = MessengerOutgoingInbox()
            val launch = OutgoingSelection(source, dest, null, false, owner)
            inbox.selection = launch
            assertTrue(launch.reconcile(dest.scope, dest.thread, bound(login(token = "renewed"))))
            inbox.bind(dest.scope, dest.thread, replacement)
            assertSame(launch, inbox.selection)
            inbox.bind(dest.scope, dest.thread, owner)
            assertFalse(launch.reconcile(dest.scope, dest.thread, owner))
            assertNull(inbox.pending)
        }
    }

    @Test fun replacingAnAccountDropsAReturnedCameraFileEvenWithTheComposerClosed() {
        val owner = bound()
        val dest = OutgoingDestination(owner.scope, "same-thread", null, "")
        val inbox = MessengerOutgoingInbox()
        val camera = cameraDraft(compose.activity)
        try {
            val launch = OutgoingSelection(OutgoingSource.Camera, dest, camera, false, owner)
            val photo = MessengerShare(files = listOf(camera.uri), destination = dest, camera = camera)
            inbox.holdPicked(launch, photo)
            inbox.bind(dest.scope, dest.thread, bound(login(token = "renewed")))
            assertTrue(inbox.allows(photo, owner))
            val changed = bound(login(profile = "work"))
            assertFalse(inbox.allows(photo, changed))
            inbox.bind(dest.scope, dest.thread, changed)
            assertFalse(camera.file.exists())
            assertNull(inbox.pending)
        } finally { camera.discard() }
    }

    @Test fun signInAfterOfferCannotClaimAnApiOnlyOrUnresolvedShare() {
        val signedOut = ManagementState(apiScope = "scope")
        val owner = checkNotNull(ShareProfile.from("scope", signedOut, null))
        val item = checkNotNull(mainMessengerShare(compose.activity, text()))
        val unresolved = MainShareOffer(item, null)
        assertFalse(unresolved.matches(null))
        assertFalse(unresolved.matches(owner))
        val apiOnly = MainShareOffer(item, owner)
        assertTrue(apiOnly.matches(owner))
        assertFalse(apiOnly.matches(bound()))
        val inbox = MessengerOutgoingInbox()
        inbox.offerExternal(apiOnly, owner)
        assertTrue(inbox.allows(item, owner))
        assertFalse(inbox.allows(item, bound()))
        inbox.bind("scope", "existing", bound())
        assertNull(inbox.pending)
        val claimed = signedOut.copy(url = login().url, signedIn = true, profile = login().profile)
        assertNull(ShareProfile.from("scope", claimed, null))
        assertNull(ShareProfile.from("scope", claimed.copy(identity = ManagementIdentity("other", "Test", "owner")), login()))
        assertNull(ShareProfile.from("scope", signedOut, login()))
    }

    @Test fun replacingASignInAtTheSameUrlAndProfileInvalidatesTheReviewBeforeRecomposition() {
        val owner = bound()
        val item = checkNotNull(mainMessengerShare(compose.activity, text()))
        val offer = MainShareOffer(item, owner)
        val renewed = bound(login(token = "rotated"))
        assertTrue(offer.matches(renewed))
        for (changed in listOf(bound(login(actor = "user-two")), bound(login(provider = "different")),
            bound(login(loginId = "fresh")), bound(login(revision = 7L)))) {
            assertFalse(offer.matches(changed))
            val inbox = MessengerOutgoingInbox()
            // Changed during navigation, before the review entered this inbox.
            inbox.offerExternal(offer, changed)
            assertNull(inbox.pending)
            val ready = MessengerOutgoingInbox()
            ready.offerExternal(offer, owner)
            assertTrue(ready.allows(item, renewed))
            // Changed after selection, before Compose runs its bind effect.
            assertFalse(ready.allows(item, changed))
            assertFalse(ready.allows(item, null))
            ready.bind("scope", "chosen-chat", changed)
            assertNull(ready.pending)
        }
        assertFalse(owner.toString().contains("user-one"))
        assertFalse(owner.toString().contains("fixture"))
    }

    @Test fun aLateImageCannotCommitAfterItsShareOwnerChanges() {
        compose.waitUntil(15_000) { vm.preferences.value.demo && !vm.connecting.value }
        val source = Uri.parse("content://org.hermesmobile.app.test.images/slow")
        val expected = bound()
        var actual = expected
        val checked = AtomicInteger()
        compose.runOnUiThread {
            vm.changeDraft("Keep this draft")
            assertTrue(vm.importImages(listOf(source), vm.profileScope.value, vm.selected.value, "Private caption") {
                checked.incrementAndGet()
                expected == actual
            })
            assertTrue(vm.imageLoading.value)
            actual = bound(login(actor = "user-two"))
        }
        compose.waitUntil(15_000) { !vm.imageLoading.value && !vm.controlBusy.value }
        assertEquals(1, checked.get())
        assertNull(vm.imageDraft.value)
        assertEquals("Keep this draft", vm.draft.value)
        compose.runOnUiThread { vm.changeDraft("") }
    }

    @Test fun textShareSurvivesRotationAndRequiresTwoReviewsWithoutSending() {
        val token = credentials.uniqueToken("main-reviewed-share")
        val writes = AtomicInteger()
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method != "GET") {
                        writes.incrementAndGet()
                        return MockResponse().setResponseCode(405)
                    }
                    if (request.getHeader("Authorization") != "Bearer $token")
                        return MockResponse().setResponseCode(401)
                    val json = when (request.requestUrl?.encodedPath) {
                        "/fixture/v1/capabilities" -> """{"features":{"session_resources":true,"session_chat":true}}"""
                        "/fixture/api/jobs" -> """{"jobs":[]}"""
                        "/fixture/api/sessions" -> """{"data":[],"has_more":false}"""
                        else -> return MockResponse().setResponseCode(404)
                    }
                    return MockResponse().setHeader("Content-Type", "application/json").setBody(json)
                }
            }
            try {
                compose.waitUntil(15_000) { vm.preferences.value.demo && !vm.connecting.value }
                val url = server.url("fixture/").toString()
                compose.runOnUiThread { vm.configure(url, token, true) }
                compose.waitUntil(15_000) { vm.connectionStatus.value == "connected" && !vm.connecting.value }
                val original = vm
                launch(text().putExtra("destination", "Tasks").putExtra(MainActivity.NOTEBOOK_HANDOFF_TOKEN, "fake"))
                ready("main-messenger-share-confirm").assertIsDisplayed()
                assertSame(original, vm)
                assertNull(vm.notebookHandoffDraft.value)
                ready("nav-home").assertIsSelected()
                ready("main-messenger-share-cancel").performClick()
                compose.onNodeWithTag("messenger-conversations").assertDoesNotExist()
                compose.runOnUiThread { vm.changeDraft("Keep the original draft") }
                launch(text())
                ready("main-messenger-share-confirm").performClick()
                assertEquals("Keep the original draft", vm.draft.value)
                compose.onNodeWithTag("messenger-conversations").assertDoesNotExist()
                compose.runOnUiThread { vm.changeDraft("") }
                launch(text())
                ready("main-messenger-share-confirm").assertIsDisplayed()
                compose.activityRule.scenario.recreate()
                ready("main-messenger-share-confirm").performClick()
                ready("messenger-new").performClick()
                ready("messenger-share-review").performClick()
                ready("messenger-share-add").assertIsEnabled()
                compose.onNodeWithText(link).assertExists()
                assertEquals(0, writes.get())
                ready("messenger-share-add").performClick()
                compose.waitUntil(10_000) {
                    compose.onAllNodes(hasTestTag("messenger-compose") and hasText(link)).fetchSemanticsNodes().size == 1
                }
                assertEquals(0, writes.get())
                ready("messenger-compose").performTextClearance()
                compose.onNodeWithTag("main-messenger-share-confirm").assertDoesNotExist()
            } finally {
                compose.runOnUiThread { vm.forgetServer() }
                compose.waitUntil(15_000) { vm.preferences.value.demo && !vm.connecting.value }
            }
        }
    }
}
