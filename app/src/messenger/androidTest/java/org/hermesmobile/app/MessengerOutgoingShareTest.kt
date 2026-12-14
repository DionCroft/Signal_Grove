package org.hermesmobile.app

import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.media.ExifInterface
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import org.hermesmobile.app.ui.CameraDraft
import org.hermesmobile.app.ui.MessengerShare
import org.hermesmobile.app.ui.OutgoingDestination
import org.hermesmobile.app.ui.cameraDraft
import org.hermesmobile.app.ui.MessengerOutgoingInbox
import org.hermesmobile.app.ui.messengerShare
import org.junit.Assert.*
import org.junit.Test

/** No access to the Android clipboard, device media or any user credentials. */
class MessengerOutgoingShareTest {
    private val ownPackage = "org.example.messenger"
    private val uri = Uri.parse("content://org.example.sender/folder/index")
    private val link = "https://example.invalid/page?x=1#link"

    private fun shareText(text: String) = Intent(Intent.ACTION_SEND).setType("text/plain")
        .putExtra(Intent.EXTRA_TEXT, text)
    private fun parse(intent: Intent) = messengerShare(intent, ownPackage)

    @Test fun linkAndDocumentAreOnlyUnaddressedCandidatesUntilReviewed() {
        val fromLink = checkNotNull(parse(shareText(link)))
        assertEquals(link, fromLink.text)
        assertNull(fromLink.destination)
        assertNull(fromLink.document)
        assertTrue(fromLink.pictures.isEmpty())
        val fromDocument = checkNotNull(parse(shareText("title").setType("text/markdown")
            .putExtra(Intent.EXTRA_STREAM, uri)))
        assertEquals("title", fromDocument.text)
        assertEquals(uri, fromDocument.document)
        assertNull(fromDocument.destination)
        assertFalse(fromDocument.toString().contains(uri.toString()))
        assertFalse(fromLink.toString().contains(link))
    }

