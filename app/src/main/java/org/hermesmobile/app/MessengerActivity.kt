package org.hermesmobile.app

import android.content.Intent
import android.os.Bundle
import androidx.lifecycle.ViewModelProvider
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import org.hermesmobile.app.ui.*

/** A share is an untrusted draft candidate. It cannot open a chat, send a message or select a server. */
class MessengerActivity : ComponentActivity() {
    private val inbox get() = ViewModelProvider(this)[MessengerOutgoingInbox::class.java]

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        inbox.accept(intent, packageName)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) inbox.accept(intent, packageName)
        WindowCompat.enableEdgeToEdge(window)
        setContent {
            val vm: HermesViewModel = viewModel()
            val management: ManagementViewModel = viewModel()
            val prefs by vm.preferences.collectAsStateWithLifecycle()
            // Use compact English labels unless this device is configured for Chinese.
            val chinese = LocalConfiguration.current.locales[0]?.language == "zh"
            HermesAppTheme(prefs.copy(chinese = chinese, pinyin = false), window) {
                MessengerOutgoingHost(vm, management, inbox) { MessengerApp(vm, management) }
            }
        }
    }
}
