package org.hermesmobile.app.ui

import android.graphics.Bitmap
import android.os.SystemClock
import android.text.format.DateUtils
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.hermesmobile.app.data.*

internal data class ObservedBrowserTimeline(
    val owner: CanonicalFeedOwner,
    val timeline: BrowserTimeline,
    val readAt: Long,
    val connected: Boolean = true
) {
    fun sameBoundary(other: ObservedBrowserTimeline?) = other != null && owner == other.owner &&
        timeline.runId == other.timeline.runId && timeline.events == other.timeline.events &&
        timeline.lease == other.timeline.lease && timeline.phoneSteps == other.timeline.phoneSteps &&
        timeline.phoneOwner == other.timeline.phoneOwner && timeline.verifiedReceipt == other.timeline.verifiedReceipt

    // A frozen poll must not leave an old claim actionable. Only the server knows the lease deadline.
    fun current(elapsed: Long) = connected && timeline.matchesOwner(owner) &&
        (timeline.lease == null || elapsed - readAt in 0L until 4_000L)
    fun writable(elapsed: Long) = current(elapsed) && timeline.canControl
    fun canPropose(elapsed: Long): Boolean {
        val event = timeline.latest ?: return false
        val plan = event.plan ?: return false
        val sinceRead = elapsed - readAt
        return writable(elapsed) && sinceRead in 0L until 4_000L && timeline.phoneSteps && timeline.verifiedReceipt &&
            timeline.lease == null && plan.runId == timeline.runId &&
            plan.step == event.step && event.step in BrowserPhonePlanProtocol.Steps &&
            timeline.serverMs - event.atMs in 0L until (25_000L - sinceRead) &&
            timeline.progress(connected, sinceRead) != BrowserProgress.WorkerStalled
    }
    fun permits(command: BrowserControl, elapsed: Long) = current(elapsed) && timeline.permits(command)
    fun claimable(elapsed: Long) = current(elapsed) && timeline.lease?.status == BrowserLeaseStatus.Available &&
        (timeline.latest?.step == BrowserStep.Paused || timeline.latest?.step == BrowserStep.Review)

    override fun toString() = "ObservedBrowserTimeline(redacted)"
}

internal enum class BrowserDecisionFeedback { Sending, Recorded, Refused, Unknown }

