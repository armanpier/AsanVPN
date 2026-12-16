package com.asanvpn.app

import com.asanvpn.app.data.models.VpnNode
import com.asanvpn.app.util.PriorityManager
import org.junit.Assert.*
import org.junit.Test

class PriorityManagerTest {

    private fun makeNode(remark: String, tier: Int, latency: Long = 0L): VpnNode {
        return VpnNode(
            protocol = "vless",
            remark = remark,
            server = "1.2.3.4",
            port = 443,
            latencyMs = latency,
            panelPriority = tier,
            panelName = "Panel $tier"
        )
    }

    @Test
    fun testStartupUntestedNodesSelectsTier1() {
        val nodes = listOf(
            makeNode("Apple-1", 1, 0L),
            makeNode("Apple-2", 1, 0L),
            makeNode("3XUI-1", 2, 0L),
            makeNode("GoGuard-1", 4, 0L)
        )
        val activeTier = PriorityManager.resolveActivePriorityTier(nodes)
        assertEquals(1, activeTier)

        val visible = PriorityManager.filterNodesForActiveTier(nodes)
        assertEquals(2, visible.size)
        assertTrue(visible.all { it.panelPriority == 1 })
    }

    @Test
    fun testTier1HealthySelectsTier1AndHidesLowerTiers() {
        val nodes = listOf(
            makeNode("Turkey", 1, 60L),
            makeNode("Germany", 1, 109L),
            makeNode("USA", 1, 60L),
            makeNode("index", 2, 243L),
            makeNode("GoGuard-1", 4, 150L),
            makeNode("GoGuard-2", 4, 180L)
        )
        val activeTier = PriorityManager.resolveActivePriorityTier(nodes)
        assertEquals(1, activeTier)

        val visible = PriorityManager.filterNodesForActiveTier(nodes)
        assertEquals(3, visible.size)
        assertTrue(visible.all { it.panelPriority == 1 })
        assertFalse(visible.any { it.panelPriority == 4 })
    }

    @Test
    fun testTier1AllFailedWaterfallsToTier2() {
        val nodes = listOf(
            makeNode("Turkey", 1, -1L),
            makeNode("Germany", 1, -1L),
            makeNode("USA", 1, -1L),
            makeNode("index", 2, 243L),
            makeNode("Tunnel-8443", 2, 0L),
            makeNode("GoGuard-1", 4, 150L)
        )
        val activeTier = PriorityManager.resolveActivePriorityTier(nodes)
        assertEquals(2, activeTier)

        val visible = PriorityManager.filterNodesForActiveTier(nodes)
        assertEquals(2, visible.size)
        assertTrue(visible.all { it.panelPriority == 2 })
    }

    @Test
    fun testTier1And2AllFailedWaterfallsToTier4() {
        val nodes = listOf(
            makeNode("Turkey", 1, -1L),
            makeNode("Germany", 1, -1L),
            makeNode("index", 2, -1L),
            makeNode("Tunnel-8443", 2, -1L),
            makeNode("GoGuard-1", 4, 150L),
            makeNode("GoGuard-2", 4, 0L)
        )
        val activeTier = PriorityManager.resolveActivePriorityTier(nodes)
        assertEquals(4, activeTier)

        val visible = PriorityManager.filterNodesForActiveTier(nodes)
        assertEquals(2, visible.size)
        assertTrue(visible.all { it.panelPriority == 4 })
    }

    @Test
    fun testTier1RecoversAutoRestoresToTier1() {
        // Initial state: Tier 1 down, Tier 2 active
        val failedNodes = listOf(
            makeNode("Turkey", 1, -1L),
            makeNode("Germany", 1, -1L),
            makeNode("index", 2, 243L)
        )
        assertEquals(2, PriorityManager.resolveActivePriorityTier(failedNodes))

        // Germany recovers in background
        val recoveredNodes = listOf(
            makeNode("Turkey", 1, -1L),
            makeNode("Germany", 1, 85L),
            makeNode("index", 2, 243L)
        )
        assertEquals(1, PriorityManager.resolveActivePriorityTier(recoveredNodes))
        val visible = PriorityManager.filterNodesForActiveTier(recoveredNodes)
        assertEquals(2, visible.size)
        assertTrue(visible.all { it.panelPriority == 1 })
    }

    @Test
    fun testUserOnlyAssignedTier4SelectsTier4() {
        val nodes = listOf(
            makeNode("GoGuard-1", 4, 120L),
            makeNode("GoGuard-2", 4, 0L)
        )
        val activeTier = PriorityManager.resolveActivePriorityTier(nodes)
        assertEquals(4, activeTier)

        val visible = PriorityManager.filterNodesForActiveTier(nodes)
        assertEquals(2, visible.size)
        assertTrue(visible.all { it.panelPriority == 4 })
    }
}
