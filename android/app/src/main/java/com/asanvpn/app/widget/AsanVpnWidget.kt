package com.asanvpn.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.util.Log
import android.widget.RemoteViews
import com.asanvpn.app.BuildConfig
import com.asanvpn.app.MainActivity
import com.asanvpn.app.R
import com.asanvpn.app.data.PreferencesManager
import com.asanvpn.app.data.models.ConnectionState
import com.asanvpn.app.service.AsanVpnService
import java.util.Locale

object AsanVpnWidgetUpdater {
    const val ACTION_TOGGLE_VPN = "com.asanvpn.app.widget.ACTION_TOGGLE_VPN"
    private const val TAG = "AsanVpnWidget"
    private const val MIN_TRAFFIC_UPDATE_MS = 2000L

    // Exact Porcelain (Day) & Obsidian (Night) glass palette tokens
    private object Palette {
        val lightTextPrimary = 0xFF0F172A.toInt()
        val lightTextSecondary = 0xFF475569.toInt()
        val lightTextMuted = 0xFF64748B.toInt()
        val lightDownload = 0xFF059669.toInt()
        val lightUpload = 0xFF0284C7.toInt()
        val lightStatusOn = 0xFF059669.toInt()
        val lightStatusWait = 0xFFD97706.toInt()
        val lightStatusOff = 0xFF64748B.toInt()
        val lightPowerOffIcon = 0xFF334155.toInt()

        val darkTextPrimary = 0xFFF8FAFC.toInt()
        val darkTextSecondary = 0xFF94A3B8.toInt()
        val darkTextMuted = 0xFF64748B.toInt()
        val darkDownload = 0xFF34D399.toInt()
        val darkUpload = 0xFF38BDF8.toInt()
        val darkStatusOn = 0xFF34D399.toInt()
        val darkStatusWait = 0xFFFBBF24.toInt()
        val darkStatusOff = 0xFF94A3B8.toInt()
        val darkPowerOffIcon = 0xFFE2E8F0.toInt()
    }

    @Volatile
    private var lastUpdateMs: Long = 0L

    @Volatile
    private var lastDownBytes: Long = 0L

    @Volatile
    private var lastUpBytes: Long = 0L

    @Volatile
    private var lastDownSpeed: String = "0 B/s"

    @Volatile
    private var lastUpSpeed: String = "0 B/s"

    @Volatile
    private var lastDownTotal: String = "0 B"

    @Volatile
    private var lastUpTotal: String = "0 B"

    fun resetTrafficCounters() {
        lastDownBytes = 0L
        lastUpBytes = 0L
        lastDownSpeed = "0 B/s"
        lastUpSpeed = "0 B/s"
        lastDownTotal = "0 B"
        lastUpTotal = "0 B"
        lastUpdateMs = 0L
    }

    fun hasActiveWidgets(context: Context): Boolean {
        if (BuildConfig.IS_TV_EDITION) return false
        return runCatching {
            val appCtx = context.applicationContext ?: context
            val mgr = AppWidgetManager.getInstance(appCtx) ?: return false
            val smallCount = mgr.getAppWidgetIds(ComponentName(appCtx, AsanVpnSmallWidgetProvider::class.java)).size
            val bigCount = mgr.getAppWidgetIds(ComponentName(appCtx, AsanVpnBigWidgetProvider::class.java)).size
            (smallCount + bigCount) > 0
        }.getOrDefault(false)
    }