    @Test fun duplicateImageGrantsDoNotCreateDuplicateAttachments() {
        val single = Intent(Intent.ACTION_SEND).setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_TEXT, "photo").apply { clipData = ClipData.newRawUri("image", uri) }
        val parsed = checkNotNull(parse(single))
        assertEquals(listOf(uri), parsed.pictures)
        assertEquals("photo", parsed.text)
        val images = ArrayList((1..3).map { Uri.withAppendedPath(uri, it.toString()) })
        val multi = Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, images)
        assertEquals(images, checkNotNull(parse(multi)).pictures)
        multi.putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(images + uri))
        assertNull(parse(multi))
    }

    @Test fun rejectUnsafeSourcesAndAmbiguousOrOversizeShares() {
        for (value in listOf("content://$ownPackage.camera/f", "content://0@$ownPackage.camera/f",
            "file:///private", "https://example.invalid/pic", "content:///path")) {
            for (type in listOf("image/jpeg", "text/plain")) {
                assertNull(parse(Intent(Intent.ACTION_SEND).setType(type)
                    .putExtra(Intent.EXTRA_STREAM, Uri.parse(value))))
            }
        }
        assertNull(parse(shareText(" \t")))
        assertNull(parse(shareText("text\u0000")))
        assertNull(parse(shareText("x".repeat(16_385))))
        assertNull(parse(shareText("x".repeat(16_385)).setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, uri)))
        assertNull(parse(shareText(link).setType("application/zip").putExtra(Intent.EXTRA_STREAM, uri)))
        assertNull(parse(shareText(link).apply { clipData = ClipData.newIntent("nested", Intent()) }))
        assertNull(parse(shareText(link).putExtra(Intent.EXTRA_STREAM, uri).apply {
            clipData = ClipData.newRawUri("different", Uri.withAppendedPath(uri, "other"))
        }))
    }

    @Test fun privateAttachmentsRequireAFileAndCannotBecomeTextOnly() {
        for (type in listOf("application/pdf", "audio/mp4", "video/webm", "application/octet-stream")) {
            assertNull(parse(shareText(link).setType(type)))
            val shared = checkNotNull(parse(shareText(link).setType(type).putExtra(Intent.EXTRA_STREAM, uri)))
            assertEquals(type, shared.type)
            assertEquals(listOf(uri), shared.files)
            assertNull(shared.destination)
            assertNull(shared.document)
            assertTrue(shared.pictures.isEmpty())
            assertFalse(shared.fromPicker)
            assertEquals(link, shared.text)
        }
        val other = Uri.withAppendedPath(uri, "other")
        val two = Intent(Intent.ACTION_SEND_MULTIPLE).setType("application/pdf")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(uri, other))
        assertEquals(listOf(uri, other), checkNotNull(parse(two)).files)
        assertNull(parse(two.apply { clipData = ClipData.newRawUri("different", other) }))
        assertNull(parse(shareText(link).setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, uri)
            .apply { clipData = ClipData.newRawUri("different", other) }))
    }

    @Test fun appCameraNormalizesBeforeReviewAndAnExternalIntentCannotSelectTheCapture() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val camera = cameraDraft(context)
        try {
            // Use a camera-sized sample so the legacy platform header probe can read a full buffer.
            val bitmap = Bitmap.createBitmap(960, 720, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(0xff306338.toInt())
                camera.file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
            } finally { bitmap.recycle() }
            // API 26's platform EXIF writer rejects some Bitmap.compress JPEGs.
            // Insert one standard APP1 segment (little-endian TIFF, IFD0 Make) on every API.
            val jpeg = camera.file.readBytes()
            assertEquals(0xff, jpeg[0].toInt() and 255)
            assertEquals(0xd8, jpeg[1].toInt() and 255)
            val make = "synthetic camera mark\u0000".encodeToByteArray()
            val tiff = java.nio.ByteBuffer.allocate(26 + make.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putShort(0x4949).putShort(42).putInt(8)
                .putShort(1).putShort(0x010f).putShort(2).putInt(make.size).putInt(26)
                .putInt(0).put(make).array()
            camera.file.outputStream().use { stream ->
                java.io.DataOutputStream(stream).use { out ->
                    out.writeShort(0xffd8)
                    out.writeShort(0xffe1)
                    out.writeShort(8 + tiff.size)
                    out.writeBytes("Exif\u0000\u0000")
                    out.write(tiff)
                    out.write(jpeg, 2, jpeg.size - 2)
                }
            }
            val captured = camera.file.readBytes()
            // Check the actual bytes, including on API 26 where the system reader returns null
            // even before normalization. A null EXIF lookup alone cannot establish removal.
            val header = "Exif\u0000\u0000".encodeToByteArray()
            assertArrayEquals(header + tiff, captured.copyOfRange(6, 6 + header.size + tiff.size))
            assertEquals("synthetic camera mark", captured.copyOfRange(38, 38 + make.size - 1).decodeToString())
            assertArrayEquals(jpeg.copyOfRange(2, jpeg.size), captured.copyOfRange(38 + make.size, captured.size))
            val intent = Intent(Intent.ACTION_SEND).setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, camera.uri)
            assertNull(messengerShare(intent, context.packageName))
            camera.review(context).use { reviewed ->
                assertEquals("camera-photo.jpg", reviewed.name)
                assertEquals("image/jpeg", reviewed.mime)
                val body = reviewed.bytes.toString(Charsets.ISO_8859_1)
                assertFalse(body.contains("Exif\u0000\u0000"))
                assertFalse(body.contains("synthetic camera mark"))
                val dimensions = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(reviewed.bytes, 0, reviewed.bytes.size, dimensions)
                assertEquals(960, dimensions.outWidth)
                assertEquals(720, dimensions.outHeight)
                assertNull(ExifInterface(reviewed.bytes.inputStream()).getAttribute(ExifInterface.TAG_MAKE))
            }
            val wrong = CameraDraft(camera.file, Uri.withAppendedPath(camera.uri, "another"))
            assertTrue(runCatching { wrong.review(context) }.isFailure)
            camera.file.writeBytes("invalid".encodeToByteArray())
            assertTrue(runCatching { camera.review(context) }.isFailure)
        } finally { camera.discard() }
        assertFalse(camera.file.exists())
    }

    @Test fun cancellingOrSwitchingChatDiscardsOnlyThePendingCameraFile() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val camera = cameraDraft(context)
        val other = cameraDraft(context)
        val inbox = MessengerOutgoingInbox()
        try {
            val dest = OutgoingDestination("account", "chat-id", null, "")
            inbox.bind(dest.scope, dest.thread)
            inbox.pending = MessengerShare(destination = dest, camera = camera)
            inbox.bind(dest.scope, dest.thread)
            assertTrue(camera.file.isFile)
            inbox.bind(dest.scope, "other-chat")
            assertFalse(camera.file.exists())
            assertTrue(other.file.isFile)
            inbox.pending = MessengerShare(camera = other)
            inbox.pending = null
            assertFalse(other.file.exists())
        } finally {
            camera.discard()
            other.discard()
        }
    }

    @Test fun historyCannotReplayAShareAndAccountSwitchClearsPendingContent() {
        val inbox = MessengerOutgoingInbox()
        inbox.bind("first-account", "thread")
        inbox.accept(shareText(link).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY), ownPackage)
        assertNull(inbox.pending)
        inbox.accept(shareText(link), ownPackage)
        val first = checkNotNull(inbox.pending)
        assertEquals(link, first.text)
        inbox.accept(shareText("replacement"), ownPackage)
        assertSame(first, inbox.pending)
        inbox.bind("first-account", "other-thread")
        assertSame(first, inbox.pending)
        inbox.bind("other-account", "thread")
        assertNull(inbox.pending)
    }
}
