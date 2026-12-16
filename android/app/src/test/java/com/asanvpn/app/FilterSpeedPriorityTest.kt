package com.asanvpn.app

import com.asanvpn.app.data.models.VpnNode
import com.asanvpn.app.service.PingTester
import com.asanvpn.app.util.PriorityManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FilterSpeedPriorityTest {

    private fun node(
        remark: String,
        protocol: String = "vless",
        type: String = "tcp",
        security: String = "tls",
        flow: String? = "xtls-rprx-vision",
        server: String = "node.example.com",
        port: Int = 443,
        panelId: String = "panel_p1",
        panelPriority: Int = 1,
        latencyMs: Long = 100L
    ) = VpnNode(
        remark = remark,
        protocol = protocol,
        server = server,
        port = port,
        uuid = "11111111-1111-1111-1111-111111111111",
        type = type,
        security = security,
        flow = flow,
        panelId = panelId,
        panelName = panelId,
        panelPriority = panelPriority,
        latencyMs = latencyMs
    )

    @Test
    fun testSlowerDualCompatibleNodeBeatsFasterPartialOrIncompatibleNode() {
        val dualCompatSlow = node(
            remark = "USA Vision Dual",
            protocol = "vless",
            type = "tcp",
            flow = "xtls-rprx-vision",
            server = "us-vision.example.com",
            port = 443
        )
        val fastVoiceOnlyTurkey = node(
            remark = "Turkey WireGuard Fast",
            protocol = "wireguard",
            type = "udp",
            security = "wireguard",
            flow = null,
            server = "tr-wg.example.com",
            port = 51820
        )
        val fastUnverifiedXhttpUsa = node(
            remark = "USA XHTTP Fast",
            protocol = "vless",
            type = "xhttp",
            security = "reality",
            flow = "",
            server = "us-xhttp.example.com",
            port = 8443
        )

        val candidates = listOf(dualCompatSlow, fastVoiceOnlyTurkey, fastUnverifiedXhttpUsa)
        val ranks = candidates.associate {
            PingTester.nodeSpeedKey(it) to PingTester.getSpecialModeCompatibilityRank(
                node = it,
                isGeminiEnabled = true,
                isVoiceEnabled = true
            )
        }
        val speeds = mapOf(
            PingTester.nodeSpeedKey(dualCompatSlow) to 0.4,
            PingTester.nodeSpeedKey(fastVoiceOnlyTurkey) to 18.0,
            PingTester.nodeSpeedKey(fastUnverifiedXhttpUsa) to 15.0
        )

        assertEquals(3, ranks[PingTester.nodeSpeedKey(dualCompatSlow)])
        assertEquals(0, ranks[PingTester.nodeSpeedKey(fastVoiceOnlyTurkey)])
        assertEquals(2, ranks[PingTester.nodeSpeedKey(fastUnverifiedXhttpUsa)])

        // Starting on slower dualCompatSlow: faster XHTTP / faster Turkey must NEVER replace it
        val fromDual = PingTester.selectSpeedOptimizationWinner(candidates, dualCompatSlow, speeds, ranks)
        assertNull("Faster lower-compatibility node must NOT override slower dual-compatible node", fromDual)

        // Starting on fast XHTTP (rank 2): slower dualCompatSlow (rank 3) MUST win immediately
        val fromXhttp = PingTester.selectSpeedOptimizationWinner(candidates, fastUnverifiedXhttpUsa, speeds, ranks)
        assertEquals("Slower dual-compatible node must beat faster partial-compatible node", dualCompatSlow.remark, fromXhttp?.remark)
    }

    @Test
    fun testSameCompatibilityRankStillOptimizesSpeed() {
        val slowUs = node(remark = "USA 1", server = "us1.example.com", latencyMs = 220L)
        val fastUs = node(remark = "USA 2", server = "us2.example.com", latencyMs = 150L)

        val candidates = listOf(slowUs, fastUs)
        val ranks = candidates.associate {
            PingTester.nodeSpeedKey(it) to PingTester.getSpecialModeCompatibilityRank(it, isGeminiEnabled = true, isVoiceEnabled = true)
        }
        val speeds = mapOf(
            PingTester.nodeSpeedKey(slowUs) to 0.8,
            PingTester.nodeSpeedKey(fastUs) to 6.5
        )

        val winner = PingTester.selectSpeedOptimizationWinner(candidates, slowUs, speeds, ranks)
        assertEquals(fastUs.remark, winner?.remark)
    }

    @Test
    fun testWhenBothFiltersOffSpeedStrictlyWins() {
        val slow = node(remark = "Slow", server = "s1.example.com")
        val fast = node(remark = "Fast", server = "s2.example.com")
        val candidates = listOf(slow, fast)
        val ranks = candidates.associate {
            PingTester.nodeSpeedKey(it) to PingTester.getSpecialModeCompatibilityRank(it, isGeminiEnabled = false, isVoiceEnabled = false)
        }
        val speeds = mapOf(
            PingTester.nodeSpeedKey(slow) to 1.0,
            PingTester.nodeSpeedKey(fast) to 8.0
        )
        val winner = PingTester.selectSpeedOptimizationWinner(candidates, slow, speeds, ranks)
        assertEquals(fast.remark, winner?.remark)
    }

    @Test
    fun testPanelPriorityStrictTieringWithPasarGuardAtPriority1() {
        val pasarNode = node(remark = "PG Germany", server = "pg.example.com", panelId = "panel_pasarguard_default", panelPriority = 1, latencyMs = 120L)
        val xuiNode = node(remark = "3X France", server = "xui.example.com", panelId = "panel_3xui_default", panelPriority = 2, latencyMs = 60L)
        val goguardNode = node(remark = "GG US", server = "gg.example.com", panelId = "panel_goguard_default", panelPriority = 4, latencyMs = 45L)

        val all = listOf(goguardNode, xuiNode, pasarNode)
        assertEquals(1, PriorityManager.resolveActivePriorityTier(all))
        val activeNodes = PriorityManager.filterNodesForActiveTier(all)
        assertEquals(1, activeNodes.size)
        assertTrue(activeNodes[0].panelId == "panel_pasarguard_default")

        // When PasarGuard (prio 1) all time out, cascade to Priority 2 (3X-UI), NOT GoGuard (prio 4)
        val failedP1 = all.map { if (it.panelPriority == 1) it.copy(latencyMs = -1L) else it }
        assertEquals(2, PriorityManager.resolveActivePriorityTier(failedP1))
    }
}
