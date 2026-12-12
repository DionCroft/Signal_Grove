package org.hermesmobile.app.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.data.CanonicalTranscriptPage
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.data.TranscriptRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CanonicalNativeMediaGateFixtureTest {
    @Test fun realHermesWavAndVideoPassTheAndroidExtractor() = runBlocking {
        val raw = InstrumentationRegistry.getInstrumentation().context.assets
            .open("native-media-wire.synthetic.json").bufferedReader().use { it.readText() }
        val wire = Json.parseToJsonElement(raw).jsonObject
        val session = wire.getValue("session_id").jsonPrimitive.content
        val owner = CanonicalFeedOwner(
            ManagementTarget("b".repeat(64), "https://fixture.invalid/dashboard/", "default", "synthetic owner"),
            "a".repeat(64), wire.getValue("profile_id").jsonPrimitive.content,
            wire.getValue("instance_id").jsonPrimitive.content, session, wire.getValue("authority_epoch").jsonPrimitive.long
        )
        val page = CanonicalTranscriptPage.parse(
            wire.getValue("page").jsonObject, session, null, withDeliveryIdentity = true, playableMediaOwner = owner
        )
        val offers = page.messages.single { it.role == TranscriptRole.Activity }.completionMedia
        val streams = wire.getValue("streams").jsonArray.associate { rawStream ->
            val stream = rawStream.jsonObject
            stream.getValue("id").jsonPrimitive.content to stream.getValue("replies").jsonArray
        }
        assertEquals(setOf("audio/wav", "video/mp4"), offers.map { it.mimeType }.toSet())
        for (offer in offers) {
            offer.startTransfer(owner).use { transfer ->
                for (chunk in streams.getValue(offer.id)) {
                    transfer.accept(owner, checkNotNull(transfer.nextRequest(owner)), chunk.jsonObject)
                }
                checkNotNull(transfer.takeVerified(owner)).use { asset ->
                    assertTrue("Expected eligible native fixture: ${offer.mimeType}", completionDecoderSupports(asset))
                    assertEquals(1, asset.readAt(0L, ByteArray(1), 0, 1))
                }
            }
        }
    }

    @Test fun realHermesScheduledPictureReconstructsAndRenders() = runBlocking {
        val input = InstrumentationRegistry.getInstrumentation().context.assets
            .open("scheduled-picture-native-wire.synthetic.json").bufferedReader().use { it.readText() }
        val wire = Json.parseToJsonElement(input).jsonObject
        val identity = wire.getValue("owner").jsonObject
        val session = identity.getValue("session_id").jsonPrimitive.content
        val owner = CanonicalFeedOwner(
            ManagementTarget("b".repeat(64), "https://fixture.invalid/dashboard/", "default",
                identity.getValue("subject").jsonPrimitive.content),
            "a".repeat(64), identity.getValue("profile_id").jsonPrimitive.content,
            identity.getValue("instance_id").jsonPrimitive.content, session, identity.getValue("authority_epoch").jsonPrimitive.long
        )
        val rawPage = wire.getValue("page").jsonObject
        val textOnly = CanonicalTranscriptPage.parse(rawPage, session, null, withDeliveryIdentity = true)
        assertTrue(textOnly.messages.all { it.completionMedia.isEmpty() })
        val page = CanonicalTranscriptPage.parse(rawPage, session, null, withDeliveryIdentity = true, pictureOwner = owner)
        val picture = page.messages.flatMap { it.completionMedia }.single()
        assertEquals("image/png", picture.mimeType)
        picture.startTransfer(owner).use { transfer ->
            val request = checkNotNull(transfer.nextRequest(owner))
            assertEquals("session.image.read", request.method)
            assertEquals(wire.getValue("range_params").jsonArray.single(), request.params())
            transfer.accept(owner, request, wire.getValue("ranges").jsonArray.single().jsonObject)
            checkNotNull(transfer.takeVerified(owner)).use { verified ->
                val bytes = ByteArray(verified.sizeBytes)
                assertEquals(bytes.size, verified.readAt(0L, bytes, 0, bytes.size))
                val bitmap = try {
                    checkNotNull(decodeCanonicalRaster(bytes, verified.offer.mimeType))
                } finally {
                    bytes.fill(0)
                }
                try {
                    assertTrue(bitmap.width > 0 && bitmap.height > 0)
                } finally {
                    bitmap.recycle()
                }
            }
        }
    }
}
