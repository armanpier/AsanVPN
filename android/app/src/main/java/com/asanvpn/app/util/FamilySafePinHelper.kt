package com.asanvpn.app.util

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Utility for normalizing, validating, hashing, and verifying the 5-digit PIN
 * that protects the Family-Safe / adult-content filtering switch in settings.
 */
object FamilySafePinHelper {

    private val secureRandom = SecureRandom()

    /**
     * Converts Persian (`۰-۹`) and Arabic-Indic (`٠-٩`) numerals to ASCII digits (`0-9`)
     * and strips leading/trailing whitespace so numeric keyboard input always validates cleanly.
     */
    fun normalizeDigits(input: String): String {
        if (input.isEmpty()) return ""
        val sb = StringBuilder(input.length)
        for (ch in input.trim()) {
            when (ch) {
                in '۰'..'۹' -> sb.append(('0'.code + (ch.code - '۰'.code)).toChar())
                in '٠'..'٩' -> sb.append(('0'.code + (ch.code - '٠'.code)).toChar())
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * Returns true iff [pin] (after numeral normalization) consists of exactly 5 ASCII digits.
     */
    fun isValidFiveDigitPin(pin: String): Boolean {
        val normalized = normalizeDigits(pin)
        return normalized.length == 5 && normalized.all { it in '0'..'9' }
    }

    /**
     * Validates PIN creation inputs (entered twice).
     * Returns null when valid, or a localized Persian validation error message otherwise.
     */
    fun validateNewPinPair(firstPin: String, confirmPin: String): String? {
        val first = normalizeDigits(firstPin)
        val second = normalizeDigits(confirmPin)
        if (!isValidFiveDigitPin(first)) {
            return "رمز باید دقیقاً ۵ رقم عددی باشد"
        }
        if (first != second) {
            return "رمز و تکرار آن یکسان نیستند"
        }
        return null
    }

    /**
     * Generates a salted SHA-256 hash (`saltHex:hashHex`) for storing the 5-digit PIN safely.
     */
    fun hashPin(pin: String): String {
        val normalized = normalizeDigits(pin)
        require(isValidFiveDigitPin(normalized)) { "Family-safe PIN must be exactly 5 digits" }
        val salt = ByteArray(16)
        secureRandom.nextBytes(salt)
        val saltHex = salt.toHex()
        val digestHex = sha256Hex("$saltHex:$normalized:AsanSafe2026")
        return "$saltHex:$digestHex"
    }

    /**
     * Verifies [inputPin] against a stored `saltHex:hashHex` string in constant time.
     */
    fun verifyPin(inputPin: String, storedHash: String?): Boolean {
        if (storedHash.isNullOrBlank()) return false
        val parts = storedHash.split(":", limit = 2)
        if (parts.size != 2) return false
        val saltHex = parts[0]
        val expectedHashHex = parts[1]
        if (saltHex.isBlank() || expectedHashHex.isBlank()) return false

        val normalized = normalizeDigits(inputPin)
        if (!isValidFiveDigitPin(normalized)) return false

        val actualHashHex = sha256Hex("$saltHex:$normalized:AsanSafe2026")
        return MessageDigest.isEqual(
            actualHashHex.toByteArray(Charsets.UTF_8),
            expectedHashHex.toByteArray(Charsets.UTF_8)
        )
    }

    private fun sha256Hex(value: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return bytes.toHex()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
