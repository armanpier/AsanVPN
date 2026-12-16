package com.asanvpn.app

import com.asanvpn.app.data.models.VpnNode
import com.asanvpn.app.service.PingTester
import com.asanvpn.app.util.AppLogger
import com.asanvpn.app.util.SecuritySigner
import com.asanvpn.app.util.TelemetryReporter
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class DeadLinkDetectionAndTelemetryTest {

    @Before
    fun setUp() {
        AppLogger.clear()
    }

    private fun pasarRelayNode(proto: String = "vless") = VpnNode(
        protocol = proto,
        remark = "🇫🇷 FR | TUNNEL¹",
        server = "godresip.cdn44azadhi.ir",
        port = 2040,
        uuid = "12345678-1234-1234-1234-1234567890ab",
        type = "tcp",
        security = "reality",
        pbk = "test_public_key_value",
        panelId = "panel_pasarguard_default",
        panelName = "پاسارگاد (PasarGuard)",
        panelPriority = 1
    )

    private fun wgNode(withKeys: Boolean = true) = VpnNode(
        protocol = "wireguard",
        remark = "🇹🇷 WireGuardTurkey",
        server = "irtur.cdn44azadhi.ir",
        port = 51820,
        uuid = if (withKeys) "MP3cvKNqr4mrXK+IbrCNqbLchl1ziRORKGeSdDFA6WI=" else null,
        pbk = if (withKeys) "2tLrmLkZMG1cjCI0eANKtWzeyrdVwB+NZ38AREO4nw8=" else null,
        type = "wireguard",
        security = "wireguard",
        panelId = "panel_pasarguard_default",
        panelName = "پاسارگاد (PasarGuard)",
        panelPriority = 1
    )

    @Test
    fun deadRelayWithOpenTcpMustNeverReturnFakeDelayWhenDisconnected() = runBlocking {
        val node = pasarRelayNode()
        val (delay, stage) = PingTester.evaluateNodeDelayProbe(
            node = node,
            networkAvailable = true,
            isTunnelRunning = false,
            tcpCheck = { _, _, _ -> 24L }, // domestic relay TCP port open!
            connectedProbe = { _, _ -> fail("Must not call connected probe when disconnected"); -1L },
            disconnectedProbe = { _, _ -> -1L to PingTester.ProbeFailureStage.PROXY_HTTP_FAILED } // upstream quota out!
        )
        assertEquals(-1L, delay)
        assertEquals(PingTester.ProbeFailureStage.PROXY_HTTP_FAILED, stage)
    }

    @Test
    fun deadRelayWithOpenTcpMustNeverReturnFakeDelayWhenTunnelRunning() = runBlocking {
        val node = pasarRelayNode()
        var tcpCalled = false
        var connectedProbeCalled = false
        val (delay, stage) = PingTester.evaluateNodeDelayProbe(
            node = node,
            networkAvailable = true,
            isTunnelRunning = true,
            tcpCheck = { _, _, _ -> tcpCalled = true; 22L },
            connectedProbe = { _, _ -> connectedProbeCalled = true; -1L },
            disconnectedProbe = { _, _ -> fail("Must not call disconnected probe when running"); -1L to null }
        )
        assertTrue(tcpCalled)
        assertTrue(connectedProbeCalled)
        assertEquals(-1L, delay)
        assertEquals(PingTester.ProbeFailureStage.CONNECTED_PROXY_FAILED, stage)
    }

    @Test
    fun healthyProxyThroughConnectedCoreReturnsRealHttpDelay() = runBlocking {
        val node = pasarRelayNode()
        val (delay, stage) = PingTester.evaluateNodeDelayProbe(
            node = node,
            networkAvailable = true,
            isTunnelRunning = true,
            tcpCheck = { _, _, _ -> 25L },
            connectedProbe = { _, _ -> 148L },
            disconnectedProbe = { _, _ -> -1L to null }
        )
        assertEquals(148L, delay)
        assertNull(stage)
    }

    @Test
    fun closedTcpFailsFastWithoutCallingProxyProbe() = runBlocking {
        val node = pasarRelayNode()
        val (delay, stage) = PingTester.evaluateNodeDelayProbe(
            node = node,
            networkAvailable = true,
            isTunnelRunning = false,
            tcpCheck = { _, _, _ -> -1L },
            connectedProbe = { _, _ -> fail("Should fail fast on TCP_UNREACHABLE"); -1L },
            disconnectedProbe = { _, _ -> fail("Should fail fast on TCP_UNREACHABLE"); -1L to null }
        )
        assertEquals(-1L, delay)
        assertEquals(PingTester.ProbeFailureStage.TCP_UNREACHABLE, stage)
    }

    @Test
    fun wireguardSkipsTcpPrecheckAndFailsMissingOrDead() = runBlocking {
        val (badDelay, badStage) = PingTester.evaluateNodeDelayProbe(
            node = wgNode(withKeys = false),
            networkAvailable = true,
            isTunnelRunning = false,
            tcpCheck = { _, _, _ -> fail("WireGuard must not probe TCP"); -1L },
            connectedProbe = { _, _ -> -1L },
            disconnectedProbe = { _, _ -> -1L to null }
        )
        assertEquals(-1L, badDelay)
        assertEquals(PingTester.ProbeFailureStage.MISSING_CREDENTIALS, badStage)

        val (okDelay, okStage) = PingTester.evaluateNodeDelayProbe(
            node = wgNode(withKeys = true),
            networkAvailable = true,
            isTunnelRunning = false,
            tcpCheck = { _, _, _ -> fail("WireGuard UDP must not use TCP precheck"); -1L },
            connectedProbe = { _, _ -> -1L },
            disconnectedProbe = { _, _ -> 195L to null }
        )
        assertEquals(195L, okDelay)
        assertNull(okStage)
    }

    @Test
    fun telemetrySanitizerRedactsAllPiiAndSecrets() {
        val raw = "[14:22:05] [ADMIN] Failed vless://12345678-1234-1234-1234-1234567890ab@85.202.207.115:443?pbk=SecretPubKey&sid=6a#Node for user RezaAhmadi PIN 2089538804 sub=https://irsub.trafficfast.ir:9090/sub/abc123token and secretKey=MYKEY"
        val clean = AppLogger.sanitizeForTelemetry(raw, redactedDisplayName = "RezaAhmadi")

        assertFalse(clean.contains("vless://"))
        assertFalse(clean.contains("12345678-1234-1234-1234-1234567890ab"))
        assertFalse(clean.contains("85.202.207.115"))
        assertFalse(clean.contains("2089538804"))
        assertFalse(clean.contains("RezaAhmadi"))
        assertFalse(clean.contains("irsub.trafficfast.ir"))
        assertFalse(clean.contains("abc123token"))
        assertFalse(clean.contains("MYKEY"))
        assertTrue(clean.contains("[14:22:05]"))
    }

    @Test
    fun telemetryPayloadAndSamplingWorkWithoutPinOrIpLeakage() {
        val n1 = pasarRelayNode().copy(remark = "FR TUNNEL 1", server = "10.20.30.40", port = 2040)
        val n2 = pasarRelayNode().copy(remark = "DE TUNNEL 2", server = "10.20.30.41", port = 2041)
        val n3 = VpnNode(
            protocol = "vless",
            remark = "Fast 3X-UI",
            server = "85.202.207.115",
            port = 443,
            panelId = "panel_3xui_default",
            panelName = "سرور ۳X-UI اصلی",
            panelPriority = 1
        )
        AppLogger.recordProbeOutcome(n1, -1L, PingTester.ProbeFailureStage.PROXY_HTTP_FAILED.code)
        AppLogger.recordProbeOutcome(n2, -1L, PingTester.ProbeFailureStage.PROXY_HTTP_FAILED.code)
        AppLogger.recordProbeOutcome(n3, 132L, null)
        AppLogger.logAdmin("User 2089538804 failed connecting to 10.20.30.40")

        val records = AppLogger.getRecentProbeRecords()
        val summaries = TelemetryReporter.buildPanelSummaries(records)
        assertTrue(TelemetryReporter.hasPanelOutage(summaries))

        val cohortId = TelemetryReporter.computeCohortId("android-device-987654")
        assertEquals(12, cohortId.length)
        assertFalse(cohortId.contains("android-device"))

        val ts = 1796634000L
        val payloadJson = TelemetryReporter.buildPayloadJson(
            cohortId = cohortId,
            eventType = "panel_all_failed",
            appVersion = "1.4.2",
            versionCode = 108,
            edition = "mobile",
            androidSdk = 34,
            abi = "arm64-v8a",
            networkType = "wifi",
            tier = "normal",
            autoServer = true,
            geminiOpt = true,
            voiceOpt = false,
            psiphonOpt = false,
            probeRecords = records,
            recentLogs = AppLogger.getSanitizedTelemetryLogs(10),
            timestampSec = ts
        )

        assertFalse(payloadJson.contains("10.20.30.40"))
        assertFalse(payloadJson.contains("85.202.207.115"))
        assertFalse(payloadJson.contains("2089538804"))
        assertFalse(payloadJson.contains("12345678-1234-1234-1234-1234567890ab"))

        val obj = JsonParser.parseString(payloadJson).asJsonObject
        assertEquals(SecuritySigner.generateTelemetrySignature(cohortId, ts), obj.get("sig").asString)
        assertEquals(2, obj.getAsJsonArray("panel_summary").size())
        assertEquals(2, obj.getAsJsonArray("failed_nodes").size())

        // Disabled / zero sample rate disables sending even on critical outage
        assertFalse(
            TelemetryReporter.shouldSendTelemetry(
                enabled = false, samplePercent = 25, minIntervalSec = 1800,
                lastSentAtMs = 0L, nowMs = 1_000_000L, cohortId = cohortId,
                eventType = "panel_all_failed", hasPanelOutageSignal = true
            )
        )
        assertTrue(
            TelemetryReporter.shouldSendTelemetry(
                enabled = true, samplePercent = 25, minIntervalSec = 1800,
                lastSentAtMs = 0L, nowMs = 1_000_000L, cohortId = cohortId,
                eventType = "panel_all_failed", hasPanelOutageSignal = true
            )
        )
        // Respects cooldown right after sending
        assertFalse(
            TelemetryReporter.shouldSendTelemetry(
                enabled = true, samplePercent = 25, minIntervalSec = 1800,
                lastSentAtMs = 990_000L, nowMs = 1_000_000L, cohortId = cohortId,
                eventType = "panel_all_failed", hasPanelOutageSignal = true
            )
        )
    }
}
