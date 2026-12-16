package com.asanvpn.app.util

import android.util.Base64
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/**
 * Provides cryptographic request integrity signing (HMAC-SHA256)
 * to prevent unauthorized API scraping or script tampering.
 */
object SecuritySigner {

    @Volatile
    var clockOffsetSeconds: Long = 0L
        private set

    fun currentEffectiveEpochSeconds(localNowMs: Long = System.currentTimeMillis()): Long {
        return (localNowMs / 1000L) + clockOffsetSeconds
    }

    fun resetClockOffsetForTests() {
        clockOffsetSeconds = 0L
    }

    /**
     * Adjusts [clockOffsetSeconds] against authoritative server epoch time so devices
     * (such as Android TV boxes with un-synced NTP or wrong timezone) produce valid timestamps.
     */
    fun updateClockOffsetFromServerEpoch(
        serverEpochSeconds: Long?,
        localNowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val srv = serverEpochSeconds ?: return false
        if (srv < 1_700_000_000L) return false
        val localSec = localNowMs / 1000L
        val currentEffective = localSec + clockOffsetSeconds
        if (abs(srv - currentEffective) <= 30L) return false
        clockOffsetSeconds = srv - localSec
        return true
    }

    fun updateClockOffsetFromHttpDate(
        dateHeader: String?,
        localNowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val raw = dateHeader?.trim().takeIf { !it.isNullOrEmpty() } ?: return false
        val patterns = arrayOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEEE, dd-MMM-yy HH:mm:ss zzz",
            "EEE MMM d HH:mm:ss yyyy"
        )
        for (pattern in patterns) {
            try {
                val fmt = SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("GMT")
                }
                val parsedMs = fmt.parse(raw)?.time ?: continue
                return updateClockOffsetFromServerEpoch(parsedMs / 1000L, localNowMs)
            } catch (_: Exception) {
            }
        }
        return false
    }

    // XOR obfuscated shared secret: "AsanVpn_HmacSec_2026_SecureKey_9f8b2c"
    private const val OBF_SECRET = "Gyk7NAwqNAUSNzs5CT85BWhqaGwFCT85Lyg/ET8jBWM8YjhoOQ=="

    private val secretKey: ByteArray by lazy {
        try {
            val bytes = try {
                Base64.decode(OBF_SECRET, Base64.DEFAULT)
            } catch (_: Throwable) {
                try {
                    java.util.Base64.getDecoder().decode(OBF_SECRET)
                } catch (_: Throwable) {
                    null
                }
            }
            if (bytes != null) {
                val decoded = ByteArray(bytes.size)
                val k = 0x5A
                for (i in bytes.indices) {
                    decoded[i] = (bytes[i].toInt() xor k).toByte()
                }
                decoded
            } else {
                "AsanVpn_HmacSec_2026_SecureKey_9f8b2c".toByteArray(Charsets.UTF_8)
            }
        } catch (_: Throwable) {
            "AsanVpn_HmacSec_2026_SecureKey_9f8b2c".toByteArray(Charsets.UTF_8)
        }
    }

    private fun signRawPayload(payload: String): String {
        return try {
            val mac = Mac.getInstance("HmacSHA256")
            val keySpec = SecretKeySpec(secretKey, "HmacSHA256")
            mac.init(keySpec)
            val signedBytes = mac.doFinal(payload.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(signedBytes.size * 2)
            for (b in signedBytes) {
                sb.append(String.format("%02x", b))
            }
            sb.toString()
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * Generates HMAC-SHA256 signature for pin and timestamp to protect API requests.
     */
    fun generateSignature(pin: String, timestampSeconds: Long): String {
        return signRawPayload("$pin:$timestampSeconds")
    }

    /**
     * Generates HMAC-SHA256 signature for anonymous diagnostic telemetry uploads (no PIN attached).
     */
    fun generateTelemetrySignature(cohortId: String, timestampSeconds: Long): String {
        return signRawPayload("telemetry:$cohortId:$timestampSeconds")
    }
}
