package org.hermesmobile.app.background

import android.app.KeyguardManager
import android.content.Context
import androidx.lifecycle.Lifecycle

internal fun Context.mayPresentPrivateNotification(lifecycle: Lifecycle): Boolean {
    if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return false
    val keyguard = getSystemService(KeyguardManager::class.java) ?: return false
    return !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked
}
