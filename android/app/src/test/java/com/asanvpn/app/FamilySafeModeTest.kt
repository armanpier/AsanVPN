package com.asanvpn.app

import com.asanvpn.app.data.models.VpnNode
import com.asanvpn.app.service.v2ray.V2RayConfigBuilder
import com.asanvpn.app.util.FamilySafePinHelper
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FamilySafeModeTest {

    private fun sampleNode() = VpnNode(
        remark = "Test-Node",
        protocol = "vless",
        server = "example.com",
        port = 443,
        uuid = "11111111-1111-1111-1111-111111111111",
        type = "tcp",
        security = "tls",
        flow = "xtls-rprx-vision"
    )

    @Test
    fun testFiveDigitPinValidationAndDigitNormalization() {
        assertEquals("12345", FamilySafePinHelper.normalizeDigits("۱۲۳۴۵"))
        assertEquals("90817", FamilySafePinHelper.normalizeDigits("٩٠٨١٧"))
        assertTrue(FamilySafePinHelper.isValidFiveDigitPin("12345"))
        assertTrue(FamilySafePinHelper.isValidFiveDigitPin("۱۲۳۴۵"))
        assertFalse(FamilySafePinHelper.isValidFiveDigitPin("1234"))
        assertFalse(FamilySafePinHelper.isValidFiveDigitPin("123456"))
        assertFalse(FamilySafePinHelper.isValidFiveDigitPin("12a45"))

        assertNull(FamilySafePinHelper.validateNewPinPair("۱۲۳۴۵", "12345"))
        assertNotNull(FamilySafePinHelper.validateNewPinPair("12345", "54321"))
        assertNotNull(FamilySafePinHelper.validateNewPinPair("123", "123"))
    }

    @Test
    fun testSaltedPinHashAndVerification() {
        val hash1 = FamilySafePinHelper.hashPin("58291")
        val hash2 = FamilySafePinHelper.hashPin("58291")
        assertTrue("Salted hashes must be distinct", hash1 != hash2)
        assertTrue(FamilySafePinHelper.verifyPin("58291", hash1))
        assertTrue("Persian numerals must verify cleanly", FamilySafePinHelper.verifyPin("۵۸۲۹۱", hash1))
        assertFalse(FamilySafePinHelper.verifyPin("00000", hash1))
        assertFalse(FamilySafePinHelper.verifyPin("5829", hash1))
        assertFalse(FamilySafePinHelper.verifyPin("58291", "badformat"))
    }

    @Test
    fun testConfigBuilderAppliesFamilySafeDnsAndBlockRulesOnlyWhenEnabled() {
        val standardJson = JsonParser.parseString(
            V2RayConfigBuilder.buildConfig(sampleNode(), safeRoutingEnabled = false)
        ).asJsonObject
        val standardDns = standardJson.getAsJsonObject("dns").getAsJsonArray("servers")
            .mapNotNull { if (it.isJsonPrimitive) it.asString else null }
        val standardRules = standardJson.getAsJsonObject("routing").getAsJsonArray("rules")
        assertTrue(standardDns.contains("1.1.1.1"))
        assertFalse(standardDns.contains("1.1.1.3"))
        assertFalse(standardRules.any { it.asJsonObject.get("outboundTag")?.asString == "block" })

        val safeJson = JsonParser.parseString(
            V2RayConfigBuilder.buildConfig(sampleNode(), safeRoutingEnabled = true)
        ).asJsonObject
        val safeDns = safeJson.getAsJsonObject("dns").getAsJsonArray("servers")
            .mapNotNull { if (it.isJsonPrimitive) it.asString else null }
        assertTrue(safeDns.contains("https://family.cloudflare-dns.com/dns-query"))
        assertTrue(safeDns.contains("1.1.1.3"))
        assertTrue(safeDns.contains("1.0.0.3"))
        assertFalse(safeDns.contains("1.1.1.1"))

        val safeRules = safeJson.getAsJsonObject("routing").getAsJsonArray("rules").map { it.asJsonObject }
        val blockRule = safeRules.firstOrNull { it.get("outboundTag")?.asString == "block" }
        assertNotNull("Safe routing must add a blackhole block rule", blockRule)
        val domains = blockRule!!.getAsJsonArray("domain").map { it.asString }
        assertTrue(domains.contains("geosite:category-porn"))
        assertTrue(domains.contains("domain:xxx"))
        assertTrue(domains.contains("domain:porn"))
        assertTrue(domains.contains("domain:adult"))
        assertTrue(domains.contains("domain:sex"))
    }
}
