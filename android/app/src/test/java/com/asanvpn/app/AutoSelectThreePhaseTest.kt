package com.asanvpn.app

import com.asanvpn.app.data.models.VpnNode
import com.asanvpn.app.service.PingTester
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoSelectThreePhaseTest {

    @Test
    fun `DE beats FE TUNNEL in Phase 1 cache seeding and never prefers tunnel on cold start`() {
        val now = 1_000_000_000L
        val feTunnel = VpnNode("vless", "FE | TUNNEL", "1.1.1.1", 443, panelId = "pg", panelPriority = 1)
        val deDirect = VpnNode("vless", "DE", "2.2.2.2", 443, panelId = "pg", panelPriority = 1)
        val frDirect = VpnNode("vless", "FR", "3.3.3.3", 443, panelId = "pg", panelPriority = 1)
        val trTunnel = VpnNode("vless", "TR | TUNNEL", "4.4.4.4", 443, panelId = "pg", panelPriority = 1)
        val nlTunnel = VpnNode("vless", "NL | TUNNEL", "5.5.5.5", 443, panelId = "pg", panelPriority = 1)

        // Warm cache: DE (117ms, 3.9 MB/s) must rank ahead of FE | TUNNEL (369ms, 2.3 MB/s)
        val latMap = mapOf("2.2.2.2" to 117L, "1.1.1.1" to 369L)
        val spdMap = mapOf("2.2.2.2" to 3.9, "1.1.1.1" to 2.3)
        val warm = PingTester.selectPhase1CandidatesForTier(
            nodes = listOf(feTunnel, trTunnel, nlTunnel, deDirect, frDirect),
            cachedLatencyProvider = { latMap[it.server] },
            cachedLatencyAtProvider = { if (latMap.containsKey(it.server)) now - 60_000L else 0L },
            cachedSpeedProvider = { spdMap[it.server] },
            nowMs = now,
            perPanelQuota = 3,
            maxTotal = 3
        )
        assertEquals("DE", warm.first().remark)

        // Cold start: direct nodes fill ahead of tunnel nodes (max 1 tunnel)
        val cold = PingTester.selectPhase1CandidatesForTier(
            nodes = listOf(feTunnel, trTunnel, nlTunnel, deDirect, frDirect),
            cachedLatencyProvider = { null },
            cachedLatencyAtProvider = { 0L },
            cachedSpeedProvider = { null },
            nowMs = now,
            perPanelQuota = 3,
            maxTotal = 3
        )
        assertTrue(cold.count { PingTester.isTunnelTagNode(it) } <= 1)
        assertTrue(cold.any { it.remark == "DE" })
        assertTrue(cold.any { it.remark == "FR" })
    }

    @Test
    fun `latency rescue switches from 369ms tunnel to 117ms DE even on closer speeds`() {
        assertTrue(
            PingTester.shouldSwitchAutoSelect(
                activeDelayMs = 369L,
                activeSpeedMBps = 2.3,
                candDelayMs = 117L,
                candSpeedMBps = 2.2 // slightly slower than 2.3 but >= 90% and 3x lower latency
            )
        )
        assertTrue(
            PingTester.shouldSwitchAutoSelect(
                activeDelayMs = 369L,
                activeSpeedMBps = 2.3,
                candDelayMs = 117L,
                candSpeedMBps = 3.9
            )
        )
        // Must NOT switch on minor jitter
        assertFalse(
            PingTester.shouldSwitchAutoSelect(
                activeDelayMs = 140L,
                activeSpeedMBps = 3.0,
                candDelayMs = 110L,
                candSpeedMBps = 3.2
            )
        )
    }

    @Test
    fun `busy guard respects 1000 KBps override, call state, low RAM, and 3 min cooldown`() {
        val now = 10_000_000L
        assertTrue(PingTester.isSafeToProbeOrSwitch(false, false, 950 * 1024L, now - 200_000L, now))
        assertFalse(PingTester.isSafeToProbeOrSwitch(false, false, 1001 * 1024L, now - 200_000L, now))
        assertFalse(PingTester.isSafeToProbeOrSwitch(true, false, 100L, now - 200_000L, now))
        assertFalse(PingTester.isSafeToProbeOrSwitch(false, true, 100L, now - 200_000L, now))
        assertFalse(PingTester.isSafeToProbeOrSwitch(false, false, 100L, now - 60_000L, now))
    }

    @Test
    fun `phase 3 keeps active node and adds panel diversity within 80ms window`() {
        val active = VpnNode("vless", "FE | TUNNEL", "1.1.1.1", 443, panelId = "pg", latencyMs = 369L)
        val pgDe1 = VpnNode("vless", "DE-1", "2.2.2.2", 443, panelId = "pg", latencyMs = 117L)
        val pgDe2 = VpnNode("vless", "DE-2", "2.2.2.3", 443, panelId = "pg", latencyMs = 120L)
        val rbFr = VpnNode("vless", "FR-RB", "3.3.3.3", 443, panelId = "rb", latencyMs = 150L)
        val slNl = VpnNode("vless", "NL-SL", "4.4.4.4", 443, panelId = "sl", latencyMs = 200L)
        val slow = VpnNode("vless", "SLOW", "5.5.5.5", 443, panelId = "pg", latencyMs = 950L)

        val picked = PingTester.selectPhase3SpeedCandidates(
            tierNodes = listOf(active, pgDe1, pgDe2, rbFr, slNl, slow),
            activeNode = active,
            maxCandidates = 5
        )
        assertEquals(5, picked.size)
        assertEquals("FE | TUNNEL", picked.first().remark)
        assertTrue(picked.any { it.panelId == "rb" })
        assertTrue(picked.any { it.remark == "DE-1" })
        assertFalse(picked.any { it.remark == "SLOW" })
    }
}