private enum class BrowserWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Title("Browser activity · Lab", "浏览器活动 · 实验", "Liúlǎnqì huódòng · shíyàn"),
    Received("Request received", "已收到请求", "Yǐ shōudào qǐngqiú"),
    Started("Hermes picked up the request", "Hermes 已接手请求", "Hermes yǐ jiēshǒu qǐngqiú"),
    Catalogue("Opened the supply catalogue", "已打开用品目录", "Yǐ dǎkāi yòngpǐn mùlù"),
    ItemSelected("Item {sku} selected", "已选择商品 {sku}", "Yǐ xuǎnzé shāngpǐn {sku}"),
    QuantityEntered("Quantity 3 entered", "已输入数量 3", "Yǐ shūrù shùliàng 3"),
    PickupSelected("Pickup B selected", "已选择取货点 B", "Yǐ xuǎnzé qǔhuò diǎn B"),
    SelectItem("Select {sku} · £{total} for 3", "选择 {sku} · 3 件共 £{total}", "Xuǎnzé {sku} · 3 jiàn gòng £{total}"),
    EnterQuantity("Enter quantity 3", "输入数量 3", "Shūrù shùliàng 3"),
    SelectPickup("Choose Pickup B", "选择取货点 B", "Xuǎnzé qǔhuò diǎn B"),
    RequestReview("Request order review", "请求审核订单", "Qǐngqiú shěnhé dìngdān"),
    StepUnavailable("This step needs a fresh browser update.", "此步骤需要最新浏览器状态。", "Cǐ bùzhòu xūyào zuìxīn liúlǎnqì zhuàngtài."),
    Review("Order ready for review", "订单待审核", "Dìngdān dài shěnhé"),
    ReviewChanged("Order changed. Nothing was saved.", "订单已变更，未保存。", "Dìngdān yǐ biàngēng, wèi bǎocún."),
    Compare("Compare details", "对比详情", "Duìbǐ xiángqíng"),
    NoComparison("Order details unavailable.", "无法获取订单详情。", "Wúfǎ huòqǔ dìngdān xiángqíng."),
    NewVersion("New order version. All values match.", "订单版本已更新，各项值均相同。", "Dìngdān bǎnběn yǐ gēngxīn, gè xiàng zhí jūn xiāngtóng."),
    ChangedCount("{count} fields changed.", "有 {count} 项变更。", "Yǒu {count} xiàng biàngēng."),
    SkuChange("SKU changed from {before} to {after}.", "商品编号从 {before} 改为 {after}。", "Shāngpǐn biānhào cóng {before} gǎi wéi {after}."),
    QuantityChange("Quantity changed from {before} to {after}.", "数量从 {before} 改为 {after}。", "Shùliàng cóng {before} gǎi wéi {after}."),
    PickupChange("Pickup changed from {before} to {after}.", "取货点从 {before} 改为 {after}。", "Qǔhuò diǎn cóng {before} gǎi wéi {after}."),
    TotalChange("Total changed from {before} to {after}.", "总额从 {before} 改为 {after}。", "Zǒng'é cóng {before} gǎi wéi {after}."),
    Sku("SKU", "商品编号", "Shāngpǐn biānhào"),
    Quantity("Quantity", "数量", "Shùliàng"),
    Pickup("Pickup", "取货点", "Qǔhuò diǎn"),
    Total("Total", "总额", "Zǒng'é"),
    Requested("Requested", "请求值", "Qǐngqiú zhí"),
    Observed("Observed", "实际值", "Shíjì zhí"),
    Changed("Changed", "已更改", "Yǐ gēnggǎi"),
    Paused("Browser paused", "浏览器已暂停", "Liúlǎnqì yǐ zàntíng"),
    Resuming("Refreshing the order for review", "正在刷新待审核的订单", "Zhèngzài shuāxīn dài shěnhé de dìngdān"),
    Saving("Saving the order", "正在保存订单", "Zhèngzài bǎocún dìngdān"),
    Stopping("Stop requested. Checking the order.", "已请求停止。正在检查订单。", "Yǐ qǐngqiú tíngzhǐ. Zhèngzài jiǎnchá dìngdān."),
    Reconciling("Stop requested during Save. Checking the receipt.", "保存期间已请求停止。正在核对凭据。", "Bǎocún qījiān yǐ qǐngqiú tíngzhǐ. Zhèngzài héduì píngjù."),
    Cancelled("Order cancelled. Nothing was saved.", "订单已取消，未保存。", "Dìngdān yǐ qǔxiāo, wèi bǎocún."),
    Pause("Pause", "暂停", "Zàntíng"),
    Resume("Resume", "继续", "Jìxù"),
    LastOrder("Last reviewed order", "上次审核的订单", "Shàng cì shěnhé de dìngdān"),
    ChoosePickup("Pickup on resume", "继续时的取货点", "Jìxù shí de qǔhuò diǎn"),
    PendingPickup("Pickup {pickup} pending", "取货点 {pickup} 待确认", "Qǔhuò diǎn {pickup} dài quèrèn"),
    RefreshReview("Resume to request a new review.", "继续以请求重新审核。", "Jìxù yǐ qǐngqiú chóngxīn shěnhé."),
    Stop("Stop", "停止", "Tíngzhǐ"),
    CheckReceipt("Stopping now may still leave a saved order. Check the receipt.", "现在停止仍可能保存订单。请核对凭据。", "Xiànzài tíngzhǐ réng kěnéng bǎocún dìngdān. Qǐng héduì píngjù."),
    Busy("Another device has control", "其他设备正在控制", "Qítā shèbèi zhèngzài kòngzhì"),
    Acquire("Take control for 12 seconds", "接管 12 秒", "Jiēguǎn 12 miǎo"),
    Held("This device has control", "本机正在控制", "Běnjī zhèngzài kòngzhì"),
    StopOnly("Approved. You can still request a stop.", "已批准。仍可请求停止。", "Yǐ pīzhǔn. Réng kě qǐngqiú tíngzhǐ."),
    Checking("Checking browser control…", "正在核实浏览器控制权…", "Zhèngzài héshí liúlǎnqì kòngzhìquán…"),
    ControlSending("Sending request…", "正在发送请求…", "Zhèngzài fāsòng qǐngqiú…"),
    ControlPending("Request received. Waiting for browser confirmation.", "已收到请求。正在等待浏览器确认。", "Yǐ shōudào qǐngqiú. Zhèngzài děngdài liúlǎnqì quèrèn."),
    ControlRefused("Request declined. Check the latest step.", "请求被拒绝。请查看最新步骤。", "Qǐngqiú bèi jùjué. Qǐng chákàn zuìxīn bùzhòu."),
    ControlUnknown("Request status unknown. Check the latest step before trying again.", "请求状态未知。请先查看最新步骤。", "Qǐngqiú zhuàngtài wèizhī. Qǐng xiān chákàn zuìxīn bùzhòu."),
    Saved("Order saved. Checking the receipt.", "订单已保存，正在核对凭据。", "Dìngdān yǐ bǎocún, zhèngzài héduì píngjù."),
    Verified("Saved order verified", "已核实保存的订单", "Yǐ héshí bǎocún de dìngdān"),
    Reference("Receipt {reference}", "收据 {reference}", "Shōujù {reference}"),
    VerifiedNote("If a reply disagrees, trust this receipt. Do not submit again.",
        "如回复与收据不符，请以收据为准。请勿重复提交。",
        "Rú huífù yǔ shōujù bù fú, qǐng yǐ shōujù wéi zhǔn. Qǐng wù chóngfù tíjiāo."),
    DeniedNote("No order was saved, even if a reply says otherwise.",
        "订单未保存，即使回复称已保存。", "Dìngdān wèi bǎocún, jíshǐ huífù chēng yǐ bǎocún."),
    Denied("Order declined", "订单已拒绝", "Dìngdān yǐ jùjué"),
    Expired("Order review expired", "订单审核已过期", "Dìngdān shěnhé yǐ guòqī"),
    WrongProfile("Order profile mismatch", "订单配置文件不匹配", "Dìngdān pèizhì wénjiàn bù pǐpèi"),
    Revoked("Order approval revoked", "订单批准已撤销", "Dìngdān pīzhǔn yǐ chèxiāo"),
    Waiting("Still waiting for Hermes to pick up the request", "仍在等待 Hermes 接手请求", "Réng zài děngdài Hermes jiēshǒu qǐngqiú"),
    Stalled("Browser runner stopped reporting", "浏览器执行器已停止报告", "Liúlǎnqì zhíxíngqì yǐ tíngzhǐ bàogào"),
    Unchanged("No new browser activity", "没有新的浏览器活动", "Méiyǒu xīn de liúlǎnqì huódòng"),
    Disconnected("Browser activity connection lost", "浏览器活动连接已断开", "Liúlǎnqì huódòng liánjiē yǐ duànkāi"),
    StepAge("Last confirmed {age} ago", "上次确认于 {age} 前", "Shàng cì quèrèn yú {age} qián"),
    Inspect("Review exact order", "审核具体订单", "Shěnhé jùtǐ dìngdān"),
    Sending("Recording your decision…", "正在记录你的决定…", "Zhèngzài jìlù nǐ de juédìng…"),
    Recorded("Decision recorded. Waiting for the browser result.", "已记录决定，等待浏览器结果。", "Yǐ jìlù juédìng, děngdài liúlǎnqì jiéguǒ."),
    Refused("The review is no longer available.", "此审核已不可用。", "Cǐ shěnhé yǐ bù kěyòng."),
    Unknown("Decision status is unknown. Check the browser result before trying again.", "决定状态未知。请先查看浏览器结果。", "Juédìng zhuàngtài wèizhī. Qǐng xiān chákàn liúlǎnqì jiéguǒ."),
    Preview("Order page preview", "订单页面预览", "Dìngdān yèmiàn yùlǎn"),
    SaveReview("Save this order once?", "仅保存此订单一次？", "Jǐn bǎocún cǐ dìngdān yí cì?"),
    Fields("Item {sku} · Qty {quantity} · Pickup {pickup} · £{total}",
        "商品 {sku} · 数量 {quantity} · 取货点 {pickup} · £{total}",
        "Shāngpǐn {sku} · Shùliàng {quantity} · Qǔhuò diǎn {pickup} · £{total}")
}

