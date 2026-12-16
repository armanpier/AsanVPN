package com.asanvpn.app

import com.asanvpn.app.data.NodeMetricsCache
import com.asanvpn.app.data.models.VpnNode
import com.asanvpn.app.service.PingTester
import com.asanvpn.app.service.v2ray.GoogleGeminiRoutingRules
import com.asanvpn.app.service.v2ray.PsiphonService
import com.asanvpn.app.service.v2ray.V2RayConfigBuilder
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class PsiphonAndConnectedAutoSwitchTest {

    private fun testNode(
        remark: String = "DE-Node",
        server: String = "de.example.com",
        port: Int = 443,
        latencyMs: Long = 120L,
        protocol: String = "vless",
        type: String = "tcp",
        flow: String? = "xtls-rprx-vision"
    ) = VpnNode(
        remark = remark,
        protocol = protocol,
        server = server,
        port = port,
        uuid = "11111111-1111-1111-1111-111111111111",
        type = type,
        security = "tls",
        flow = flow,
        latencyMs = latencyMs
    )

    @Test
    fun testGranularPsiphonServiceRuleResolution() {
        val geminiOnly = GoogleGeminiRoutingRules.resolveRules(setOf(PsiphonService.GEMINI))
        assertTrue(geminiOnly.domains.contains("geosite:google-gemini"))
        assertTrue(geminiOnly.domains.contains("domain:accounts.google.com"))
        assertFalse(geminiOnly.domains.contains("domain:youtube.com"))
        assertFalse(geminiOnly.domains.contains("full:cloudflare.com"))
        assertTrue(geminiOnly.ips.isEmpty())

        val igOnly = GoogleGeminiRoutingRules.resolveRules(setOf(PsiphonService.INSTAGRAM))
        assertTrue(igOnly.domains.contains("geosite:instagram"))
        assertTrue(igOnly.domains.contains("domain:rupload.facebook.com"))
        assertFalse(igOnly.domains.contains("domain:whatsapp.com"))
        assertTrue(igOnly.ips.isEmpty())

        val googleAll = GoogleGeminiRoutingRules.resolveRules(setOf(PsiphonService.GOOGLE_ALL))
        assertTrue(googleAll.domains.contains("geosite:google"))
        assertTrue(googleAll.domains.contains("domain:youtube.com"))
        assertTrue(googleAll.ips.contains("geoip:google"))

        val metaAll = GoogleGeminiRoutingRules.resolveRules(setOf(PsiphonService.META))
        assertTrue(metaAll.domains.contains("geosite:meta"))
        assertTrue(metaAll.domains.contains("domain:whatsapp.com"))
        assertTrue(metaAll.ips.contains("geoip:facebook"))

        val aiPair = GoogleGeminiRoutingRules.resolveRules(setOf(PsiphonService.CHATGPT, PsiphonService.CLAUDE))
        assertTrue(aiPair.domains.contains("geosite:openai"))
        assertTrue(aiPair.domains.contains("geosite:anthropic"))
        assertTrue(aiPair.domains.contains("domain:platform.claude.com"))
        assertTrue(aiPair.domains.contains("domain:challenges.cloudflare.com"))
        assertTrue(aiPair.ips.isEmpty())

        val empty = GoogleGeminiRoutingRules.resolveRules(emptySet())
        assertFalse(empty.isNotEmpty())
    }

    @Test
    fun testV2RayConfigIsolatesStunUdpAndEnforcesTcpOnlyPsiphon() {
        val node = testNode()
        val cfgStr = V2RayConfigBuilder.buildConfig(
            node = node,
            safeRoutingEnabled = false,
            psiphonEnabled = true,
            psiphonSocksPort = 10810,
            psiphonServices = setOf(PsiphonService.META, PsiphonService.CLAUDE)
        )
        val root = JsonParser.parseString(cfgStr).asJsonObject
        val rules = root.getAsJsonObject("routing").getAsJsonArray("rules")

        var stunBypassIndex = -1
        var psiphonDomainRuleIndex = -1
        var psiphonIpRuleIndex = -1

        rules.forEachIndexed { idx, el ->
            val obj = el.asJsonObject
            val tag = obj.get("outboundTag")?.asString
            val net = obj.get("network")?.asString
            val port = obj.get("port")?.asString
            if (tag == "proxy" && net == "udp" && port == "3478,19302") {
                stunBypassIndex = idx
            }
            if (tag == "psiphon-gemini" && obj.has("domain")) {
                psiphonDomainRuleIndex = idx
                assertEquals("Psiphon domain rule must be TCP-only", "tcp", net)
            }
            if (tag == "psiphon-gemini" && obj.has("ip")) {
                psiphonIpRuleIndex = idx
                assertEquals("Psiphon IP rule must be TCP-only", "tcp", net)
            }
        }

        assertTrue("STUN UDP bypass rule must exist", stunBypassIndex >= 0)
        assertTrue("Psiphon domain rule must exist", psiphonDomainRuleIndex > stunBypassIndex)
        assertTrue("Psiphon IP rule for Meta must exist", psiphonIpRuleIndex > stunBypassIndex)

        // Empty service set must disable psiphon outbound even if psiphonEnabled=true
        val disabledCfg = JsonParser.parseString(
            V2RayConfigBuilder.buildConfig(
                node = node,
                psiphonEnabled = true,
                psiphonServices = emptySet()
            )
        ).asJsonObject
        val outTags = disabledCfg.getAsJsonArray("outbounds").map { it.asJsonObject.get("tag").asString }
        assertFalse("Empty Psiphon services must not emit psiphon-gemini outbound", "psiphon-gemini" in outTags)

        // Minimal probe config must omit heavy routing/geosite tables
        val minimal = JsonParser.parseString(V2RayConfigBuilder.buildMinimalProbeConfig(node)).asJsonObject
        assertFalse(minimal.has("routing"))
        assertFalse(minimal.has("inbounds"))
        assertEquals(1, minimal.getAsJsonArray("outbounds").size())
    }

    @Test
    fun testVlessHttpUpgradeWithNativeEncryptionIsUsableAndBuildsSettings() {
        val huEncNode = VpnNode(
            remark = "FRANCE-HU-Enc",
            protocol = "vless",
            server = "95.182.87.115",
            port = 2086,
            uuid = "3cab54df-ae37-4893-9ce4-85c1ea2fac0b",
            type = "httpupgrade",
            security = "none",
            encryption = "mlkem768x25519plus.native.0rtt.oTACtvF1UPx2ltNr9zn-vL8FnVAyZwjDe_bY7mSQMV4",
            hostHeader = "dl.google.com",
            path = "/api/v2/stream",
            flow = null
        )
        assertTrue("VLESS with PQ encryption and security=none must be usable", PingTester.isUsableEgressNode(huEncNode))

        val cfg = JsonParser.parseString(V2RayConfigBuilder.buildMinimalProbeConfig(huEncNode)).asJsonObject
        val proxy = cfg.getAsJsonArray("outbounds").get(0).asJsonObject
        val stream = proxy.getAsJsonObject("streamSettings")
        assertEquals("httpupgrade", stream.get("network").asString)
        val huSettings = stream.getAsJsonObject("httpupgradeSettings")
        assertNotNull(huSettings)
        assertEquals("/api/v2/stream", huSettings.get("path").asString)
        assertEquals("dl.google.com", huSettings.get("host").asString)
    }

    @Test
    fun testNodeMetricsVoiceCacheStreakPreventsSingleTransientFalseNegative() {
        NodeMetricsCache.clearAll()
        val node = testNode(remark = "Clubhouse-Node", server = "198.51.100.10")

        NodeMetricsCache.saveVoiceCallCompatibility(node, true)
        assertEquals(true, NodeMetricsCache.getVoiceCallCompatibility(node))

        // First transient timeout must NOT flip verified true -> false
        NodeMetricsCache.saveVoiceCallCompatibility(node, false)
        assertEquals(true, NodeMetricsCache.getVoiceCallCompatibility(node))

        // Second consecutive failure flips to false
        NodeMetricsCache.saveVoiceCallCompatibility(node, false)
        assertEquals(false, NodeMetricsCache.getVoiceCallCompatibility(node))

        // Passing probe resets fail streak
        NodeMetricsCache.saveVoiceCallCompatibility(node, true)
        assertEquals(true, NodeMetricsCache.getVoiceCallCompatibility(node))
        NodeMetricsCache.clearAll()
    }

    @Test
    fun testConnectedAutoSwitchHysteresisAndFilterPrecedence() {
        val active = testNode(remark = "Active", server = "1.1.1.1", latencyMs = 200L)
        val slightlyFaster = testNode(remark = "Slight", server = "2.2.2.2", latencyMs = 190L)
        val muchFaster = testNode(remark = "Fast", server = "3.3.3.3", latencyMs = 150L)
        val muchLowerDelay = testNode(remark = "LowPing", server = "4.4.4.4", latencyMs = 90L)

        // Slight gain (2.2 vs 2.0 MB/s) must NOT flap
        assertNull(
            PingTester.selectConnectedAutoSwitchWinner(
                orderedCandidates = listOf(active, slightlyFaster),
                activeNode = active,
                speedResults = mapOf(
                    PingTester.nodeSpeedKey(active) to 2.0,
                    PingTester.nodeSpeedKey(slightlyFaster) to 2.2
                ),
                delayResults = mapOf(
                    PingTester.nodeSpeedKey(active) to 200L,
                    PingTester.nodeSpeedKey(slightlyFaster) to 190L
                ),
                compatRanks = mapOf(
                    PingTester.nodeSpeedKey(active) to 2,
                    PingTester.nodeSpeedKey(slightlyFaster) to 2
                )
            )
        )

        // >=25% throughput gain (3.0 vs 2.0 MB/s) must switch
        assertEquals(
            muchFaster,
            PingTester.selectConnectedAutoSwitchWinner(
                orderedCandidates = listOf(active, muchFaster),
                activeNode = active,
                speedResults = mapOf(
                    PingTester.nodeSpeedKey(active) to 2.0,
                    PingTester.nodeSpeedKey(muchFaster) to 3.0
                ),
                delayResults = mapOf(
                    PingTester.nodeSpeedKey(active) to 200L,
                    PingTester.nodeSpeedKey(muchFaster) to 150L
                ),
                compatRanks = mapOf(
                    PingTester.nodeSpeedKey(active) to 2,
                    PingTester.nodeSpeedKey(muchFaster) to 2
                )
            )
        )

        // >=80ms realDelay improvement within 15% speed (1.85 vs 2.0 MB/s, 90ms vs 200ms) must switch
        assertEquals(
            muchLowerDelay,
            PingTester.selectConnectedAutoSwitchWinner(
                orderedCandidates = listOf(active, muchLowerDelay),
                activeNode = active,
                speedResults = mapOf(
                    PingTester.nodeSpeedKey(active) to 2.0,
                    PingTester.nodeSpeedKey(muchLowerDelay) to 1.85
                ),
                delayResults = mapOf(
                    PingTester.nodeSpeedKey(active) to 200L,
                    PingTester.nodeSpeedKey(muchLowerDelay) to 90L
                ),
                compatRanks = mapOf(
                    PingTester.nodeSpeedKey(active) to 2,
                    PingTester.nodeSpeedKey(muchLowerDelay) to 2
                )
            )
        )
    }

    @Test
    fun testV2RayPolicyLevel8HandshakeAccommodatesPostQuantumAndHttpUpgrade() {
        val node = VpnNode(
            remark = "FRANCE-HU-Enc",
            protocol = "vless",
            server = "213.152.182.226",
            port = 2086,
            uuid = "11111111-1111-1111-1111-111111111111",
            type = "httpupgrade",
            security = "none",
            encryption = "mlkem768x25519plus.native.0rtt.test",
            hostHeader = "dl.google.com",
            path = "/api/v2/stream",
            flow = null
        )
        val json = V2RayConfigBuilder.buildConfig(
            node = node,
            psiphonEnabled = true,
            psiphonServices = setOf(PsiphonService.GEMINI)
        )
        val root = JsonParser.parseString(json).asJsonObject
        val level8 = root.getAsJsonObject("policy")
            .getAsJsonObject("levels")
            .getAsJsonObject("8")
        assertTrue(level8.get("handshake").asInt >= 10)
    }

    @Test
    fun testPsiphonProtocolFallbackAndSocksGeneralFailureDetection() {
        assertEquals(
            listOf("OSSH", "SSH", "TLS-OSSH", "FRONTED-MEEK-OSSH", "UNFRONTED-MEEK-OSSH"),
            com.asanvpn.app.service.psiphon.PsiphonManager.selectTunnelProtocols(false)
        )
        assertEquals(
            listOf("SSH", "OSSH", "TLS-OSSH", "FRONTED-MEEK-OSSH", "UNFRONTED-MEEK-OSSH"),
            com.asanvpn.app.service.psiphon.PsiphonManager.selectTunnelProtocols(true)
        )
        assertTrue(PingTester.isSocksGeneralFailure(java.net.SocketException("SOCKS server general failure")))
        assertTrue(
            PingTester.isSocksGeneralFailure(
                RuntimeException("wrapped", java.net.SocketException("SOCKS server general failure"))
            )
        )
        assertFalse(PingTester.isSocksGeneralFailure(java.net.SocketTimeoutException("timeout")))

        val cfg = com.asanvpn.app.service.psiphon.PsiphonManager.buildConfigJson(
            dataDirPath = "/tmp/psi",
            upstreamHttpPort = 10811,
            socksPort = 10810,
            targetRegion = "US",
            useFallbackProtocols = false
        )
        assertEquals(2, cfg.get("TunnelPoolSize").asInt)
        assertEquals(4, cfg.get("ConnectionWorkerPoolSize").asInt)
        assertEquals(10000, cfg.get("SSHKeepAlivePeriodicTimeoutMilliseconds").asInt)
        assertEquals(6000, cfg.get("SSHKeepAliveProbeTimeoutMilliseconds").asInt)
        assertEquals(4000, cfg.get("SSHKeepAliveResumeProbeTimeoutMilliseconds").asInt)
        assertEquals(2, cfg.get("ServerEntryIteratorMaxMoveToFront").asInt)
        assertTrue(cfg.get("DisableDSLFetcher").asBoolean)
        assertTrue(cfg.get("DisableTactics").asBoolean)
    }

    @Test
    fun testTvAndMobileUpdateEditionSeparation() {
        val u = com.asanvpn.app.util.AppUpdateManager
        assertTrue(u.isCompatibleEditionResponse("tv", isTv = true))
        assertFalse(u.isCompatibleEditionResponse("mobile", isTv = true))
        assertFalse(u.isCompatibleEditionResponse(null, isTv = true))
        assertTrue(u.isCompatibleEditionResponse("mobile", isTv = false))
        assertFalse(u.isCompatibleEditionResponse("tv", isTv = false))

        assertTrue(u.isCompatibleUpdateUrl("http://95.182.87.115/download/tv?abi=arm64-v8a&edition=tv", isTv = true))
        assertFalse(u.isCompatibleUpdateUrl("http://95.182.87.115/download?abi=arm64-v8a", isTv = true))
        assertFalse(u.isCompatibleUpdateUrl("http://95.182.87.115/download?abi=arm64-v8a&edition=mobile", isTv = true))
        assertTrue(u.isCompatibleUpdateUrl("https://github.com/armanpier/AsanVPN/releases/download/v1.3.92/AsanVPN-TV-v1.3.92-arm64-v8a.apk", isTv = true))
        assertFalse(u.isCompatibleUpdateUrl("https://github.com/armanpier/AsanVPN/releases/download/v1.3.92/AsanVPN-v1.3.92-arm64-v8a.apk", isTv = true))

        assertTrue(u.isCompatibleUpdateUrl("http://95.182.87.115/download?abi=arm64-v8a&edition=mobile", isTv = false))
        assertFalse(u.isCompatibleUpdateUrl("http://95.182.87.115/download/tv?abi=arm64-v8a&edition=tv", isTv = false))

        assertTrue(u.isMatchingPackageName("com.asanvpn.app.tv", "com.asanvpn.app.tv"))
        assertFalse(u.isMatchingPackageName("com.asanvpn.app", "com.asanvpn.app.tv"))
        assertFalse(u.isMatchingPackageName("com.asanvpn.app.tv", "com.asanvpn.app"))
        assertFalse(u.isMatchingPackageName(null, "com.asanvpn.app.tv"))
    }
}
