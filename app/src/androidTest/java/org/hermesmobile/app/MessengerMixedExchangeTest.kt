package org.hermesmobile.app

import android.graphics.Bitmap
import android.graphics.pdf.PdfDocument
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.*
import org.hermesmobile.app.ui.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** In-memory owner replies. No real conversation, picker, network or provider is used. */
@RunWith(AndroidJUnit4::class)
class MessengerMixedExchangeTest {
    private val link = "https://fixture.invalid/project"
    private val newId = "local-" + "1".repeat(64)
    private val existingId = "local-" + "2".repeat(64)
    private val profile = "/fixture/default"
    private val binding = CanonicalRuntimeBinding(
        ManagementTarget("a".repeat(64), "https://fixture.invalid/", "default", "fixture owner"),
        checkNotNull(PluginHome.project(JsonPrimitive(profile))).identity(), profile, "runtime", 7,
        setOf("durable-admission-v1", "event-replay-v1", "session-transcript-v1", "local-cli-create-v1",
            MessengerFileProtocol.Capability),
        setOf("gui"), setOf("request_id", "source")
    )

    private fun snapshot(id: String): CanonicalSessionSnapshot {
        val fresh = id == newId
        val history = listOf(existingId, newId).map { RemoteSession(it, "Same title", source = "local") }
        if (fresh) {
            val request = NativeFileChatReview.prepare(binding, 1).consume(binding)
            assertEquals(setOf("request_id", "source"), request.keys)
        }
        val frame = buildJsonObject {
            put("session_id", id); put("stored_session_id", id); put("authority_epoch", binding.authorityEpoch)
            put("subscription_id", "sub"); put("replay_epoch", "ring"); put("last_sequence", 0)
            put("revision", 1); put("execution_generation", 1); put("running", false)
            put("messages_omitted", !fresh); put("message_count", if (fresh) 0 else 82)
            for (name in listOf("messages", "pending", "prompts", "open_requests")) put(name, buildJsonArray {})
            put("info", buildJsonObject {
                put("desktop_protocol", "hermes-gateway-v1"); put("profile_id", profile)
            })
        }
        val snapshot = if (fresh) NativeFileChatReview.created(binding, frame)
            else CanonicalSessionProtocol.snapshot(frame, binding, id)
        assertEquals(id, NativeFileChatReview.exactHistory(snapshot.owner.sessionId, history)?.id)
        return snapshot
    }

    private class Sample(val name: String, val mime: String, val bytes: ByteArray) {
        val digest = MessengerFileProtocol.hash(bytes)
        val id = MessengerFileProtocol.hash(name.toByteArray())
    }

    private fun image(format: Bitmap.CompressFormat): ByteArray {
        val bitmap = Bitmap.createBitmap(48, 36, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(0xff226644.toInt())
            val output = ByteArrayOutputStream()
            check(bitmap.compress(format, 90, output))
            output.toByteArray()
        } finally { bitmap.recycle() }
    }

    private val png by lazy { Sample("first.png", "image/png", image(Bitmap.CompressFormat.PNG)) }
    private val jpg by lazy { Sample("second.jpg", "image/jpeg", image(Bitmap.CompressFormat.JPEG)) }
    private val pdf by lazy {
        val output = ByteArrayOutputStream()
        val doc = PdfDocument()
        try {
            val page = doc.startPage(PdfDocument.PageInfo.Builder(72, 72, 1).create())
            page.canvas.drawColor(0xff226644.toInt())
            doc.finishPage(page)
            doc.writeTo(output)
        } finally { doc.close() }
        Sample("report.pdf", "application/pdf", output.toByteArray())
    }
    private val audio by lazy {
        val size = 3200
        Sample("clip.wav", "audio/wav", ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(size).array())
    }
    private val video by lazy {
        val raw = InstrumentationRegistry.getInstrumentation().context.assets
            .open("canonical-aac-completion.synthetic.json").bufferedReader().use { it.readText() }
        val encoded = Json.parseToJsonElement(raw).jsonObject.getValue("avc-aac-lc.mp4").jsonPrimitive.content
        Sample("clip.mp4", "video/mp4", Base64.getDecoder().decode(encoded))
    }
    private val project = Sample("demo.kicad_sch", "text/plain", "(kicad_sch (version 20231120))".toByteArray())
    private val report = Sample("result.md", "text/markdown", ("# Result\n" + "Data\n".repeat(30_000)).toByteArray())
    private val notes = Sample("notes.txt", "text/plain", "Short note".toByteArray())

