package org.hermesmobile.app

import java.util.Base64
import kotlinx.serialization.json.*
import org.hermesmobile.app.data.CanonicalTranscriptImage
import org.hermesmobile.app.data.CanonicalTranscriptLink
import org.hermesmobile.app.data.CanonicalTranscriptPage
import org.hermesmobile.app.data.TranscriptOrder
import org.hermesmobile.app.network.GatewayProtocolException
import org.junit.Assert.*
import org.junit.Test

internal const val CanonicalFixturePng =
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+4YmkAAAAASUVORK5CYII="

class CanonicalTranscriptMediaTest {
    private val image = buildJsonObject {
        put("kind", "image")
        put("id", "f".repeat(64))
        put("mime_type", "image/png")
        put("size_bytes", Base64.getDecoder().decode(CanonicalFixturePng).size)
        put("content_base64", CanonicalFixturePng)
    }

    private fun assistant(vararg images: JsonElement, row: Int = 1) = buildJsonObject {
        put("row_kind", "message")
        put("role", "assistant")
        put("row_id", row)
        put("text", "Private assistant caption\n[image]")
        put("media", JsonArray(images.toList()))
    }

    private fun parse(
        vararg rows: JsonObject, withMedia: Boolean = true, order: TranscriptOrder = TranscriptOrder.Latest,
        responseSession: String = "exact-chat"
    ) = CanonicalTranscriptPage.parse(
        buildJsonObject {
            put("session_id", responseSession)
            put("rows", JsonArray(rows.toList()))
            put("next_cursor", "bounded-cursor")
            put("reset", true)
        }, "exact-chat", null, order = order, withMedia = withMedia
    )

    @Test fun acceptedBytesAreScopedToTheirForegroundVisibleMessage() {
        val row = assistant(image)
        val message = parse(row).messages.single()
        val attachment = message.images.single()
        assertEquals("Private assistant caption\n[image]", message.text)
        assertEquals("f".repeat(64), attachment.id)
        assertEquals("image/png", attachment.mimeType)
        assertArrayEquals(Base64.getDecoder().decode(CanonicalFixturePng), attachment.decode { it })
        assertEquals("CanonicalTranscriptImage(redacted)", attachment.toString())
        assertTrue(parse(row, withMedia = false).messages.single().images.isEmpty())
        assertTrue(parse(row, order = TranscriptOrder.Oldest).messages.single().images.isEmpty())
        val foreign = runCatching { parse(row, responseSession = "another-chat") }.exceptionOrNull()
        assertTrue(foreign is GatewayProtocolException)
        val redacted = JsonObject(row + ("display_content" to JsonPrimitive("")))
        assertTrue(parse(redacted).messages.isEmpty())
    }

    @Test fun malformedTypedValuesKeepOnlyTheCanonicalTextFallback() {
        val malformed = listOf(
            JsonNull,
            JsonObject(image - "content_base64"),
            JsonObject(image + ("url" to JsonPrimitive("https://unreviewed.example/image.png"))),
            JsonObject(image + ("content_base64" to JsonPrimitive("file:///not-an-attachment"))),
            JsonObject(image + ("content_base64" to JsonPrimitive("%".repeat(CanonicalFixturePng.length)))),
            JsonObject(image + ("size_bytes" to JsonPrimitive(CanonicalTranscriptImage.MaxImageBytes + 1))),
            JsonObject(image + ("size_bytes" to JsonPrimitive("68"))),
            JsonObject(image + ("size_bytes" to JsonPrimitive(2))),
            JsonObject(image + ("mime_type" to JsonPrimitive("image/svg+xml"))),
            JsonObject(image + ("mime_type" to JsonPrimitive("image/jpeg"))),
            JsonObject(image + ("kind" to JsonPrimitive("video"))),
            JsonObject(image + ("id" to JsonPrimitive("F".repeat(64))))
        )
        for (payload in malformed) {
            val fallback = parse(assistant(payload)).messages.single()
            assertEquals("Private assistant caption\n[image]", fallback.text)
            assertTrue(fallback.images.isEmpty())
        }
        val sameId = JsonObject(image + ("mime_type" to JsonPrimitive("image/png")))
        assertTrue(parse(assistant(image, sameId)).messages.single().images.isEmpty())
        val validOther = JsonObject(image + ("id" to JsonPrimitive("b".repeat(64))))
        assertTrue(parse(assistant(image, validOther, sameId)).messages.single().images.isEmpty())
    }

    @Test fun misplacedRepeatedOrOverBudgetAttachmentsDoNotReachTheRenderer() {
        val noRow = JsonObject(assistant(image) - "row_id")
        val user = JsonObject(assistant(image) + ("role" to JsonPrimitive("user")))
        val hidden = JsonObject(assistant(image) + ("display_kind" to JsonPrimitive("hidden")))
        val invalidRowId = JsonObject(assistant(image) + ("row_id" to JsonPrimitive("1")))
        for (row in listOf(noRow, user, hidden, invalidRowId)) {
            assertTrue(parse(row).messages.all { it.images.isEmpty() })
        }
        val repeated = parse(assistant(image), assistant(image, row = 2))
        assertTrue(repeated.messages.all { it.images.isEmpty() })
        val tooMany = (1..5).map { ordinal ->
            val first = JsonObject(image + ("id" to JsonPrimitive((ordinal * 2).toString(16).padStart(64, '0'))))
            val second = JsonObject(image + ("id" to JsonPrimitive((ordinal * 2 + 1).toString(16).padStart(64, '0'))))
            assistant(first, second, row = ordinal)
        }
        assertEquals(8, parse(*tooMany.take(4).toTypedArray()).messages.sumOf { it.images.size })
        assertTrue(parse(*tooMany.toTypedArray()).messages.all { it.images.isEmpty() })
    }

    @Test fun onlyActualExplicitHttpsMarkdownLinksAreActionable() {
        val text = """
            [Review](https://allowed.example/p\(a\)?n=1)
            [Same](https://allowed.example/p\(a\)?n=1)
            ![Remote thumbnail](https://never-fetch.example/i.png)
            [Credential-looking userinfo](https://secret@unreviewed.example/)
            \<https://escaped.example/>
            \[Escaped example](https://also-escaped.example/)
            [Unsupported](file:///private/local)
            [Unsupported](content://fixture/path)
            [Unsupported](javascript:alert\(1\))
            [Unsupported](data:text/plain;base64,abc)
            [Unsupported](http://unencrypted.example/)
            https://bare-text.example/
        """.trimIndent() + "\n\n" + "    [Example in code](https://code.example/)"
        val links = CanonicalTranscriptLink.find(text)
        val result = links.single()
        assertEquals("allowed.example", result.host)
        assertEquals("https://allowed.example/p(a)?n=1", result.destination)
        assertEquals("CanonicalTranscriptLink(redacted)", result.toString())
        assertEquals(4, CanonicalTranscriptLink.find((1..8).joinToString("\n") { "[Link](https://example.test/$it)" }).size)
        assertTrue(CanonicalTranscriptLink.find("x".repeat(8192) + text).isEmpty())
    }
}
