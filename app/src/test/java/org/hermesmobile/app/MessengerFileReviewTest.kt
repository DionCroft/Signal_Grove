package org.hermesmobile.app

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.hermesmobile.app.network.MessengerFileProtocol
import org.hermesmobile.app.network.PrivateUpload
import org.hermesmobile.app.ui.MessengerFilePolicy
import org.hermesmobile.app.ui.MessengerPrivateFiles
import org.junit.Assert.*
import org.junit.Test

class MessengerFileReviewTest {
    private val policy = MessengerFilePolicy

    @Test fun onlyExternalContentAuthoritiesAreEligibleForTheGrantCheck() {
        fun accepts(scheme: String, authority: String, path: String = "/doc/1", fragment: String? = null) =
            policy.sourceAllowed(scheme, authority, path, fragment, "org.hermesmobile.app")
        assertTrue(accepts("content", "com.android.providers.downloads.documents"))
        assertFalse(accepts("file", "external"))
        assertFalse(accepts("https", "external"))
        assertFalse(accepts("content", ""))
        assertFalse(accepts("content", "Org.hermesmobile.app.updates"))
        assertFalse(accepts("content", "10@org.hermesmobile.app"))
        assertFalse(accepts("content", "external", path = ""))
        assertFalse(accepts("content", "external", fragment = "other"))
    }

    private fun read(name: String, mime: String, bytes: ByteArray, declared: Long? = null, used: Int = 0) =
        policy.read(name, mime, declared, used) { bytes.inputStream() }

    @Test fun rawPathsControlsAndBidiAreRemovedAndDiscardWipesPayload() {
        val sample = "the private project\n".toByteArray()
        val file = read("C:\\private\\test\u202e\n.KICAD_PCB", "application/octet-stream", sample)
        assertEquals("test__.kicad_pcb", file.name)
        assertEquals("text/plain", file.mime)
        assertEquals(sample.size, file.size)
        assertArrayEquals(sample, file.bytes)
        assertFalse(file.toString().contains("test"))
        assertFalse(file.toString().contains("project"))
        file.close()
        assertTrue(file.closed)
        assertTrue(file.bytes.all { it == 0.toByte() })
        assertEquals("the private project\n", String(sample))
    }

    @Test fun reviewedNamesFitTheGatewayUtf8LimitAndPreserveTheExtension() {
        val cjk = "中".repeat(58)
        val accents = "é".repeat(85)
        val sample = "ok".toByteArray()
        val exact = cjk + "ab.txt"
        assertEquals(180, exact.toByteArray(Charsets.UTF_8).size)
        assertFalse(MessengerFileProtocol.valid(listOf(PrivateUpload(cjk + "中.txt", "text/plain", sample))))
        val cases = listOf(
            exact to exact,
            cjk + "中.txt" to cjk + ".txt",
            cjk + "ab后续.txt" to exact,
            cjk + " .后续.txt" to cjk + ".txt",
            accents + "é.KICAD_PCB" to accents + ".kicad_pcb",
            "x".repeat(97) + ".txt" to "x".repeat(96) + ".txt"
        )
        for ((raw, expected) in cases) {
            read(raw, "text/plain", sample).use { file ->
                assertEquals(expected, file.name)
                assertTrue(file.name.toByteArray(Charsets.UTF_8).size <= 180)
                assertTrue(MessengerFileProtocol.valid(listOf(PrivateUpload(file.name, file.mime, file.bytes))))
            }
        }
    }

    @Test fun byteClampingMustNotAllowIndistinguishableFilesIntoTheSameReview() {
        val prefix = "中".repeat(58)
        fun item(tail: String) = read(prefix + tail, "text/plain", "sample".toByteArray())
        item("甲.txt").use { first ->
            item("乙.TXT").use { collision ->
                assertEquals(first.name, collision.name)
                assertFalse(policy.distinctNames(listOf(first, collision)))
            }
            item("A.txt").use { other -> assertTrue(policy.distinctNames(listOf(first, other))) }
        }
    }

    @Test fun rejectInvalidUtf8MislabelledDocumentsAndExecutableFormats() {
        val bytes = "document".toByteArray()
        for ((name, mime) in listOf(
            "note.html" to "text/html", "note.txt" to "text/html", "note.js" to "text/plain",
            "note.pdf" to "text/plain", "note.pdf" to "application/pdf", "note.mp3" to "audio/mpeg",
            "document.docx" to "application/zip", "note.png" to "image/png", "x.svg" to "image/svg+xml",
            "recording.mp4" to "video/mp4", "script.apk" to "application/octet-stream"
        )) assertTrue(runCatching { read(name, mime, bytes) }.isFailure)
        assertTrue(runCatching { read("t.txt", "text/plain", byteArrayOf(0)) }.isFailure)
        assertTrue(runCatching { read("t.txt", "text/plain", byteArrayOf(0xff.toByte())) }.isFailure)
        val note = read("notes.md", "text/plain; charset=UTF-8", "Hello 🌳".toByteArray())
        assertEquals("text/markdown", note.mime)
        assertEquals("Hello 🌳", policy.scanText(note.bytes))
        note.close()
    }

