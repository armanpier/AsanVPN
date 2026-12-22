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

    fun updateTraffic(context: Context, downlinkBytes: Long, uplinkBytes: Long) {
        if (BuildConfig.IS_TV_EDITION) return
        val now = System.currentTimeMillis()
        val prevMs = lastUpdateMs
        if (prevMs > 0L && (now - prevMs) < MIN_TRAFFIC_UPDATE_MS) return

        val elapsedSec = if (prevMs > 0L) ((now - prevMs) / 1000.0).coerceAtLeast(0.5) else 1.0
        val dlDelta = if (lastDownBytes > 0L) (downlinkBytes - lastDownBytes).coerceAtLeast(0L) else 0L
        val ulDelta = if (lastUpBytes > 0L) (uplinkBytes - lastUpBytes).coerceAtLeast(0L) else 0L

        lastDownBytes = downlinkBytes.coerceAtLeast(0L)
        lastUpBytes = uplinkBytes.coerceAtLeast(0L)
        lastDownSpeed = formatSpeed((dlDelta / elapsedSec).toLong())
        lastUpSpeed = formatSpeed((ulDelta / elapsedSec).toLong())
        lastDownTotal = formatBytes(lastDownBytes)
        lastUpTotal = formatBytes(lastUpBytes)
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
        val effectiveRemark = remark.ifBlank { prefs.selectedServerRemark }.ifBlank { "سرور هوشمند" }

        val smallIds = mgr.getAppWidgetIds(ComponentName(appCtx, AsanVpnSmallWidgetProvider::class.java))
        if (smallIds.isNotEmpty()) {
            val views = buildSmallViews(appCtx, state)
            mgr.updateAppWidget(smallIds, views)
        }

        val bigIds = mgr.getAppWidgetIds(ComponentName(appCtx, AsanVpnBigWidgetProvider::class.java))
        if (bigIds.isNotEmpty()) {
            val views = buildBigViews(appCtx, state, effectiveRemark)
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

    private fun togglePendingIntent(context: Context, providerClass: Class<out AppWidgetProvider>, requestCode: Int): PendingIntent {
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

    private fun statusStyle(state: ConnectionState): Triple<String, Int, Int> {
        return when (state) {
            ConnectionState.CONNECTED -> Triple("متصل", R.drawable.widget_btn_on, R.drawable.widget_dot_on)
            ConnectionState.CONNECTING, ConnectionState.RECOVERING -> Triple("در حال اتصال...", R.drawable.widget_btn_connecting, R.drawable.widget_dot_connecting)
            ConnectionState.DISCONNECTED -> Triple("اتصال قطع", R.drawable.widget_btn_off, R.drawable.widget_dot_off)
        }
    }

    private fun buildSmallViews(context: Context, state: ConnectionState): RemoteViews {
        val (statusText, btnBg, dotBg) = statusStyle(state)
        val statusColor = when (state) {
            ConnectionState.CONNECTED -> 0xFF059669.toInt()
            ConnectionState.CONNECTING, ConnectionState.RECOVERING -> 0xFFD97706.toInt()
            ConnectionState.DISCONNECTED -> 0xFF64748B.toInt()
        }
        val iconTint = when (state) {
            ConnectionState.CONNECTED, ConnectionState.CONNECTING, ConnectionState.RECOVERING -> 0xFFFFFFFF.toInt()
            ConnectionState.DISCONNECTED -> 0xFF475569.toInt()
        }
        return RemoteViews(context.packageName, R.layout.widget_asan_vpn_small).apply {
            setTextViewText(R.id.widget_small_status, statusText)
            setTextColor(R.id.widget_small_status, statusColor)
            setInt(R.id.widget_small_toggle, "setBackgroundResource", btnBg)
            setInt(R.id.widget_small_toggle, "setColorFilter", iconTint)
            setInt(R.id.widget_small_dot, "setBackgroundResource", dotBg)
            setOnClickPendingIntent(R.id.widget_small_root, openAppPendingIntent(context, 7101))
            setOnClickPendingIntent(R.id.widget_small_toggle, togglePendingIntent(context, AsanVpnSmallWidgetProvider::class.java, 7102))
        }
    }

    private fun buildBigViews(context: Context, state: ConnectionState, remark: String): RemoteViews {
        val (statusText, btnBg, dotBg) = statusStyle(state)
        val statusColor = when (state) {
            ConnectionState.CONNECTED -> 0xFF059669.toInt()
            ConnectionState.CONNECTING, ConnectionState.RECOVERING -> 0xFFD97706.toInt()
            ConnectionState.DISCONNECTED -> 0xFF64748B.toInt()
        }
        val showActive = state == ConnectionState.CONNECTED
        val downSpeed = if (showActive) lastDownSpeed else "0 B/s"
        val upSpeed = if (showActive) lastUpSpeed else "0 B/s"
        val downTotal = if (showActive) lastDownTotal else "0 B"
        val upTotal = if (showActive) lastUpTotal else "0 B"
        val longStatus = when (state) {
            ConnectionState.CONNECTED -> "متصل و محافظت‌شده"
            ConnectionState.CONNECTING -> "در حال برقراری اتصال..."
            ConnectionState.RECOVERING -> "در حال بازیابی..."
            ConnectionState.DISCONNECTED -> "اتصال قطع است"
        }

        val iconTint = when (state) {
            ConnectionState.CONNECTED, ConnectionState.CONNECTING, ConnectionState.RECOVERING -> 0xFFFFFFFF.toInt()
            ConnectionState.DISCONNECTED -> 0xFF475569.toInt()
        }
        return RemoteViews(context.packageName, R.layout.widget_asan_vpn_big).apply {
            setTextViewText(R.id.widget_big_status, longStatus)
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
            setOnClickPendingIntent(R.id.widget_big_toggle, togglePendingIntent(context, AsanVpnBigWidgetProvider::class.java, 7202))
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
