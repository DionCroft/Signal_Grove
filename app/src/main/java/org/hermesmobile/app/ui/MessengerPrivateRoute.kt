package org.hermesmobile.app.ui

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.net.URI

private enum class RouteHelp(
    override val en: String, override val zh: String, override val pin: String
) : LocalizedText {
    Open("Check connection in Tailscale", "打开 Tailscale 检查连接", "Dǎkāi Tailscale jiǎnchá liánjiē"),
    Manual("Open Tailscale manually, check the VPN, then return here and refresh.",
        "请手动打开 Tailscale，检查 VPN，然后返回刷新。",
        "Qǐng shǒudòng dǎkāi Tailscale, jiǎnchá VPN, ránhòu fǎnhuí shuāxīn.")
}

internal fun messengerTailnetAddress(value: String): Boolean {
    val uri = try { URI(value) } catch (_: java.net.URISyntaxException) { return false }
    val host = uri.host?.lowercase()?.removeSuffix(".") ?: return false
    return uri.scheme.equals("https", ignoreCase = true) && uri.rawUserInfo == null &&
        uri.rawQuery == null && uri.rawFragment == null && host.endsWith(".ts.net") &&
        host.removeSuffix(".ts.net").contains('.')
}

// Only open the launcher on request. Never send the API URL, thread, credentials or a VPN command.
internal const val MessengerVpnPackage = "com.tailscale.ipn"

internal fun messengerRouteIntent(launcher: ComponentName?): Intent? {
    if (launcher?.packageName != MessengerVpnPackage) return null
    return Intent.makeMainActivity(launcher).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

@Composable
internal fun MessengerRouteHelp(vm: HermesViewModel, enabled: Boolean) {
    val config by vm.preferences.collectAsStateWithLifecycle()
    if (config.demo || !messengerTailnetAddress(config.url)) return
    val context = LocalContext.current
    var unavailable by remember(config.url) { mutableStateOf(false) }
    // Returning to Messenger already triggers a fresh connection check via rememberMessengerNetwork.
    TextButton(onClick = {
        try {
            val launcher = context.packageManager.getLaunchIntentForPackage(MessengerVpnPackage)?.component
            val intent = messengerRouteIntent(launcher)
            unavailable = intent == null
            if (intent != null) context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            unavailable = true
        } catch (_: SecurityException) {
            unavailable = true
        }
    }, enabled = enabled, modifier = Modifier.fillMaxWidth().testTag("messenger-check-private-route")) {
        Text(label(if (unavailable) RouteHelp.Manual else RouteHelp.Open), style = MaterialTheme.typography.labelLarge)
    }
}
