package com.asanvpn.app

import com.asanvpn.app.data.models.VpnNode
import com.asanvpn.app.service.PingTester
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceAndGeminiFilterTest {

    private fun node(
        remark: String,
        protocol: String = "vless",
        type: String = "tcp",
        security: String = "tls",
        flow: String? = "xtls-rprx-vision",
        server: String = "us.example.com",
        port: Int = 443
    ) = VpnNode(
        remark = remark,
        protocol = protocol,
        server = server,
        port = port,
        uuid = "11111111-1111-1111-1111-111111111111",
        type = type,
        security = security,
        flow = flow
    )

    @Test
    fun testNfkcNormalizationDetectsStylizedUnicodeCountriesForGemini() {
        val turkeyFancy = node("🇹🇷 𝘛𝘶𝘳𝘬𝘦𝘺", protocol = "vless", type = "tcp", flow = "xtls-rprx-vision")
        val hongKongFancy = node("🇭🇰 𝘏𝘰𝘯𝘨 𝘒𝘰𝘯𝘨", protocol = "vless", type = "tcp", flow = "xtls-rprx-vision")
        val russiaFancy = node("🇷🇺 𝘙𝘶𝘴𝘴𝘪𝘢", protocol = "vless", type = "tcp", flow = "xtls-rprx-vision")
        val gamingTurkeyHost = node("🎮 Gaming", server = "ira.singbox.ir", port = 21001)

        assertTrue("Stylized Turkey should be Gemini restricted", PingTester.isGeminiRestrictedNode(turkeyFancy))
        assertTrue("Stylized Hong Kong should be Gemini restricted", PingTester.isGeminiRestrictedNode(hongKongFancy))
        assertTrue("Stylized Russia should be Gemini restricted", PingTester.isGeminiRestrictedNode(russiaFancy))
        assertTrue("ira.singbox.ir (Turkey exit) should be Gemini restricted", PingTester.isGeminiRestrictedNode(gamingTurkeyHost))

        val usaFancy = node("🇺🇸 𝘜𝘯𝘪𝘵𝘦𝘥 𝘚𝘵𝘢𝘵𝘦𝘴", server = "us.example.com")
        val germanyFancy = node("🇩🇪 𝘎𝘦𝘳𝘮𝘢𝘯𝘺", server = "de.example.com")
        assertFalse("Stylized USA should NOT be restricted", PingTester.isGeminiRestrictedNode(usaFancy))
        assertTrue("Stylized USA should be Gemini preferred", PingTester.isGeminiPreferredNode(usaFancy))
        assertTrue("Stylized Germany should be Gemini preferred", PingTester.isGeminiPreferredNode(germanyFancy))
    }

    @Test
    fun testVoiceCallPreferenceNeverApprovesUnverifiedXhttpBlindly() {
        val wireguardNode = node("Turkey", protocol = "wireguard", type = "udp", security = "wireguard", flow = null)
        val hysteriaNode = node("Hysteria2", protocol = "hysteria2", type = "udp", security = "tls", flow = null)
        val visionNode = node("Denmark", protocol = "vless", type = "tcp", security = "tls", flow = "xtls-rprx-vision")
        val xhttpNode = node("USA", protocol = "vless", type = "xhttp", security = "reality", flow = "")
        val knownBrokenGermany = node("Germany", protocol = "vless", type = "xhttp", security = "reality", flow = "", server = "par237.ramzshadi.ir", port = 8808)

        assertTrue("WireGuard must be preferred for Voice/Clubhouse", PingTester.isVoiceCallPreferredNode(wireguardNode))
        assertTrue("Hysteria2 must be preferred for Voice/Clubhouse", PingTester.isVoiceCallPreferredNode(hysteriaNode))
        assertTrue("VLESS TCP+Vision must be preferred for Voice/Clubhouse", PingTester.isVoiceCallPreferredNode(visionNode))
        assertFalse("Unverified XHTTP must NOT be marked preferred for Voice/Clubhouse", PingTester.isVoiceCallPreferredNode(xhttpNode))
        assertTrue("Unverified XHTTP must be flagged as unverified HTTP transport", PingTester.isVoiceCallUnverifiedHttpTransport(xhttpNode))
        assertTrue("par237.ramzshadi.ir must be strictly Voice restricted", PingTester.isVoiceCallRestrictedNode(knownBrokenGermany))
    }

    @Test
    fun testGeminiVerdictRejects403404SorryAndBlockedCountries() {
        val ok = PingTester.evaluateGeminiVerdict(
            webStatusCode = 200,
            webFinalUrl = "https://gemini.google.com/app",
            webBody = "<html><title>Google Gemini</title></html>",
            apiStatusCode = 400,
            apiBody = """{"error":{"code":400,"status":"INVALID_ARGUMENT"}}""",
            traceCountryCode = "US",
            latencyMs = 120L
        )
        assertTrue("Valid US 200 + API 400 must succeed", ok.isSuccess)

        val fail404 = PingTester.evaluateGeminiVerdict(
            webStatusCode = 404,
            webFinalUrl = "https://gemini.google.com/app",
            webBody = "<title>Error 404 (Not Found)!!1</title>",
            apiStatusCode = 404,
            apiBody = "Not Found",
            traceCountryCode = "DE",
            latencyMs = 110L
        )
        assertFalse("HTTP 404 must be rejected", fail404.isSuccess)

        val fail403 = PingTester.evaluateGeminiVerdict(
            webStatusCode = 403,
            webFinalUrl = "https://gemini.google.com/app",
            webBody = "<title>Error 403 (Forbidden)!!1</title>",
            apiStatusCode = 403,
            apiBody = "Error 403",
            traceCountryCode = "HK",
            latencyMs = 95L
        )
        assertFalse("HTTP 403 / HK must be rejected", fail403.isSuccess)

        val failSorry = PingTester.evaluateGeminiVerdict(
            webStatusCode = 200,
            webFinalUrl = "https://www.google.com/sorry/index?continue=https://gemini.google.com/app",
            webBody = "unusual traffic",
            apiStatusCode = 400,
            apiBody = "INVALID_ARGUMENT",
            traceCountryCode = "FR",
            latencyMs = 140L
        )
        assertFalse("Google /sorry/ redirect must be rejected", failSorry.isSuccess)

        val failTurkeyTrace = PingTester.evaluateGeminiVerdict(
            webStatusCode = 200,
            webFinalUrl = "https://gemini.google.com/app",
            webBody = "<title>Google Gemini</title>",
            apiStatusCode = 400,
            apiBody = "INVALID_ARGUMENT",
            traceCountryCode = "TR",
            latencyMs = 80L
        )
        assertFalse("Blocked trace country TR must be rejected even if web HTML returns 200", failTurkeyTrace.isSuccess)

        assertEquals("US", PingTester.extractCloudflareTraceCountry("fl=12f\nip=1.2.3.4\nloc=US\ntls=TLSv1.3"))
    }

    @Test
    fun testStunRequestAndSocks5ResponseParsing() {
        val txId = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)
        val req = PingTester.buildStunBindingRequest(txId)
        assertEquals(20, req.size)
        assertEquals(0x00, req[0].toInt() and 0xFF)
        assertEquals(0x01, req[1].toInt() and 0xFF)
        assertEquals(0x21, req[4].toInt() and 0xFF)
        assertEquals(0x12, req[5].toInt() and 0xFF)

        val validSocksStunResp = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, // SOCKS5 IPv4 header
            74, 125, 250.toByte(), 129.toByte(), // Server IP
            0x4B, 0x66, // Port 19302
            // STUN Binding Success Response (0x0101)
            0x01, 0x01, 0x00, 0x0C,
            0x21, 0x12, 0xA4.toByte(), 0x42
        ) + txId + byteArrayOf(0, 0, 0, 0)

        assertTrue("Valid SOCKS5 STUN response should parse true", PingTester.parseSocks5StunResponse(validSocksStunResp, validSocksStunResp.size, txId))

        val wrongTxIdResp = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 74, 125, 250.toByte(), 129.toByte(), 0x4B, 0x66,
            0x01, 0x01, 0x00, 0x00, 0x21, 0x12, 0xA4.toByte(), 0x42
        ) + ByteArray(12) { 0x55 }
        assertFalse("Mismatched STUN txId must be rejected", PingTester.parseSocks5StunResponse(wrongTxIdResp, wrongTxIdResp.size, txId))
    }

    @Test
    fun testGoogleGeoIpExtractorsAndStrictGemini1060Verdict() {
        // Real captured YouTube sw.js_data responses where Accept-Language echoes "US" in metaArr[1],
        // while true GFE IP geo sits in VisitorData protobuf ("FR" for FR IPv4, "HK" for HK/MM IPv6).
        val swPayloadFr = ")]}'\n[[\"yt.sw.adr\",null,[[[\"en\",\"US\",null,\"95.182.87.115\",null,null,null,null,null,null,null,\"\",\"\",\"CgtuMzlTZzFrZTYxWSjk8LvYBjIsCgJGUhImEiISIAsMDg8QERITFBUWFxgZGhscHR4fICEiIyQlJicoKSosIFpI\"]]]]]"
        val (frCountry, frIp) = PingTester.extractYouTubeSwGeoInfo(swPayloadFr)
        assertEquals("FR", frCountry)
        assertEquals("95.182.87.115", frIp)

        val swPayloadHk = ")]}'\n[[\"yt.sw.adr\",null,[[[\"en\",\"US\",null,\"2a13:7c00:5:5:f816:3eff:fe21:868a\",null,null,null,null,null,null,null,\"\",\"\",\"CgtPcXhSS09MNHhGVSjX8bvYBjIKCgJISxIEGgAgPkgB\"]]]]]"
        val (hkCountry, hkIp) = PingTester.extractYouTubeSwGeoInfo(swPayloadHk)
        assertEquals("HK", hkCountry)
        assertEquals("2a13:7c00:5:5:f816:3eff:fe21:868a", hkIp)

        // Ensure spoofed Accept-Language "US" without VisitorData protobuf returns null (not fake US)
        val swSpoofedOnly = ")]}'\n[[\"yt.sw.adr\",null,[[[\"en\",\"US\",null,\"1.2.3.4\",0,0,1]]]]]"
        assertEquals(null, PingTester.extractYouTubeSwGeoInfo(swSpoofedOnly).first)

        assertEquals("RU", PingTester.extractGoogleSearchDomainCountry(".google.ru\n").second)
        assertEquals("HK", PingTester.extractGoogleSearchDomainCountry(".google.com.hk").second)
        assertEquals("MM", PingTester.extractGoogleSearchDomainCountry(".google.com.mm").second)
        assertEquals("TR", PingTester.extractGoogleSearchDomainCountry(".google.com.tr").second)
        assertEquals("DE", PingTester.extractGoogleSearchDomainCountry(".google.de").second)

        val realWizBody = "<html><script>window.WIZ_global_data = {\"cfb2h\":\"boq_gemini-web-uiserver_20261201.00_p0\",\"45810605\":true};</script></html>"

        // Passes with live boq_gemini-web-uiserver + valid FR/DE GeoIP even though unrelated flag "45810605" contains "1060"
        val verifiedOk = PingTester.evaluateGeminiVerdict(
            webStatusCode = 200,
            webFinalUrl = "https://gemini.google.com/app",
            webBody = realWizBody,
            latencyMs = 140L,
            youtubeCountryCode = "FR",
            searchDomain = ".google.com",
            requireWizContext = true
        )
        assertTrue("Valid FR + boq_gemini-web-uiserver Wiz shell should succeed", verifiedOk.isSuccess)

        // Rejects Myanmar .google.com.mm even if Cloudflare trace claims DE/FR
        val mmBlocked = PingTester.evaluateGeminiVerdict(
            webStatusCode = 200,
            webFinalUrl = "https://gemini.google.com/app",
            webBody = realWizBody,
            traceCountryCode = "FR",
            latencyMs = 140L,
            youtubeCountryCode = "FR",
            searchDomain = ".google.com.mm",
            requireWizContext = true
        )
        assertFalse("Blocked .google.com.mm domain must reject", mmBlocked.isSuccess)

        // Rejects mismatch: Cloudflare/remark claims DE/US, but YouTube sw.js_data detects RU
        val mismatchBlocked = PingTester.evaluateGeminiVerdict(
            webStatusCode = 200,
            webFinalUrl = "https://gemini.google.com/app",
            webBody = realWizBody,
            traceCountryCode = "DE",
            latencyMs = 140L,
            youtubeCountryCode = "RU",
            searchDomain = ".google.de",
            requireWizContext = true
        )
        assertFalse("Blocked Google YouTube GeoIP RU must override Cloudflare trace DE", mismatchBlocked.isSuccess)

        // Rejects blocked Google searchdomaincheck (.google.com.hk)
        val searchDomainBlocked = PingTester.evaluateGeminiVerdict(
            webStatusCode = 200,
            webFinalUrl = "https://gemini.google.com/app",
            webBody = realWizBody,
            latencyMs = 140L,
            youtubeCountryCode = null,
            searchDomain = ".google.com.hk",
            requireWizContext = true
        )
        assertFalse("Blocked .google.com.hk domain must reject", searchDomainBlocked.isSuccess)

        // Rejects Error (1060) / BardErrorInfo body even on HTTP 200
        val error1060Body = PingTester.evaluateGeminiVerdict(
            webStatusCode = 200,
            webFinalUrl = "https://gemini.google.com/app",
            webBody = "<div>Something went wrong (1060) - Google Gemini isn't available in your region</div>",
            latencyMs = 150L,
            youtubeCountryCode = "US",
            searchDomain = ".google.com",
            requireWizContext = true
        )
        assertFalse("Error (1060) in body must be rejected", error1060Body.isSuccess)

        // Rejects redirect location to /sorry/
        val sorryRedirect = PingTester.evaluateGeminiVerdict(
            webStatusCode = 302,
            webFinalUrl = "https://gemini.google.com/app",
            webBody = "",
            latencyMs = 100L,
            youtubeCountryCode = "CH",
            searchDomain = ".google.ch",
            redirectLocation = "https://www.google.com/sorry/index?continue=https://gemini.google.com/app",
            requireWizContext = true
        )
        assertFalse("Redirect to /sorry/ must be rejected", sorryRedirect.isSuccess)

        // Rejects generic HTML missing Wiz context
        val missingWiz = PingTester.evaluateGeminiVerdict(
            webStatusCode = 200,
            webFinalUrl = "https://gemini.google.com/app",
            webBody = "<html><body>Sign in or generic page</body></html>",
            latencyMs = 100L,
            youtubeCountryCode = "US",
            searchDomain = ".google.com",
            requireWizContext = true
        )
        assertFalse("Generic HTML without Wiz context must be rejected", missingWiz.isSuccess)

        // Rejects missing both Google GeoIP signals when requireWizContext = true
        val missingGeoIp = PingTester.evaluateGeminiVerdict(
            webStatusCode = 200,
            webFinalUrl = "https://gemini.google.com/app",
            webBody = realWizBody,
            latencyMs = 100L,
            youtubeCountryCode = null,
            searchDomain = null,
            requireWizContext = true
        )
        assertFalse("Missing all Google GeoIP signals must be rejected", missingGeoIp.isSuccess)
    }

    @Test
    fun testUntestedEuUsNodesNeverShowVerifiedBadgeAndCacheExpires() {
        com.asanvpn.app.data.NodeMetricsCache.clearGeminiCache()
        val germanyUntested = node("🇩🇪 Germany Fast", server = "de.untested.example.com")
        assertEquals(
            "Untested Germany node must be UNVERIFIED, never VERIFIED",
            PingTester.GeminiBadgeState.UNVERIFIED,
            PingTester.resolveGeminiBadgeState(germanyUntested)
        )

        val now = System.currentTimeMillis()
        com.asanvpn.app.data.NodeMetricsCache.saveGeminiCompatibility(germanyUntested, true, 120L, testedAtMs = now)
        assertEquals(
            "Fresh live verification should return VERIFIED",
            PingTester.GeminiBadgeState.VERIFIED,
            PingTester.resolveGeminiBadgeState(germanyUntested)
        )

        // Positive cache expires after 30 minutes
        val afterTtl = now + com.asanvpn.app.data.NodeMetricsCache.GEMINI_CACHE_POSITIVE_TTL_MS + 1000L
        assertEquals(null, com.asanvpn.app.data.NodeMetricsCache.getGeminiCompatibility(germanyUntested, nowMs = afterTtl))

        // Negative cache expires after 15 minutes
        com.asanvpn.app.data.NodeMetricsCache.saveGeminiCompatibility(germanyUntested, false, -1L, testedAtMs = now)
        assertEquals(
            PingTester.GeminiBadgeState.BLOCKED,
            PingTester.resolveGeminiBadgeState(germanyUntested)
        )
        val afterNegTtl = now + com.asanvpn.app.data.NodeMetricsCache.GEMINI_CACHE_NEGATIVE_TTL_MS + 1000L
        assertEquals(null, com.asanvpn.app.data.NodeMetricsCache.getGeminiCompatibility(germanyUntested, nowMs = afterNegTtl))

        // Clear for clean test hygiene
        com.asanvpn.app.data.NodeMetricsCache.clearGeminiCache()
    }

    @Test
    fun testWarpTraceEvaluationRequiresWarpOnAndValidIp() {
        val validWarpOn = """
            fl=21f182
            h=cloudflare.com
            ip=104.28.211.192
            ts=1733165000.0
            visit_scheme=https
            colo=CDG
            loc=FR
            warp=on
        """.trimIndent()
        val okRes = PingTester.evaluateWarpTrace(validWarpOn, latencyMs = 145L)
        assertTrue("warp=on with valid IP must pass", okRes.isConnected)
        assertEquals("104.28.211.192", okRes.exitIp)
        assertEquals("FR", okRes.countryCode)

        val validWarpPlus = "ip=104.28.211.193\nloc=DE\nwarp=plus\n"
        val plusRes = PingTester.evaluateWarpTrace(validWarpPlus, latencyMs = 90L)
        assertTrue("warp=plus with valid IP must pass", plusRes.isConnected)

        val warpOff = "ip=95.182.87.115\nloc=FR\nwarp=off\n"
        val offRes = PingTester.evaluateWarpTrace(warpOff, latencyMs = 80L)
        assertFalse("warp=off must be rejected", offRes.isConnected)

        val emptyRes = PingTester.evaluateWarpTrace("", latencyMs = 50L)
        assertFalse("Empty trace body must be rejected", emptyRes.isConnected)
        assertFalse("Null trace body must be rejected", PingTester.evaluateWarpTrace(null, 50L).isConnected)
    }
}
