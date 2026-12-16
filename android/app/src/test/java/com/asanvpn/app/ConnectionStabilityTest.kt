package com.asanvpn.app

import com.asanvpn.app.data.models.VpnNode
import com.asanvpn.app.service.AsanVpnService
import com.asanvpn.app.service.PingTester
import com.asanvpn.app.service.v2ray.V2RayConfigBuilder
import com.asanvpn.app.service.v2ray.V2RayCoreManager
import com.google.gson.JsonParser
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionStabilityTest {

    @Test
    fun testHealthEvaluationDefersDuringBackgroundProbesAndMutationGrace() {
        val now = 100_000L

        assertTrue(
            "Background speed/Gemini probe must defer live health failure accounting",
            AsanVpnService.shouldDeferHealthEvaluation(
                nowMs = now,
                lastMutationAtMs = 0L,
                isBackgroundProbeActive = true
            )
        )

        assertTrue(
            "Tunnel start/config switch within 8s grace window must defer health evaluation",
            AsanVpnService.shouldDeferHealthEvaluation(
                nowMs = now,
                lastMutationAtMs = now - (AsanVpnService.TUNNEL_MUTATION_GRACE_MS - 1L),
                isBackgroundProbeActive = false
            )
        )

        assertTrue(
            "Special mode verification in progress must defer health evaluation",
            AsanVpnService.shouldDeferHealthEvaluation(
                nowMs = now,
                lastMutationAtMs = 0L,
                isBackgroundProbeActive = false,
                isVerifyingModes = true
            )
        )

        assertFalse(
            "Steady-state idle tunnel past grace window should allow health monitoring",
            AsanVpnService.shouldDeferHealthEvaluation(
                nowMs = now,
                lastMutationAtMs = now - AsanVpnService.TUNNEL_MUTATION_GRACE_MS - 1L,
                isBackgroundProbeActive = false,
                isVerifyingModes = false
            )
        )
    }

    @Test
    fun testFailoverRequiresThresholdAndNoTrafficAndNoDeferral() {
        val threshold = AsanVpnService.HEALTH_FAILURE_THRESHOLD
        assertTrue(threshold >= 3)

        assertFalse(
            "2 transient ping misses must not trigger disruptive auto-failover",
            AsanVpnService.shouldTriggerFailover(
                consecutiveFails = 2,
                isTrafficFlowing = false,
                isDeferred = false
            )
        )

        assertFalse(
            "Active downlink traffic must suppress failover even after ping timeouts",
            AsanVpnService.shouldTriggerFailover(
                consecutiveFails = threshold,
                isTrafficFlowing = true,
                isDeferred = false
            )
        )

        assertFalse(
            "Deferred state during benchmark/switch must never trigger failover",
            AsanVpnService.shouldTriggerFailover(
                consecutiveFails = threshold,
                isTrafficFlowing = false,
                isDeferred = true
            )
        )

        assertTrue(
            "Sustained silent failure outside deferral triggers failover",
            AsanVpnService.shouldTriggerFailover(
                consecutiveFails = threshold,
                isTrafficFlowing = false,
                isDeferred = false
            )
        )
    }

    @Test
    fun testConnectedThroughputPayloadCapPreventsTunnelSaturation() {
        assertEquals(
            PingTester.CONNECTED_BENCHMARK_MAX_PAYLOAD_MB,
            PingTester.resolveConnectedSafePayloadMB(requestedPayloadMB = 5.0, isVpnTunnelActive = true),
            0.001
        )

        assertEquals(
            1.0,
            PingTester.resolveConnectedSafePayloadMB(requestedPayloadMB = 1.0, isVpnTunnelActive = true),
            0.001
        )

        assertEquals(
            5.0,
            PingTester.resolveConnectedSafePayloadMB(requestedPayloadMB = 5.0, isVpnTunnelActive = false),
            0.001
        )

        assertEquals(
            0.5,
            PingTester.resolveConnectedSafePayloadMB(requestedPayloadMB = 0.1, isVpnTunnelActive = false),
            0.001
        )
    }

    @Test
    fun testV2RayConfigUsesBoundedPerConnectionBufferAndWarningLogLevel() {
        val sampleNode = VpnNode(
            remark = "USA Test",
            protocol = "vless",
            server = "us.example.com",
            port = 443,
            uuid = "11111111-1111-1111-1111-111111111111",
            type = "tcp",
            security = "tls",
            flow = "xtls-rprx-vision",
            panelId = "p1",
            panelName = "Panel1"
        )

        val json = JsonParser.parseString(V2RayConfigBuilder.buildConfig(sampleNode)).asJsonObject
        val logLevel = json.getAsJsonObject("log").get("loglevel").asString
        val bufferSize = json.getAsJsonObject("policy")
            .getAsJsonObject("levels")
            .getAsJsonObject("8")
            .get("bufferSize").asInt
        val proxySockopt = json.getAsJsonArray("outbounds")[0].asJsonObject
            .getAsJsonObject("streamSettings")
            .getAsJsonObject("sockopt")

        assertEquals("warning", logLevel)
        assertEquals(1024, bufferSize)
        assertTrue(proxySockopt.get("tcpNoDelay").asBoolean)
        assertEquals(15, proxySockopt.get("tcpKeepAliveInterval").asInt)

        val inbounds = json.getAsJsonArray("inbounds").associateBy { it.asJsonObject.get("tag").asString }
        val tunMtu = inbounds["tun"]!!.asJsonObject.getAsJsonObject("settings").get("MTU").asInt
        val tunSniffing = inbounds["tun"]!!.asJsonObject.getAsJsonObject("sniffing")
        val tunDestOverride = tunSniffing.getAsJsonArray("destOverride").map { it.asString }
        val httpLevel = inbounds["http-in"]!!.asJsonObject.getAsJsonObject("settings").get("userLevel").asInt
        assertEquals(1280, tunMtu)
        assertEquals(8, httpLevel)
        assertFalse("TUN sniffing must rewrite hostnames (routeOnly=false) for server GeoIP routing", tunSniffing.get("routeOnly").asBoolean)
        assertTrue("TUN sniffing must include quic for Android Cronet HTTP/3", tunDestOverride.contains("quic"))

        val rules = json.getAsJsonObject("routing").getAsJsonArray("rules").map { it.asJsonObject }
        val v6BlockRule = rules.firstOrNull {
            it.get("outboundTag")?.asString == "block-ipv6" &&
                it.getAsJsonArray("ip")?.any { ipEl -> ipEl.asString == "::/0" } == true
        }
        assertTrue("Routing must blackhole ::/0 locally via block-ipv6 to avoid poisoned remote IPv6 exits", v6BlockRule != null)
    }

    @Test
    fun testSocks5UdpAssociateRelayPortParsesIpv4AndIpv6() {
        val ipv4Assoc = byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0x2A, 0x39)
        assertEquals(10809, PingTester.parseSocks5RelayPort(ipv4Assoc, ipv4Assoc.size))

        val ipv6Assoc = ByteArray(22).apply {
            this[0] = 0x05
            this[1] = 0x00
            this[3] = 0x04
            this[19] = 0x01
            this[20] = 0x1F
            this[21] = 0x90.toByte() // 8080
        }
        assertEquals(8080, PingTester.parseSocks5RelayPort(ipv6Assoc, ipv6Assoc.size))
    }

    @Test
    fun testManualSpeedTestListIncludesAllUsableLinksWithoutFiveItemCap() {
        val sampleNodes = (1..12).map { i ->
            VpnNode(
                remark = "Server-$i",
                protocol = "vless",
                server = "srv$i.example.com",
                port = 443 + i,
                uuid = "11111111-1111-1111-1111-111111111111",
                type = "tcp",
                security = "tls",
                panelId = if (i <= 6) "panel_a" else "panel_b",
                panelName = if (i <= 6) "PanelA" else "PanelB",
                panelPriority = if (i <= 6) 1 else 2
            )
        }
        val headerNode = VpnNode(
            remark = "⚠️ حجم باقیمانده: 20 GB",
            protocol = "vless",
            server = "127.0.0.1",
            port = 0,
            uuid = "11111111-1111-1111-1111-111111111111"
        )
        val result = com.asanvpn.app.ui.components.buildSpeedTestNodeList(listOf(headerNode) + sampleNodes)
        assertEquals(12, result.size)
        assertEquals("Server-1", result.first().remark)
        assertEquals("Server-12", result.last().remark)
    }

    @Test
    fun testSelectTop10LowLatencyNodesAndSortDescendingBySpeed() {
        val nodes = (1..15).map { i ->
            VpnNode(
                remark = "Node-$i",
                protocol = "vless",
                server = "s$i.example.com",
                port = 443 + i,
                uuid = "11111111-1111-1111-1111-111111111111",
                type = "tcp",
                security = "tls",
                latencyMs = when (i) {
                    13 -> -1L
                    14 -> 0L
                    else -> (16 - i) * 20L // Node-15 = 20ms, Node-1 = 300ms
                }
            )
        }

        val top10 = com.asanvpn.app.ui.components.selectTopLowLatencyNodesForSpeedTest(nodes, maxCount = 10)
        assertEquals(10, top10.size)
        assertEquals(listOf(20L, 80L, 100L, 120L, 140L, 160L, 180L, 200L, 220L, 240L), top10.map { it.latencyMs })

        val withSpeeds = listOf(
            top10[0].copy(downloadSpeedMBs = 2.1),
            top10[1].copy(downloadSpeedMBs = 8.4),
            top10[2].copy(downloadSpeedMBs = 4.5),
            nodes[13], // untested 0ms
            nodes[12]  // timeout -1ms
        )
        val sorted = com.asanvpn.app.ui.components.sortNodesBySpeedDescending(withSpeeds)
        assertEquals(listOf(8.4, 4.5, 2.1), sorted.take(3).map { it.downloadSpeedMBs })
        assertEquals("Node-14", sorted[3].remark)
        assertEquals("Node-13", sorted[4].remark)

        assertEquals(3_600_000L, PingTester.HOURLY_SPEED_TEST_INTERVAL_MS)
        assertEquals(10, PingTester.AUTO_SPEED_TEST_TOP_LIMIT)
        assertEquals(1.0, PingTester.HOURLY_SPEED_TEST_PAYLOAD_MB, 0.001)
    }

    @Test
    fun testPublicShareUrlHidesAdminPanelAndDeveloperUsername() {
        val defaultUrl = com.asanvpn.app.util.AppShareHelper.DEFAULT_PUBLIC_SHARE_URL
        assertTrue(defaultUrl.startsWith("https://drive.google.com/"))
        assertFalse(defaultUrl.contains("armanpier", ignoreCase = true))
        assertFalse(defaultUrl.contains("asanvpn-dashboard", ignoreCase = true))
        assertFalse(defaultUrl.contains("arvanedge", ignoreCase = true))

        // Ensure leaked panel URLs from stale/malformed payloads are rejected cleanly
        val sanitized = com.asanvpn.app.util.AppShareHelper.resolvePublicShareUrl(
            "https://asanvpn-dashboard.armanpier-oxvrx.arvanedge.ir/download",
            null
        )
        assertEquals(defaultUrl, sanitized)

        // Ensure valid non-leaking remote share URLs are accepted
        val overrideUrl = "https://drive.google.com/drive/folders/1_ewu1BnqY7ubeI52MXXjrwxGI25DnRM_"
        assertEquals(overrideUrl, com.asanvpn.app.util.AppShareHelper.resolvePublicShareUrl(overrideUrl))
    }

    @Test
    fun testPhysicalNetworkChangeAndScreenOnAndSilenceDeadlockGuards() {
        assertFalse(
            "Initial physical network attachment must not force a spurious restart",
            AsanVpnService.shouldProcessPhysicalNetworkChange(newHandle = 1001L, prevHandle = -1L, isVpnActive = true)
        )
        assertFalse(
            "Same physical network handle change event must be ignored",
            AsanVpnService.shouldProcessPhysicalNetworkChange(newHandle = 1001L, prevHandle = 1001L, isVpnActive = true)
        )
        assertFalse(
            "Inactive VPN must ignore network transitions",
            AsanVpnService.shouldProcessPhysicalNetworkChange(newHandle = 2002L, prevHandle = 1001L, isVpnActive = false)
        )
        assertTrue(
            "Switching Wi-Fi <-> Cellular handles while VPN is active must trigger recovery check",
            AsanVpnService.shouldProcessPhysicalNetworkChange(newHandle = 2002L, prevHandle = 1001L, isVpnActive = true)
        )

        val now = 500_000L
        assertFalse(
            "Recent healthy ping within 20s must not trigger redundant screen-on probe",
            AsanVpnService.shouldRunScreenOnCheck(nowMs = now, lastHealthyAtMs = now - 5_000L)
        )
        assertTrue(
            "Stale tunnel older than 20s must trigger immediate probe when screen turns on",
            AsanVpnService.shouldRunScreenOnCheck(nowMs = now, lastHealthyAtMs = now - AsanVpnService.SCREEN_ON_STALE_MS - 1L)
        )
        assertFalse(
            "Silence deadlock guard waits for sustained ping failure window",
            AsanVpnService.shouldBypassStaleTrafficSuppression(consecutivePingFails = 3, disconnectedSinceMs = now - 5_000L, nowMs = now)
        )
        assertTrue(
            "Sustained silent drop >= 24s bypasses stale packet suppression",
            AsanVpnService.shouldBypassStaleTrafficSuppression(consecutivePingFails = 3, disconnectedSinceMs = now - 25_000L, nowMs = now)
        )
    }

    @Test
    fun testUnexpectedCoreShutdownDispatchesOnlyWhenUnplanned() {
        var calls = 0
        com.asanvpn.app.service.v2ray.V2RayCoreManager.dispatchCoreShutdownEvent(isExpected = true) { calls++ }
        Thread.sleep(50)
        assertEquals("Expected stopLoop restart must not trigger unexpected recovery", 0, calls)

        val latch = java.util.concurrent.CountDownLatch(1)
        com.asanvpn.app.service.v2ray.V2RayCoreManager.dispatchCoreShutdownEvent(isExpected = false) {
            calls++
            latch.countDown()
        }
        assertTrue(latch.await(2, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals("Unexpected Go core shutdown must notify service recovery immediately", 1, calls)
    }

    @Test
    fun testManualModeFailoverRestrictsToSamePanelAndExcludesFailedNodes() {
        val nodes = listOf(
            VpnNode("vless", "P1-Cur", "1.1.1.1", 443, panelId = "panel_a", panelName = "PanelA", panelPriority = 1),
            VpnNode("vless", "P1-Alt1", "1.1.1.2", 443, panelId = "panel_a", panelName = "PanelA", panelPriority = 1),
            VpnNode("vless", "P1-Alt2", "1.1.1.3", 443, panelId = "panel_a", panelName = "PanelA", panelPriority = 1),
            VpnNode("vless", "P2-Other", "2.2.2.2", 443, panelId = "panel_b", panelName = "PanelB", panelPriority = 1)
        )

        val manualPool = PingTester.filterFailoverCandidatePool(
            allNodes = nodes,
            currentNodeRemark = "P1-Cur",
            restrictToSamePanelOnly = true,
            excludeRemarks = setOf("P1-Alt1")
        )
        assertEquals(listOf("P1-Alt2"), manualPool.map { it.remark })

        val autoPool = PingTester.filterFailoverCandidatePool(
            allNodes = nodes,
            currentNodeRemark = "P1-Cur",
            restrictToSamePanelOnly = false
        )
        assertEquals(listOf("P1-Alt1", "P1-Alt2", "P2-Other"), autoPool.map { it.remark })
    }

    @Test
    fun testShouldCommitTunnelStartRejectsStaleOrStoppingEpochs() {
        assertTrue(
            AsanVpnService.shouldCommitTunnelStart(
                expectedEpoch = 5L,
                currentEpoch = 5L,
                stoppingIntentionally = false,
                coreStarted = true
            )
        )
        assertFalse(
            "Intentional disconnect during start must never commit CONNECTED state",
            AsanVpnService.shouldCommitTunnelStart(
                expectedEpoch = 5L,
                currentEpoch = 5L,
                stoppingIntentionally = true,
                coreStarted = true
            )
        )
        assertFalse(
            "Superseded connect epoch must abort without clobbering newer tunnel",
            AsanVpnService.shouldCommitTunnelStart(
                expectedEpoch = 5L,
                currentEpoch = 6L,
                stoppingIntentionally = false,
                coreStarted = true
            )
        )
        assertFalse(
            AsanVpnService.shouldCommitTunnelStart(
                expectedEpoch = 5L,
                currentEpoch = 5L,
                stoppingIntentionally = false,
                coreStarted = false
            )
        )
        assertTrue(AsanVpnService.isTunDescriptorPath("/dev/tun"))
        assertTrue(AsanVpnService.isTunDescriptorPath("/dev/tun (deleted)"))
        assertFalse(AsanVpnService.isTunDescriptorPath("socket:[56546]"))
        assertFalse(AsanVpnService.isTunDescriptorPath(null))
    }

    @Test
    fun testBoundedCoreExecutionReturnsOnTimeoutAndTriggersRotationCallback() {
        val stuckWorker = Executors.newSingleThreadExecutor { r -> Thread(r, "test-stuck-core").apply { isDaemon = true } }
        val fastWorker = Executors.newSingleThreadExecutor { r -> Thread(r, "test-fast-core").apply { isDaemon = true } }
        val releaseBlockedCall = CountDownLatch(1)
        val rotated = AtomicBoolean(false)
        try {
            val fast = V2RayCoreManager.runBoundedWithTimeout(
                executor = fastWorker,
                timeoutMs = 500L,
                onTimeout = { rotated.set(true) }
            ) { true }
            assertEquals(true, fast)
            assertFalse(rotated.get())

            val startNs = System.nanoTime()
            val timedOut = V2RayCoreManager.runBoundedWithTimeout(
                executor = stuckWorker,
                timeoutMs = 150L,
                onTimeout = { rotated.set(true) }
            ) {
                releaseBlockedCall.await()
                true
            }
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            assertNull("Hung Go core operation must return null instead of blocking caller", timedOut)
            assertTrue("Timeout callback must fire to rotate stuck worker/controller", rotated.get())
            assertTrue("Bounded timeout must return promptly without wedging teardown (elapsed=${elapsedMs}ms)", elapsedMs < 1500L)
        } finally {
            releaseBlockedCall.countDown()
            stuckWorker.shutdownNow()
            fastWorker.shutdownNow()
        }
    }

    @Test
    fun testV2RayCoreManagerMethodsAreNeverBlockingSynchronized() {
        val startMethod = V2RayCoreManager::class.java.getDeclaredMethod(
            "startLoop",
            String::class.java,
            Int::class.javaPrimitiveType
        )
        val stopMethod = V2RayCoreManager::class.java.getDeclaredMethod("stopLoop")
        val stopBoundedMethod = V2RayCoreManager::class.java.getDeclaredMethod(
            "stopLoopBounded",
            Long::class.javaPrimitiveType
        )

        assertFalse(
            "startLoop must never use @Synchronized monitor lock that blocks disconnect",
            java.lang.reflect.Modifier.isSynchronized(startMethod.modifiers)
        )
        assertFalse(
            "stopLoop must never use @Synchronized monitor lock that deadlocks behind hung Go JNI",
            java.lang.reflect.Modifier.isSynchronized(stopMethod.modifiers)
        )
        assertFalse(
            "stopLoopBounded must never use @Synchronized monitor lock",
            java.lang.reflect.Modifier.isSynchronized(stopBoundedMethod.modifiers)
        )
    }

    @Test
    fun testServerMenuSortsMeasuredLinksFastestToLowestAfterManualSpeedTest() {
        val slow = VpnNode(
            remark = "Slow",
            protocol = "vless",
            server = "1.1.1.1",
            port = 443,
            latencyMs = 50L,
            downloadSpeedMBs = 0.8
        )
        val fastest = VpnNode(
            remark = "Fastest",
            protocol = "vless",
            server = "2.2.2.2",
            port = 443,
            latencyMs = 120L,
            downloadSpeedMBs = 6.4
        )
        val medium = VpnNode(
            remark = "Medium",
            protocol = "vless",
            server = "3.3.3.3",
            port = 443,
            latencyMs = 80L,
            downloadSpeedMBs = 3.1
        )
        val untestedFastPing = VpnNode(
            remark = "Untested",
            protocol = "vless",
            server = "4.4.4.4",
            port = 443,
            latencyMs = 40L,
            downloadSpeedMBs = null
        )

        val sorted = com.asanvpn.app.ui.components.sortNodesForServerMenu(
            nodes = listOf(slow, untestedFastPing, medium, fastest)
        )
        assertEquals(
            listOf("Fastest", "Medium", "Slow", "Untested"),
            sorted.map { it.remark }
        )

        val untestedOnly = listOf(slow.copy(downloadSpeedMBs = null), untestedFastPing)
        val untouched = com.asanvpn.app.ui.components.sortNodesForServerMenu(untestedOnly)
        assertEquals(listOf("Slow", "Untested"), untouched.map { it.remark })
    }

    @Test
    fun testExpiredScreenExplainsTrafficVsDaysAndTelegramBotPurchase() {
        val (trTitle, trBody) = com.asanvpn.app.ui.screens.resolveExpiredScreenCopy("traffic_exhausted")
        assertTrue(trTitle.contains("حجم"))
        assertTrue(trBody.contains("حجم") && trBody.contains("ربات تلگرام"))

        val (expTitle, expBody) = com.asanvpn.app.ui.screens.resolveExpiredScreenCopy("expired")
        assertTrue(expTitle.contains("زمان"))
        assertTrue(expBody.contains("روز") && expBody.contains("ربات تلگرام"))

        val (disTitle, disBody) = com.asanvpn.app.ui.screens.resolveExpiredScreenCopy("disabled")
        assertTrue(disTitle.contains("غیرفعال"))
        assertTrue(disBody.contains("ربات تلگرام"))
    }

    @Test
    fun testGeminiWarpRoutingAppliesOnlyWhenEnabledWithValidConfig() {
        val sampleNode = VpnNode(
            remark = "FRANCE",
            protocol = "vless",
            server = "95.182.87.115",
            port = 443,
            uuid = "11111111-1111-1111-1111-111111111111",
            type = "xhttp",
            security = "reality",
            pbk = "pubkey",
            sid = "sid"
        )
        val warp = com.asanvpn.app.data.models.WarpConfig(
            secretKey = "secretKey123=",
            publicKey = "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=",
            address = "172.16.0.2/32",
            endpoint = "162.159.192.1:2408",
            mtu = 1280
        )

        val standardJson = JsonParser.parseString(
            V2RayConfigBuilder.buildConfig(sampleNode, psiphonEnabled = false, psiphonSocksPort = 10810)
        ).asJsonObject
        val stdOutbounds = standardJson.getAsJsonArray("outbounds").map { it.asJsonObject.get("tag").asString }
        assertFalse("Standard mode must NOT include psiphon-gemini outbound", stdOutbounds.contains("psiphon-gemini"))
        val stdCatchAll = standardJson.getAsJsonObject("routing").getAsJsonArray("rules").last().asJsonObject
        assertEquals("proxy", stdCatchAll.get("outboundTag").asString)

        val psiphonJson = JsonParser.parseString(
            V2RayConfigBuilder.buildConfig(
                sampleNode,
                psiphonEnabled = true,
                psiphonSocksPort = 10810,
                psiphonServices = setOf(
                    com.asanvpn.app.service.v2ray.PsiphonService.GEMINI,
                    com.asanvpn.app.service.v2ray.PsiphonService.GOOGLE_ALL
                )
            )
        ).asJsonObject
        val inbounds = psiphonJson.getAsJsonArray("inbounds").associateBy { it.asJsonObject.get("tag").asString }
        val upstreamInbound = inbounds["psiphon-upstream-in"]?.asJsonObject
        assertTrue("Psiphon mode must expose dedicated psiphon-upstream-in inbound on 10811", upstreamInbound != null)
        assertEquals(10811, upstreamInbound!!.get("port").asInt)

        val outbounds = psiphonJson.getAsJsonArray("outbounds").associateBy { it.asJsonObject.get("tag").asString }
        val psiphonOutbound = outbounds["psiphon-gemini"]?.asJsonObject
        assertTrue("Psiphon mode must attach psiphon-gemini SOCKS outbound", psiphonOutbound != null)
        assertEquals("socks", psiphonOutbound!!.get("protocol").asString)
        val serverObj = psiphonOutbound.getAsJsonObject("settings").getAsJsonArray("servers").get(0).asJsonObject
        assertEquals("127.0.0.1", serverObj.get("address").asString)
        assertEquals(10810, serverObj.get("port").asInt)

        val rules = psiphonJson.getAsJsonObject("routing").getAsJsonArray("rules").map { it.asJsonObject }
        val upstreamRule = rules.firstOrNull {
            it.get("outboundTag")?.asString == "proxy" &&
                it.getAsJsonArray("inboundTag")?.any { tag -> tag.asString == "psiphon-upstream-in" } == true
        }
        assertTrue("Psiphon upstream inbound must route straight to proxy without loops or DNS hijack", upstreamRule != null)

        val dnsRule = rules.firstOrNull { it.get("outboundTag")?.asString == "dns-out" }
        val dnsInbounds = dnsRule?.getAsJsonArray("inboundTag")?.map { it.asString } ?: emptyList()
        assertEquals("Port-53 DNS hijack must only apply to tun so Psiphon port-53 tunnels work", listOf("tun"), dnsInbounds)

        val healthExemptRule = rules.firstOrNull {
            it.get("outboundTag")?.asString == "proxy" &&
                it.getAsJsonArray("domain")?.any { dom -> dom.asString == "full:cp.cloudflare.com" } == true
        }
        assertTrue("Primary health probe & captive-portal domains must bypass psiphon-gemini", healthExemptRule != null)

        val psiphonDomainRule = rules.firstOrNull {
            it.get("outboundTag")?.asString == "psiphon-gemini" && it.has("domain")
        }
        assertTrue("Psiphon mode must route Google/Gemini domains to psiphon-gemini", psiphonDomainRule != null)
        val domains = psiphonDomainRule!!.getAsJsonArray("domain").map { it.asString }
        assertTrue(domains.contains("geosite:google-gemini"))
        assertTrue(domains.contains("geosite:google"))
        assertTrue(domains.contains("domain:gemini.google.com"))
        assertTrue(domains.contains("domain:gemini.google"))
        assertTrue(domains.contains("domain:gemini.gstatic.com"))
        assertTrue(domains.contains("domain:geminiweb-pa.googleapis.com"))
        assertTrue(domains.contains("domain:proactivebackend-pa.googleapis.com"))
        assertTrue(domains.contains("domain:googleapis.com"))
        assertTrue(domains.contains("domain:goog"))
        assertTrue(domains.contains("domain:labs.google"))

        val quicBlockRule = rules.firstOrNull {
            it.get("outboundTag")?.asString == "block-ipv6" &&
                it.get("network")?.asString == "udp" &&
                it.get("port")?.asString == "443"
        }
        assertTrue("Psiphon mode must block UDP:443 QUIC for Gemini domains so Chrome Custom Tabs use TCP over SOCKS5", quicBlockRule != null)

        val psiphonIpRule = rules.firstOrNull {
            it.get("outboundTag")?.asString == "psiphon-gemini" && it.has("ip")
        }
        assertTrue("Psiphon mode must route first-party Google IP ranges to psiphon-gemini", psiphonIpRule != null)
        val ips = psiphonIpRule!!.getAsJsonArray("ip").map { it.asString }
        assertTrue(ips.contains("geoip:google"))
        assertFalse("DNS resolver 8.8.8.0/24 must not be hijacked by Google IP rule", ips.contains("8.8.8.0/24"))

        val catchAll = rules.last()
        assertEquals("General non-Gemini traffic must remain on primary proxy", "proxy", catchAll.get("outboundTag").asString)

        val dnsServers = psiphonJson.getAsJsonObject("dns").getAsJsonArray("servers")
            .mapNotNull { if (it.isJsonPrimitive) it.asString else null }
        val udpIdx = dnsServers.indexOf("1.1.1.1")
        val dohIdx = dnsServers.indexOf("https://1.1.1.1/dns-query")
        assertTrue("Standard DNS must include 1.1.1.1", udpIdx >= 0)
        assertTrue("Fast encrypted-tunnel UDP DNS 1.1.1.1 must precede DoH over XHTTP to prevent 4s DNS stalls", udpIdx < dohIdx)
    }
}