private fun BrowserStep.words(reason: BrowserClosureReason? = null) = when (this) {
    BrowserStep.Received -> BrowserWords.Received
    BrowserStep.GatewayStarted -> BrowserWords.Started
    BrowserStep.Catalogue -> BrowserWords.Catalogue
    BrowserStep.ItemSelected -> BrowserWords.ItemSelected
    BrowserStep.QuantityEntered -> BrowserWords.QuantityEntered
    BrowserStep.PickupSelected -> BrowserWords.PickupSelected
    BrowserStep.Review -> BrowserWords.Review
    BrowserStep.ReviewChanged -> BrowserWords.ReviewChanged
    BrowserStep.Paused -> BrowserWords.Paused
    BrowserStep.Resuming -> BrowserWords.Resuming
    BrowserStep.Saving -> BrowserWords.Saving
    BrowserStep.Stopping -> BrowserWords.Stopping
    BrowserStep.Reconciling -> BrowserWords.Reconciling
    BrowserStep.Cancelled -> BrowserWords.Cancelled
    BrowserStep.Saved -> BrowserWords.Saved
    BrowserStep.Verified -> BrowserWords.Verified
    BrowserStep.Denied -> when (reason) {
        BrowserClosureReason.Expired -> BrowserWords.Expired
        BrowserClosureReason.WrongProfile -> BrowserWords.WrongProfile
        BrowserClosureReason.Revoked -> BrowserWords.Revoked
        null -> BrowserWords.Denied
    }
}

