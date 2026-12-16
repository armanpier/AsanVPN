package com.asanvpn.app

import com.asanvpn.app.data.models.VpnNode
import com.asanvpn.app.service.v2ray.PsiphonService
import com.asanvpn.app.service.v2ray.V2RayConfigBuilder
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class GuardGeminiRoutingTest {

    private fun primary3xuiNode() = VpnNode(
        remark = "🇫🇷 France - 3XUI",
        protocol = "vless",
        server = "85.202.207.115",
        port = 443,
        uuid = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
        type = "xhttp",
        security = "reality",
        panelId = "panel_3xui_default",
        panelPriority = 1
    )

    private fun guardNode(port: Int, remark: String) = VpnNode(
        remark = remark,
        protocol = "vless",
        server = "ip5.fadaei.top",
        port = port,
        uuid = "user-gg-uuid-1234",
        type = "xhttp",
        security = "none",
        path = "/assets",
        hostHeader = "upload.parsabr.com",
        mode = "auto",
        encryption = "mlkem768x25519plus.native.0rtt.TEST_KEY",
        panelId = "panel_goguard_default",
        panelPriority = 3
    )

    @Test
    fun testGuardHandlesGeminiWithoutStartingPsiphonDaemon() {
        val guardList = listOf(
            guardNode(14907, "🇫🇮 FI"),
            guardNode(14900, "🇩🇪 DE")
        )
        val effectivePsi = V2RayConfigBuilder.effectivePsiphonServices(
            node = primary3xuiNode(),
            psiphonEnabled = true,
            psiphonServices = setOf(PsiphonService.GEMINI),
            guardGeminiNodes = guardList
        )
        assertTrue("Psiphon daemon should stay stopped when only GEMINI is enabled and Guard is available", effectivePsi.isEmpty())

        val json = V2RayConfigBuilder.buildConfig(
            node = primary3xuiNode(),
            psiphonEnabled = true,
            psiphonSocksPort = 10810,
            psiphonServices = setOf(PsiphonService.GEMINI),
            guardGeminiNodes = guardList
        )
        val root = JsonParser.parseString(json).asJsonObject
        val outbounds = root.getAsJsonArray("outbounds").map { it.asJsonObject }
        val guardOutbound = outbounds.firstOrNull { it.get("tag").asString == "guard-gemini" }
        assertNotNull("Expected guard-gemini outbound", guardOutbound)
        assertFalse("Should not emit psiphon-gemini outbound when Guard handles GEMINI alone",
            outbounds.any { it.get("tag").asString == "psiphon-gemini" })

        val vnext = guardOutbound!!.getAsJsonObject("settings").getAsJsonArray("vnext")[0].asJsonObject
        assertEquals("ip5.fadaei.top", vnext.get("address").asString)
        assertEquals(14907, vnext.get("port").asInt)
        val user = vnext.getAsJsonArray("users")[0].asJsonObject
        assertEquals("user-gg-uuid-1234", user.get("id").asString)
        assertEquals("mlkem768x25519plus.native.0rtt.TEST_KEY", user.get("encryption").asString)

        val stream = guardOutbound.getAsJsonObject("streamSettings")
        assertNull("guard-gemini must dial directly without dialerProxy", stream.getAsJsonObject("sockopt")?.get("dialerProxy"))
        assertEquals("UseIPv4", stream.getAsJsonObject("sockopt")?.get("domainStrategy")?.asString)
        assertEquals("upload.parsabr.com", stream.getAsJsonObject("xhttpSettings").get("host").asString)
        assertEquals("/assets", stream.getAsJsonObject("xhttpSettings").get("path").asString)

        val rules = root.getAsJsonObject("routing").getAsJsonArray("rules").map { it.asJsonObject }
        val directLoopIdx = rules.indexOfFirst {
            it.get("outboundTag").asString == "direct" &&
                it.getAsJsonArray("domain")?.any { d -> d.asString == "full:ip5.fadaei.top" } == true
        }
        val quicBlockIdx = rules.indexOfFirst {
            it.get("outboundTag").asString == "block-ipv6" &&
                it.get("network")?.asString == "udp" &&
                it.get("port")?.asString == "443" &&
                it.getAsJsonArray("domain")?.any { d -> d.asString == "domain:gemini.google.com" } == true
        }
        val guardRuleIdx = rules.indexOfFirst {
            it.get("outboundTag").asString == "guard-gemini" &&
                it.get("network")?.asString == "tcp" &&
                it.getAsJsonArray("domain")?.any { d -> d.asString == "domain:gemini.google.com" } == true
        }
        val catchAllIdx = rules.indexOfLast { it.get("outboundTag").asString == "proxy" }
        assertTrue(directLoopIdx >= 0)
        assertTrue(quicBlockIdx in (directLoopIdx + 1) until guardRuleIdx)
        assertTrue(guardRuleIdx in 0 until catchAllIdx)
    }

    @Test
    fun testMixedGeminiAndGoogleAllRoutesGeminiThroughGuardBeforePsiphon() {
        val guardList = listOf(guardNode(14901, "🇳🇱 NL"))
        val selected = setOf(PsiphonService.GEMINI, PsiphonService.GOOGLE_ALL, PsiphonService.INSTAGRAM)
        val effectivePsi = V2RayConfigBuilder.effectivePsiphonServices(
            node = primary3xuiNode(),
            psiphonEnabled = true,
            psiphonServices = selected,
            guardGeminiNodes = guardList
        )
        assertEquals(setOf(PsiphonService.GOOGLE_ALL, PsiphonService.INSTAGRAM), effectivePsi)

        val json = V2RayConfigBuilder.buildConfig(
            node = primary3xuiNode(),
            psiphonEnabled = true,
            psiphonSocksPort = 10810,
            psiphonServices = selected,
            guardGeminiNodes = guardList
        )
        val root = JsonParser.parseString(json).asJsonObject
        val outbounds = root.getAsJsonArray("outbounds").map { it.asJsonObject.get("tag").asString }
        assertTrue(outbounds.contains("guard-gemini"))
        assertTrue(outbounds.contains("psiphon-gemini"))

        val rules = root.getAsJsonObject("routing").getAsJsonArray("rules").map { it.asJsonObject }
        val guardIdx = rules.indexOfFirst { it.get("outboundTag").asString == "guard-gemini" }
        val psiphonIdx = rules.indexOfFirst { it.get("outboundTag").asString == "psiphon-gemini" }
        assertTrue("Guard Gemini rule must precede Psiphon catch-all Google/Instagram rules", guardIdx in 0 until psiphonIdx)

        val psiphonDomainRule = rules[psiphonIdx].getAsJsonArray("domain").map { it.asString }.toSet()
        assertFalse("GEMINI domains should be subtracted from psiphon-gemini when Guard handles Gemini", "domain:gemini.google.com" in psiphonDomainRule)
        assertTrue("Non-Gemini Google domains stay in psiphon-gemini", "domain:youtube.com" in psiphonDomainRule)
    }

    @Test
    fun testSeparateGeminiGuardButtonWorksWithPsiphonOffAndCanAlsoBeDisabledIndependently() {
        val guardList = listOf(guardNode(14907, "🇫🇮 FI"))

        // Gemini button ON (default) + Psiphon button OFF -> only guard-gemini active
        val guardOnlyCfg = JsonParser.parseString(
            V2RayConfigBuilder.buildConfig(
                node = primary3xuiNode(),
                psiphonEnabled = false,
                psiphonServices = setOf(PsiphonService.GEMINI),
                guardGeminiNodes = guardList,
                geminiGuardEnabled = true
            )
        ).asJsonObject
        val guardOnlyTags = guardOnlyCfg.getAsJsonArray("outbounds").map { it.asJsonObject.get("tag").asString }
        assertTrue(guardOnlyTags.contains("guard-gemini"))
        assertFalse(guardOnlyTags.contains("psiphon-gemini"))

        // Gemini button OFF + Psiphon button ON -> falls back to Psiphon for Gemini
        val psiOnlyCfg = JsonParser.parseString(
            V2RayConfigBuilder.buildConfig(
                node = primary3xuiNode(),
                psiphonEnabled = true,
                psiphonServices = setOf(PsiphonService.GEMINI),
                guardGeminiNodes = guardList,
                geminiGuardEnabled = false
            )
        ).asJsonObject
        val psiOnlyTags = psiOnlyCfg.getAsJsonArray("outbounds").map { it.asJsonObject.get("tag").asString }
        assertFalse(psiOnlyTags.contains("guard-gemini"))
        assertTrue(psiOnlyTags.contains("psiphon-gemini"))

        // Both OFF -> direct proxy only
        val bothOffCfg = JsonParser.parseString(
            V2RayConfigBuilder.buildConfig(
                node = primary3xuiNode(),
                psiphonEnabled = false,
                psiphonServices = setOf(PsiphonService.GEMINI),
                guardGeminiNodes = guardList,
                geminiGuardEnabled = false
            )
        ).asJsonObject
        val bothOffTags = bothOffCfg.getAsJsonArray("outbounds").map { it.asJsonObject.get("tag").asString }
        assertFalse(bothOffTags.contains("guard-gemini"))
        assertFalse(bothOffTags.contains("psiphon-gemini"))
    }

    @Test
    fun testTvModeDisablesBothGeminiGuardAndPsiphonCompletely() {
        val guardList = listOf(guardNode(14907, "🇫🇮 FI"), guardNode(14900, "🇩🇪 DE"))
        val effectivePsi = V2RayConfigBuilder.effectivePsiphonServices(
            node = primary3xuiNode(),
            psiphonEnabled = true,
            psiphonServices = PsiphonService.entries.toSet(),
            guardGeminiNodes = guardList,
            geminiGuardEnabled = true,
            isTvMode = true
        )
        assertTrue("TV mode must never start Psiphon", effectivePsi.isEmpty())

        val tvCfg = JsonParser.parseString(
            V2RayConfigBuilder.buildConfig(
                node = primary3xuiNode(),
                psiphonEnabled = true,
                psiphonSocksPort = 10810,
                psiphonServices = PsiphonService.entries.toSet(),
                guardGeminiNodes = guardList,
                geminiGuardEnabled = true,
                isTvMode = true
            )
        ).asJsonObject
        val tvTags = tvCfg.getAsJsonArray("outbounds").map { it.asJsonObject.get("tag").asString }
        assertFalse("TV mode must never emit guard-gemini outbound", tvTags.contains("guard-gemini"))
        assertFalse("TV mode must never emit psiphon-gemini outbound", tvTags.contains("psiphon-gemini"))
    }

    @Test
    fun testPrimaryHealthyGuardSkipsDuplicateOutboundWhileBlockedGuardFailsOver() {
        val guardList = listOf(guardNode(14907, "🇫🇮 FI"), guardNode(14900, "🇩🇪 DE"))

        val healthyPrimary = guardNode(14907, "🇫🇮 FI")
        val sameNodeJson = V2RayConfigBuilder.buildConfig(
            node = healthyPrimary,
            psiphonEnabled = true,
            psiphonSocksPort = 10810,
            psiphonServices = setOf(PsiphonService.GEMINI),
            guardGeminiNodes = guardList
        )
        val sameOutbounds = JsonParser.parseString(sameNodeJson).asJsonObject
            .getAsJsonArray("outbounds").map { it.asJsonObject.get("tag").asString }
        assertFalse("Must omit duplicate guard-gemini outbound when primary is already healthy GoGuard", sameOutbounds.contains("guard-gemini"))
        assertFalse(sameOutbounds.contains("psiphon-gemini"))

        val albaniaPrimary = guardNode(14903, "🇦🇱 AL")
        val albaniaJson = V2RayConfigBuilder.buildConfig(
            node = albaniaPrimary,
            psiphonEnabled = true,
            psiphonSocksPort = 10810,
            psiphonServices = setOf(PsiphonService.GEMINI),
            guardGeminiNodes = guardList
        )
        val albaniaOutbounds = JsonParser.parseString(albaniaJson).asJsonObject
            .getAsJsonArray("outbounds").map { it.asJsonObject }
        val failoverGuard = albaniaOutbounds.firstOrNull { it.get("tag").asString == "guard-gemini" }
        assertNotNull("Blocked Albania GoGuard primary must still fail over Gemini to working 14907 guard-gemini", failoverGuard)
        val port = failoverGuard!!.getAsJsonObject("settings").getAsJsonArray("vnext")[0].asJsonObject.get("port").asInt
        assertEquals(14907, port)
    }

    @Test
    fun testOptionBEmptyGuardNodesFallsBackToPsiphonCleanly() {
        val effectivePsi = V2RayConfigBuilder.effectivePsiphonServices(
            node = primary3xuiNode(),
            psiphonEnabled = true,
            psiphonServices = setOf(PsiphonService.GEMINI),
            guardGeminiNodes = emptyList()
        )
        assertEquals(setOf(PsiphonService.GEMINI), effectivePsi)

        val json = V2RayConfigBuilder.buildConfig(
            node = primary3xuiNode(),
            psiphonEnabled = true,
            psiphonSocksPort = 10810,
            psiphonServices = setOf(PsiphonService.GEMINI),
            guardGeminiNodes = emptyList()
        )
        val outbounds = JsonParser.parseString(json).asJsonObject
            .getAsJsonArray("outbounds").map { it.asJsonObject.get("tag").asString }
        assertFalse(outbounds.contains("guard-gemini"))
        assertTrue(outbounds.contains("psiphon-gemini"))
    }

    @Test
    fun `unlimited tier disables both Guard and Psiphon Gemini routing while keeping Instagram`() {
        val json = V2RayConfigBuilder.buildConfig(
            node = primary3xuiNode(),
            psiphonEnabled = true,
            psiphonSocksPort = 10810,
            psiphonServices = setOf(PsiphonService.GEMINI, PsiphonService.INSTAGRAM),
            guardGeminiNodes = listOf(guardNode(14900, "🇩🇪 DE • ⅓ بها")),
            geminiGuardEnabled = true,
            isTvMode = false,
            isUnlimitedTier = true
        )
        val parsed = JsonParser.parseString(json).asJsonObject
        val outbounds = parsed.getAsJsonArray("outbounds").map { it.asJsonObject.get("tag").asString }
        assertFalse("Unlimited tier must never emit guard-gemini", outbounds.contains("guard-gemini"))
        assertTrue("Unlimited tier can still run Psiphon for non-Gemini services", outbounds.contains("psiphon-gemini"))

        val rulesJson = parsed.getAsJsonObject("routing").getAsJsonArray("rules").toString()
        assertFalse("Unlimited tier must strip Gemini domains from Psiphon routing", rulesJson.contains("gemini.google.com"))
        assertTrue("Unlimited tier must retain Instagram routing via Psiphon", rulesJson.contains("instagram"))
    }
}
