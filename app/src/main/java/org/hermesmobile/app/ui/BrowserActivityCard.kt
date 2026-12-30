package org.hermesmobile.app.ui

import android.os.SystemClock
import android.text.format.DateUtils
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.delay
import org.hermesmobile.app.data.*

internal data class ObservedBrowserTimeline(
    val owner: CanonicalFeedOwner,
    val timeline: BrowserTimeline,
    val readAt: Long,
    val connected: Boolean = true
) {
    fun sameBoundary(other: ObservedBrowserTimeline?) = other != null && owner == other.owner &&
        timeline.runId == other.timeline.runId && timeline.latest == other.timeline.latest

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
    Review("Order ready for review", "订单待审核", "Dìngdān dài shěnhé"),
    Paused("Browser paused", "浏览器已暂停", "Liúlǎnqì yǐ zàntíng"),
    Resuming("Refreshing the order for review", "正在刷新待审核的订单", "Zhèngzài shuāxīn dài shěnhé de dìngdān"),
    Saving("Saving the order", "正在保存订单", "Zhèngzài bǎocún dìngdān"),
    Stopping("Stop requested. Checking the order.", "已请求停止。正在检查订单。", "Yǐ qǐngqiú tíngzhǐ. Zhèngzài jiǎnchá dìngdān."),
    Reconciling("Stop requested during Save. Checking the receipt.", "保存期间已请求停止。正在核对凭据。", "Bǎocún qījiān yǐ qǐngqiú tíngzhǐ. Zhèngzài héduì píngjù."),
    Cancelled("Order cancelled. Nothing was saved.", "订单已取消，未保存。", "Dìngdān yǐ qǔxiāo, wèi bǎocún."),
    Pause("Pause", "暂停", "Zàntíng"),
    Resume("Resume", "继续", "Jìxù"),
    Stop("Stop", "停止", "Tíngzhǐ"),
    CheckReceipt("Stopping now may still leave a saved order. Check the receipt.", "现在停止仍可能保存订单。请核对凭据。", "Xiànzài tíngzhǐ réng kěnéng bǎocún dìngdān. Qǐng héduì píngjù."),
    ControlSending("Sending request…", "正在发送请求…", "Zhèngzài fāsòng qǐngqiú…"),
    ControlPending("Request received. Waiting for browser confirmation.", "已收到请求。正在等待浏览器确认。", "Yǐ shōudào qǐngqiú. Zhèngzài děngdài liúlǎnqì quèrèn."),
    ControlRefused("Request declined. Check the latest step.", "请求被拒绝。请查看最新步骤。", "Qǐngqiú bèi jùjué. Qǐng chákàn zuìxīn bùzhòu."),
    ControlUnknown("Request status unknown. Check the latest step before trying again.", "请求状态未知。请先查看最新步骤。", "Qǐngqiú zhuàngtài wèizhī. Qǐng xiān chákàn zuìxīn bùzhòu."),
    Saved("Order saved. Checking the receipt.", "订单已保存，正在核对凭据。", "Dìngdān yǐ bǎocún, zhèngzài héduì píngjù."),
    Verified("Saved order verified", "已核实保存的订单", "Yǐ héshí bǎocún de dìngdān"),
    Denied("Order declined", "订单已拒绝", "Dìngdān yǐ jùjué"),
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
    SaveReview("Save this order once?", "仅保存此订单一次？", "Jǐn bǎocún cǐ dìngdān yí cì?"),
    Fields("Item {sku} · Qty {quantity} · Pickup {pickup} · £{total}",
        "商品 {sku} · 数量 {quantity} · 取货点 {pickup} · £{total}",
        "Shāngpǐn {sku} · Shùliàng {quantity} · Qǔhuò diǎn {pickup} · £{total}")
}

private fun BrowserStep.words() = when (this) {
    BrowserStep.Received -> BrowserWords.Received
    BrowserStep.GatewayStarted -> BrowserWords.Started
    BrowserStep.Catalogue -> BrowserWords.Catalogue
    BrowserStep.Review -> BrowserWords.Review
    BrowserStep.Paused -> BrowserWords.Paused
    BrowserStep.Resuming -> BrowserWords.Resuming
    BrowserStep.Saving -> BrowserWords.Saving
    BrowserStep.Stopping -> BrowserWords.Stopping
    BrowserStep.Reconciling -> BrowserWords.Reconciling
    BrowserStep.Cancelled -> BrowserWords.Cancelled
    BrowserStep.Saved -> BrowserWords.Saved
    BrowserStep.Verified -> BrowserWords.Verified
    BrowserStep.Denied -> BrowserWords.Denied
}

@Composable
internal fun BrowserActivityCard(
    observation: ObservedBrowserTimeline,
    online: Boolean,
    review: BrowserReview? = null,
    feedback: BrowserDecisionFeedback? = null,
    decide: ((BrowserReview, BrowserReviewChoice) -> Unit)? = null,
    control: ((BrowserControl) -> Unit)? = null,
    controlFeedback: BrowserDecisionFeedback? = null
) {
    val timeline = observation.timeline
    val last = timeline.latest ?: return
    var clock by remember(observation.owner, timeline.runId) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(observation.readAt, online, last.step.finished) {
        clock = SystemClock.elapsedRealtime()
        while (online && !last.step.finished) {
            delay(1_000)
            clock = SystemClock.elapsedRealtime()
        }
    }
    val elapsed = clock - observation.readAt
    val progress = timeline.progress(online && observation.connected, elapsed)
    val offer = review?.takeIf {
        online && observation.connected && decide != null && controlFeedback == null &&
            it.matches(observation.owner, timeline) && it.fresh(clock)
    }
    var showReview by remember(offer?.id) { mutableStateOf(false) }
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
            Text(label(last.step.words()), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium)
            last.order?.let { Text(browserOrderLabel(it), style = MaterialTheme.typography.bodySmall) }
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
            if (control != null && online && observation.connected && controlFeedback == null &&
                BrowserControl.Stop.available(last.step)) {
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    for (command in BrowserControl.entries) {
                        if (!command.available(last.step)) continue
                        val words = when (command) {
                            BrowserControl.Pause -> BrowserWords.Pause
                            BrowserControl.Resume -> BrowserWords.Resume
                            BrowserControl.Stop -> BrowserWords.Stop
                        }
                        TextButton({ control(command) }, Modifier.testTag("browser-control-" + command.wire)) {
                            Text(label(words))
                        }
                    }
                }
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

@Composable
private fun browserOrderLabel(order: BrowserOrder): String {
    val pence = (order.totalPence % 100).toString().padStart(2, '0')
    val total = (order.totalPence / 100).toString() + "." + pence
    return label(BrowserWords.Fields).replace("{sku}", order.sku).replace("{quantity}", order.quantity.toString())
        .replace("{pickup}", order.pickup).replace("{total}", total)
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
                TextButton(close) { Text(label(Words.Cancel)) }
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