    private fun reviewed(samples: List<Sample>): List<PrivateUpload> {
        val draft = MessengerPrivateFiles()
        var used = 0
        val batch = samples.map { sample ->
            MessengerFilePolicy.read(sample.name, sample.mime, sample.bytes.size.toLong(), used) {
                sample.bytes.inputStream()
            }.also { used += it.size }
        }
        assertTrue(MessengerFilePolicy.distinctNames(batch))
        assertTrue(draft.attach(batch))
        val visible = draft.files
        val approved = checkNotNull(draft.handOff(visible))
        assertNull(draft.handOff(visible))
        return approved.map { PrivateUpload(it.name, it.mime, it.bytes) }
    }

    private open class Owner(
        snapshot: CanonicalSessionSnapshot,
        val samples: List<Sample>,
        val caption: String,
        val swapAck: Boolean
    ) : CanonicalViewerLink {
        private val session = snapshot.owner.sessionId
        override val attachment = CanonicalGatewayChannel.Attachment(snapshot, CanonicalFeedDelivery(
            CanonicalFeedStatus(CanonicalFeedPhase.Following, snapshot.cursor, null, 0), emptyList()))
        override val receipt: ManagementOperation get() = error("Unexpected management action")
        override val sharedChatAvailable = true
        override val privateFilesAvailable = true
        override fun observations() = emptyFlow<CanonicalFeedDelivery>()
        override suspend fun heartbeat() = Unit
        override fun close() = Unit
        val verified = mutableListOf<JsonObject>()
        var submissions = 0
        var mismatchSent = false

        override suspend fun stageFiles(files: List<PrivateUpload>, progress: (Int, Int) -> Unit): UploadedBatch {
            var offset = 0
            var sent = 0
            val total = samples.sumOf { it.bytes.size }
            val batch = MessengerFileProtocol.upload(session, files, { count, size ->
                assertEquals(total, size)
                assertEquals(sent, count)
                progress(count, size)
            }) { request ->
                assertEquals(JsonPrimitive(session), request["session_id"])
                val meta = request.getValue("file").jsonObject
                assertEquals(setOf("index", "file_id", "name", "mime", "size", "sha256"), meta.keys)
                val sample = samples[verified.size]
                assertEquals(JsonPrimitive(verified.size), meta["index"])
                assertEquals(JsonPrimitive(sample.name), meta["name"])
                assertEquals(JsonPrimitive(sample.mime), meta["mime"])
                assertEquals(JsonPrimitive(sample.digest), meta["sha256"])
                assertEquals(JsonPrimitive(sample.bytes.size), meta["size"])
                assertEquals(JsonPrimitive(offset), request["offset"])
                val part = Base64.getDecoder().decode(request.getValue("data").jsonPrimitive.content)
                val end = minOf(offset + MessengerFileProtocol.Chunk, sample.bytes.size)
                assertArrayEquals(sample.bytes.copyOfRange(offset, end), part)
                sent += part.size
                val complete = end == sample.bytes.size
                val ackId = if (swapAck && verified.size == 1 && complete) {
                    mismatchSent = true
                    verified.first().getValue("file_id")
                } else meta.getValue("file_id")
                if (complete && !mismatchSent) verified.add(meta)
                offset = if (complete) 0 else end
                buildJsonObject {
                    put("session_id", session); put("file_id", ackId); put("next", end)
                    put("verified", if (complete) JsonPrimitive(sample.digest) else JsonNull)
                }
            }
            assertEquals(total, sent)
            return batch
        }

        override suspend fun sendFiles(text: String, batch: UploadedBatch, onClaimed: suspend () -> Unit): SharedPromptReceipt {
            submissions++
            assertEquals(samples.size, verified.map { it.getValue("file_id") }.distinct().size)
            onClaimed()
            val wire = MessengerFileProtocol.submit(session, java.util.UUID.randomUUID().toString(), text, batch)
            assertEquals(setOf("session_id", "submission_id", "text", "files"), wire.keys)
            assertEquals(JsonPrimitive(session), wire["session_id"])
            assertEquals(JsonPrimitive(caption), wire["text"])
            assertEquals(JsonArray(verified), wire["files"])
            return SharedPromptReceipt("a".repeat(32), 1, SharedPromptStatus.Terminal, "completed", "Received")
        }
    }

