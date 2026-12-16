package com.asanvpn.app.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import androidx.annotation.RequiresApi
import com.asanvpn.app.MainActivity
import com.asanvpn.app.data.PreferencesManager
import com.asanvpn.app.data.models.ConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Android Quick Settings tile allowing one-tap VPN connect/disconnect from the
 * notification shade without opening MainActivity (unless VPN permission or login PIN is needed).
 */
@RequiresApi(Build.VERSION_CODES.N)
class AsanTileService : TileService() {

    private var scope: CoroutineScope? = null
    private var stateJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        scope?.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        stateJob = scope?.launch {
            AsanVpnService.tunnelStatusState.collectLatest { state ->
                syncTileVisuals(state, AsanVpnService.currentServerRemarkFlow.value)
            }
        }
        syncTileVisuals(AsanVpnService.tunnelStatusState.value, AsanVpnService.currentServerRemarkFlow.value)
    }

    override fun onStopListening() {
        stateJob?.cancel()
        stateJob = null
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val prefs = PreferencesManager(this)
        val hasPin = !prefs.savedPin.isNullOrBlank()
        val needVpnPerm = VpnService.prepare(this) != null
        val cachedConfig = prefs.activeV2RayConfig

        if (!hasPin || needVpnPerm || cachedConfig.isNullOrBlank()) {
            launchMainApp()
            return
        }

        val state = AsanVpnService.tunnelStatusState.value
        val intent = if (state == ConnectionState.CONNECTED ||
            state == ConnectionState.CONNECTING ||
            state == ConnectionState.RECOVERING
        ) {
            Intent(this, AsanVpnService::class.java).apply {
                action = AsanVpnService.ACTION_DISCONNECT
            }
        } else {
            Intent(this, AsanVpnService::class.java).apply {
                action = AsanVpnService.ACTION_CONNECT
                putExtra(AsanVpnService.EXTRA_CONFIG, cachedConfig)
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (e: Exception) {
            Log.w("AsanTileService", "Tile action failed; opening MainActivity: ${e.message}")
            launchMainApp()
        }
    }

    private fun syncTileVisuals(state: ConnectionState, remark: String) {
        val tile = qsTile ?: return
        val prefs = PreferencesManager(this)
        val hasPin = !prefs.savedPin.isNullOrBlank()
        when {
            !hasPin -> {
                tile.state = Tile.STATE_UNAVAILABLE
                tile.label = "آسان وی‌پی‌ان"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = "نیاز به ورود"
                }
            }
            state == ConnectionState.CONNECTED -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = "آسان وی‌پی‌ان"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = remark.ifBlank { "متصل" }
                }
            }
            state == ConnectionState.CONNECTING || state == ConnectionState.RECOVERING -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = "در حال اتصال..."
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = remark.ifBlank { null }
                }
            }
            else -> {
                tile.state = Tile.STATE_INACTIVE
                tile.label = "آسان وی‌پی‌ان"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = "قطع"
                }
            }
        }
        runCatching { tile.updateTile() }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun launchMainApp() {
        val appIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                4021,
                appIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            runCatching { startActivityAndCollapse(pi) }
        } else {
            @Suppress("DEPRECATION")
            runCatching { startActivityAndCollapse(appIntent) }
        }
    }
}
