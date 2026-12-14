package org.hermesmobile.app.background

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat

/** Only built with the full manifest, which declares these services and permissions. */
internal object AppNotifications {
    fun post(manager: NotificationManager, id: Int, notice: Notification, tag: String? = null) {
        manager.notify(tag, id, notice)
    }

    fun reminder(context: Context, id: Int, notice: Notification) {
        try {
            NotificationManagerCompat.from(context).notify(id, notice)
        } catch (_: SecurityException) {
            // Permission can be revoked after the worker checked it.
        }
    }

    fun foreground(service: Service, id: Int, notice: Notification, type: Int) {
        ServiceCompat.startForeground(service, id, notice, type)
    }
}