    private suspend fun send(snapshot: CanonicalSessionSnapshot, caption: String, samples: List<Sample>,
                             swapAck: Boolean = false) = coroutineScope {
        val owner = Owner(snapshot, samples, caption, swapAck)
        val chat = SharedChatController(this, { _, _ -> })
        try {
            chat.attach(owner) { true }
            chat.start()
            chat.edit(caption)
            val uploads = reviewed(samples)
            chat.sendWithFiles(uploads, null)
            val state = chat.state.first { !it.busy }
            assertTrue(uploads.all { file -> file.bytes.all { it == 0.toByte() } })
            assertNull(state.pending)
            assertEquals(swapAck, owner.mismatchSent)
            if (swapAck) {
                assertEquals(1, owner.verified.size)
                assertEquals(0, owner.submissions)
                assertNull(state.terminalAdmission)
                assertEquals(TransferWords.Stopped, state.status)
                assertEquals(caption, state.draft)
            } else {
                assertEquals(1, owner.submissions)
                assertEquals(SharedAdmissionReference("a".repeat(32), 1), state.terminalAdmission)
                assertEquals(Words.SharedPromptCompleted, state.status)
                assertEquals("", state.draft)
            }
        } finally { chat.close() }
    }

    @Test fun swappedSecondFileAckStopsWholeBatchBeforeSubmission() = runBlocking<Unit> {
        withTimeout(20_000) { send(snapshot(existingId), "Keep this draft", listOf(png, report, notes), swapAck = true) }
    }

    @Test fun reviewedMixedFilesInNewNativeChat() = exchange(newId)
    @Test fun reviewedMixedFilesInExistingNativeChat() = exchange(existingId)
    @Test fun cancelledUploadAndInterruptedDownloadInNewChat() = interrupted(newId)
    @Test fun cancelledUploadAndInterruptedDownloadInExistingChat() = interrupted(existingId)

    private fun interrupted(id: String) = runBlocking<Unit> {
        withTimeout(30_000) {
            val chat = snapshot(id)
            val sample = Sample("project.md", "text/markdown", "# End of stage\n".repeat(15_000).toByteArray())
            cancelThenReselect(chat, sample)
            // A captionless delivery must retain exactly one reviewed identity on reconnect.
            val row = delivery(1, listOf(sample))
            val bubble = liveBubbles(page(chat.owner, listOf(row))).single()
            assertEquals("", bubble.text)
            val offer = (bubble.incoming as MessengerIncoming.Live).message.completionMedia.single()
            assertEquals(chat.owner, offer.owner)
            assertEquals(sample.id, offer.id)
            assertEquals("1".repeat(64), offer.deliveryId)
            for (result in Resume.entries) resumeDownload(offer, sample, result)
        }
    }

