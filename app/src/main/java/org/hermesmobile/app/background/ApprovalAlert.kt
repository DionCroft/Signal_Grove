package org.hermesmobile.app.background

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.hermesmobile.app.BuildConfig
import org.hermesmobile.app.HermesApplication
import org.hermesmobile.app.MainActivity
import org.hermesmobile.app.R
import org.hermesmobile.app.data.AppPreferences
import org.hermesmobile.app.data.CanonicalApprovalNotice
import org.hermesmobile.app.data.CanonicalFeedOwner
import org.hermesmobile.app.data.NotificationReceipt
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.data.StoredManagementLogin
import org.hermesmobile.app.network.OkHttpHermesApiClient
import org.hermesmobile.app.network.SharedApproval
import org.hermesmobile.app.network.SharedChatProtocol
import org.hermesmobile.app.ui.Words
import org.hermesmobile.app.ui.localized
import java.security.MessageDigest

/** Navigation hint only. The current authority supplies and revalidates all review details. */
internal data class ApprovalAlertKey(val digest: String, val generation: Long) {
    val value get() = "$digest.$generation"
    val notificationTag get() = "approval:$value"
    val postedReceipt get() = "approval-posted-v2:$value"
    val closedReceipt get() = "approval-closed-v1:$value"

    fun matches(notice: CanonicalApprovalNotice): Boolean {
        val owner = notice.binding
        return notice.request.reviewable && digest == fingerprint(
            owner.target, owner.homeId, owner.profileId, owner.instanceId, owner.authorityEpoch,
            notice.session.sessionId, notice.request.alertFingerprint
        )
    }

    companion object {
        private val pattern = Regex("([a-f0-9]{64})\\.(0|[1-9][0-9]{0,18})")
        fun parse(value: String?): ApprovalAlertKey? {
            val match = value?.takeIf { it.length <= 84 }?.let(pattern::matchEntire) ?: return null
            return ApprovalAlertKey(match.groupValues[1], match.groupValues[2].toLongOrNull() ?: return null)
        }

        fun from(owner: CanonicalFeedOwner, approval: SharedApproval): ApprovalAlertKey {
            val request = SharedChatProtocol.approvalFingerprint(
                approval.id, approval.command, approval.description, approval.choices
            )
            return ApprovalAlertKey(fingerprint(owner.target, owner.homeId, owner.profileId, owner.instanceId,
                owner.authorityEpoch, owner.sessionId, request), approval.generation)
        }

        private fun fingerprint(
            target: ManagementTarget, home: String, profile: String, instance: String, epoch: Long,
            session: String, request: String
        ): String {
            val fields = listOf("approval-alert-v1", target.apiScope, target.url, target.profile,
                target.actor, home, profile, instance, epoch.toString(), session, request)
            val data = fields.joinToString("") { "${it.length}:$it" }
            return MessageDigest.getInstance("SHA-256").digest(data.toByteArray()).joinToString("") { "%02x".format(it) }
        }
    }
}

/** Each notification open needs a fresh lookup, even when its request key matches. */
internal class ApprovalAlertOpen(val key: ApprovalAlertKey)

/** The API connection alone can outlive several different management sign-ins.
 * Token rotation may keep the original grant, but a fresh sign-in to the same profile may not.
 */
internal fun approvalSignInCurrent(
    target: ManagementTarget, origin: StoredManagementLogin, active: StoredManagementLogin?,
    nowSeconds: Long, debugBuild: Boolean
): Boolean {
    if (active == null || origin.awaitingSignIn || active.awaitingSignIn ||
        !origin.sameSelection(active) || active.tokens.expiresAt <= nowSeconds ||
        target.apiScope != active.scope || target.profile != active.profile ||
        target.actor != active.tokens.provider + " · " + active.tokens.userId) return false
    val base = try {
        OkHttpHermesApiClient.validateBaseUrl(active.url, active.debugHttp, debugBuild)
    } catch (_: IllegalArgumentException) {
        return false
    }
    return target.url == base.toString()
}

internal object ApprovalAlert {
    private val delivery = ApprovalAlertDelivery()
    private const val action = "org.hermesmobile.app.action.REVIEW_APPROVAL"
    private const val scheme = "signal-grove-approval"
    private const val host = "review"

