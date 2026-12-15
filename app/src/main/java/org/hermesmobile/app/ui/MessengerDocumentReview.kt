package org.hermesmobile.app.ui

import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.hermesmobile.app.data.CanonicalCompletionMedia
import org.hermesmobile.app.data.CanonicalCompletionMediaKind.*
import org.hermesmobile.app.data.CanonicalReviewChanged
import org.hermesmobile.app.data.CanonicalVerifiedCompletionMedia

/** Only document metadata and the limits of the original consent. No bytes, URI, tokens or viewer link. */
internal class MessengerDocumentReview(
    val offer: CanonicalCompletionMedia,
    private val subject: String,
    private val grantGeneration: Long,
    private val expiresAt: Long,
    private val cursor: String?,
    private val route: Long,
    private val created: Long
) {
    init { require(subject.isNotBlank() && offer.kind.isDocument && !offer.isReplyVoice && offer.owner.target.url.startsWith("https://")) }

    private val submitted = AtomicBoolean()
    val filename = "Signal-Grove." + when (offer.kind) {
        Pdf -> "pdf"
        Text -> "txt"
        Csv -> "csv"
        Markdown -> "md"
        Json -> "json"
        Docx -> "docx"
        Xlsx -> "xlsx"
        Pptx -> "pptx"
        Odt -> "odt"
        Ods -> "ods"
        Odp -> "odp"
        Zip -> "zip"
        else -> throw CanonicalReviewChanged()
    }

    fun valid(revision: Long, elapsed: Long, seconds: Long) =
        route == revision && elapsed >= created && elapsed - created < 300_000L && seconds < expiresAt

    fun matches(item: CanonicalCompletionMedia, user: String, generation: Long, expiry: Long, page: String?) =
        user == subject && !item.isReplyVoice && item.kind == offer.kind && item.owner == offer.owner && item.id == offer.id &&
            item.deliveryId == offer.deliveryId && item.sizeBytes == offer.sizeBytes && item.sha256 == offer.sha256 &&
            generation == grantGeneration && expiry == expiresAt && page == cursor

    /** The post-picker action is single-use even if authorization, retrieval or provider I/O fails. */
    suspend fun export(
        current: () -> Boolean,
        authorize: suspend () -> Unit,
        load: suspend () -> CanonicalVerifiedCompletionMedia,
        write: suspend (CanonicalVerifiedCompletionMedia) -> Unit
    ) {
        suspend fun verify() {
            currentCoroutineContext().ensureActive()
            if (!current()) throw CanonicalReviewChanged()
        }
        if (!submitted.compareAndSet(false, true)) throw CanonicalReviewChanged()
        verify()
        authorize()
        verify()
        load().use { media ->
            verify()
            if (media.offer !== offer) throw CanonicalReviewChanged()
            // The original page may have been withdrawn during a long range transfer.
            authorize()
            verify()
            write(media)
            verify()
        }
    }

    override fun toString() = "MessengerDocumentReview(redacted)"
}

internal fun writeVerifiedDocument(
    media: CanonicalVerifiedCompletionMedia, output: OutputStream, current: () -> Boolean
) {
    require(media.offer.kind.isDocument)
    val buffer = ByteArray(minOf(media.sizeBytes, 32 * 1024))
    try {
        var offset = 0
        while (offset < media.sizeBytes) {
            val length = minOf(buffer.size, media.sizeBytes - offset)
            if (!current() || media.readAt(offset.toLong(), buffer, 0, length) != length || !current())
                throw CanonicalReviewChanged()
            output.write(buffer, 0, length)
            offset += length
        }
        if (!current()) throw CanonicalReviewChanged()
        output.flush()
    } finally { buffer.fill(0) }
}