    /** The first writer stores two ranges before losing its second ACK. Only a fresh
     * review can reuse those ranges, and only the original chat may receive the manifest.
     */
    private suspend fun cancelThenReselect(snapshot: CanonicalSessionSnapshot, sample: Sample) = coroutineScope {
        val blocked = CompletableDeferred<Unit>()
        val offsets = mutableListOf<Int>()
        val manifests = mutableSetOf<JsonObject>()
        val chunk = MessengerFileProtocol.Chunk
        val link = object : Owner(snapshot, listOf(sample), "", false) {
            var retained = 0
            override suspend fun stageFiles(files: List<PrivateUpload>, progress: (Int, Int) -> Unit): UploadedBatch =
                MessengerFileProtocol.upload(snapshot.owner.sessionId, files, progress) { request ->
                    assertEquals(JsonPrimitive(snapshot.owner.sessionId), request["session_id"])
                    val meta = request.getValue("file").jsonObject
                    manifests += meta
                    assertEquals(JsonPrimitive(sample.digest), meta["sha256"])
                    val offset = request.getValue("offset").jsonPrimitive.int
                    val part = Base64.getDecoder().decode(request.getValue("data").jsonPrimitive.content)
                    assertTrue(offset <= retained)
                    assertArrayEquals(sample.bytes.copyOfRange(offset, offset + part.size), part)
                    retained = maxOf(retained, offset + part.size)
                    offsets += offset
                    if (offsets.size == 2) {
                        blocked.complete(Unit)
                        awaitCancellation()
                    }
                    val done = retained == sample.bytes.size
                    if (done) verified.add(meta)
                    buildJsonObject {
                        put("session_id", snapshot.owner.sessionId)
                        put("file_id", meta.getValue("file_id"))
                        put("next", retained)
                        put("verified", if (done) JsonPrimitive(sample.digest) else JsonNull)
                    }
                }
        }
        val controller = SharedChatController(this, { _, _ -> })
        try {
            controller.attach(link) { true }
            controller.start()
            val first = reviewed(listOf(sample))
            controller.sendWithFiles(first, null)
            blocked.await()
            assertNotNull(controller.state.value.uploadPercent)
            controller.cancelUpload()
            val cancelled = controller.state.first { !it.busy }
            assertEquals(TransferWords.Stopped, cancelled.status)
            assertTrue(first.single().bytes.all { it == 0.toByte() })
            assertNull(cancelled.pending)
            assertEquals(0, link.submissions)
            controller.sendWithFiles(reviewed(listOf(sample)), null)
            val completed = controller.state.first { !it.busy }
            assertEquals(Words.SharedPromptCompleted, completed.status)
            assertEquals(listOf(0, chunk, 0, 2 * chunk), offsets)
            assertEquals(manifests.single(), link.verified.single())
            assertEquals(1, link.submissions)
        } finally {
            controller.close()
        }
    }

    private enum class Resume { Valid, ForeignProfile, Corrupt, Cancel }

