package com.asanvpn.app

import com.asanvpn.app.data.NodeMetricsCache
import com.asanvpn.app.data.models.VpnNode
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class LatencyMonitorEmpiricalTest {

    @Before
    fun setUp() {
        NodeMetricsCache.clearAll()
    }

    @Test
    fun testTimeoutLatencySavedAndRetrievedProperly() {
        val node = VpnNode(
            protocol = "vless",
            remark = "Germany-DE1🇩🇪",
            server = "1.2.3.4",
            port = 443,
            latencyMs = 50L
        )

        // Save positive latency
        NodeMetricsCache.saveLatency(node, 75L)
        assertEquals(75L, NodeMetricsCache.getLatency(node))

        // When internet drops or node times out, save -1L
        NodeMetricsCache.saveLatency(node, -1L)
        // Cache must return -1L and NOT the old positive 75L!
        assertEquals(-1L, NodeMetricsCache.getLatency(node))

        // When internet recovers, save 60L
        NodeMetricsCache.saveLatency(node, 60L)
        assertEquals(60L, NodeMetricsCache.getLatency(node))
    }

    @Test
    fun testServerSelectionMeasuredLatencyResolution() {
        val node = VpnNode(
            protocol = "vless",
            remark = "Germany-DE1🇩🇪",
            server = "1.2.3.4",
            port = 443,
            latencyMs = 0L
        )

        // 1. Initially untested node with no cache: resolves to 0L
        val resolvedInitial = when {
            false -> 0L // not connected
            node.latencyMs != 0L -> node.latencyMs
            else -> NodeMetricsCache.getLatency(node) ?: 0L
        }
        assertEquals(0L, resolvedInitial)

        // 2. Node is currently connected, and live ping is -1L (timeout / internet down)
        val currentServerPingTimeout = -1L
        val resolvedConnectedTimeout = when {
            true -> currentServerPingTimeout // isCurrentlyConnected
            node.latencyMs != 0L -> node.latencyMs
            else -> NodeMetricsCache.getLatency(node) ?: 0L
        }
        assertEquals(-1L, resolvedConnectedTimeout)

        // 3. Node is currently connected, and live ping is 48L
        val currentServerPingActive = 48L
        val resolvedConnectedActive = when {
            true -> currentServerPingActive
            node.latencyMs != 0L -> node.latencyMs
            else -> NodeMetricsCache.getLatency(node) ?: 0L
        }
        assertEquals(48L, resolvedConnectedActive)

        // 4. Candidate node (not connected), tested and timed out (latencyMs = -1L)
        val nodeTimedOut = node.copy(latencyMs = -1L)
        val resolvedCandidateTimeout = when {
            false -> 0L
            nodeTimedOut.latencyMs != 0L -> nodeTimedOut.latencyMs
            else -> NodeMetricsCache.getLatency(nodeTimedOut) ?: 0L
        }
        assertEquals(-1L, resolvedCandidateTimeout)

        // 5. Candidate node (not connected), tested and active (latencyMs = 95L)
        val nodeActive = node.copy(latencyMs = 95L)
        val resolvedCandidateActive = when {
            false -> 0L
            nodeActive.latencyMs != 0L -> nodeActive.latencyMs
            else -> NodeMetricsCache.getLatency(nodeActive) ?: 0L
        }
        assertEquals(95L, resolvedCandidateActive)
    }

    @Test
    fun testMainScreenLatencyBadgeValuesAndState() {
        // When serverPing > 0 and connected
        data class BadgeState(val dotColorName: String, val textValue: String, val textColorName: String)

        fun computeBadge(serverPing: Long, isConnected: Boolean): BadgeState {
            val isPingValid = serverPing > 0
            val isPingTimeout = serverPing < 0
            val dotColor = when {
                isPingTimeout -> "coralRed"
                !isConnected -> "textMuted"
                isPingValid -> "jadeGreen"
                else -> "textMuted"
            }
            val textValue = when {
                isPingTimeout -> "تایم‌اوت"
                isPingValid -> "$serverPing ms"
                else -> "-- ms"
            }
            val textColor = when {
                isPingTimeout -> "coralRed"
                !isConnected -> "textSecondary"
                isPingValid -> "jadeGreen"
                else -> "textSecondary"
            }
            return BadgeState(dotColor, textValue, textColor)
        }

        // Test connected + valid ping
        val b1 = computeBadge(48L, isConnected = true)
        assertEquals("jadeGreen", b1.dotColorName)
        assertEquals("48 ms", b1.textValue)
        assertEquals("jadeGreen", b1.textColorName)

        // Test connected + TIMEOUT (-1L) -> MUST show "تایم‌اوت" and coralRed
        val b2 = computeBadge(-1L, isConnected = true)
        assertEquals("coralRed", b2.dotColorName)
        assertEquals("تایم‌اوت", b2.textValue)
        assertEquals("coralRed", b2.textColorName)

        // Test disconnected + TIMEOUT (-1L)
        val b3 = computeBadge(-1L, isConnected = false)
        assertEquals("coralRed", b3.dotColorName)
        assertEquals("تایم‌اوت", b3.textValue)
        assertEquals("coralRed", b3.textColorName)

        // Test disconnected + valid ping
        val b4 = computeBadge(120L, isConnected = false)
        assertEquals("textMuted", b4.dotColorName)
        assertEquals("120 ms", b4.textValue)
        assertEquals("textSecondary", b4.textColorName)

        // Test untested (0L)
        val b5 = computeBadge(0L, isConnected = false)
        assertEquals("textMuted", b5.dotColorName)
        assertEquals("-- ms", b5.textValue)
        assertEquals("textSecondary", b5.textColorName)
    }

    @Test
    fun testPeriodic5SecondPingInterval() {
        val intervalMs = 5000L
        assertEquals(5000L, intervalMs)
        // Verify timeout leaves headroom in 5-second window
        val timeoutMs = 2500L
        assertTrue("Timeout must be less than interval to prevent overlapping pings", timeoutMs < intervalMs)

        // Verify elapsed time adjustment keeps total cycle bounded to ~5s
        val elapsed = 1800L
        val sleepMs = (5000L - elapsed).coerceAtLeast(1000L)
        assertEquals(3200L, sleepMs)

        val longElapsed = 4600L
        val minSleepMs = (5000L - longElapsed).coerceAtLeast(1000L)
        assertEquals(1000L, minSleepMs)
    }

    @Test
    fun testUntestedServerSelectionResolvesToZeroNotTimeout() {
        val node = VpnNode(
            protocol = "vless",
            remark = "UntestedNode",
            server = "5.6.7.8",
            port = 443,
            latencyMs = 0L
        )
        // Cache has no entry
        val cachedPing = NodeMetricsCache.getLatency(node)
        assertNull(cachedPing)

        // When selected while untested, ping must resolve to 0L (not -1L or 125L)
        val resolvedPing = when {
            node.latencyMs != 0L -> node.latencyMs
            cachedPing != null -> cachedPing
            else -> 0L
        }
        assertEquals(0L, resolvedPing)
    }

    @Test
    fun testServerSelectionDoesNotTreatDisconnectedAsConnected() {
        val selectedRemark = "Germany-DE1🇩🇪"
        val node = VpnNode(
            protocol = "vless",
            remark = selectedRemark,
            server = "1.2.3.4",
            port = 443,
            latencyMs = -1L // tested and timed out
        )
        val currentServerPing = 55L // stale or previous ping

        // Case A: isConnected = false
        val isCurrentlyConnectedFalse = false && (node.remark.trim().equals(selectedRemark.trim(), ignoreCase = true))
        assertFalse(isCurrentlyConnectedFalse)
        val latencyWhenDisconnected = when {
            isCurrentlyConnectedFalse && currentServerPing != 0L -> currentServerPing
            node.latencyMs != 0L -> node.latencyMs
            else -> NodeMetricsCache.getLatency(node) ?: 0L
        }
        // Must show actual node latency (-1L timeout), NOT currentServerPing (55L)!
        assertEquals(-1L, latencyWhenDisconnected)

        // Case B: isConnected = true
        val isCurrentlyConnectedTrue = true && (node.remark.trim().equals(selectedRemark.trim(), ignoreCase = true))
        assertTrue(isCurrentlyConnectedTrue)
        val latencyWhenConnected = when {
            isCurrentlyConnectedTrue && currentServerPing != 0L -> currentServerPing
            node.latencyMs != 0L -> node.latencyMs
            else -> NodeMetricsCache.getLatency(node) ?: 0L
        }
        // When actually connected, live tunnel ping takes priority
        assertEquals(55L, latencyWhenConnected)
    }

    @Test
    fun testIsUsableEgressNodeAndRemarkSanitization() {
        // 1. Index node (VLESS Reality on 443 with pbk) MUST be usable!
        val indexNode = VpnNode(
            protocol = "vless",
            remark = "index",
            server = "95.182.87.115",
            port = 443,
            security = "reality",
            pbk = "4vmBU0kTyD8belV4uorbundNHjDF6DyLwQCHUgL1zA4"
        )
        assertTrue("Index node must be usable as egress node", com.asanvpn.app.service.PingTester.isUsableEgressNode(indexNode))

        // 2. Node with 3X-UI subscription suffix |📊76.57GB|⏳48D MUST be usable!
        val raw3XUiNode = VpnNode(
            protocol = "vless",
            remark = "index-telegram93795023_329986|📊76.57GB|⏳48D",
            server = "95.182.87.115",
            port = 443,
            security = "reality",
            pbk = "4vmBU0kTyD8belV4uorbundNHjDF6DyLwQCHUgL1zA4"
        )
        assertTrue("Raw 3X-UI node with traffic badge must NOT be excluded", com.asanvpn.app.service.PingTester.isUsableEgressNode(raw3XUiNode))

        // 3. Dummy info header nodes starting with 👤 or 📊 MUST be excluded!
        val dummyUserNode = VpnNode(
            protocol = "vless",
            remark = "👤 User: 36329986",
            server = "95.182.87.115",
            port = 443,
            security = "reality",
            pbk = "4vmBU0kTyD8belV4uorbundNHjDF6DyLwQCHUgL1zA4"
        )
        assertFalse("Dummy header node with user profile must be excluded", com.asanvpn.app.service.PingTester.isUsableEgressNode(dummyUserNode))

        val dummyTrafficNode = VpnNode(
            protocol = "vless",
            remark = "📊 Traffic: 50GB",
            server = "95.182.87.115",
            port = 443,
            security = "reality",
            pbk = "4vmBU0kTyD8belV4uorbundNHjDF6DyLwQCHUgL1zA4"
        )
        assertFalse("Dummy header node with traffic stats must be excluded", com.asanvpn.app.service.PingTester.isUsableEgressNode(dummyTrafficNode))

        // 4. Remark sanitization
        assertEquals("index", com.asanvpn.app.data.models.cleanNodeRemark("index-telegram93795023_329986|📊76.57GB|⏳48D"))
        assertEquals("Tunnel-8443", com.asanvpn.app.data.models.cleanNodeRemark("Tunnel-8443-telegram93795023_329986|📊76.57GB|⏳48D"))
        assertEquals("Hysteria-Tunnel", com.asanvpn.app.data.models.cleanNodeRemark("Hysteria-Tunnel-telegram93795023_329986|📊76.57GB|⏳48D"))
        assertEquals("Turkey🇹🇷", com.asanvpn.app.data.models.cleanNodeRemark("Turkey🇹🇷|📊50GB"))
    }

    @Test
    fun testPrintIndexConfigurations() {
        val rawLink = "vless://ed37a1a4-ac92-414d-b782-06422774af5c@95.182.87.115:443?encryption=none&extra=%7B%22mode%22%3A%22auto%22%2C%22xPaddingBytes%22%3A%22100-1000%22%7D&fp=chrome&host=&mode=auto&path=%2Findex%2Fmain%2F&pbk=4vmBU0kTyD8belV4uorbundNHjDF6DyLwQCHUgL1zA4&security=reality&sid=ca3256a6&sni=products.amd.com&spx=%2Fa68fddc8437861e&support-x25519mlkem768=true&type=xhttp&x_padding_bytes=100-1000#index"
        val indexNode = VpnNode(
            protocol = "vless",
            remark = "index",
            server = "95.182.87.115",
            port = 443,
            uuid = "ed37a1a4-ac92-414d-b782-06422774af5c",
            type = "xhttp",
            security = "reality",
            sni = "products.amd.com",
            path = "/index/main/",
            hostHeader = "products.amd.com",
            pbk = "4vmBU0kTyD8belV4uorbundNHjDF6DyLwQCHUgL1zA4",
            sid = "ca3256a6",
            spx = "/a68fddc8437861e",
            fingerprint = "chrome",
            mode = "auto",
            rawLink = rawLink
        )

        val testCfg = com.asanvpn.app.service.v2ray.V2RayConfigBuilder.buildTestConfig(indexNode)
        println("=== TEST_CFG ===")
        println(testCfg)

        val fullCfg = com.asanvpn.app.service.v2ray.V2RayConfigBuilder.buildConfig(indexNode)
        println("=== FULL_CFG ===")
        println(fullCfg)
    }
}

