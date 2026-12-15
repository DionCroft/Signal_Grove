package org.hermesmobile.app.ui

import org.hermesmobile.app.network.ExactQuestion

import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.hermesmobile.app.data.ProjectActionBinding
import org.hermesmobile.app.data.ProjectActionJournal
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.network.SharedApproval
import org.hermesmobile.app.network.SharedPromptStatus
import org.hermesmobile.app.network.ConfirmedApproval

/**
 * A live decision observation is independent of prompt receipts. Neither the command nor the
 * answer is stored on disk. A settlement alone says nothing about who answered or what ran.
 */
internal class SharedDecisionReceipt(
    val owner: CanonicalFeedOwner,
    val requestId: String,
    val generation: Long,
    val status: LocalizedText
) {
    fun matches(request: SharedApproval) = requestId == request.id && generation == request.generation

    fun settled(payload: JsonObject): SharedDecisionReceipt {
        if (status != Words.SharedApprovalUnknown && status != DecisionWords.Waiting) return this
        if (payload["prompt_id"] != JsonPrimitive(requestId) ||
            payload["execution_generation"] != JsonPrimitive(generation)) return this
        return SharedDecisionReceipt(owner, requestId, generation, DecisionWords.Closed)
    }

    fun interrupted() = if (status == DecisionWords.Waiting)
        SharedDecisionReceipt(owner, requestId, generation, Words.SharedApprovalUnknown) else this

    override fun toString() = "SharedDecisionReceipt(redacted)"
}

/** Both the alert viewer and the Messenger chat spend the same pre-existing, private marker. */
internal class SharedDecisionStore(root: File, private val io: CoroutineDispatcher = Dispatchers.IO) {
    private val guard = MessengerDecisionGuard(root)

    private val projects = ProjectActionJournal(root)

    suspend fun projectReservation(claim: ProjectActionBinding) = withContext(io) { projects.lookup(claim) }

    suspend fun reserveProject(claim: ProjectActionBinding, actionId: String) =
        withContext(io) { projects.reserve(claim, actionId) }

    private val questions = MessengerDecisionGuard(File(root, "questions"))

    suspend fun questionBlocked(owner: CanonicalFeedOwner, q: ExactQuestion) =
        withContext(io) { questions.questionBlocked(owner, q) }

    suspend fun reserveQuestion(owner: CanonicalFeedOwner, q: ExactQuestion) =
        withContext(io) { questions.reserveQuestion(owner, q) }

    suspend fun blocked(owner: CanonicalFeedOwner, requests: List<SharedApproval>): List<SharedApproval> =
        if (requests.isEmpty()) emptyList() else withContext(io) { requests.filter { guard.blocked(owner, it) } }

    suspend fun reserve(owner: CanonicalFeedOwner, request: SharedApproval): LocalizedText? = withContext(io) {
        when {
            guard.reserve(owner, request) -> null
            guard.blocked(owner, request) -> Words.SharedApprovalUnknown
            else -> DecisionWords.StorageError
        }
    }
}

internal enum class DecisionWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Recorded("Decision recorded by Hermes", "Hermes 已记录决定", "Hermes yǐ jìlù juédìng"),
    Waiting("Waiting for Hermes to confirm this decision.", "正在等待 Hermes 确认此决定。", "Zhèngzài děngdài Hermes quèrèn cǐ juédìng."),
    Closed("Hermes closed this request. The answer is unconfirmed.", "Hermes 已关闭此请求。答复尚未确认。",
        "Hermes yǐ guānbì cǐ qǐngqiú. Dáfù shàng wèi quèrèn."),
    Scope("This decision applies only to this request and generation.", "此决定仅适用于本次请求及其执行代次。",
        "Cǐ juédìng jǐn shìyòng yú běn cì qǐngqiú jí qí zhíxíng dàicì."),
    NoWorker("The request does not verify a project, worker or workspace.", "该请求未验证项目、工作节点或工作区。",
        "Gāi qǐngqiú wèi yànzhèng xiàngmù, gōngzuò jiédiǎn huò gōngzuòqū."),
    Execution("Check task progress separately. This receipt only covers the decision.", "请另行检查任务进度。此回执仅涉及决定。",
        "Qǐng lìngxíng jiǎnchá rènwù jìndù. Cǐ huízhí jǐn shèjí juédìng."),
    Inspect("Check the outcome in Hermes. This phone will not repeat the decision.", "请在 Hermes 中核查结果。此手机不会重复提交决定。",
        "Qǐng zài Hermes zhōng héchá jiéguǒ. Cǐ shǒujī bú huì chóngfù tíjiāo juédìng."),
    StorageError("Could not protect this decision from repeat submission. Nothing was sent.", "无法防止重复提交此决定。未发送任何内容。",
        "Wúfǎ fángzhǐ chóngfù tíjiāo cǐ juédìng. Wèi fāsòng rènhé nèiróng.")
}

internal fun SharedChatState.recordedDecisions() = activity?.takeIf {
    available && it.status == SharedPromptStatus.Terminal
}?.confirmedApprovals.orEmpty().filterNot { answer ->
    approvals.any { it.id == answer.requestId }
}

internal fun SharedChatState.recoveredDecision(
    records: List<ConfirmedApproval> = recordedDecisions()
) = decision?.takeIf { local ->
    val execution = activity?.events?.lastOrNull()?.execution
    execution?.epoch == local.owner.authorityEpoch && execution.generation == local.generation &&
        records.any { it.requestId == local.requestId }
}