    private suspend fun resumeDownload(offer: CanonicalCompletionMedia, sample: Sample, result: Resume) {
        val offsets = mutableListOf<Int>()
        var connections = 0
        var closes = 0
        var checks = 0
        val failure = runCatching {
            offer.readWithReconnect {
                val attempt = ++connections
                val reader = if (attempt == 2 && result == Resume.ForeignProfile)
                    offer.owner.copy(target = offer.owner.target.copy(profile = "other")) else offer.owner
                object : CompletionMediaReader {
                    override suspend fun checkAccess() {
                        checks++
                        if (reader != offer.owner) throw CanonicalReviewChanged()
                    }
                    override suspend fun read(request: CanonicalCompletionMediaRead): JsonObject {
                        assertTrue(request.belongsTo(reader))
                        assertEquals(JsonPrimitive(sample.id), request.params()["attachment_id"])
                        assertEquals(JsonPrimitive(offer.deliveryId), request.params()["delivery_id"])
                        assertEquals(JsonPrimitive(reader.sessionId), request.params()["session_id"])
                        offsets += request.offset
                        if (request.offset > 0 && attempt == 1) {
                            if (result == Resume.Cancel) throw CancellationException()
                            throw GatewayUnavailable()
                        }
                        if (attempt == 2 && result == Resume.Corrupt) {
                            val altered = sample.bytes.copyOf().apply { this[lastIndex] = 32 }
                            return response(offer, Sample(sample.name, sample.mime, altered), request)
                        }
                        return response(offer, sample, request)
                    }
                    override fun close() { closes++ }
                }
            }.use { verified ->
                assertSame(offer, verified.offer)
                val data = ByteArray(sample.bytes.size)
                assertEquals(data.size, verified.readAt(0, data, 0, data.size))
                assertArrayEquals(sample.bytes, data)
            }
        }.exceptionOrNull()
        val second = CanonicalCompletionMedia.MaxChunkBytes
        val resumed = result == Resume.Valid || result == Resume.Corrupt
        assertEquals(if (resumed) listOf(0, second, second) else listOf(0, second), offsets)
        assertEquals(if (result == Resume.Cancel) 1 else 2, connections)
        assertEquals(connections, closes)
        assertEquals(connections + if (result == Resume.Valid) 1 else 0, checks)
        when (result) {
            Resume.Valid -> assertNull(failure)
            Resume.ForeignProfile -> assertTrue(failure is CanonicalReviewChanged)
            Resume.Corrupt -> assertTrue(failure is GatewayProtocolException)
            Resume.Cancel -> assertTrue(failure is CancellationException)
        }
    }

    private fun exchange(id: String) = runBlocking<Unit> {
        withTimeout(30_000) {
            val chat = snapshot(id)
            send(chat, link, listOf(png, jpg, pdf))
            send(chat, "", listOf(audio, video, project))
            send(chat, "Read these", listOf(notes, report))
            val pairs = listOf(listOf(png, pdf), listOf(audio, report), listOf(video, jpg))
            val rows = pairs.mapIndexed { index, samples -> delivery(index + 1, samples) }
            val bubbles = liveBubbles(page(chat.owner, rows))
            assertEquals(pairs.size, bubbles.size)
            bubbles.forEachIndexed { index, bubble ->
                assertFalse(bubble.fromPhone)
                if (index == 1) assertEquals(link, messengerLinks(bubble.text).single().address)
                else assertEquals("", bubble.text)
                val offers = (bubble.incoming as MessengerIncoming.Live).message.completionMedia
                assertEquals(pairs[index].map { it.id }, offers.map { it.id })
                for ((offer, sample) in offers.zip(pairs[index])) {
                    assertEquals(chat.owner, offer.owner)
                    assertEquals((index + 1).toString().repeat(64), offer.deliveryId)
                    assertEquals(sample.mime, offer.mimeType)
                    receive(offer, sample)
                }
            }
        }
    }

    private fun delivery(row: Int, samples: List<Sample>) = buildJsonObject {
        put("row_kind", "message"); put("role", "user"); put("display_kind", HermesInternalNotificationKind)
        put("row_id", row); put("text", if (row == 2) "[Report]($link)" else "")
        put("delivery", buildJsonObject { put("kind", "scheduled"); put("id", row.toString().repeat(64)) })
        for (sample in samples) {
            val kind = CanonicalCompletionMediaKind.entries.single { it.mimeType == sample.mime }
            val field = when {
                kind.isPicture -> "scheduled_images"
                kind.isDocument -> "scheduled_documents"
                else -> "playable_media"
            }
            put(field, buildJsonArray { add(buildJsonObject {
                put("kind", kind.wire); put("mime_type", sample.mime); put("id", sample.id)
                put("size_bytes", sample.bytes.size); put("sha256", sample.digest)
            }) })
        }
    }

