package com.asanvpn.app.util

/**
 * Pure policy helpers for reacting to backend `panels_version` bumps (priority/panel config edits).
 * Keeps Auto-mode mid-session switching strictly isolated from Manual and Economy (Aether) modes.
 */
object PanelVersionPolicy {
    fun shouldRefreshForPanelsVersion(incomingVersion: Long?, lastSeenVersion: Long): Boolean {
        val inc = incomingVersion ?: return false
        return inc > 0L && inc > lastSeenVersion
    }

    fun shouldForceSwitchOnPanelsVersion(
        isConnected: Boolean,
        isAutoServerMode: Boolean,
        isEconomyMode: Boolean,
        isAetherPrimary: Boolean,
        versionChanged: Boolean
    ): Boolean {
        return versionChanged && isConnected && isAutoServerMode && !isEconomyMode && !isAetherPrimary
    }
}
