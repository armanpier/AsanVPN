package com.asanvpn.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class SecuritySignerTest {

    @Test
    fun testGenerateSignatureMatchesStandardHmacSha256() {
        val pin = "36329986"
        val timestamp = 1795458000L
        val sig = SecuritySigner.generateSignature(pin, timestamp)

        assertTrue("Signature should not be blank", sig.isNotBlank())
        assertEquals("HMAC-SHA256 hex string should be 64 characters", 64, sig.length)

        // Validate against reference computation with known key
        val expectedKey = "AsanVpn_HmacSec_2026_SecureKey_9f8b2c"
        val payload = "$pin:$timestamp"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(expectedKey.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val expectedHex = mac.doFinal(payload.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

        assertEquals("Generated signature must match expected HMAC-SHA256", expectedHex, sig)
    }

    @Test
    fun testSignatureDiffersForDifferentPinsOrTimestamps() {
        val sig1 = SecuritySigner.generateSignature("11111111", 1000L)
        val sig2 = SecuritySigner.generateSignature("22222222", 1000L)
        val sig3 = SecuritySigner.generateSignature("11111111", 2000L)

        assertFalse("Different pins must produce different signatures", sig1 == sig2)
        assertFalse("Different timestamps must produce different signatures", sig1 == sig3)
    }
}