    private fun page(owner: CanonicalFeedOwner, rows: List<JsonObject>) = CanonicalTranscriptPage.parse(
        buildJsonObject {
            put("session_id", owner.sessionId); put("rows", JsonArray(rows))
            put("next_cursor", JsonNull); put("reset", false)
        }, owner.sessionId, null, withDeliveryIdentity = true, playableMediaOwner = owner,
        pictureOwner = owner, documentOwner = owner, privateNoteOwner = owner
    )

    private fun response(offer: CanonicalCompletionMedia, sample: Sample, req: CanonicalCompletionMediaRead,
                         attachmentId: String = sample.id) = buildJsonObject {
        val end = req.offset + req.limit
        put("session_id", offer.owner.sessionId); put("delivery_id", offer.deliveryId); put("attachment_id", attachmentId)
        put("offset", req.offset); put("next_offset", end); put("total_bytes", sample.bytes.size)
        put("content_base64", Base64.getEncoder().encodeToString(sample.bytes.copyOfRange(req.offset, end)))
        put("done", end == sample.bytes.size)
    }

    private suspend fun receive(offer: CanonicalCompletionMedia, sample: Sample) {
        val owner = offer.owner
        val method = when (sample.mime.substringBefore('/')) {
            "image" -> "session.image.read"
            "audio", "video" -> "session.media.read"
            else -> "session.document.read"
        }
        offer.startTransfer(owner).use { transfer ->
            var received = 0
            while (true) {
                val req = transfer.nextRequest(owner) ?: break
                assertEquals(method, req.method)
                assertEquals(received, req.offset)
                assertEquals(JsonPrimitive(owner.sessionId), req.params()["session_id"])
                assertEquals(JsonPrimitive(sample.id), req.params()["attachment_id"])
                assertEquals(JsonPrimitive(offer.deliveryId), req.params()["delivery_id"])
                assertNull(transfer.takeVerified(owner))
                transfer.accept(owner, req, response(offer, sample, req))
                received += req.limit
            }
            assertEquals(sample.bytes.size, received)
            checkNotNull(transfer.takeVerified(owner)).use { verified ->
                if (method == "session.media.read") assertTrue(completionDecoderSupports(verified))
                val data = ByteArray(received)
                assertEquals(received, verified.readAt(0, data, 0, received))
                assertArrayEquals(sample.bytes, data)
            }
        }
    }

    @Test fun sameDeliveryCannotSubstituteASiblingOrExceedTheMixedLimit() {
        val owner = snapshot(existingId).owner
        val row = delivery(1, listOf(png, pdf))
        val offers = page(owner, listOf(row)).messages.single().completionMedia
        val first = offers.first()
        first.startTransfer(owner).use { transfer ->
            val req = checkNotNull(transfer.nextRequest(owner))
            assertThrows(GatewayProtocolException::class.java) {
                transfer.accept(owner, req, response(first, png, req, offers.last().id))
            }
            assertThrows(IllegalStateException::class.java) { transfer.takeVerified(owner) }
        }
        val tooMany = delivery(1, listOf(png, pdf, audio))
        assertThrows(GatewayProtocolException::class.java) { page(owner, listOf(tooMany)) }
        val file = row.getValue("scheduled_documents").jsonArray.single().jsonObject
        val duplicate = JsonObject(file + ("id" to JsonPrimitive(first.id)))
        val unsupported = JsonObject(file + ("mime_type" to JsonPrimitive("application/unsupported")))
        val invalid = listOf(tooMany) + listOf(duplicate, unsupported).map { descriptor ->
            JsonObject(row + ("scheduled_documents" to JsonArray(listOf(descriptor))))
        }
        for (bad in invalid) {
            val captioned = JsonObject(bad + ("text" to JsonPrimitive("Report available")))
            val bubble = liveBubbles(page(owner, listOf(captioned))).single()
            assertEquals("Report available", bubble.text)
            val message = (bubble.incoming as MessengerIncoming.Live).message
            assertTrue(message.attachmentsUnavailable)
            assertTrue(message.completionMedia.isEmpty())
        }
    }
}
