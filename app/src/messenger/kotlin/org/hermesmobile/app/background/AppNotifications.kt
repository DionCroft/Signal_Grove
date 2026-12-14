package org.hermesmobile.app.background

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context

/** This package has no notification permission or foreground services. Fail closed on accidental use. */
internal object AppNotifications {
    private fun unavailable(): Nothing = throw SecurityException("Background notifications are unavailable in Messenger.")

    fun post(manager: NotificationManager, id: Int, notice: Notification, tag: String? = null): Unit = unavailable()
    fun reminder(context: Context, id: Int, notice: Notification): Unit = unavailable()
    fun foreground(service: Service, id: Int, notice: Notification, type: Int): Unit = unavailable()
}
