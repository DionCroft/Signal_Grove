package org.hermesmobile.app.ui

import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.hermesmobile.app.background.ApprovalAlertKey
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.network.SharedApproval

/** An already attached writer stays attached. Never take a second lease to answer an alert. */
internal class ActiveApprovalReview private constructor(
    private val key: ApprovalAlertKey,
    private val reviewed: CanonicalViewerSelection,
    val request: SharedApproval,
    val owner: CanonicalFeedOwner
) {
    val selection = reviewed.copy(approval = null)

    fun current(controller: CanonicalViewerController, signedIn: CanonicalViewerSelection?): Boolean {
        if (signedIn != selection) return false
        val viewer = controller.state.value
        val snapshot = viewer.workspaceSnapshot ?: return false
        val notice = reviewed.approval ?: return false
        return viewer.phase == CanonicalViewerPhase.Following && viewer.sessionId == selection.sessionId &&
            !viewer.workspaceChanging && snapshot.owner == owner && key.matches(notice) &&
            notice.request.matches(request) && controller.sharedChat.activeApprovalCurrent(snapshot, request, key)
    }

    override fun toString() = "ActiveApprovalReview(redacted)"

    companion object {
        fun from(
            key: ApprovalAlertKey, reviewed: CanonicalViewerSelection, controller: CanonicalViewerController,
            signedIn: CanonicalViewerSelection?
        ): ActiveApprovalReview? {
            val snapshot = controller.state.value.workspaceSnapshot ?: return null
            val notice = reviewed.approval ?: return null
            val request = controller.sharedChat.state.value.approvals.singleOrNull { it.id == notice.request.id }
                ?: return null
            val owner = snapshot.owner
            if (owner.target != reviewed.target || owner.homeId != reviewed.home ||
                owner.sessionId != reviewed.sessionId) return null
            return ActiveApprovalReview(key, reviewed, request, owner).takeIf { it.current(controller, signedIn) }
        }
    }
}

@Composable
internal fun ActiveApprovalDialog(
    review: ActiveApprovalReview, controller: CanonicalViewerController,
    signedIn: () -> CanonicalViewerSelection?, close: () -> Unit
) {
    val viewer by controller.state.collectAsStateWithLifecycle()
    val live by controller.sharedChat.state.collectAsStateWithLifecycle()
    val current = { review.current(controller, signedIn()) }
    if (!current()) {
        LaunchedEffect(review) { close() }
        return
    }
    key(review) {
        // Do not attribute the attachment's directory or an earlier worker review to a later execution.
        val context = if (viewer.workspaceSnapshot?.executionGeneration == review.request.generation) viewer
            else viewer.copy(workspace = null, verifiedWorkspace = null)
        MessengerDecisionDialog(review.request, review.owner, review.selection, context, live,
            controller.sharedChat, current, close)
    }
}

/** Only an exact confirmed decision may offer to leave a restricted alert reader.
 * The normal route independently checks for a single saved chat, outstanding drafts and account changes.
 */
internal fun completedAlertChat(
    key: ApprovalAlertKey, reviewed: CanonicalViewerSelection,
    viewer: CanonicalViewerState, live: SharedChatState
): CanonicalViewerSelection? {
    val notice = reviewed.approval ?: return null
    val receipt = live.decision ?: return null
    val binding = notice.binding
    if (viewer.phase != CanonicalViewerPhase.Following || viewer.workspaceChanging || live.busy ||
        viewer.sessionId != reviewed.sessionId || reviewed.sessionId != notice.session.sessionId ||
        !key.matches(notice) || receipt.requestId != notice.request.id || key.generation != receipt.generation ||
        binding.target != reviewed.target || binding.homeId != reviewed.home ||
        receipt.owner != CanonicalFeedOwner(binding.target, binding.homeId, binding.profileId,
            binding.instanceId, reviewed.sessionId, binding.authorityEpoch) ||
        viewer.workspaceSnapshot?.owner != receipt.owner ||
        receipt.status !in listOf(Words.SharedApprovalRecorded, Words.SharedApprovalAlreadyResolved, DecisionWords.Closed))
        return null
    return reviewed.copy(approval = null)
}
