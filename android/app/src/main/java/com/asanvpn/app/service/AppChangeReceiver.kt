package com.asanvpn.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.asanvpn.app.data.PreferencesManager
import com.asanvpn.app.util.AppFilterHelper

/**
 * Listens for package install/uninstall events so app lists in cache and
 * per-app whitelist cleanup stay fresh without stale uninstalled entries.
 */
class AppChangeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_PACKAGE_ADDED &&
            action != Intent.ACTION_PACKAGE_REMOVED &&
            action != Intent.ACTION_PACKAGE_REPLACED
        ) {
            return
        }
        val pkgName = intent.data?.schemeSpecificPart ?: return
        AppFilterHelper.invalidateCache()

        if (action == Intent.ACTION_PACKAGE_REMOVED && !intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) {
            val prefs = PreferencesManager(context)
            val currentWhitelist = prefs.appFilterWhitelist
            if (pkgName in currentWhitelist) {
                prefs.appFilterWhitelist = currentWhitelist - pkgName
                Log.i("AppChangeReceiver", "Removed uninstalled app $pkgName from whitelist")
            }
        }
    }
}
