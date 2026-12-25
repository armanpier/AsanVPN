package com.asanvpn.app

import com.asanvpn.app.util.PanelVersionPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelVersionPolicyTest {
    @Test
    fun refreshTriggeredOnlyWhenVersionIncreases() {
        assertFalse(PanelVersionPolicy.shouldRefreshForPanelsVersion(null, 10L))
        assertFalse(PanelVersionPolicy.shouldRefreshForPanelsVersion(0L, 0L))
        assertFalse(PanelVersionPolicy.shouldRefreshForPanelsVersion(10L, 10L))
        assertFalse(PanelVersionPolicy.shouldRefreshForPanelsVersion(9L, 10L))
        assertTrue(PanelVersionPolicy.shouldRefreshForPanelsVersion(11L, 10L))
    }

    @Test
    fun forceSwitchOnlyAppliesToConnectedAutoModeOutsideEcoAndAether() {
        assertTrue(
            PanelVersionPolicy.shouldForceSwitchOnPanelsVersion(
                isConnected = true,
                isAutoServerMode = true,
                isEconomyMode = false,
                isAetherPrimary = false,
                versionChanged = true
            )
        )
        assertFalse(
            PanelVersionPolicy.shouldForceSwitchOnPanelsVersion(
                isConnected = true,
                isAutoServerMode = false,
                isEconomyMode = false,
                isAetherPrimary = false,
                versionChanged = true
            )
        )
        assertFalse(
            PanelVersionPolicy.shouldForceSwitchOnPanelsVersion(
                isConnected = true,
                isAutoServerMode = true,
                isEconomyMode = true,
                isAetherPrimary = false,
                versionChanged = true
            )
        )
        assertFalse(
            PanelVersionPolicy.shouldForceSwitchOnPanelsVersion(
                isConnected = true,
                isAutoServerMode = true,
                isEconomyMode = false,
                isAetherPrimary = true,
                versionChanged = true
            )
        )
        assertFalse(
            PanelVersionPolicy.shouldForceSwitchOnPanelsVersion(
                isConnected = false,
                isAutoServerMode = true,
                isEconomyMode = false,
                isAetherPrimary = false,
                versionChanged = true
            )
        )
    }
}
