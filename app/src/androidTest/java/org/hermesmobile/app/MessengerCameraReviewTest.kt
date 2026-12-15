package org.hermesmobile.app

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.hermesmobile.app.data.ImageCodec
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The test APK stands in for a camera grant recipient. No external activity, camera or server. */
class MessengerCameraReviewTest {
    @get:Rule(order = 0) val credentials = CredentialFixtureRule()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<ComponentActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val testApp get() = InstrumentationRegistry.getInstrumentation().context
    private val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private val key = UUID.randomUUID().toString()
    private val owner = CanonicalViewerSelection(
        ManagementTarget("a".repeat(64), "https://fixture.invalid/", "default", "fixture owner"),
        "fixture-home", 1L, "shared-camera"
    )
    private val dest = OutgoingDestination(owner.target.apiScope, key, owner.target, owner.home, owner)

    private fun jpeg(): ByteArray {
        val bitmap = Bitmap.createBitmap(1536, 768, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(0xff206938.toInt())
            val bytes = ByteArrayOutputStream()
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, bytes))
            bytes.toByteArray()
        } finally { bitmap.recycle() }
    }

    private fun assertGrant(uri: Uri, granted: Boolean) {
        // API 26's instrumentation context can report uid 0. Resolve the installed recipient.
        val uid = context.packageManager.getPackageUid(testApp.packageName, 0)
        assertTrue(uid > 0)
        assertNotEquals(context.applicationInfo.uid, uid)
        val result = checkNotNull(context.contentResolver.call(Uri.parse("content://org.hermesmobile.app.test.images"),
            "share-camera-access", uri.lastPathSegment, null))
        assertEquals(uid, result.getInt("recipient", -1))
        for (flag in listOf(Intent.FLAG_GRANT_READ_URI_PERMISSION, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)) {
            assertEquals(if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED,
                result.getInt("grant-$flag", -2))
        }
    }

    private fun writeCapture(camera: CameraDraft, bytes: ByteArray) {
        assertEquals(context.packageName + ".camera", camera.uri.authority)
        assertGrant(camera.uri, false)
        context.grantUriPermission(testApp.packageName, camera.uri, flags)
        assertGrant(camera.uri, true)
        checkNotNull(context.contentResolver.openOutputStream(camera.uri, "w")).use { it.write(bytes) }
        assertArrayEquals(bytes, camera.file.readBytes())
        val share = Intent(Intent.ACTION_SEND).setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, camera.uri)
        assertNull(messengerShare(share, context.packageName))
    }

    private fun ready(tag: String, nested: Boolean = false): SemanticsNodeInteraction {
        val match = hasTestTag(tag) and isEnabled()
        compose.waitUntil(20_000) {
            compose.onAllNodes(match, useUnmergedTree = nested)
                .fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
        return compose.onNode(match, useUnmergedTree = nested)
    }

    private inner class CameraResult : ActivityResultRegistry(), ActivityResultRegistryOwner {
        override val activityResultRegistry: ActivityResultRegistry get() = this
        private var code: Int? = null
        var output: Uri? = null

        override fun <I, O> onLaunch(
            requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?
        ) {
            assertNull(code)
            val intent = contract.createIntent(context, input)
            assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, intent.action)
            output = input as Uri
            assertEquals(output, IntentCompat.getParcelableExtra(intent, MediaStore.EXTRA_OUTPUT, Uri::class.java))
            code = requestCode
        }

        fun finish(success: Boolean) {
            assertTrue(dispatchResult(checkNotNull(code), if (success) Activity.RESULT_OK else Activity.RESULT_CANCELED, null))
        }
    }

    @Test fun apiCameraResultRevokesAccessAndOnlyStagesACompactDraft() = apiCapture(true)
    @Test fun cancelledApiCameraResultDiscardsEvenAFullyWrittenJpeg() = apiCapture(false)
    @Test fun invalidSuccessfulApiResultCannotEnableSend() = apiCapture(true, invalid = true)

    private fun apiCapture(success: Boolean, invalid: Boolean = false) {
        val activity = compose.activity
        val vm = compose.runOnUiThread { ViewModelProvider(activity)[HermesViewModel::class.java] }
        val management = compose.runOnUiThread { ViewModelProvider(activity)[ManagementViewModel::class.java] }
        val inbox = MessengerOutgoingInbox()
        val camera = CameraResult()
        val sends = AtomicInteger()
        compose.waitUntil(15_000) { vm.connectionStatus.value == "demo" && !vm.connecting.value }
        assertEquals("", vm.selected.value)
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides camera) {
                MaterialTheme {
                    MessengerOutgoingHost(vm, management, inbox) {
                        Column {
                            val scope = vm.profileScope.collectAsStateWithLifecycle().value
                            MessengerOutgoingComposer(vm, scope, "", rememberMessengerDraft(key), true, true) {
                                sends.incrementAndGet()
                            }
                        }
                    }
                }
            }
        }
        ready("messenger-attach", nested = true).performClick()
        ready("messenger-attachment-compact").performScrollTo().performClick().assertIsOn()
        ready("messenger-camera").performScrollTo().performClick()
        val capture = compose.runOnIdle { checkNotNull(inbox.selection?.camera) }
        try {
            assertEquals(capture.uri, camera.output)
            val bytes = if (invalid) "unreadable jpeg".toByteArray() else jpeg()
            writeCapture(capture, bytes)
            assertNull(vm.imageDraft.value)
            compose.runOnIdle { camera.finish(success) }
            assertGrant(capture.uri, false)
            compose.waitUntil(20_000) { !vm.imageLoading.value && !capture.file.exists() }
            assertNull(inbox.selection)
            assertNull(inbox.pending)
            if (success && !invalid) {
                val draft = checkNotNull(vm.imageDraft.value)
                assertEquals(vm.profileScope.value, draft.scope)
                assertEquals("", draft.conversation)
                val ref = draft.refs.single()
                val expected = ImageCodec.normalize(bytes, compact = true)
                assertEquals(expected.width, ref.width)
                assertEquals(expected.height, ref.height)
                assertArrayEquals(expected.bytes, (activity.application as HermesApplication)
                    .imageDrafts.read(draft.scope, draft.namespace, ref))
                ready("draft-image-0").assertIsDisplayed()
                ready("messenger-send", nested = true).assertIsEnabled()
            } else {
                assertNull(vm.imageDraft.value)
                compose.onNodeWithTag("image-draft-strip").assertDoesNotExist()
                compose.onNodeWithTag("messenger-send", useUnmergedTree = true).assertIsNotEnabled()
                if (invalid) assertNotNull(vm.error.value)
            }
            assertEquals(0, sends.get())
        } finally {
            context.revokeUriPermission(capture.uri, flags)
            capture.discard()
            compose.runOnUiThread { vm.clearDraftImages() }
        }
    }

    private fun returnedPhoto(camera: CameraDraft) = MessengerShare(
        destination = dest, type = "image/jpeg", files = listOf(camera.uri), camera = camera, compact = true
    )

    @Test fun sharedCameraReviewKeepsThePreviewedBytesAndWaitsForSend() = sharedReview(true)
    @Test fun cancellingSharedCameraReviewClearsThePrivateCapture() = sharedReview(false)

    /** Start at the returned camera share. The shared gateway itself is not simulated here. */
    private fun sharedReview(accept: Boolean) {
        val camera = cameraDraft(context)
        val inbox = MessengerOutgoingInbox()
        val batch = MessengerPrivateFiles()
        val sends = AtomicInteger()
        try {
            val bytes = jpeg()
            writeCapture(camera, bytes)
            context.revokeUriPermission(camera.uri, flags)
            assertGrant(camera.uri, false)
            inbox.pending = returnedPhoto(camera)
            compose.setContent {
                MaterialTheme {
                    inbox.pending?.let { share ->
                        MessengerFileReview(owner, true, share, { inbox.pending = null }) { reviewed, compact ->
                            assertTrue(compact)
                            assertTrue(batch.attach(reviewed, compact))
                        }
                    }
                    MessageComposer(rememberMessengerDraft(key), true, true, hasPictures = batch.files.isNotEmpty()) {
                        sends.incrementAndGet()
                    }
                }
            }
            val add = ready("messenger-file-accept")
            compose.onNodeWithTag("messenger-file-destination").assertTextContains(owner.sessionId, substring = true)
            compose.onNodeWithText("camera-photo.jpg").assertExists()
            assertTrue(batch.files.isEmpty())
            assertEquals(0, sends.get())
            if (accept) {
                // A changed source after preview must not substitute other bytes at confirmation.
                camera.file.writeBytes("changed after review".toByteArray())
                add.performClick()
                ready("messenger-send", nested = true).assertIsEnabled()
                val reviewed = batch.files.single()
                assertEquals("image/jpeg", reviewed.mime)
                assertArrayEquals(ImageCodec.normalize(bytes, compact = true).bytes, reviewed.bytes)
            } else {
                compose.onNodeWithText(Words.Cancel.en, substring = true).performClick()
                assertTrue(batch.files.isEmpty())
                compose.onNodeWithTag("messenger-send", useUnmergedTree = true).assertIsNotEnabled()
            }
            compose.runOnIdle {
                assertNull(inbox.pending)
                assertFalse(camera.file.exists())
                assertEquals(0, sends.get())
            }
        } finally {
            context.revokeUriPermission(camera.uri, flags)
            compose.runOnIdle { batch.dispose() }
            camera.discard()
        }
    }

    @Test fun sameApiAndChatWithAnotherManagementProfileDropsTheSharedPhoto() {
        val activity = compose.activity
        val vm = compose.runOnUiThread { ViewModelProvider(activity)[HermesViewModel::class.java] }
        val management = compose.runOnUiThread { ViewModelProvider(activity)[ManagementViewModel::class.java] }
        val inbox = MessengerOutgoingInbox()
        val batch = MessengerPrivateFiles()
        val camera = cameraDraft(context)
        val host = OutgoingHostState(vm, management, inbox) { _, _, _ -> fail("Unexpected picker") }
        try {
            writeCapture(camera, jpeg())
            context.revokeUriPermission(camera.uri, flags)
            inbox.pending = returnedPhoto(camera)
            val other = owner.copy(target = owner.target.copy(profile = "other"))
            compose.setContent {
                CompositionLocalProvider(LocalOutgoingHost provides host) {
                    MaterialTheme {
                        MessengerPrivateComposer(other, key, rememberMessengerDraft(key), true, true, true, batch) { _, _ ->
                            fail("A returned camera file must never submit automatically")
                        }
                    }
                }
            }
            compose.waitUntil(15_000) { inbox.pending == null }
            compose.runOnIdle {
                assertEquals(Words.ImageContextChanged, inbox.prompt)
                assertFalse(camera.file.exists())
                assertTrue(batch.files.isEmpty())
            }
            compose.onNodeWithTag("messenger-file-review").assertDoesNotExist()
        } finally {
            context.revokeUriPermission(camera.uri, flags)
            camera.discard()
        }
    }
}
