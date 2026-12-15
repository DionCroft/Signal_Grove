package org.hermesmobile.app.ui

import org.hermesmobile.app.data.Conversation

internal enum class NoticeRouteResult { Open, ReaderOnly, Occupied }

/** Created only by the verified alert's Continue button. Never save titles, keys or a sign-in to a Bundle. */
internal class MessengerNoticeRoute private constructor(
    val selection: CanonicalViewerSelection,
    private val generation: Long,
    private val previous: String,
    val key: String
) {
    fun current(
        scope: String, connectionGeneration: Long, signedIn: CanonicalViewerSelection?,
        selected: String, rows: List<Conversation>
    ) = signedIn == selection && generation == connectionGeneration && previous == selected &&
        exactRow(selection, scope, rows)?.key == key

    override fun toString() = "MessengerNoticeRoute(redacted)"

    companion object {
        private fun exactRow(
            selection: CanonicalViewerSelection, scope: String, rows: List<Conversation>
        ): Conversation? {
            if (selection.approval != null || selection.sourceProject != null || selection.target.apiScope != scope ||
                !selection.target.url.startsWith("https://") || selection.sessionId.isBlank()) return null
            val row = rows.singleOrNull { it.scope == scope && it.remoteId == selection.sessionId } ?: return null
            return row.takeIf { !it.hidden && it.key.isNotBlank() && canContinueShared(it) &&
                (it.status == "idle" || it.status in org.hermesmobile.app.data.RunStates.terminal) }
        }

        fun prepare(
            selection: CanonicalViewerSelection, scope: String, generation: Long, selected: String,
            rows: List<Conversation>
        ): MessengerNoticeRoute? = exactRow(selection, scope, rows)?.let {
            MessengerNoticeRoute(selection, generation, selected, it.key)
        }
    }
}

internal fun HermesViewModel.canOpenNotice() = !connecting.value && !busy.value && !controlBusy.value &&
    !jobBusy.value && !imageLoading.value && imageDraft.value == null && draft.value.isEmpty() &&
    notebookHandoffDraft.value == null
