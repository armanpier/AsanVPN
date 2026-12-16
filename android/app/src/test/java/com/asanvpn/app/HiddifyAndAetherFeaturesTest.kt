package com.asanvpn.app

import com.asanvpn.app.data.PreferencesManager
import com.asanvpn.app.data.models.VpnNode
import com.asanvpn.app.data.models.WarpConfig
import com.asanvpn.app.service.BootReceiver
import com.asanvpn.app.service.PingTester
import com.asanvpn.app.service.aether.AetherDegradeReason
import com.asanvpn.app.service.aether.AetherFailoverPolicy
import com.asanvpn.app.service.aether.AetherManager
import com.asanvpn.app.service.v2ray.GoogleGeminiRoutingRules
import com.asanvpn.app.service.v2ray.PsiphonService
import com.asanvpn.app.service.v2ray.V2RayConfigBuilder
import com.asanvpn.app.ui.components.SpeedTestMode
import com.asanvpn.app.ui.components.buildSpeedTestNodeList
import com.asanvpn.app.ui.components.sortNodesBySpeedDescending
import com.asanvpn.app.ui.components.speedForMode
import com.asanvpn.app.util.AppLogger
import com.asanvpn.app.util.DeviceMemoryHelper
import com.asanvpn.app.util.NetworkLeakTester
import com.asanvpn.app.util.PriorityManager
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddifyAndAetherFeaturesTest {

    private fun wsTlsNode() = VpnNode(
        protocol = "vless",
        remark = "WS-TLS-Test",
        server = "edge.example.com",
        port = 443,
        uuid = "11111111-1111-1111-1111-111111111111",
        type = "ws",
        security = "tls",
        sni = "edge.example.com",
        path = "/ws",
        hostHeader = "edge.example.com"
    )

    private fun realityXhttpNode() = VpnNode(
        protocol = "vless",
        remark = "Reality-Test",
        server = "1.2.3.4",
        port = 443,
        uuid = "22222222-2222-2222-2222-222222222222",
        type = "xhttp",
        security = "reality",
        pbk = "test-pbk",
        sid = "ab12"
    )

    private fun guardNode() = VpnNode(
        protocol = "vless",
        remark = "GoGuard-VIP",
        server = "guard.example.com",
        port = 8443,
        uuid = "33333333-3333-3333-3333-333333333333",
        type = "ws",
        security = "tls"
    )

    @Test
    fun phase1_splitDns_hasIrExpectIps_and_remoteDoh_and_blocksPort853() {
        val cfgJson = V2RayConfigBuilder.buildConfig(node = wsTlsNode())
        val root = JsonParser.parseString(cfgJson).asJsonObject
        val dns = root.getAsJsonObject("dns")
        assertTrue(dns.get("disableFallback").asBoolean)
        assertNull(dns.get("clientIp"))

        val servers = dns.getAsJsonArray("servers")
        assertTrue(servers.any { it.isJsonPrimitive && it.asString == "https://1.1.1.1/dns-query" })
        val irObj = servers.firstOrNull { it.isJsonObject }?.asJsonObject
        assertNotNull("Expected split IR DNS resolver object", irObj)
        assertEquals("localhost", irObj!!.get("address").asString)
        assertTrue(irObj.getAsJsonArray("domains").any { it.asString == "domain:ir" })
        assertTrue(irObj.getAsJsonArray("expectIPs").any { it.asString == "geoip:ir" })

        val rules = root.getAsJsonObject("routing").getAsJsonArray("rules")
        assertTrue(
            rules.any {
                val obj = it.asJsonObject
                obj.get("port")?.asString == "853" && obj.get("outboundTag")?.asString == "block-ipv6"
            }
        )
    }

    @Test
    fun phase1_deviceMemoryHelper_tunesConstrainedAndTvBoxes() {
        val lowRam = DeviceMemoryHelper.resolveProfileForValues(totalRamMiB = 2048L, isTv = false)
        assertTrue(lowRam.isConstrained)
        assertEquals(512, lowRam.bufferSizeKb)
        assertEquals(180, lowRam.connIdleSec)
        assertEquals("128MiB", lowRam.goMemLimit)
        assertEquals("80", lowRam.goGc)

        val tvHighRam = DeviceMemoryHelper.resolveProfileForValues(totalRamMiB = 4096L, isTv = true)
        assertTrue(tvHighRam.isConstrained)
        assertEquals(512, tvHighRam.bufferSizeKb)
        assertNull(tvHighRam.goMemLimit)
        assertNull(tvHighRam.goGc)

        val flagship = DeviceMemoryHelper.resolveProfileForValues(totalRamMiB = 8192L, isTv = false)
        assertFalse(flagship.isConstrained)
        assertEquals(1024, flagship.bufferSizeKb)
        assertEquals(300, flagship.connIdleSec)

        val constrainedCfg = JsonParser.parseString(
            V2RayConfigBuilder.buildConfig(node = wsTlsNode(), isConstrainedDevice = true)
        ).asJsonObject
        val level8 = constrainedCfg.getAsJsonObject("policy").getAsJsonObject("levels").getAsJsonObject("8")
        assertEquals(512, level8.get("bufferSize").asInt)
        assertEquals(180, level8.get("connIdle").asInt)
    }

    @Test
    fun phase1_tlsFragment_gating_strictlyAppliesOnlyToTlsWsHttpUpgradeGrpc() {
        assertTrue(V2RayConfigBuilder.supportsTlsFragment(wsTlsNode()))
        assertFalse(V2RayConfigBuilder.supportsTlsFragment(realityXhttpNode()))
        assertFalse(
            V2RayConfigBuilder.supportsTlsFragment(
                wsTlsNode().copy(protocol = "hysteria2")
            )
        )

        val wsWithFrag = JsonParser.parseString(
            V2RayConfigBuilder.buildConfig(node = wsTlsNode(), useTlsFragment = true)
        ).asJsonObject
        val outboundsWs = wsWithFrag.getAsJsonArray("outbounds")
        assertTrue(outboundsWs.any { it.asJsonObject.get("tag").asString == "fragment" })
        val primaryWs = outboundsWs.first { it.asJsonObject.get("tag").asString == "proxy" }.asJsonObject
        assertEquals(
            "fragment",
            primaryWs.getAsJsonObject("streamSettings").getAsJsonObject("sockopt").get("dialerProxy").asString
        )

        val realityNoFrag = JsonParser.parseString(
            V2RayConfigBuilder.buildConfig(node = realityXhttpNode(), useTlsFragment = true)
        ).asJsonObject
        assertFalse(
            realityNoFrag.getAsJsonArray("outbounds").any { it.asJsonObject.get("tag").asString == "fragment" }
        )
    }

    @Test
    fun phase1_atomicConfigFallback_returnsPreviousConfigWhenCorrupt() {
        val valid = V2RayConfigBuilder.buildConfig(node = wsTlsNode())
        assertEquals(valid, V2RayConfigBuilder.validateConfigOrFallback(valid, "{\"broken\":true}"))
        assertEquals(valid, V2RayConfigBuilder.validateConfigOrFallback("{not-json", valid))
        assertEquals(valid, V2RayConfigBuilder.validateConfigOrFallback("{\"inbounds\":[],\"outbounds\":[]}", valid))
    }

    @Test
    fun phase2_bootReceiver_requiresValidatedNetworkAndConsent() {
        assertTrue(BootReceiver.shouldAutoReconnectOnBoot(true, true, true, true, true))
        assertFalse(BootReceiver.shouldAutoReconnectOnBoot(false, true, true, true, true))
        assertFalse(BootReceiver.shouldAutoReconnectOnBoot(true, false, true, true, true))
        assertFalse(BootReceiver.shouldAutoReconnectOnBoot(true, true, false, true, true))
        assertFalse(BootReceiver.shouldAutoReconnectOnBoot(true, true, true, false, true))
        assertFalse(BootReceiver.shouldAutoReconnectOnBoot(true, true, true, true, false))
    }

    @Test
    fun phase3_warpOverProxy_usedOnlyAsGeminiFallbackNeverOverAetherOrGuard() {
        val warp = WarpConfig(secretKey = "secKey", publicKey = "pubKey", address = "172.16.0.2/32", endpoint = "162.159.192.1:2408")

        // Fallback active when neither guard nor psiphon nor aether handles Gemini
        val fallbackCfg = JsonParser.parseString(
            V2RayConfigBuilder.buildConfig(
                node = wsTlsNode(),
                geminiGuardEnabled = true,
                guardGeminiNodes = emptyList(),
                psiphonEnabled = false,
                warpConfig = warp,
                useWarpForGeminiFallback = true,
                useAetherAsPrimary = false
            )
        ).asJsonObject
        val outbounds = fallbackCfg.getAsJsonArray("outbounds")
        val warpOut = outbounds.firstOrNull { it.asJsonObject.get("tag").asString == "warp-clean" }?.asJsonObject
        assertNotNull("Expected warp-clean fallback outbound", warpOut)
        assertEquals(
            "proxy",
            warpOut!!.getAsJsonObject("streamSettings").getAsJsonObject("sockopt").get("dialerProxy").asString
        )
        assertTrue(
            fallbackCfg.getAsJsonObject("routing").getAsJsonArray("rules").any {
                it.asJsonObject.get("outboundTag")?.asString == "warp-clean"
            }
        )

        // MUST NOT enable warp-clean when Aether is primary (no double WARP-over-MASQUE)
        val aetherCfg = JsonParser.parseString(
            V2RayConfigBuilder.buildConfig(
                node = wsTlsNode(),
                geminiGuardEnabled = true,
                guardGeminiNodes = emptyList(),
                warpConfig = warp,
                useWarpForGeminiFallback = true,
                useAetherAsPrimary = true,
                aetherSocksPort = 10819
            )
        ).asJsonObject
        assertFalse(
            aetherCfg.getAsJsonArray("outbounds").any { it.asJsonObject.get("tag").asString == "warp-clean" }
        )

        // MUST NOT enable warp-clean when guard-gemini already handles Gemini
        val guardCfg = JsonParser.parseString(
            V2RayConfigBuilder.buildConfig(
                node = wsTlsNode(),
                geminiGuardEnabled = true,
                guardGeminiNodes = listOf(guardNode()),
                warpConfig = warp,
                useWarpForGeminiFallback = true
            )
        ).asJsonObject
        assertFalse(
            guardCfg.getAsJsonArray("outbounds").any { it.asJsonObject.get("tag").asString == "warp-clean" }
        )
    }

    @Test
    fun phase3_networkLeakTester_classifiesSafeWarningAndLeakProperly() {
        val safe = NetworkLeakTester.evaluateLeakStatus(
            tunnelIp = "104.28.214.161",
            tunnelCountry = "de",
            directIp = "5.10.20.30",
            ipv6ReachableDirectly = false,
            systemDnsResolvesForeignBypass = false
        )
        assertEquals(NetworkLeakTester.LeakSeverity.SAFE, safe.severity)
        assertEquals("DE", safe.tunnelCountry)

        val v6Leak = NetworkLeakTester.evaluateLeakStatus(
            tunnelIp = "104.28.214.161",
            tunnelCountry = "DE",
            directIp = "5.10.20.30",
            ipv6ReachableDirectly = true,
            systemDnsResolvesForeignBypass = false
        )
        assertEquals(NetworkLeakTester.LeakSeverity.LEAK_DETECTED, v6Leak.severity)

        val sameIpWarn = NetworkLeakTester.evaluateLeakStatus(
            tunnelIp = "5.10.20.30",
            tunnelCountry = "IR",
            directIp = "5.10.20.30",
            ipv6ReachableDirectly = false,
            systemDnsResolvesForeignBypass = false
        )
        assertEquals(NetworkLeakTester.LeakSeverity.WARNING, sameIpWarn.severity)
    }

    @Test
    fun aether_config_usesSocks10819_dropsQuic443_neverUsesFragment_keepsGuardGemini() {
        val cfg = JsonParser.parseString(
            V2RayConfigBuilder.buildConfig(
                node = wsTlsNode(),
                guardGeminiNodes = listOf(guardNode()),
                geminiGuardEnabled = true,
                useTlsFragment = true,
                useAetherAsPrimary = true,
                aetherSocksPort = 10819
            )
        ).asJsonObject
        val outbounds = cfg.getAsJsonArray("outbounds")
        val proxy = outbounds.first { it.asJsonObject.get("tag").asString == "proxy" }.asJsonObject
        assertEquals("socks", proxy.get("protocol").asString)
        val server = proxy.getAsJsonObject("settings").getAsJsonArray("servers")[0].asJsonObject
        assertEquals("127.0.0.1", server.get("address").asString)
        assertEquals(10819, server.get("port").asInt)
        assertNull(proxy.get("streamSettings"))
        assertFalse(outbounds.any { it.asJsonObject.get("tag").asString == "fragment" })
        assertTrue(outbounds.any { it.asJsonObject.get("tag").asString == "guard-gemini" })

        val rules = cfg.getAsJsonObject("routing").getAsJsonArray("rules")
        assertTrue(
            rules.any {
                val r = it.asJsonObject
                r.get("network")?.asString == "udp" &&
                    r.get("port")?.asString == "443" &&
                    r.get("outboundTag")?.asString == "block-ipv6"
            }
        )
        assertTrue(
            rules.any {
                val r = it.asJsonObject
                r.get("outboundTag")?.asString == "guard-gemini" &&
                    r.getAsJsonArray("domain").any { d -> d.asString == GoogleGeminiRoutingRules.GEMINI_DOMAINS.first() }
            }
        )
    }

    @Test
    fun aether_failoverPolicy_and_commandBuilder_workAsExpected() {
        val freshArgs = AetherManager.buildCommandArgs("/data/libaether.so", 10819, "/files/masque.toml", forceFreshScan = true)
        assertTrue(freshArgs.contains("--masque"))
        assertTrue(freshArgs.contains("--no-quick-reconnect"))
        assertTrue(freshArgs.contains("-4"))

        // Single timeout does not fallback yet; 2nd consecutive timeout triggers fallback
        val firstFail = AetherFailoverPolicy.evaluateActiveHealth(AetherFailoverPolicy.HealthSnapshot(-1L), 0, 0, 0)
        assertFalse(firstFail.shouldFallbackToPanel)
        val secondFail = AetherFailoverPolicy.evaluateActiveHealth(AetherFailoverPolicy.HealthSnapshot(-1L), firstFail.nextConsecutiveFails, 0, 0)
        assertTrue(secondFail.shouldFallbackToPanel)
        assertEquals(AetherDegradeReason.INSTABILITY, secondFail.reason)

        // 2 consecutive slow speed readings (< 0.20 MB/s) trigger SLOW_SPEED fallback
        val slow1 = AetherFailoverPolicy.evaluateActiveHealth(AetherFailoverPolicy.HealthSnapshot(500L, 0.14), 0, 0, 0)
        assertFalse(slow1.shouldFallbackToPanel)
        val slow2 = AetherFailoverPolicy.evaluateActiveHealth(AetherFailoverPolicy.HealthSnapshot(520L, 0.11), 0, 0, slow1.nextSlowSpeedStreak)
        assertTrue(slow2.shouldFallbackToPanel)
        assertEquals(AetherDegradeReason.SLOW_SPEED, slow2.reason)

        // Backoff progression & asymmetric hysteresis gate
        assertEquals(180_000L, AetherFailoverPolicy.computeCooldownMs(1))
        assertEquals(360_000L, AetherFailoverPolicy.computeCooldownMs(2))
        assertEquals(1_440_000L, AetherFailoverPolicy.computeCooldownMs(10))
        assertFalse(AetherFailoverPolicy.isRecoveryCandidateHealthy(latencyMs = 500L, speedMBs = 0.25))
        assertTrue(AetherFailoverPolicy.isRecoveryCandidateHealthy(latencyMs = 600L, speedMBs = 0.50))
    }

    @Test
    fun freeAetherLink_routesViaPsiphon_neverHiddenByTier_andCommandIncludesHttpProxy() {
        val args = AetherManager.buildCommandArgs("/data/libaether.so", 10819, "/files/masque.toml", forceFreshScan = false, httpPort = 10820)
        val hpIdx = args.indexOf("--http-proxy")
        assertTrue(hpIdx >= 0 && hpIdx + 1 < args.size)
        assertEquals("127.0.0.1:10820", args[hpIdx + 1])

        val freeNode = AetherManager.createFreeAetherNode()
        assertEquals("serverless", AetherManager.AETHER_VIRTUAL_REMARK)
        assertEquals("serverless", freeNode.remark)
        assertTrue(AetherManager.isAetherRemark("serverless"))
        assertTrue(AetherManager.isAetherRemark("⚡ Aether Free (خارج از ایران)"))
        assertEquals(AetherManager.AETHER_PROTOCOL, freeNode.protocol)
        assertEquals(AetherManager.FREE_PANEL_NAME, freeNode.panelName)
        assertTrue(AetherManager.isAetherNode(freeNode))
        assertTrue(PingTester.isUsableEgressNode(freeNode))

        val goGuardPanelNode = guardNode().copy(panelId = PriorityManager.PANEL_ID_GOGUARD, panelName = "GoGuard")
        val normalVisible = PriorityManager.filterUiVisibleNodes(listOf(freeNode, goGuardPanelNode), "normal")
        assertTrue(normalVisible.any { AetherManager.isAetherNode(it) })
        assertFalse(normalVisible.any { it.remark == "GoGuard-VIP" })

        val unlimitedVisible = PriorityManager.filterUiVisibleNodes(listOf(freeNode, goGuardPanelNode), "unlimited")
        assertTrue(unlimitedVisible.any { AetherManager.isAetherNode(it) })

        // Normal & VIP tiers: serverless primary goes to Psiphon (10810), while Gemini uses VIP GoGuard (guard-gemini)
        val cfgNormal = JsonParser.parseString(
            V2RayConfigBuilder.buildConfig(
                node = freeNode,
                psiphonEnabled = true,
                guardGeminiNodes = listOf(guardNode()),
                geminiGuardEnabled = true,
                isUnlimitedTier = false,
                aetherSocksPort = 10819,
                aetherPsiphonSocksPort = 10810
            )
        ).asJsonObject
        val outboundsNormal = cfgNormal.getAsJsonArray("outbounds")
        val proxyNormal = outboundsNormal.first { it.asJsonObject.get("tag").asString == "proxy" }.asJsonObject
        assertEquals("socks", proxyNormal.get("protocol").asString)
        val serverNormal = proxyNormal.getAsJsonObject("settings").getAsJsonArray("servers")[0].asJsonObject
        assertEquals("127.0.0.1", serverNormal.get("address").asString)
        assertEquals(10810, serverNormal.get("port").asInt)
        assertTrue(outboundsNormal.any { it.asJsonObject.get("tag").asString == "guard-gemini" })
        assertFalse(outboundsNormal.any { it.asJsonObject.get("tag").asString == "warp-clean" })
        assertTrue(
            cfgNormal.getAsJsonObject("routing").getAsJsonArray("rules").any {
                it.asJsonObject.get("outboundTag")?.asString == "guard-gemini"
            }
        )

        // Unlimited tier: NO guard-gemini outbound; Gemini also routes via Psiphon primary outbound
        val cfgUnlimited = JsonParser.parseString(
            V2RayConfigBuilder.buildConfig(
                node = freeNode,
                psiphonEnabled = true,
                guardGeminiNodes = listOf(guardNode()),
                geminiGuardEnabled = true,
                isUnlimitedTier = true,
                aetherSocksPort = 10819,
                aetherPsiphonSocksPort = 10810
            )
        ).asJsonObject
        val outboundsUnlimited = cfgUnlimited.getAsJsonArray("outbounds")
        assertFalse(outboundsUnlimited.any { it.asJsonObject.get("tag").asString == "guard-gemini" })
        assertFalse(outboundsUnlimited.any { it.asJsonObject.get("tag").asString == "warp-clean" })

        val fallbackCfg = JsonParser.parseString(
            V2RayConfigBuilder.buildConfig(
                node = freeNode,
                aetherSocksPort = 10819,
                aetherPsiphonSocksPort = 0
            )
        ).asJsonObject
        val fallbackProxyPort = fallbackCfg.getAsJsonArray("outbounds")
            .first { it.asJsonObject.get("tag").asString == "proxy" }.asJsonObject
            .getAsJsonObject("settings").getAsJsonArray("servers")[0].asJsonObject
            .get("port").asInt
        assertEquals(10819, fallbackProxyPort)
    }

    @Test
    fun appLogger_incrementsVersionOnAppendAndClear() {
        AppLogger.clear()
        val v0 = AppLogger.logVersion.value
        AppLogger.logUser("test user log")
        assertTrue(AppLogger.logVersion.value > v0)
        val v1 = AppLogger.logVersion.value
        AppLogger.logAdmin("test admin log")
        assertTrue(AppLogger.logVersion.value > v1)
        val v2 = AppLogger.logVersion.value
        AppLogger.clear()
        assertTrue(AppLogger.logVersion.value > v2)
    }

    @Test
    fun preferencesManager_clearAllPreservesUserSettingsAndWhitelist() {
        val store = mutableMapOf<String, Any?>()
        val editorProxy = object : android.content.SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAllRequested = false
            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { pending[key] = values?.toSet() }
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun remove(key: String) = apply { pending[key] = REMOVED_SENTINEL }
            override fun clear() = apply { clearAllRequested = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAllRequested) {
                    store.clear()
                    clearAllRequested = false
                }
                pending.forEach { (k, v) ->
                    if (v === REMOVED_SENTINEL) store.remove(k) else store[k] = v
                }
                pending.clear()
            }
        }
        val prefsProxy = object : android.content.SharedPreferences {
            override fun getAll(): MutableMap<String, *> = store
            override fun getString(key: String, defValue: String?): String? = store[key] as? String ?: defValue
            @Suppress("UNCHECKED_CAST")
            override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
                (store[key] as? Set<String>)?.toMutableSet() ?: defValues
            override fun getInt(key: String, defValue: Int): Int = store[key] as? Int ?: defValue
            override fun getLong(key: String, defValue: Long): Long = store[key] as? Long ?: defValue
            override fun getFloat(key: String, defValue: Float): Float = store[key] as? Float ?: defValue
            override fun getBoolean(key: String, defValue: Boolean): Boolean = store[key] as? Boolean ?: defValue
            override fun contains(key: String): Boolean = store.containsKey(key)
            override fun edit(): android.content.SharedPreferences.Editor = editorProxy
            override fun registerOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun unregisterOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
        }
        val ctxProxy = object : android.content.ContextWrapper(null) {
            override fun getPackageName(): String = "com.asanvpn.app"
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences = prefsProxy
        }

        val pm = PreferencesManager(ctxProxy)
        assertTrue(pm.isSpeedOptimizationEnabled)
        assertEquals(BuildConfig.IS_TV_EDITION, pm.isEconomyMode)
        assertFalse(pm.isPsiphonEnabled)
        pm.subscriptionTier = "unlimited"
        assertEquals(PsiphonService.DEFAULT_NON_GEMINI_SERVICES, pm.psiphonServices)

        pm.savedPin = "1234567890"
        pm.userName = "Ali"
        pm.subscriptionTier = "vip"
        pm.isAppFilterEnabled = true
        pm.appFilterWhitelist = setOf("com.whatsapp", "org.telegram.messenger")
        pm.isDarkMode = true
        pm.isAutoServerMode = false
        pm.isEconomyMode = true
        pm.isPsiphonEnabled = true
        pm.psiphonServices = setOf(PsiphonService.GEMINI, PsiphonService.INSTAGRAM)
        pm.isAutoConnectOnBootEnabled = true

        pm.clearAll()

        // Session cleared
        assertNull(pm.savedPin)
        assertEquals("کاربر گرامی", pm.userName)
        assertEquals("normal", pm.subscriptionTier)
        // Settings preserved!
        assertTrue(pm.isAppFilterEnabled)
        assertEquals(setOf("com.whatsapp", "org.telegram.messenger"), pm.appFilterWhitelist)
        assertTrue(pm.isDarkMode)
        assertFalse(pm.isAutoServerMode)
        assertTrue(pm.isEconomyMode)
        assertTrue(pm.isPsiphonEnabled)
        assertEquals(setOf(PsiphonService.GEMINI, PsiphonService.INSTAGRAM), pm.psiphonServices)
        assertTrue(pm.isAutoConnectOnBootEnabled)
    }

    @Test
    fun singleAuxiliaryOutbound_enforcesGeminiOrPsiphon_andPsiphonStartsWithUsThenCa() {
        // When Gemini button is ON (Psiphon OFF by mutual exclusion) with VIP GoGuard nodes,
        // ONLY guard-gemini exists (never psiphon-gemini simultaneously).
        val gemActiveCfg = JsonParser.parseString(
            V2RayConfigBuilder.buildConfig(
                node = wsTlsNode(),
                psiphonEnabled = false,
                psiphonServices = setOf(PsiphonService.INSTAGRAM, PsiphonService.CHATGPT),
                guardGeminiNodes = listOf(guardNode()),
                geminiGuardEnabled = true,
                isTvMode = false,
                isUnlimitedTier = false
            )
        ).asJsonObject
        val gemOutbounds = gemActiveCfg.getAsJsonArray("outbounds")
        assertTrue(gemOutbounds.any { it.asJsonObject.get("tag").asString == "guard-gemini" })
        assertFalse(gemOutbounds.any { it.asJsonObject.get("tag").asString == "psiphon-gemini" })

        // When geminiGuardEnabled is false & psiphonEnabled is true -> psiphon-gemini only.
        val psiActiveCfg = JsonParser.parseString(
            V2RayConfigBuilder.buildConfig(
                node = wsTlsNode(),
                psiphonEnabled = true,
                psiphonServices = setOf(PsiphonService.INSTAGRAM, PsiphonService.CHATGPT),
                guardGeminiNodes = listOf(guardNode()),
                geminiGuardEnabled = false,
                isTvMode = false,
                isUnlimitedTier = false
            )
        ).asJsonObject
        val psiOutbounds = psiActiveCfg.getAsJsonArray("outbounds")
        assertFalse(psiOutbounds.any { it.asJsonObject.get("tag").asString == "guard-gemini" })
        assertTrue(psiOutbounds.any { it.asJsonObject.get("tag").asString == "psiphon-gemini" })
    }

    companion object {
        private val REMOVED_SENTINEL = Any()
    }

    @Test
    fun speedTestSorting_neverRanksTimedOutNodesAboveHealthy_andSupportsDirectionModes() {
        val timedOutWithStaleSpeed = wsTlsNode().copy(
            remark = "PasarGuard-Timeout",
            latencyMs = -1L,
            downloadSpeedMBs = 5.2,
            uploadSpeedMBs = 3.8
        )
        val healthyNode = wsTlsNode().copy(
            remark = "France-XHTTP",
            latencyMs = 95L,
            downloadSpeedMBs = 4.0,
            uploadSpeedMBs = 1.6
        )

        assertNull(speedForMode(timedOutWithStaleSpeed, SpeedTestMode.DOWNLOAD))
        assertNull(speedForMode(timedOutWithStaleSpeed, SpeedTestMode.UPLOAD))
        assertEquals(4.0, speedForMode(healthyNode, SpeedTestMode.DOWNLOAD)!!, 0.001)
        assertEquals(1.6, speedForMode(healthyNode, SpeedTestMode.UPLOAD)!!, 0.001)
        assertEquals(2.8, speedForMode(healthyNode, SpeedTestMode.BOTH)!!, 0.001)

        val sorted = sortNodesBySpeedDescending(listOf(timedOutWithStaleSpeed, healthyNode)) {
            speedForMode(it, SpeedTestMode.DOWNLOAD)
        }
        assertEquals("France-XHTTP", sorted.first().remark)

        val freeNode = AetherManager.createFreeAetherNode()
        val goGuardPanelNode = guardNode().copy(panelId = PriorityManager.PANEL_ID_GOGUARD, panelName = "GoGuard")
        val normalPool = buildSpeedTestNodeList(listOf(healthyNode, goGuardPanelNode), "normal", freeNode)
        assertTrue(normalPool.any { it.remark == "France-XHTTP" })
        assertTrue(normalPool.any { AetherManager.isAetherNode(it) })
        assertFalse(normalPool.any { it.remark == "GoGuard-VIP" })
    }

    private fun createInMemoryPreferencesManager(): PreferencesManager {
        val store = java.util.concurrent.ConcurrentHashMap<String, Any?>()
        val editorProxy = object : android.content.SharedPreferences.Editor {
            override fun putString(key: String, value: String?): android.content.SharedPreferences.Editor { store[key] = value; return this }
            override fun putStringSet(key: String, values: MutableSet<String>?): android.content.SharedPreferences.Editor { store[key] = values?.toSet(); return this }
            override fun putInt(key: String, value: Int): android.content.SharedPreferences.Editor { store[key] = value; return this }
            override fun putLong(key: String, value: Long): android.content.SharedPreferences.Editor { store[key] = value; return this }
            override fun putFloat(key: String, value: Float): android.content.SharedPreferences.Editor { store[key] = value; return this }
            override fun putBoolean(key: String, value: Boolean): android.content.SharedPreferences.Editor { store[key] = value; return this }
            override fun remove(key: String): android.content.SharedPreferences.Editor { store.remove(key); return this }
            override fun clear(): android.content.SharedPreferences.Editor { store.clear(); return this }
            override fun commit(): Boolean = true
            override fun apply() {}
        }
        val prefsProxy = object : android.content.SharedPreferences {
            override fun getAll(): MutableMap<String, *> = store
            override fun getString(key: String, defValue: String?): String? = store[key] as? String ?: defValue
            @Suppress("UNCHECKED_CAST")
            override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = (store[key] as? Set<String>)?.toMutableSet() ?: defValues
            override fun getInt(key: String, defValue: Int): Int = store[key] as? Int ?: defValue
            override fun getLong(key: String, defValue: Long): Long = store[key] as? Long ?: defValue
            override fun getFloat(key: String, defValue: Float): Float = store[key] as? Float ?: defValue
            override fun getBoolean(key: String, defValue: Boolean): Boolean = store[key] as? Boolean ?: defValue
            override fun contains(key: String): Boolean = store.containsKey(key)
            override fun edit(): android.content.SharedPreferences.Editor = editorProxy
            override fun registerOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun unregisterOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
        }
        val ctxProxy = object : android.content.ContextWrapper(null) {
            override fun getPackageName(): String = "com.asanvpn.app"
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences = prefsProxy
        }
        return PreferencesManager(ctxProxy)
    }

    @Test
    fun serverlessCacheAndRecoveryProbe_preservePingAndPrioritizeServerless() {
        val node = AetherManager.createFreeAetherNode()
        assertEquals("serverless", node.remark)
        assertEquals(1, node.panelPriority)
        val pm = createInMemoryPreferencesManager()
        com.asanvpn.app.data.NodeMetricsCache.init(pm)
        com.asanvpn.app.data.NodeMetricsCache.saveLatency(node, 145L)
        assertEquals(145L, com.asanvpn.app.data.NodeMetricsCache.getLatency(AetherManager.createFreeAetherNode()))
        assertTrue(com.asanvpn.app.service.aether.AetherFailoverPolicy.shouldAttemptRecoveryProbe(true, true, 500_000L, 400_000L))
    }

    @Test
    fun mainActivity_launchTunnelTimeout_allowsAetherAndTvStartup() {
        assertEquals(
            70_000L,
            com.asanvpn.app.MainActivity.resolveLaunchTunnelTimeoutMs(
                isEconomyMode = true,
                isAutoServerMode = true,
                selectedRemark = "DE2"
            )
        )
        assertEquals(
            70_000L,
            com.asanvpn.app.MainActivity.resolveLaunchTunnelTimeoutMs(
                isEconomyMode = false,
                isAutoServerMode = false,
                selectedRemark = AetherManager.AETHER_VIRTUAL_REMARK
            )
        )
        assertEquals(
            25_000L,
            com.asanvpn.app.MainActivity.resolveLaunchTunnelTimeoutMs(
                isEconomyMode = false,
                isAutoServerMode = true,
                selectedRemark = "FRANCE-Vision-Reality"
            )
        )
    }

    @Test
    fun aetherManager_probeProxy_usesResolvedAddressAndPrefersHttpForAether() {
        val httpListener = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        try {
            val httpPort = httpListener.localPort
            val activeSocksField = AetherManager::class.java.getDeclaredField("activeSocksPort").apply { isAccessible = true }
            val activeHttpField = AetherManager::class.java.getDeclaredField("activeHttpPort").apply { isAccessible = true }
            val origSocks = activeSocksField.getInt(AetherManager)
            val origHttp = activeHttpField.getInt(AetherManager)
            try {
                activeSocksField.setInt(AetherManager, 10819)
                activeHttpField.setInt(AetherManager, httpPort)

                val aetherProxy = AetherManager.resolveProbeProxy(10819)
                assertEquals(java.net.Proxy.Type.HTTP, aetherProxy.type())
                val aetherAddr = aetherProxy.address() as java.net.InetSocketAddress
                assertFalse(aetherAddr.isUnresolved)
                assertEquals(httpPort, aetherAddr.port)
                assertEquals("https://cp.cloudflare.com/generate_204", AetherManager.buildProbeUrls(aetherProxy).first())

                val psiphonProxy = AetherManager.resolveProbeProxy(10810)
                assertEquals(java.net.Proxy.Type.SOCKS, psiphonProxy.type())
                val psiphonAddr = psiphonProxy.address() as java.net.InetSocketAddress
                assertFalse(psiphonAddr.isUnresolved)
                assertEquals(10810, psiphonAddr.port)
                assertEquals("https://1.1.1.1/cdn-cgi/trace", AetherManager.buildProbeUrls(psiphonProxy).first())
                val expectedConcurrency = if (BuildConfig.IS_TV_EDITION || com.asanvpn.app.util.DeviceMemoryHelper.is32BitArmDevice()) 1 else 2
                assertEquals(expectedConcurrency, com.asanvpn.app.service.PingTester.nativeProbeConcurrency)

                val wgNode = wsTlsNode().copy(protocol = "wireguard", remark = "WireGuardTurkey")
                assertFalse(com.asanvpn.app.service.PingTester.isNativeProbeAllowedForNode(wgNode, is32BitArm = true))
                assertTrue(com.asanvpn.app.service.PingTester.isNativeProbeAllowedForNode(wgNode, is32BitArm = false))
                assertTrue(com.asanvpn.app.service.PingTester.isNativeProbeAllowedForNode(wsTlsNode(), is32BitArm = true))
            } finally {
                activeSocksField.setInt(AetherManager, origSocks)
                activeHttpField.setInt(AetherManager, origHttp)
            }
        } finally {
            httpListener.close()
        }
    }

    @Test
    fun aetherLatencyCacheWithTimestamp_andStickyH2Window_behavePredictably() {
        val pm = createInMemoryPreferencesManager()
        com.asanvpn.app.data.NodeMetricsCache.init(pm)
        com.asanvpn.app.data.NodeMetricsCache.clearAll()

        val node = AetherManager.createFreeAetherNode()
        com.asanvpn.app.data.NodeMetricsCache.saveLatency(node, 138L)
        val entry = com.asanvpn.app.data.NodeMetricsCache.getLatencyWithTimestamp(node)
        assertNotNull(entry)
        assertEquals(138L, entry!!.latencyMs)
        assertTrue(entry.testedAtMs > 0L)

        val now = System.currentTimeMillis()
        pm.isAetherH2FallbackEnabled = true
        pm.aetherH2FallbackAtMs = now - 60_000L
        assertTrue(pm.shouldUseStickyAetherH2(now))
        pm.aetherH2FallbackAtMs = now - (7L * 3_600_000L)
        assertFalse(pm.shouldUseStickyAetherH2(now))
        com.asanvpn.app.data.NodeMetricsCache.clearAll()
    }
}
