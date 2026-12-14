package org.hermesmobile.app

import android.net.Uri
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileNotFoundException
import org.junit.Assert.*
import org.junit.Test

/** Validate the installed manifest and roots without creating a capture or launching another app. */
class MessengerMediaProviderIsolationTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Suppress("DEPRECATION")
    private fun provider(suffix: String) =
        checkNotNull(context.packageManager.resolveContentProvider(context.packageName + suffix, 0))

    @Test fun captureProviderAndUpdaterDoNotShareAnyRoots() {
        val camera = provider(".camera")
        assertFalse(camera.exported)
        assertTrue(camera.grantUriPermissions)
        val capture = File(context.cacheDir, "messenger-camera/capture-fixture.jpg")
        val apk = File(context.filesDir, "updates/apks/fixture.apk")
        fun uri(authority: String, file: File) = FileProvider.getUriForFile(context, authority, file)
        val handle = uri(camera.authority, capture)
        assertEquals("content", handle.scheme)
        assertEquals(camera.authority, handle.authority)
        assertEquals(listOf("capture", capture.name), handle.pathSegments)
        for (outside in listOf(apk, File(context.cacheDir, "private.jpg"), File(context.filesDir, "private.jpg"))) {
            assertTrue(runCatching { uri(camera.authority, outside) }.exceptionOrNull() is IllegalArgumentException)
        }
        if (!BuildConfig.MESSENGER) {
            val updater = provider(".updates")
            assertFalse(updater.exported)
            assertNotEquals(camera.name, updater.name)
            assertEquals(updater.authority, uri(updater.authority, apk).authority)
            assertTrue(runCatching { uri(updater.authority, capture) }.exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test fun unissuedMediaHandleCannotReadOrWriteAnyBytes() {
        val media = provider(".messenger-share")
        assertFalse(media.exported)
        assertNotEquals(provider(".camera").name, media.name)
        val handle = Uri.Builder().scheme("content").authority(media.authority)
            .appendPath("share").appendPath("unissued").build()
        for (mode in listOf("r", "w")) {
            val failure = runCatching {
                context.contentResolver.openFileDescriptor(handle, mode)?.use { fail("Unissued media handle opened") }
            }.exceptionOrNull()
            assertTrue(failure is FileNotFoundException || failure is SecurityException)
        }
    }
}
