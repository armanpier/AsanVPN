package com.asanvpn.app

import com.asanvpn.app.data.NodeMetricsCache
import com.asanvpn.app.data.models.VpnNode
import com.asanvpn.app.service.PingTester
import com.asanvpn.app.service.v2ray.PsiphonService
import com.asanvpn.app.service.v2ray.V2RayConfigBuilder
import com.asanvpn.app.ui.components.buildSpeedTestNodeList
import com.asanvpn.app.util.PriorityManager
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class NormalGoGuardPolicyTest {

    @Before
    fun setUp() {
        NodeMetricsCache.clearAll()
    }

    private fun makeNode(
        remark: String,
        panelId: String,
        panelName: String = panelId,
        priority: Int = 1,
        latencyMs: Long = 100L,
        speedMBs: Double? = null,
        server: String = "example.com",
        port: Int = 443
    ) = VpnNode(
        protocol = "vless",
        remark = remark,
        server = server,
        port = port,
        uuid = "11111111-1111-1111-1111-111111111111",
        type = "tcp",
        security = "tls",
        panelId = panelId,
        panelName = panelName,
        panelPriority = priority,
        latencyMs = latencyMs,
        downloadSpeedMBs = speedMBs
    )

    private fun pasarNode(remark: String = "PG Germany", latency: Long = 120L) = makeNode(
        remark = remark,
        panelId = "panel_pasarguard_default",
        panelName = "پاسارگاد (PasarGuard)",
        priority = 1,
        latencyMs = latency,
        server = "pg.example.com"
    )

    private fun xuiNode(remark: String = "3X France", latency: Long = 150L, speed: Double? = 1.5, port: Int = 2082) = makeNode(
        remark = remark,
        panelId = "panel_3xui_default",
        panelName = "سرور ۳X-UI اصلی",
        priority = 1,
        latencyMs = latency,
        speedMBs = speed,
        server = "85.202.207.115",
        port = port
    )

    private fun goGuardNode(remark: String = "🇩🇪 Germany", latency: Long = 80L, port: Int = 14900) = makeNode(
        remark = remark,
        panelId = "panel_goguard_default",
        panelName = "سرور گوگارد (GoGuard Core)",
        priority = 3,
        latencyMs = latency,
        server = "gg.example.com",
        port = port
    )

    @Test
    fun `normal account hides GoGuard everywhere in UI manual list and speedtest even when higher panels fail`() {
        val nodes = listOf(
            pasarNode(latency = -1L),
            xuiNode(latency = -1L, speed = 0.0),
            goGuardNode("🇩🇪 Germany", latency = 75L, port = 14900),
            goGuardNode("🇺🇸 USA", latency = 95L, port = 14901)
        )

        val visibleUi = PriorityManager.filterUiVisibleNodes(nodes, "normal")
        assertFalse("GoGuard must never appear in UI for normal tier", visibleUi.any { PriorityManager.isGoGuardNode(it) })

        val manualNodes = PriorityManager.filterManualSelectableNodes(nodes, "normal")
        assertFalse("GoGuard must never appear in manual list for normal tier", manualNodes.any { PriorityManager.isGoGuardNode(it) })

        val speedTestNodes = buildSpeedTestNodeList(nodes, "normal")
        assertFalse("GoGuard must never appear in SpeedTest list for normal tier", speedTestNodes.any { PriorityManager.isGoGuardNode(it) })
        assertEquals(2, speedTestNodes.size)
    }

    @Test
    fun `vip account retains GoGuard visibility in UI and SpeedTest when active tier falls through`() {
        val nodes = listOf(
            pasarNode(latency = -1L),
            goGuardNode("🇩🇪 Germany", latency = 75L, port = 14900)
        )

        val visibleVip = PriorityManager.filterUiVisibleNodes(nodes, "vip")
        assertTrue(visibleVip.any { PriorityManager.isGoGuardNode(it) })
        assertEquals(3, PriorityManager.resolveActivePriorityTier(nodes, "vip"))
        assertTrue(buildSpeedTestNodeList(nodes, "vip").any { PriorityManager.isGoGuardNode(it) })
    }

    @Test
    fun `normal fallback is disallowed when PasarGuard connects`() {
        val nodes = listOf(
            pasarNode(latency = 130L),
            xuiNode(latency = 850L, speed = 0.05),
            goGuardNode()
        )
        assertFalse(PriorityManager.isGoGuardFallbackAllowedForNormal(nodes))
    }

    @Test
    fun `normal fallback is disallowed when 3X-UI is within 600ms and at least 0_2 MBs`() {
        val boundaryOk = listOf(
            pasarNode(latency = -1L),
            xuiNode(latency = 600L, speed = 0.2),
            goGuardNode()
        )
        assertFalse("Exact 600ms and 0.2 MB/s must stay on 3X-UI", PriorityManager.isGoGuardFallbackAllowedForNormal(boundaryOk))

        val mixedXui = listOf(
            pasarNode(latency = -1L),
            xuiNode("3X Slow", latency = 800L, speed = 0.1, port = 443),
            xuiNode("3X Healthy", latency = 320L, speed = 0.5, port = 2082),
            goGuardNode()
        )
        assertFalse("If ANY 3X-UI link is healthy, do NOT fall back to GoGuard", PriorityManager.isGoGuardFallbackAllowedForNormal(mixedXui))
    }

    @Test
    fun `normal fallback is allowed ONLY when PasarGuard fails and all 3X-UI links are under 0_2 MBs or over 600ms`() {
        val slowSpeedNodes = listOf(
            pasarNode(latency = -1L),
            xuiNode("3X Slow Speed", latency = 240L, speed = 0.19),
            goGuardNode()
        )
        assertTrue("< 0.2 MB/s with PasarGuard dead must allow GoGuard fallback", PriorityManager.isGoGuardFallbackAllowedForNormal(slowSpeedNodes))

        val highLatencyNodes = listOf(
            pasarNode(latency = -1L),
            xuiNode("3X High Latency", latency = 601L, speed = 2.5),
            goGuardNode()
        )
        assertTrue("> 600ms latency with PasarGuard dead must allow GoGuard fallback", PriorityManager.isGoGuardFallbackAllowedForNormal(highLatencyNodes))

        val allDeadHigherNodes = listOf(
            pasarNode(latency = -1L),
            xuiNode("3X Dead", latency = -1L, speed = 0.0),
            goGuardNode()
        )
        assertTrue("All higher panels dead must allow GoGuard fallback", PriorityManager.isGoGuardFallbackAllowedForNormal(allDeadHigherNodes))
    }

    @Test
    fun `normal failover pool in manual mode strips all GoGuard nodes`() {
        val nodes = listOf(
            pasarNode("PG-1", latency = -1L),
            xuiNode("3X-1", latency = -1L),
            goGuardNode("GG-1", latency = 60L, port = 14900)
        )
        val manualPool = PingTester.filterFailoverCandidatePool(
            allNodes = nodes,
            currentNodeRemark = "3X-1",
            restrictToSamePanelOnly = false,
            subscriptionTier = "normal",
            isManualMode = true
        )
        assertFalse("Manual failover must NEVER include GoGuard for normal accounts", manualPool.any { PriorityManager.isGoGuardNode(it) })

        val autoPool = PingTester.filterFailoverCandidatePool(
            allNodes = nodes,
            currentNodeRemark = "3X-1",
            restrictToSamePanelOnly = false,
            subscriptionTier = "normal",
            isManualMode = false
        )
        assertTrue("Auto failover preserves GoGuard as last-resort tier", autoPool.any { PriorityManager.isGoGuardNode(it) })
    }

    @Test
    fun `direct verified GoGuard link skips duplicate guard-gemini outbound even outside top 6 guard list`() {
        val guardList = listOf(goGuardNode("🇫🇮 FI", port = 14907))
        val cachedVerifiedPrimaryGoGuard = goGuardNode("🇩🇪 DE Direct", port = 14999)
        NodeMetricsCache.saveGeminiCompatibility(cachedVerifiedPrimaryGoGuard, true, 180L)

        val json = V2RayConfigBuilder.buildConfig(
            node = cachedVerifiedPrimaryGoGuard,
            psiphonEnabled = true,
            psiphonSocksPort = 10810,
            psiphonServices = setOf(PsiphonService.GEMINI, PsiphonService.INSTAGRAM),
            guardGeminiNodes = guardList,
            geminiGuardEnabled = true
        )
        val outbounds = JsonParser.parseString(json).asJsonObject
            .getAsJsonArray("outbounds").map { it.asJsonObject.get("tag").asString }

        assertFalse("Direct Gemini-verified GoGuard link must NOT spawn redundant guard-gemini outbound", outbounds.contains("guard-gemini"))
        assertTrue("Non-Gemini Psiphon service (Instagram) remains active cleanly", outbounds.contains("psiphon-gemini"))
    }

    @Test
    fun `GoGuard Gemini ordering prefers verified Gemini links and avoids restricted regions`() {
        val restricted = goGuardNode("🇹🇷 Turkey", port = 14902)
        val nonRestricted = goGuardNode("🇳🇱 NL", port = 14905)
        val verifiedGuard = goGuardNode("🇫🇮 FI", port = 14907)
        val ordered = PingTester.orderGoGuardCandidatesForGemini(
            nodes = listOf(restricted, nonRestricted, verifiedGuard),
            geminiRequested = true,
            preferredGuardNodes = listOf(verifiedGuard)
        )
        assertEquals(verifiedGuard.port, ordered.first().port)
        assertFalse("Restricted GoGuard link should be excluded when Gemini-working links exist", ordered.any { it.port == restricted.port })
    }
}