@Composable
internal fun BrowserActivityCard(
    observation: ObservedBrowserTimeline,
    online: Boolean,
    review: BrowserReview? = null,
    feedback: BrowserDecisionFeedback? = null,
    decide: ((BrowserReview, BrowserReviewChoice) -> Unit)? = null,
    control: ((BrowserControl) -> Unit)? = null,
    controlFeedback: BrowserDecisionFeedback? = null,
    acquire: (() -> Unit)? = null,
    propose: (() -> Unit)? = null
) {
    val timeline = observation.timeline
    if (!timeline.matchesOwner(observation.owner)) return
    val last = timeline.latest ?: return
    // A changed order ends this run. Remove the old dialog, preview and all decision handlers.
    if (last.step == BrowserStep.ReviewChanged) {
        key(observation.owner, timeline.runId, last.sequence, timeline.lastReview?.order, last.order) {
            BrowserChangeCard(timeline.lastReview?.order, last.order)
        }
        return
    }
    var clock by remember(observation.owner, timeline.runId) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(observation.readAt, online, last.step.finished, review) {
        clock = SystemClock.elapsedRealtime()
        while (online && !last.step.finished) {
            val remaining = review?.remainingMs(clock)?.takeIf { it > 0 } ?: 1_000L
            delay(minOf(remaining, 1_000L))
            clock = SystemClock.elapsedRealtime()
        }
    }
    val elapsed = clock - observation.readAt
    val progress = timeline.progress(online && observation.connected, elapsed)
    val sampled = maxOf(clock, observation.readAt)
    val writable = online && observation.writable(sampled)
    val offer = review?.takeIf {
        writable && decide != null && controlFeedback == null &&
            it.matches(observation.owner, timeline) && it.fresh(clock)
    }
    var showReview by remember(offer?.owner, offer?.body, offer?.sequence, offer?.preview?.sha256, timeline.lease) {
        mutableStateOf(false)
    }
    val warning = when (progress) {
        BrowserProgress.WaitingForGateway -> BrowserWords.Waiting
        BrowserProgress.WorkerStalled -> BrowserWords.Stalled
        BrowserProgress.NoNewStep -> BrowserWords.Unchanged
        BrowserProgress.Disconnected -> BrowserWords.Disconnected
        BrowserProgress.Active, BrowserProgress.Finished -> null
    }
    OutlinedCard(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).testTag("browser-activity")) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(label(BrowserWords.Title), style = MaterialTheme.typography.labelMedium)
            Text(label(last.step.words(last.reason)).replace("{sku}", last.plan?.order?.sku.orEmpty()),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium)
            last.order?.let { Text(browserOrderLabel(it), style = MaterialTheme.typography.bodySmall) }
            if (timeline.verifiedReceipt) {
                if (last.step == BrowserStep.Verified && last.reference != null) {
                    Text(label(BrowserWords.Reference).replace("{reference}", last.reference),
                        Modifier.testTag("browser-receipt"), style = MaterialTheme.typography.labelLarge)
                    Text(label(BrowserWords.VerifiedNote), style = MaterialTheme.typography.bodySmall)
                } else if (last.step == BrowserStep.Denied) {
                    Text(label(BrowserWords.DeniedNote), style = MaterialTheme.typography.bodySmall)
                }
            }
            if (last.step == BrowserStep.Paused) timeline.lastReview?.order?.let { witnessed ->
                Text(label(BrowserWords.LastOrder), style = MaterialTheme.typography.labelSmall)
                Text(browserOrderLabel(witnessed), style = MaterialTheme.typography.bodySmall)
            }
            last.pickup?.let { PendingPickup(it) }
            if (online && observation.connected && timeline.lease != null && !last.step.finished) {
                val notice = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                when {
                    !observation.current(sampled) ->
                        Text(label(BrowserWords.Checking), notice, style = MaterialTheme.typography.bodySmall)
                    timeline.lease.status == BrowserLeaseStatus.Busy ->
                        Text(label(BrowserWords.Busy), notice.testTag("browser-lease-busy"),
                            style = MaterialTheme.typography.bodySmall)
                    timeline.lease.status == BrowserLeaseStatus.StopOnly && timeline.permits(BrowserControl.Stop) ->
                        Text(label(BrowserWords.StopOnly), notice.testTag("browser-lease-stop-only"),
                            style = MaterialTheme.typography.bodySmall)
                    writable ->
                        Text(label(BrowserWords.Held), notice.testTag("browser-lease-held"),
                            style = MaterialTheme.typography.bodySmall)
                    acquire != null && controlFeedback == null && observation.claimable(sampled) ->
                        TextButton(acquire, Modifier.testTag("browser-lease-acquire")) {
                            Text(label(BrowserWords.Acquire))
                        }
                }
            }
            if (last.plan != null && online && observation.connected && controlFeedback == null) {
                if (propose != null && observation.canPropose(sampled)) {
                    val action = when (last.step) {
                        BrowserStep.Catalogue -> BrowserWords.SelectItem
                        BrowserStep.ItemSelected -> BrowserWords.EnterQuantity
                        BrowserStep.QuantityEntered -> BrowserWords.SelectPickup
                        BrowserStep.PickupSelected -> BrowserWords.RequestReview
                        else -> error("Unexpected phone step")
                    }
                    TextButton({
                        if (observation.canPropose(SystemClock.elapsedRealtime())) propose()
                    }, Modifier.testTag("browser-plan-next")) {
                        Text(label(action).replace("{sku}", last.plan.order.sku)
                            .replace("{total}", last.plan.order.price()))
                    }
                } else {
                    Text(label(BrowserWords.StepUnavailable), style = MaterialTheme.typography.bodySmall)
                }
            }
            if (offer != null) {
                TextButton({ showReview = true }, Modifier.testTag("browser-review-open")) {
                    Text(label(BrowserWords.Inspect))
                }
            } else if (controlFeedback != null && !last.step.finished) {
                val words = when (controlFeedback) {
                    BrowserDecisionFeedback.Sending -> BrowserWords.ControlSending
                    BrowserDecisionFeedback.Recorded -> BrowserWords.ControlPending
                    BrowserDecisionFeedback.Refused -> BrowserWords.ControlRefused
                    BrowserDecisionFeedback.Unknown -> BrowserWords.ControlUnknown
                }
                Text(label(words), style = MaterialTheme.typography.bodySmall)
            } else if (feedback != null && last.step == BrowserStep.Review) {
                val words = when (feedback) {
                    BrowserDecisionFeedback.Sending -> BrowserWords.Sending
                    BrowserDecisionFeedback.Recorded -> BrowserWords.Recorded
                    BrowserDecisionFeedback.Refused -> BrowserWords.Refused
                    BrowserDecisionFeedback.Unknown -> BrowserWords.Unknown
                }
                Text(label(words), style = MaterialTheme.typography.bodySmall)
            }
            if (last.step == BrowserStep.Saving) {
                Text(label(BrowserWords.CheckReceipt), style = MaterialTheme.typography.bodySmall)
            }
            if (control != null && online && observation.permits(BrowserControl.Stop, sampled)) {
                BrowserControls(observation, controlFeedback, control)
            }
            warning?.let { Text(label(it), style = MaterialTheme.typography.bodySmall) }
            if (!last.step.finished) {
                val age = DateUtils.formatElapsedTime(timeline.ageMs(last.atMs, elapsed) / 1_000)
                Text(label(BrowserWords.StepAge).replace("{age}", age), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
    if (showReview && offer != null && decide != null) {
        BrowserReviewDialog(offer, close = { showReview = false }) { review, choice ->
            showReview = false
            if (review.fresh(SystemClock.elapsedRealtime())) decide(review, choice)
        }
    }
}

private class ComparedField(
    val id: String, val name: BrowserWords, val delta: BrowserWords,
    val requested: String, val observed: String
) {
    val changed = requested != observed
}

private fun BrowserOrder.price(): String =
    (totalPence / 100).toString() + "." + (totalPence % 100).toString().padStart(2, '0')

@Composable
private fun BrowserChangeCard(requested: BrowserOrder?, observed: BrowserOrder?) {
    val fields = remember(requested, observed) {
        if (requested == null || observed == null) emptyList() else listOf(
            ComparedField("sku", BrowserWords.Sku, BrowserWords.SkuChange,
                requested.sku, observed.sku),
            ComparedField("quantity", BrowserWords.Quantity, BrowserWords.QuantityChange,
                requested.quantity.toString(), observed.quantity.toString()),
            ComparedField("pickup", BrowserWords.Pickup, BrowserWords.PickupChange,
                requested.pickup, observed.pickup),
            ComparedField("total", BrowserWords.Total, BrowserWords.TotalChange,
                "£" + requested.price(), "£" + observed.price())
        ).sortedByDescending { it.changed }
    }
    val count = fields.count { it.changed }
    val summary = when {
        fields.isEmpty() -> label(BrowserWords.NoComparison)
        count == 0 -> label(BrowserWords.NewVersion)
        count == 1 -> {
            val field = fields.first()
            label(field.delta).replace("{before}", field.requested).replace("{after}", field.observed)
        }
        else -> label(BrowserWords.ChangedCount).replace("{count}", count.toString())
    }
    var expanded by remember { mutableStateOf(false) }
    OutlinedCard(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).testTag("browser-activity")) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                Text(label(BrowserStep.ReviewChanged.words()), style = MaterialTheme.typography.titleSmall)
                Text(summary, Modifier.testTag("browser-change-summary"), style = MaterialTheme.typography.bodyMedium)
            }
            if (fields.isNotEmpty()) {
                OutlinedButton({ expanded = true }, Modifier.heightIn(min = 48.dp).testTag("browser-change-details")) {
                    Text(label(BrowserWords.Compare))
                }
            }
        }
    }
    if (expanded) {
        AlertDialog(
            onDismissRequest = { expanded = false },
            text = {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val sideBySide = maxWidth >= 220.dp * LocalDensity.current.fontScale
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(label(BrowserWords.ReviewChanged), Modifier.semantics { heading() },
                            style = MaterialTheme.typography.titleMedium)
                        Text(summary, style = MaterialTheme.typography.bodyMedium)
                        fields.forEach { BrowserFieldComparison(it, sideBySide) }
                    }
                }
            },
            confirmButton = {
                TextButton({ expanded = false }, Modifier.heightIn(min = 48.dp).testTag("browser-change-close")) {
                    Text(label(Words.Close))
                }
            },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
        )
    }
}

