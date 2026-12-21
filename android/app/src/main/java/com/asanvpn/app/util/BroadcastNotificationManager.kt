package com.asanvpn.app.util

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.asanvpn.app.BuildConfig
import com.asanvpn.app.MainActivity
import com.asanvpn.app.data.PreferencesManager
import com.asanvpn.app.data.VpnRepository
import com.asanvpn.app.ui.theme.isTvDevice
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class BroadcastNotificationItem(
    @SerializedName("id") val id: String = "",
    @SerializedName("title") val title: String = "",
    @SerializedName("body") val body: String = "",
    @SerializedName("target_tier") val targetTier: String = "all",
    @SerializedName("created_at") val createdAt: Long = 0L,
    @SerializedName("expires_at") val expiresAt: Long = 0L
)

data class BroadcastNotificationsResponse(
    @SerializedName("success") val success: Boolean = false,
    @SerializedName("edition") val edition: String = "mobile",
    @SerializedName("server_time") val serverTime: Long = 0L,
    @SerializedName("notifications") val notifications: List<BroadcastNotificationItem>? = null
)

object BroadcastNotificationManager {
    private const val TAG = "BroadcastNotifMgr"
    const val CHANNEL_ID = "asanvpn_broadcast_notifications"
    const val CHANNEL_NAME = "اطلاعیه‌های مهم آسان وی‌پی‌ان"
    const val MAX_SHOW_PER_CHECK = 3
    const val MAX_AGE_SECONDS = 7L * 24L * 3600L

    private val checkMutex = Mutex()

    fun isMobileEligible(context: Context): Boolean {
        if (BuildConfig.IS_TV_EDITION) return false
        return runCatching { !isTvDevice(context) }.getOrDefault(true)
    }

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
        }
        return runCatching { NotificationManagerCompat.from(context).areNotificationsEnabled() }
            .getOrDefault(true)
    }

    /**
     * Pure filtering logic (unit-testable without Android Context).
     * Excludes TV, expired items, already-seen IDs, mismatched tiers, and items older than 7 days.
     */
    internal fun filterDisplayableNotifications(
        items: List<BroadcastNotificationItem>,
        seenIds: Set<String>,
        userTier: String,
        nowEpochSec: Long,
        isTv: Boolean,
        maxCount: Int = MAX_SHOW_PER_CHECK,
        maxAgeSec: Long = MAX_AGE_SECONDS
    ): List<BroadcastNotificationItem> {
        if (isTv || items.isEmpty() || maxCount <= 0) return emptyList()
        val normalizedTier = userTier.trim().lowercase().let {
            if (it in setOf("normal", "vip", "unlimited")) it else "normal"
        }
        val oldestAllowed = if (maxAgeSec > 0L) nowEpochSec - maxAgeSec else 0L
        return items
            .filter { item ->
                item.id.isNotBlank() &&
                    item.title.isNotBlank() &&
                    item.body.isNotBlank() &&
                    item.id !in seenIds &&
                    (item.expiresAt <= 0L || item.expiresAt > nowEpochSec) &&
                    (item.createdAt <= 0L || item.createdAt >= oldestAllowed) &&
                    item.targetTier.trim().lowercase().let { t -> t.isBlank() || t == "all" || t == normalizedTier }
            }
            .sortedByDescending { it.createdAt }
            .take(maxCount)
    }

    fun ensureChannel(context: Context) {
        if (!isMobileEligible(context)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "پیام‌ها و اطلاعیه‌های همگانی مدیریت برای کاربران موبایل"
                    enableVibration(true)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    suspend fun checkAndShowNotifications(
        context: Context,
        minIntervalMs: Long = 5L * 60_000L
    ): Int {
        val appContext = context.applicationContext ?: context
        if (!isMobileEligible(appContext)) return 0

        return checkMutex.withLock {
            val prefs = PreferencesManager(appContext)
            val nowMs = System.currentTimeMillis()
            if (minIntervalMs > 0L && (nowMs - prefs.lastNotificationCheckAtMs) in 0L until minIntervalMs) {
                return@withLock 0
            }
            prefs.lastNotificationCheckAtMs = nowMs

            val repo = VpnRepository(appContext)
            val items = try {
                repo.fetchBroadcastNotifications(prefs.subscriptionTier)
            } catch (e: Exception) {
                Log.w(TAG, "Failed fetching broadcast notifications: ${e.message}")
                return@withLock 0
            }
            if (items.isEmpty()) return@withLock 0

            // Wait until notification permission is granted before marking items as seen
            if (!hasNotificationPermission(appContext)) {
                return@withLock 0
            }

            ensureChannel(appContext)
            val nowSec = nowMs / 1000L
            val toShow = filterDisplayableNotifications(
                items = items,
                seenIds = prefs.seenNotificationIds.toSet(),
                userTier = prefs.subscriptionTier,
                nowEpochSec = nowSec,
                isTv = false
            )
            if (toShow.isEmpty()) return@withLock 0

            val nm = NotificationManagerCompat.from(appContext)
            val shownIds = mutableListOf<String>()
            for (item in toShow) {
                try {
                    val openIntent = Intent(appContext, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        putExtra("from_broadcast_notification_id", item.id)
                    }
                    val pi = PendingIntent.getActivity(
                        appContext,
                        item.id.hashCode(),
                        openIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
                        .setSmallIcon(android.R.drawable.ic_dialog_info)
                        .setContentTitle(item.title)
                        .setContentText(item.body)
                        .setStyle(NotificationCompat.BigTextStyle().bigText(item.body))
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                        .setAutoCancel(true)
                        .setContentIntent(pi)
                        .build()
                    val notifId = 40000 + (item.id.hashCode() and 0x7FFF)
                    nm.notify(notifId, notification)
                    shownIds.add(item.id)
                } catch (e: SecurityException) {
                    Log.w(TAG, "POST_NOTIFICATIONS denied while displaying broadcast notification")
                    break
                } catch (e: Exception) {
                    Log.w(TAG, "Error showing broadcast notification ${item.id}: ${e.message}")
                }
            }
            if (shownIds.isNotEmpty()) {
                prefs.markNotificationsSeen(shownIds)
            }
            shownIds.size
        }
    }
}
