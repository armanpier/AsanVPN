package com.asanvpn.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.util.Log
import com.asanvpn.app.data.PreferencesManager

/**
 * Restores the VPN tunnel cleanly on device boot or app self-update when opted in
 * by the user, prerequisites are satisfied, and the active network is validated
 * (avoiding captive-portal / no-network boot loops).
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootReceiver"

        fun shouldAutoReconnectOnBoot(
            autoConnectEnabled: Boolean,
            hasSavedPin: Boolean,
            hasCachedConfig: Boolean,
            hasVpnPermission: Boolean,
            isNetworkValidated: Boolean
        ): Boolean {
            return autoConnectEnabled &&
                hasSavedPin &&
                hasCachedConfig &&
                hasVpnPermission &&
                isNetworkValidated
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        val prefs = PreferencesManager(context)
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val activeNet = cm?.activeNetwork
        val caps = activeNet?.let { cm.getNetworkCapabilities(it) }
        val isValidated = caps != null &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

        val shouldStart = shouldAutoReconnectOnBoot(
            autoConnectEnabled = prefs.isAutoConnectOnBootEnabled && prefs.isConnected,
            hasSavedPin = !prefs.savedPin.isNullOrBlank(),
            hasCachedConfig = !prefs.activeV2RayConfig.isNullOrBlank(),
            hasVpnPermission = VpnService.prepare(context) == null,
            isNetworkValidated = isValidated
        )
        if (!shouldStart) {
            Log.d(TAG, "Skipping boot reconnect ($action): conditions not met (validated=$isValidated)")
            return
        }

        val svcIntent = Intent(context, AsanVpnService::class.java).apply {
            this.action = AsanVpnService.ACTION_CONNECT
            putExtra(AsanVpnService.EXTRA_CONFIG, prefs.activeV2RayConfig)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svcIntent)
            } else {
                context.startService(svcIntent)
            }
            Log.i(TAG, "Triggered validated-network VPN reconnect ($action)")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start AsanVpnService on boot ($action): ${e.message}")
        }
    }
}