    @Test fun sizeIsCheckedBeforeOpeningAndAgainWhileReading() {
        var opened = false
        for ((name, mime, size) in listOf(
            Triple("x.png", "image/png", policy.MaxImages + 1L),
            Triple("x.txt", "text/plain", policy.MaxFile + 1L),
            Triple("x.txt", "text/plain", 0L)
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                policy.read(name, mime, size, 0) { opened = true; byteArrayOf(1).inputStream() }
            }
        }
        assertFalse(opened)
        val data = "one".toByteArray()
        for (size in listOf(1L, 4L)) assertThrows(IllegalArgumentException::class.java) {
            read("x.txt", "text/plain", data, declared = size)
        }
        assertThrows(IllegalArgumentException::class.java) {
            read("x.txt", "text/plain", data, used = policy.MaxBatch - 2)
        }
        read("x.txt", "text/plain", data, used = policy.MaxBatch - 3).use { assertArrayEquals(data, it.bytes) }
    }

    @Test fun officeArchiveMustMatchTheChosenFileWithoutMacrosOrTraversal() {
        val word = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        fun document(extra: String = "word/styles.xml"): ByteArray {
            val bytes = ByteArrayOutputStream()
            ZipOutputStream(bytes).use { output ->
                fun entry(path: String, body: String) {
                    output.putNextEntry(ZipEntry(path))
                    output.write(body.toByteArray())
                    output.closeEntry()
                }
                entry("[Content_Types].xml", "<Types><Override ContentType=\"" + word + ".main+xml\"/></Types>")
                entry("word/document.xml", "<document/>")
                entry(extra, "<style/>")
            }
            return bytes.toByteArray()
        }
        read("Plan.docx", word, document()).use { assertEquals(word, it.mime) }
        assertTrue(runCatching { read("Plan.xlsx", "application/zip", document()) }.isFailure)
        for (extra in listOf("word/vbaProject.bin", "../outside", "word/embeddings/inside", "word/DOCUMENT.XML")) {
            assertTrue(runCatching { read("Plan.docx", word, document(extra)) }.isFailure)
        }
    }

    @Test fun mixedDraftOwnsTheReviewedBytesAndRevokesStaleSendSelections() {
        // Header checks exercise the local format gates only. Device decoding is separate.
        val voice = read("comment.opus", "audio/opus", "OggSfixture".toByteArray())
        val clip = read("clip.mp4", "video/mp4", "0000ftypisom".toByteArray())
        val project = read("board.kicad_sch", "text/plain", "(kicad_sch)".toByteArray())
        val draft = MessengerPrivateFiles()
        try {
            assertTrue(draft.attach(listOf(voice, clip, project)))
            val first = draft.files
            assertEquals(listOf("audio/ogg", "video/mp4", "text/plain"), first.map { it.mime })
            assertTrue(MessengerFileProtocol.valid(first.map { PrivateUpload(it.name, it.mime, it.bytes) }))
            draft.remove(voice)
            assertTrue(voice.closed && voice.bytes.all { it == 0.toByte() })
            assertNull(draft.handOff(first))
            val reviewed = draft.files
            val outgoing = checkNotNull(draft.handOff(reviewed))
            assertEquals(listOf(clip, project), outgoing)
            assertNull(draft.handOff(reviewed))
            assertTrue(outgoing.none { it.closed })
        } finally {
            draft.dispose()
            listOf(voice, clip, project).forEach { it.close() }
        }
    }

    @Test fun pdfAndImageHeadersAreRequiredBeforeAnyPreview() {
        val pdf = "%PDF-1.7\n1 0 obj\n<<>>\nendobj\nstartxref\n0\n%%EOF".toByteArray()
        read("x.pdf", "application/pdf", pdf).use { assertArrayEquals(pdf, it.bytes) }
        val png = java.util.Base64.getDecoder().decode(CanonicalFixturePng)
        read("x.png", "image/png", png).use { assertArrayEquals(png, it.bytes) }
        assertThrows(IllegalArgumentException::class.java) { read("x.jpg", "image/jpeg", png) }
        assertThrows(IllegalArgumentException::class.java) { read("x.pdf", "application/pdf", pdf.copyOf(10)) }
    }
}
