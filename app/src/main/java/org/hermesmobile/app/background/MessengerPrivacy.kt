package org.hermesmobile.app.background

import android.content.Context
import org.hermesmobile.app.BuildConfig
import org.hermesmobile.app.MainActivity
import org.hermesmobile.app.MessengerActivity
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.data.ManagementTarget
import java.security.MessageDigest
import java.time.LocalTime

internal fun privateNotificationActivity() =
    if (BuildConfig.MESSENGER) MessengerActivity::class.java else MainActivity::class.java

internal fun Context.alertPrefs() = getSharedPreferences("messenger-alerts", Context.MODE_PRIVATE)

internal fun muteKey(target: ManagementTarget, home: String, session: String): String {
    val parts = listOf(target.apiScope, target.url, target.profile, target.actor, home, session)
    val identity = parts.joinToString("") { it.length.toString() + ":" + it }
    return "mute." + MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
        .joinToString("") { "%02x".format(it) }
}

internal fun duringQuietHours(hour: Int, start: Int, end: Int): Boolean {
    if (hour !in 0..23 || start !in 0..23 || end !in 0..23) return true
    return if (start < end) hour in start until end else hour >= start || hour < end
}

// Called again at the last possible posting boundary. Silence never counts as a read or a decision.
internal fun messengerCanNotify(context: Context, owner: CanonicalFeedOwner): Boolean {
    if (!BuildConfig.MESSENGER) return true
    return try {
        val prefs = context.alertPrefs()
        !prefs.getBoolean(muteKey(owner.target, owner.homeId, owner.sessionId), false) &&
            (!prefs.getBoolean("quiet", false) || !duringQuietHours(LocalTime.now().hour,
                prefs.getInt("start", 22), prefs.getInt("end", 7)))
    } catch (_: Exception) { false }
}