    fun read(intent: Intent): ApprovalAlertOpen? {
        val uri = intent.data ?: return null
        val key = uri.pathSegments.singleOrNull()?.let(ApprovalAlertKey::parse) ?: return null
        return key.takeIf { intent.action == action && uri == uri(key) }?.let(::ApprovalAlertOpen)
    }

    private fun uri(key: ApprovalAlertKey): Uri = Uri.Builder().scheme(scheme).authority(host)
        .appendPath(key.value).build()

    /** Only the original grant can withdraw this one opaque Android tag. */
    suspend fun withdraw(
        app: HermesApplication, owner: CanonicalFeedOwner, key: ApprovalAlertKey, origin: StoredManagementLogin
    ): Unit = withContext(Dispatchers.IO) {
        val manager = app.getSystemService(NotificationManager::class.java)
        val dao = app.database.dao()
        delivery.settle(
            key = key,
            allowed = {
                approvalSignInCurrent(owner.target, origin, app.credentials.activeManagement(owner.target.apiScope),
                    System.currentTimeMillis() / 1_000, BuildConfig.DEBUG)
            },
            recordClosed = {
                // A posted receipt already prevents duplicates. A closure first needs a separate
                // marker so a delayed monitor read cannot recreate the exact alert.
                if (!dao.notificationPosted(key.postedReceipt)) {
                    dao.claimNotification(NotificationReceipt(key.closedReceipt, System.currentTimeMillis()))
                }
            },
            cancel = { tag -> manager.cancel(tag, 0) }
        )
    }

    suspend fun post(
        app: HermesApplication, owner: CanonicalFeedOwner, request: SharedApproval,
        origin: StoredManagementLogin, monitorCurrent: (() -> Boolean)? = null
    ): Unit = withContext(Dispatchers.IO) {
        fun allowed(prefs: AppPreferences) =
            messengerCanNotify(app, owner) && prefs.notifications && !prefs.demo &&
                (monitorCurrent?.invoke() ?: prefs.monitorRuns) && BackgroundChecks.permitted(app) &&
                approvalSignInCurrent(
                    owner.target, origin, app.credentials.activeManagement(owner.target.apiScope),
                    System.currentTimeMillis() / 1_000, BuildConfig.DEBUG
                )

        val preferences = app.preferences.flow.first()
        if (!allowed(preferences)) return@withContext
        BackgroundChecks.channel(app, preferences)
        val manager = app.getSystemService(NotificationManager::class.java)
        val key = ApprovalAlertKey.from(owner, request)
        val tag = key.notificationTag
        val dao = app.database.dao()
        val intent = Intent(app, privateNotificationActivity()).setAction(action).setData(uri(key))
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = PendingIntent.getActivity(app, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        val title = app.getString(R.string.app_name)
        val text = Words.ApprovalAlertText.localized(preferences)
        val public = NotificationCompat.Builder(app, BackgroundChecks.CHANNEL)
            .setLocalOnly(true)
            .setSmallIcon(R.drawable.ic_notification).setContentTitle(title).setContentText(text).build()
        val alert = NotificationCompat.Builder(app, BackgroundChecks.CHANNEL)
            .setLocalOnly(true)
            .setSmallIcon(R.drawable.ic_notification).setContentTitle(title).setContentText(text)
            .setContentIntent(open).setAutoCancel(false).setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(public).build()

        delivery.post(
            allowed = {
                allowed(app.preferences.flow.first()) &&
                    manager.getNotificationChannel(BackgroundChecks.CHANNEL)?.let {
                        it.importance != NotificationManager.IMPORTANCE_NONE
                    } == true
            },
            key = key,
            alreadyPosted = { dao.notificationPosted(key.postedReceipt) || dao.notificationPosted(key.closedReceipt) },
            notify = {
                try {
                    AppNotifications.post(manager, 0, alert, tag)
                    true
                } catch (_: SecurityException) {
                    false
                }
            },
            recordPosted = {
                dao.claimNotification(NotificationReceipt(key.postedReceipt, System.currentTimeMillis()))
            },
            withdraw = { manager.cancel(tag, 0) }
        )
    }
}