@Composable
private fun BrowserFieldComparison(field: ComparedField, sideBySide: Boolean) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (field.changed) colors.primaryContainer else colors.surface,
        contentColor = if (field.changed) colors.onPrimaryContainer else colors.onSurface,
        border = if (field.changed) BorderStroke(2.dp, colors.onPrimaryContainer) else BorderStroke(1.dp, colors.outline)
    ) {
        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Column(Modifier.semantics(mergeDescendants = true) { heading() }) {
                Text(label(field.name), style = MaterialTheme.typography.titleSmall)
                if (field.changed) Text(label(BrowserWords.Changed), style = MaterialTheme.typography.labelMedium)
            }
            if (sideBySide) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ComparisonCell(field, true, Modifier.weight(1f))
                    ComparisonCell(field, false, Modifier.weight(1f))
                }
            } else {
                ComparisonCell(field, true, Modifier.fillMaxWidth())
                ComparisonCell(field, false, Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun ComparisonCell(field: ComparedField, requested: Boolean, modifier: Modifier) {
    val role = if (requested) "requested" else "observed"
    Column(modifier) {
        Text(label(if (requested) BrowserWords.Requested else BrowserWords.Observed),
            style = MaterialTheme.typography.labelMedium)
        Text(if (requested) field.requested else field.observed, Modifier.testTag("browser-change-$role-${field.id}"),
            style = MaterialTheme.typography.bodyLarge, fontWeight = if (field.changed) FontWeight.Bold else FontWeight.Normal)
    }
}

@Composable
private fun PendingPickup(pickup: String) {
    Text(label(BrowserWords.PendingPickup).replace("{pickup}", pickup),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun BrowserControls(
    observation: ObservedBrowserTimeline, feedback: BrowserDecisionFeedback?, control: (BrowserControl) -> Unit
) {
    val timeline = observation.timeline
    // This local draft survives heartbeats only. Picking a chip cannot send an RPC.
    var resume by remember(observation.owner, timeline.runId, timeline.events, timeline.lease) {
        mutableStateOf(BrowserControl.Resume)
    }
    val current = timeline.lastReview?.order?.pickup
    if (current != null && timeline.permits(BrowserControl.Resume)) {
        if (feedback == null) {
            Text(label(BrowserWords.ChoosePickup), style = MaterialTheme.typography.labelMedium)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (choice in listOf(BrowserControl.ResumePickupA, BrowserControl.ResumePickupB)) {
                    val pickup = checkNotNull(choice.pickup)
                    if (pickup != current && !timeline.permits(choice)) continue
                    FilterChip(
                        selected = (resume.pickup ?: current) == pickup,
                        onClick = { resume = if (pickup == current) BrowserControl.Resume else choice },
                        label = { Text(pickup) },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).testTag("browser-pickup-" + pickup)
                    )
                }
            }
        }
        if (feedback != BrowserDecisionFeedback.Refused && feedback != BrowserDecisionFeedback.Unknown) {
            resume.pickup?.let {
                PendingPickup(it)
                if (feedback == null) Text(label(BrowserWords.RefreshReview), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (feedback != null) return
    Row(Modifier.horizontalScroll(rememberScrollState())) {
        if (timeline.permits(BrowserControl.Pause)) {
            TextButton({ control(BrowserControl.Pause) }, Modifier.testTag("browser-control-pause")) {
                Text(label(BrowserWords.Pause))
            }
        }
        if (timeline.permits(resume)) {
            TextButton({ control(resume) }, Modifier.testTag("browser-control-resume")) {
                Text(label(BrowserWords.Resume))
            }
        }
        TextButton({
            resume = BrowserControl.Resume
            control(BrowserControl.Stop)
        }, Modifier.testTag("browser-control-stop")) {
            Text(label(BrowserWords.Stop))
        }
    }
}

@Composable
private fun browserOrderLabel(order: BrowserOrder): String {
    return label(BrowserWords.Fields).replace("{sku}", order.sku).replace("{quantity}", order.quantity.toString())
        .replace("{pickup}", order.pickup).replace("{total}", order.price())
}

internal fun decodeBrowserReviewPreview(preview: BrowserReviewPreview): Bitmap? = try {
    preview.decode { bytes ->
        decodeCanonicalRaster(bytes, "image/png")?.takeIf {
            it.width == preview.width && it.height == preview.height
        }
    }
} catch (_: RuntimeException) {
    // Native decoding may reject a damaged stream. The exact typed fields remain authoritative.
    null
}

@Composable
private fun BrowserReviewDialog(
    review: BrowserReview,
    close: () -> Unit,
    decide: (BrowserReview, BrowserReviewChoice) -> Unit
) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text(label(BrowserWords.SaveReview)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(browserOrderLabel(review.order))
                Text(review.destination, style = MaterialTheme.typography.bodySmall)
                review.preview?.let { preview ->
                    key(review.owner, preview.reviewId, preview.sequence, preview.sha256) {
                        val bitmap by produceState<Bitmap?>(null) {
                            value = withContext(Dispatchers.Default) { decodeBrowserReviewPreview(preview) }
                        }
                        bitmap?.let {
                            Image(it.asImageBitmap(), label(BrowserWords.Preview),
                                Modifier.fillMaxWidth().aspectRatio(preview.width.toFloat() / preview.height)
                                    .testTag("browser-review-preview"))
                        }
                    }
                }
                TextButton(close, Modifier.testTag("browser-review-cancel")) { Text(label(Words.Cancel)) }
            }
        },
        confirmButton = {
            TextButton({ decide(review, BrowserReviewChoice.AllowOnce) }, Modifier.testTag("browser-review-allow")) {
                Text(label(Words.AllowOnce))
            }
        },
        dismissButton = {
            TextButton({ decide(review, BrowserReviewChoice.Deny) }, Modifier.testTag("browser-review-deny")) {
                Text(label(Words.Deny))
            }
        },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
    )

}