    fun formatBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L)
        return when {
            b >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", b / (1024.0 * 1024.0 * 1024.0))
            b >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", b / (1024.0 * 1024.0))
            b >= 1024L -> String.format(Locale.US, "%.0f KB", b / 1024.0)
            else -> "$b B"
        }
    }

    fun formatSpeed(bytesPerSec: Long): String {
        return "${formatBytes(bytesPerSec.coerceAtLeast(0L))}/s"
    }

    /**
     * Pure traffic snapshot computation (kept internal for unit tests).
     * Returns (downSpeedText, upSpeedText, downTotalText, upTotalText).
     */
    internal fun computeTrafficDisplay(
        nowMs: Long,
        prevMs: Long,
        prevDownBytes: Long,
        prevUpBytes: Long,
        downlinkBytes: Long,
        uplinkBytes: Long
    ): Array<String> {
        val curDown = downlinkBytes.coerceAtLeast(0L)
        val curUp = uplinkBytes.coerceAtLeast(0L)
        val elapsedSec = if (prevMs > 0L) ((nowMs - prevMs) / 1000.0).coerceAtLeast(0.5) else 1.0
        val dlDelta = if (prevMs > 0L) (curDown - prevDownBytes).coerceAtLeast(0L) else 0L
        val ulDelta = if (prevMs > 0L) (curUp - prevUpBytes).coerceAtLeast(0L) else 0L
        return arrayOf(
            formatSpeed((dlDelta / elapsedSec).toLong()),
            formatSpeed((ulDelta / elapsedSec).toLong()),
            formatBytes(curDown),
            formatBytes(curUp)
        )
    }

    fun updateTraffic(context: Context, downlinkBytes: Long, uplinkBytes: Long) {
        if (BuildConfig.IS_TV_EDITION) return
        if (!hasActiveWidgets(context)) return

        val now = System.currentTimeMillis()
        val prevMs = lastUpdateMs
        if (prevMs > 0L && (now - prevMs) < MIN_TRAFFIC_UPDATE_MS) return

        val curDown = downlinkBytes.coerceAtLeast(0L)
        val curUp = uplinkBytes.coerceAtLeast(0L)
        val display = computeTrafficDisplay(
            nowMs = now,
            prevMs = prevMs,
            prevDownBytes = lastDownBytes,
            prevUpBytes = lastUpBytes,
            downlinkBytes = curDown,
            uplinkBytes = curUp
        )

        lastDownBytes = curDown
        lastUpBytes = curUp
        lastDownSpeed = display[0]
        lastUpSpeed = display[1]
        lastDownTotal = display[2]
        lastUpTotal = display[3]
        lastUpdateMs = now

        updateAll(
            context = context,
            state = AsanVpnService.tunnelStatusState.value,
            remark = AsanVpnService.currentServerRemarkFlow.value
        )
    }

    fun updateAll(
        context: Context,
        state: ConnectionState = AsanVpnService.tunnelStatusState.value,
        remark: String = AsanVpnService.currentServerRemarkFlow.value
    ) {
        if (BuildConfig.IS_TV_EDITION) return
        val appCtx = context.applicationContext ?: context
        val mgr = AppWidgetManager.getInstance(appCtx) ?: return
        val prefs = PreferencesManager(appCtx)
        val isDark = prefs.isDarkMode
        val effectiveRemark = remark.ifBlank { prefs.selectedServerRemark }.ifBlank { "سرور هوشمند" }

        val smallIds = mgr.getAppWidgetIds(ComponentName(appCtx, AsanVpnSmallWidgetProvider::class.java))
        if (smallIds.isNotEmpty()) {
            val views = buildSmallViews(appCtx, state, isDark)
            mgr.updateAppWidget(smallIds, views)
        }

        val bigIds = mgr.getAppWidgetIds(ComponentName(appCtx, AsanVpnBigWidgetProvider::class.java))
        if (bigIds.isNotEmpty()) {
            val views = buildBigViews(appCtx, state, effectiveRemark, isDark)
            mgr.updateAppWidget(bigIds, views)
        }
    }

    fun handleToggle(context: Context) {
        if (BuildConfig.IS_TV_EDITION) return
        val appCtx = context.applicationContext ?: context
        val prefs = PreferencesManager(appCtx)
        val hasPin = !prefs.savedPin.isNullOrBlank()
        val needVpnPerm = VpnService.prepare(appCtx) != null
        val cachedConfig = prefs.activeV2RayConfig

        if (!hasPin || needVpnPerm || cachedConfig.isNullOrBlank()) {
            openMainApp(appCtx)
            return
        }

        val state = AsanVpnService.tunnelStatusState.value
        val intent = if (state == ConnectionState.CONNECTED ||
            state == ConnectionState.CONNECTING ||
            state == ConnectionState.RECOVERING
        ) {
            Intent(appCtx, AsanVpnService::class.java).apply {
                action = AsanVpnService.ACTION_DISCONNECT
            }
        } else {
            Intent(appCtx, AsanVpnService::class.java).apply {
                action = AsanVpnService.ACTION_CONNECT
                putExtra(AsanVpnService.EXTRA_CONFIG, cachedConfig)
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appCtx.startForegroundService(intent)
            } else {
                appCtx.startService(intent)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Widget toggle failed; opening MainActivity: ${e.message}")
            openMainApp(appCtx)
        }
    }

    private fun openMainApp(context: Context) {
        val launch = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        runCatching { context.startActivity(launch) }
    }

    private fun openAppPendingIntent(context: Context, requestCode: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun togglePendingIntent(
        context: Context,
        providerClass: Class<out AppWidgetProvider>,
        requestCode: Int
    ): PendingIntent {
        val intent = Intent(context, providerClass).apply {
            action = ACTION_TOGGLE_VPN
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun statusStyle(state: ConnectionState, isDark: Boolean): Triple<String, Int, Int> {
        val offBtn = if (isDark) R.drawable.widget_btn_off_dark else R.drawable.widget_btn_off_light
        return when (state) {
            ConnectionState.CONNECTED -> Triple("متصل", R.drawable.widget_btn_on, R.drawable.widget_dot_on)
            ConnectionState.CONNECTING -> Triple("در حال اتصال...", R.drawable.widget_btn_connecting, R.drawable.widget_dot_connecting)
            ConnectionState.RECOVERING -> Triple("بازیابی...", R.drawable.widget_btn_connecting, R.drawable.widget_dot_connecting)
            ConnectionState.DISCONNECTED -> Triple("قطع", offBtn, R.drawable.widget_dot_off)
        }
    }

    private fun statusTextColor(state: ConnectionState, isDark: Boolean): Int {
        return when (state) {
            ConnectionState.CONNECTED -> if (isDark) Palette.darkStatusOn else Palette.lightStatusOn
            ConnectionState.CONNECTING, ConnectionState.RECOVERING -> if (isDark) Palette.darkStatusWait else Palette.lightStatusWait
            ConnectionState.DISCONNECTED -> if (isDark) Palette.darkStatusOff else Palette.lightStatusOff
        }
    }

    private fun powerIconTint(state: ConnectionState, isDark: Boolean): Int {
        return when (state) {
            ConnectionState.CONNECTED,
            ConnectionState.CONNECTING,
            ConnectionState.RECOVERING -> 0xFFFFFFFF.toInt()
            ConnectionState.DISCONNECTED -> if (isDark) Palette.darkPowerOffIcon else Palette.lightPowerOffIcon
        }
    }

    private fun buildSmallViews(context: Context, state: ConnectionState, isDark: Boolean): RemoteViews {
        val (statusText, btnBg, dotBg) = statusStyle(state, isDark)
        val statusColor = statusTextColor(state, isDark)
        val iconTint = powerIconTint(state, isDark)
        val cardBg = if (isDark) R.drawable.widget_bg_card_dark else R.drawable.widget_bg_card_light
        val pillBg = if (isDark) R.drawable.widget_pill_bg_dark else R.drawable.widget_pill_bg_light
        val textPrimary = if (isDark) Palette.darkTextPrimary else Palette.lightTextPrimary

        return RemoteViews(context.packageName, R.layout.widget_asan_vpn_small).apply {
            setInt(R.id.widget_small_card, "setBackgroundResource", cardBg)
            setInt(R.id.widget_small_status_pill, "setBackgroundResource", pillBg)
            setTextColor(R.id.widget_small_brand, textPrimary)
            setTextViewText(R.id.widget_small_status, statusText)
            setTextColor(R.id.widget_small_status, statusColor)
            setInt(R.id.widget_small_toggle, "setBackgroundResource", btnBg)
            setInt(R.id.widget_small_toggle, "setColorFilter", iconTint)
            setInt(R.id.widget_small_dot, "setBackgroundResource", dotBg)
            setOnClickPendingIntent(R.id.widget_small_root, openAppPendingIntent(context, 7101))
            setOnClickPendingIntent(
                R.id.widget_small_toggle,
                togglePendingIntent(context, AsanVpnSmallWidgetProvider::class.java, 7102)
            )
        }
    }

    private fun buildBigViews(context: Context, state: ConnectionState, remark: String, isDark: Boolean): RemoteViews {
        val (shortStatus, btnBg, dotBg) = statusStyle(state, isDark)
        val statusColor = statusTextColor(state, isDark)
        val iconTint = powerIconTint(state, isDark)
        val cardBg = if (isDark) R.drawable.widget_bg_card_dark else R.drawable.widget_bg_card_light
        val pillBg = if (isDark) R.drawable.widget_pill_bg_dark else R.drawable.widget_pill_bg_light
        val textPrimary = if (isDark) Palette.darkTextPrimary else Palette.lightTextPrimary
        val textSecondary = if (isDark) Palette.darkTextSecondary else Palette.lightTextSecondary
        val textMuted = if (isDark) Palette.darkTextMuted else Palette.lightTextMuted
        val dlColor = if (isDark) Palette.darkDownload else Palette.lightDownload
        val ulColor = if (isDark) Palette.darkUpload else Palette.lightUpload

        val showActive = state == ConnectionState.CONNECTED
        val downSpeed = if (showActive) lastDownSpeed else "0 B/s"
        val upSpeed = if (showActive) lastUpSpeed else "0 B/s"
        val downTotal = if (showActive) lastDownTotal else "0 B"
        val upTotal = if (showActive) lastUpTotal else "0 B"

        return RemoteViews(context.packageName, R.layout.widget_asan_vpn_big).apply {
            setInt(R.id.widget_big_card, "setBackgroundResource", cardBg)
            setInt(R.id.widget_big_status_pill, "setBackgroundResource", pillBg)
            setInt(R.id.widget_big_down_card, "setBackgroundResource", pillBg)
            setInt(R.id.widget_big_up_card, "setBackgroundResource", pillBg)
            setTextColor(R.id.widget_big_brand, textPrimary)
            setTextColor(R.id.widget_big_server, textSecondary)
            setTextColor(R.id.widget_big_down_arrow, dlColor)
            setTextColor(R.id.widget_big_up_arrow, ulColor)
            setTextColor(R.id.widget_big_down_label, textMuted)
            setTextColor(R.id.widget_big_up_label, textMuted)
            setTextColor(R.id.widget_big_down_speed, textPrimary)
            setTextColor(R.id.widget_big_up_speed, textPrimary)
            setTextColor(R.id.widget_big_down_total, textSecondary)
            setTextColor(R.id.widget_big_up_total, textSecondary)

            setTextViewText(R.id.widget_big_status, shortStatus)
            setTextColor(R.id.widget_big_status, statusColor)
            setTextViewText(R.id.widget_big_server, remark)
            setTextViewText(R.id.widget_big_down_speed, downSpeed)
            setTextViewText(R.id.widget_big_up_speed, upSpeed)
            setTextViewText(R.id.widget_big_down_total, downTotal)
            setTextViewText(R.id.widget_big_up_total, upTotal)
            setInt(R.id.widget_big_toggle, "setBackgroundResource", btnBg)
            setInt(R.id.widget_big_toggle, "setColorFilter", iconTint)
            setInt(R.id.widget_big_dot, "setBackgroundResource", dotBg)
            setOnClickPendingIntent(R.id.widget_big_root, openAppPendingIntent(context, 7201))
            setOnClickPendingIntent(
                R.id.widget_big_toggle,
                togglePendingIntent(context, AsanVpnBigWidgetProvider::class.java, 7202)
            )
        }
    }
}

class AsanVpnSmallWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        AsanVpnWidgetUpdater.updateAll(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == AsanVpnWidgetUpdater.ACTION_TOGGLE_VPN) {
            AsanVpnWidgetUpdater.handleToggle(context)
        }
    }
}

class AsanVpnBigWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        AsanVpnWidgetUpdater.updateAll(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == AsanVpnWidgetUpdater.ACTION_TOGGLE_VPN) {
            AsanVpnWidgetUpdater.handleToggle(context)
        }
    }
}
