package org.hermesmobile.app.data

import java.net.URI
import java.net.URISyntaxException
import java.util.ArrayDeque
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.node.Node
import org.commonmark.parser.Parser

/** Only recognized HTTPS Markdown links open on a user's tap. */
internal class CanonicalTranscriptLink private constructor(val host: String, val destination: String) {
    override fun toString() = "CanonicalTranscriptLink(redacted)"

    companion object {
        private const val MaxInput = 8192
        private const val MaxLinks = 4
        private val parser = Parser.builder().build()

        fun find(text: String): List<CanonicalTranscriptLink> {
            if (text.length > MaxInput || ('[' !in text && '<' !in text)) return emptyList()
            val links = linkedMapOf<String, CanonicalTranscriptLink>()
            val pending = ArrayDeque<Node>().apply { add(parser.parse(text)) }
            while (pending.isNotEmpty() && links.size < MaxLinks) {
                val node = pending.removeLast()
                if (node is Image) continue
                if (node is Link) destination(node.destination)?.let { links.putIfAbsent(it.destination, it) }
                var child = node.lastChild
                while (child != null) {
                    pending.add(child)
                    child = child.previous
                }
            }
            return links.values.toList()
        }

        private fun destination(value: String): CanonicalTranscriptLink? {
            if (value.length !in 1..2048 || value.any { it !in '!'..'~' || it == '\\' }) return null
            val uri = try {
                URI(value)
            } catch (_: URISyntaxException) {
                return null
            }
            val host = uri.host ?: return null
            if (!uri.scheme.equals("https", ignoreCase = true) ||
                uri.rawUserInfo != null || uri.port !in -1..65535) return null
            return CanonicalTranscriptLink(host, uri.toASCIIString())
        }
    }
}
