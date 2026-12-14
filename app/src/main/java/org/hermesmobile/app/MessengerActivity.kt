package org.hermesmobile.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import org.hermesmobile.app.ui.*

/** Separate launcher. No local AI, share intents, background jobs or release updater. */
class MessengerActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.enableEdgeToEdge(window)
        setContent {
            val vm: HermesViewModel = viewModel()
            val management: ManagementViewModel = viewModel()
            val prefs by vm.preferences.collectAsStateWithLifecycle()
            // Use compact English labels unless this device is configured for Chinese.
            val chinese = LocalConfiguration.current.locales[0]?.language == "zh"
            HermesAppTheme(prefs.copy(chinese = chinese, pinyin = false), window) {
                MessengerApp(vm, management)
            }
        }
    }
}
