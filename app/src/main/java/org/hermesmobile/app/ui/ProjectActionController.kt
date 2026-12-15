package org.hermesmobile.app.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.hermesmobile.app.data.*
import org.hermesmobile.app.network.ConfirmedChoice

internal enum class ProjectActionStatus { NothingPending, Unavailable, Expired, Uncertain, InvalidJournal }

internal data class ProjectActionState(
    val binding: ProjectActionBinding,
    val busy: Boolean = false,
    val review: ProjectActionReview? = null,
    val actionId: String? = null,
    val receipt: ProjectActionReceipt? = null,
    val status: ProjectActionStatus? = null
) {
    override fun toString() = "ProjectActionState(redacted)"
}

/** One foreground review on one attachment. Reads are explicit, including after an uncertain choice. */
internal class ProjectActionController(
    private val scope: CoroutineScope,
    private val link: CanonicalViewerLink,
    private val store: SharedDecisionStore,
    binding: ProjectActionBinding,
    private val elapsedNow: () -> Long,
    private val visible: () -> Boolean,
    private val canReview: () -> Boolean
) {
    val state = MutableStateFlow(ProjectActionState(binding))
    private var closed = false
    private fun active() = !closed && visible()
    fun reviewable() = active() && canReview()
    fun close() {
        closed = true
        dismiss()
    }

    fun dismiss() {
        val before = state.value
        val review = before.review ?: return
        state.value = before.copy(review = null,
            status = if (review.isCurrent(elapsedNow())) null else ProjectActionStatus.Expired)
    }

    fun read() {
        val before = state.value
        if (before.busy || before.review != null || !active()) return
        state.value = before.copy(busy = true, status = null)
        scope.launch {
            val binding = before.binding
            var result = before.copy(status = ProjectActionStatus.InvalidJournal)
            try {
                val reserved = store.projectReservation(binding)
                if (!active()) return@launch
                if (reserved != null) {
                    if (before.actionId != null && reserved != before.actionId) return@launch
                    result = before.copy(actionId = reserved, status = ProjectActionStatus.Uncertain)
                    val receipt = link.projectReceipt(binding, reserved, before.receipt)
                    if (receipt.binding == binding && receipt.actionId == reserved)
                        result = result.copy(receipt = receipt,
                            status = if (receipt.confirmed) null else ProjectActionStatus.Uncertain)
                } else if (before.actionId == null) {
                    result = before.copy(status = ProjectActionStatus.NothingPending)
                    if (!canReview()) return@launch
                    result = before.copy(status = ProjectActionStatus.Unavailable)
                    val review = link.currentProjectAction(binding)
                    if (!reviewable()) return@launch
                    result = when {
                        review == null -> before.copy(status = ProjectActionStatus.NothingPending)
                        review.binding != binding || !review.isCurrent(elapsedNow()) ->
                            before.copy(status = ProjectActionStatus.Expired)
                        else -> before.copy(review = review, status = null)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Preserve the stage-specific safe result. Protocol or storage errors can contain private data.
            } finally {
                state.value = if (active()) result else ProjectActionState(binding)
            }
        }
    }

    fun decide(review: ProjectActionReview, choice: ConfirmedChoice) {
        val before = state.value
        if (before.busy || before.review !== review || before.binding != review.binding ||
            before.actionId != null) return
        val clean = before.copy(review = null)
        if (!reviewable() || !review.isCurrent(elapsedNow())) {
            state.value = clean.copy(status = ProjectActionStatus.Expired)
            return
        }
        state.value = clean.copy(busy = true)
        scope.launch {
            fun permitted() = reviewable() && review.isCurrent(elapsedNow())
            var result = clean.copy(status = ProjectActionStatus.InvalidJournal)
            try {
                if (!store.reserveProject(before.binding, review.actionId)) {
                    result = clean.copy(actionId = checkNotNull(store.projectReservation(before.binding)),
                        status = ProjectActionStatus.Uncertain)
                    return@launch
                }
                // A crash here may leave no receipt. The durable marker still prohibits a second write.
                result = clean.copy(actionId = review.actionId, status = ProjectActionStatus.Uncertain)
                if (!permitted()) return@launch
                val receipt = link.decideProjectAction(review, choice, ::permitted)
                if (receipt.binding == before.binding && receipt.actionId == review.actionId)
                    result = result.copy(receipt = receipt,
                        status = if (receipt.confirmed) null else ProjectActionStatus.Uncertain)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Lost acknowledgement. The only recovery operation is an explicit receipt lookup.
            } finally {
                state.value = if (active()) result else ProjectActionState(before.binding)
            }
        }
    }
}
