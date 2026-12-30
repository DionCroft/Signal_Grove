package org.hermesmobile.app.ui

import android.os.SystemClock
import android.text.format.DateUtils
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.hermesmobile.app.data.*

internal data class ObservedBrowserTimeline(
    val owner: CanonicalFeedOwner,
    val timeline: BrowserTimeline,
    val readAt: Long,
    val connected: Boolean = true
) {
    override fun toString() = "ObservedBrowserTimeline(redacted)"
}

private enum class BrowserWords(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Title("Browser activity · Lab", "浏览器活动 · 实验", "Liúlǎnqì huódòng · shíyàn"),
    Received("Request received", "已收到请求", "Yǐ shōudào qǐngqiú"),
    Started("Hermes picked up the request", "Hermes 已接手请求", "Hermes yǐ jiēshǒu qǐngqiú"),
    Catalogue("Opened the supply catalogue", "已打开用品目录", "Yǐ dǎkāi yòngpǐn mùlù"),
    Review("Order ready for review", "订单待审核", "Dìngdān dài shěnhé"),
    Saved("Order saved. Checking the receipt.", "订单已保存，正在核对凭据。", "Dìngdān yǐ bǎocún, zhèngzài héduì píngjù."),
    Verified("Saved order verified", "已核实保存的订单", "Yǐ héshí bǎocún de dìngdān"),
    Denied("Order declined", "订单已拒绝", "Dìngdān yǐ jùjué"),
    Waiting("Still waiting for Hermes to pick up the request", "仍在等待 Hermes 接手请求", "Réng zài děngdài Hermes jiēshǒu qǐngqiú"),
    Stalled("Browser runner stopped reporting", "浏览器执行器已停止报告", "Liúlǎnqì zhíxíngqì yǐ tíngzhǐ bàogào"),
    Unchanged("No new browser activity", "没有新的浏览器活动", "Méiyǒu xīn de liúlǎnqì huódòng"),
    Disconnected("Browser activity connection lost", "浏览器活动连接已断开", "Liúlǎnqì huódòng liánjiē yǐ duànkāi"),
    StepAge("Last confirmed {age} ago", "上次确认于 {age} 前", "Shàng cì quèrèn yú {age} qián"),
    Fields("Item {sku} · Qty {quantity} · Pickup {pickup} · £{total}",
        "商品 {sku} · 数量 {quantity} · 取货点 {pickup} · £{total}",
        "Shāngpǐn {sku} · Shùliàng {quantity} · Qǔhuò diǎn {pickup} · £{total}")
}

private fun BrowserStep.words() = when (this) {
    BrowserStep.Received -> BrowserWords.Received
    BrowserStep.GatewayStarted -> BrowserWords.Started
    BrowserStep.Catalogue -> BrowserWords.Catalogue
    BrowserStep.Review -> BrowserWords.Review
    BrowserStep.Saved -> BrowserWords.Saved
    BrowserStep.Verified -> BrowserWords.Verified
    BrowserStep.Denied -> BrowserWords.Denied
}

@Composable
internal fun BrowserActivityCard(observation: ObservedBrowserTimeline, online: Boolean) {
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
            last.order?.let { order ->
                val pence = (order.totalPence % 100).toString().padStart(2, '0')
                val total = "${order.totalPence / 100}.$pence"
                Text(label(BrowserWords.Fields).replace("{sku}", order.sku)
                    .replace("{quantity}", order.quantity.toString()).replace("{pickup}", order.pickup)
                    .replace("{total}", total), style = MaterialTheme.typography.bodySmall)
            }
            warning?.let { Text(label(it), style = MaterialTheme.typography.bodySmall) }
            if (!last.step.finished) {
                val age = DateUtils.formatElapsedTime(timeline.ageMs(last.atMs, elapsed) / 1_000)
                Text(label(BrowserWords.StepAge).replace("{age}", age), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}
