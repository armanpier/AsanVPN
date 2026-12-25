package com.asanvpn.app.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Base64
import com.asanvpn.app.util.FamilySafePinHelper
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class PreferencesManager(context: Context) {
    private val appContext: Context = runCatching { context.applicationContext ?: context }.getOrDefault(context)
    private val prefs: SharedPreferences = context.getSharedPreferences("asan_vpn_prefs", Context.MODE_PRIVATE)
    private val defaultIsTv: Boolean by lazy {
        com.asanvpn.app.BuildConfig.IS_TV_EDITION ||
            runCatching { com.asanvpn.app.ui.theme.isTvDevice(appContext) }.getOrDefault(false)
    }

    init {
        if (!prefs.getBoolean(KEY_TOGGLE_SPLIT_MIGRATED, false)) {
            val editor = prefs.edit()
            if (prefs.contains(KEY_PSIPHON_ENABLED) || prefs.contains(KEY_GEMINI_OPTIMIZATION_ENABLED)) {
                editor.putBoolean(KEY_GEMINI_OPTIMIZATION_ENABLED, true)
                val storedServices = prefs.getStringSet(KEY_PSIPHON_SERVICES, null)
                val hasCustomNonGeminiPsiphon = storedServices != null &&
                    storedServices.any { it != com.asanvpn.app.service.v2ray.PsiphonService.GEMINI.id }
                val wasPsiphonOn = prefs.getBoolean(KEY_PSIPHON_ENABLED, false)
                editor.putBoolean(KEY_PSIPHON_ENABLED, wasPsiphonOn && hasCustomNonGeminiPsiphon)
            }
            editor.putBoolean(KEY_TOGGLE_SPLIT_MIGRATED, true)
            editor.apply()
        }
        if (!prefs.getBoolean(KEY_DEFAULTS_V146_MIGRATED, false)) {
            val editor = prefs.edit()
            editor.putBoolean(KEY_SPEED_OPTIMIZATION_ENABLED, true)
            if (defaultIsTv) {
                editor.putBoolean(KEY_ECONOMY_MODE, true)
                editor.putBoolean("is_auto_server_mode", true)
                editor.putBoolean(KEY_PSIPHON_ENABLED, false)
            } else if (!isUnlimitedTier &&
                prefs.getBoolean(KEY_GEMINI_OPTIMIZATION_ENABLED, true) &&
                prefs.getBoolean(KEY_PSIPHON_ENABLED, false)
            ) {
                // Only one auxiliary outbound (GoGuard Gemini vs Psiphon) can be active at a time
                editor.putBoolean(KEY_PSIPHON_ENABLED, false)
            }
            editor.putBoolean(KEY_DEFAULTS_V146_MIGRATED, true)
            editor.apply()
        }
    }

    // Hardware-bound deterministic AES key (stable across OS OTA fingerprint updates)
    private val aesKey: SecretKeySpec by lazy {
        val seed = "${context.packageName}:${Build.MODEL ?: "Asan"}:${Build.DEVICE ?: "Vpn"}:AsanVpnSecureKey2026"
        val sha = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
        SecretKeySpec(sha, "AES")
    }

    private val legacyFingerprintAesKey: SecretKeySpec by lazy {
        val seed = "${context.packageName}:${Build.FINGERPRINT ?: "AsanVpn"}:AsanVpnSecureKey2026"
        val sha = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
        SecretKeySpec(sha, "AES")
    }

    private val ivSpec by lazy {
        val ivSeed = "AsanVpnInitV2026".toByteArray(Charsets.UTF_8)
        IvParameterSpec(ivSeed)
    }

    private fun encrypt(plainText: String?): String? {
        if (plainText.isNullOrEmpty()) return null
        return try {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.ENCRYPT_MODE, aesKey, ivSpec)
            val encryptedBytes = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
            "ENC:" + Base64.encodeToString(encryptedBytes, Base64.NO_WRAP)
        } catch (e: Exception) {
            plainText
        }
    }

    private fun decrypt(cipherText: String?): String? {
        if (cipherText.isNullOrEmpty()) return null
        if (!cipherText.startsWith("ENC:")) return cipherText // backwards compatibility for existing plaintext
        val rawBase64 = cipherText.removePrefix("ENC:")
        val decoded = runCatching { Base64.decode(rawBase64, Base64.NO_WRAP) }.getOrNull() ?: return null
        for (candidateKey in listOf(aesKey, legacyFingerprintAesKey)) {
            val result = try {
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, candidateKey, ivSpec)
                String(cipher.doFinal(decoded), Charsets.UTF_8)
            } catch (_: Exception) {
                null
            }
            if (result != null) return result
        }
        return null
    }

    companion object {
        private const val KEY_PIN = "saved_pin"
        private const val KEY_USER_NAME = "saved_user_name"
        private const val KEY_DAYS_LEFT = "saved_days_left"
        private const val KEY_SUPPORT_PHONE = "saved_support_phone"
        private const val KEY_SUPPORT_TG = "saved_support_tg"
        private const val KEY_IS_CONNECTED = "saved_is_connected"
        private const val KEY_IS_ADMIN = "saved_is_admin"
        private const val KEY_SERVER_REMARK = "saved_server_remark"
        private const val KEY_SERVER_PING = "saved_server_ping"
        private const val KEY_V2RAY_CONFIG = "saved_v2ray_config"
        private const val KEY_FAILED_ATTEMPTS = "failed_pin_attempts"
        private const val KEY_LOCKOUT_UNTIL = "lockout_until_timestamp"
        private const val KEY_TRAFFIC_REMAINING = "saved_traffic_remaining_bytes"
        private const val KEY_TRAFFIC_TOTAL = "saved_traffic_total_bytes"
        private const val KEY_LAST_GEO_RULES_CHECK = "last_geo_rules_check_timestamp"
        private const val KEY_APP_FILTER_ENABLED = "app_filter_enabled"
        private const val KEY_APP_FILTER_WHITELIST = "app_filter_whitelist"
        private const val KEY_SPEED_OPTIMIZATION_ENABLED = "speed_optimization_enabled"
        private const val KEY_GEMINI_OPTIMIZATION_ENABLED = "gemini_optimization_enabled"
        private const val KEY_WARP_ENABLED = "warp_enabled"
        private const val KEY_PSIPHON_ENABLED = "psiphon_enabled"
        private const val KEY_PSIPHON_SERVICES = "psiphon_selected_services"
        private const val KEY_VOICE_CALL_OPTIMIZATION_ENABLED = "voice_call_optimization_enabled"
        private const val KEY_FAMILY_SAFE_ENABLED = "family_safe_enabled"
        private const val KEY_WARP_CONFIG_JSON = "saved_warp_config_json"
        private const val KEY_FAMILY_SAFE_PIN_HASH = "family_safe_pin_hash"
        private const val KEY_NODE_METRICS_CACHE = "node_metrics_cache"
        private const val KEY_LAST_HOURLY_SPEED_TEST_AT = "last_hourly_speed_test_at"
        private const val KEY_CACHED_SHARE_URL = "cached_public_share_url"
        private const val KEY_PENDING_REVOKED_STATUS = "pending_revoked_status"
        private const val KEY_PENDING_REVOKED_MESSAGE = "pending_revoked_message"
        private const val KEY_CACHED_GEMINI_GUARD_NODES = "cached_gemini_guard_nodes_json"
        private const val KEY_LAST_WORKING_GUARD_PORT = "last_working_guard_port"
        private const val KEY_SUBSCRIPTION_TIER = "saved_subscription_tier"
        private const val KEY_TOGGLE_SPLIT_MIGRATED = "gemini_psiphon_split_v105_migrated"
        private const val KEY_TELEMETRY_ENABLED = "telemetry_enabled"
        private const val KEY_TELEMETRY_SAMPLE_PERCENT = "telemetry_sample_percent"
        private const val KEY_TELEMETRY_MIN_INTERVAL_SEC = "telemetry_min_interval_sec"
        private const val KEY_LAST_TELEMETRY_SENT_AT = "last_telemetry_sent_at_ms"
        private const val KEY_AETHER_ENABLED = "aether_masque_enabled"
        private const val KEY_AETHER_H2_FALLBACK = "aether_h2_fallback_enabled"
        private const val KEY_AETHER_H2_FALLBACK_AT = "aether_h2_fallback_at_ms"
        private const val KEY_AUTO_CONNECT_ON_BOOT = "auto_connect_on_boot_enabled"
        private const val KEY_TRANSITION_KILL_SWITCH = "transition_kill_switch_enabled"
        private const val KEY_TLS_FRAGMENT_FALLBACK = "tls_fragment_fallback_enabled"
        private const val KEY_ECONOMY_MODE = "economy_mode_enabled"
        private const val KEY_DEFAULTS_V146_MIGRATED = "defaults_v146_migrated"
        private const val KEY_SEEN_NOTIFICATION_IDS = "seen_broadcast_notification_ids"
        private const val KEY_LAST_NOTIF_CHECK_AT = "last_broadcast_notification_check_at_ms"
        private const val KEY_NOTIF_PERMISSION_ASKED = "notification_permission_asked_once"
        private const val KEY_LAST_SEEN_PANELS_VERSION = "last_seen_panels_version"
        private const val MAX_SEEN_NOTIFICATION_IDS = 100

        fun defaultRevocationMessage(status: String): String = when (status) {
            "disabled" -> "اشتراک شما توسط مدیر غیرفعال شده است. برای خرید اشتراک جدید به ربات تلگرام مراجعه کنید."
            "expired" -> "مدت زمان (روزهای) اشتراک شما به پایان رسیده و اشتراک غیرفعال شده است. لطفاً برای خرید یا تمدید از ربات تلگرام اقدام کنید."
            "device_locked" -> "ظرفیت دستگاه‌های مجاز برای این اشتراک تکمیل شده است یا دستگاه شما حذف شده است."
            "traffic_exhausted" -> "حجم اینترنت اشتراک شما به پایان رسیده و اشتراک غیرفعال شده است. لطفاً برای خرید حجم یا اشتراک جدید به ربات تلگرام مراجعه کنید."
            else -> "کد اشتراک شما نامعتبر یا توسط مدیر حذف شده است."
        }
    }

    var trafficTotalBytes: Long
        get() = prefs.getLong(KEY_TRAFFIC_TOTAL, 0L)
        set(value) = prefs.edit().putLong(KEY_TRAFFIC_TOTAL, value).apply()

    var trafficRemainingBytes: Long
        get() {
            val total = prefs.getLong(KEY_TRAFFIC_TOTAL, 0L)
            if (total <= 0L) return -1L
            return prefs.getLong(KEY_TRAFFIC_REMAINING, -1L)
        }
        set(value) = prefs.edit().putLong(KEY_TRAFFIC_REMAINING, value).apply()

    var cachedNodesJson: String?
        get() = decrypt(prefs.getString("cached_nodes_json", null))
        set(value) = prefs.edit().putString("cached_nodes_json", encrypt(value)).apply()

    var failedPinAttempts: Int
        get() = prefs.getInt(KEY_FAILED_ATTEMPTS, 0)
        set(value) = prefs.edit().putInt(KEY_FAILED_ATTEMPTS, value).apply()

    var lockoutUntil: Long
        get() = prefs.getLong(KEY_LOCKOUT_UNTIL, 0L)
        set(value) = prefs.edit().putLong(KEY_LOCKOUT_UNTIL, value).apply()

    var activeV2RayConfig: String?
        get() = decrypt(prefs.getString(KEY_V2RAY_CONFIG, null))
        set(value) = prefs.edit().putString(KEY_V2RAY_CONFIG, encrypt(value)).apply()

    var selectedServerRemark: String
        get() = prefs.getString(KEY_SERVER_REMARK, "🇩🇪 DE2 (سرور پیشنهادی)") ?: "🇩🇪 DE2 (سرور پیشنهادی)"
        set(value) = prefs.edit().putString(KEY_SERVER_REMARK, value).apply()

    var selectedServerPing: Long
        get() = prefs.getLong(KEY_SERVER_PING, 0L)
        set(value) = prefs.edit().putLong(KEY_SERVER_PING, value).apply()

    var savedPin: String?
        get() = decrypt(prefs.getString(KEY_PIN, null))
        set(value) = prefs.edit().putString(KEY_PIN, encrypt(value)).apply()

    var userName: String
        get() = decrypt(prefs.getString(KEY_USER_NAME, null)) ?: "کاربر گرامی"
        set(value) = prefs.edit().putString(KEY_USER_NAME, encrypt(value)).apply()

    var daysLeft: Int
        get() = prefs.getInt(KEY_DAYS_LEFT, -1)
        set(value) = prefs.edit().putInt(KEY_DAYS_LEFT, value).apply()

    var supportPhone: String
        get() = prefs.getString(KEY_SUPPORT_PHONE, "+989120000000") ?: "+989120000000"
        set(value) = prefs.edit().putString(KEY_SUPPORT_PHONE, value).apply()

    var supportTelegram: String
        get() = prefs.getString(KEY_SUPPORT_TG, "AsanSupport") ?: "AsanSupport"
        set(value) = prefs.edit().putString(KEY_SUPPORT_TG, value).apply()

    var isConnected: Boolean
        get() = prefs.getBoolean(KEY_IS_CONNECTED, false)
        set(value) = prefs.edit().putBoolean(KEY_IS_CONNECTED, value).apply()

    var isAdmin: Boolean
        get() = prefs.getBoolean(KEY_IS_ADMIN, false)
        set(value) = prefs.edit().putBoolean(KEY_IS_ADMIN, value).apply()

    var isDarkMode: Boolean
        get() = prefs.getBoolean("is_dark_mode", false)
        set(value) = prefs.edit().putBoolean("is_dark_mode", value).apply()

    var lastGeoRulesCheckTime: Long
        get() = prefs.getLong(KEY_LAST_GEO_RULES_CHECK, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_GEO_RULES_CHECK, value).apply()

    var isAppFilterEnabled: Boolean
        get() = prefs.getBoolean(KEY_APP_FILTER_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_APP_FILTER_ENABLED, value).apply()

    var appFilterWhitelist: Set<String>
        get() = prefs.getStringSet(KEY_APP_FILTER_WHITELIST, emptySet()) ?: emptySet()
        set(value) = prefs.edit().putStringSet(KEY_APP_FILTER_WHITELIST, HashSet(value)).apply()

    var isSpeedOptimizationEnabled: Boolean
        get() = prefs.getBoolean(KEY_SPEED_OPTIMIZATION_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_SPEED_OPTIMIZATION_ENABLED, value).apply()

    var isGeminiOptimizationEnabled: Boolean
        get() = prefs.getBoolean(KEY_GEMINI_OPTIMIZATION_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_GEMINI_OPTIMIZATION_ENABLED, value).apply()

    var isVoiceCallOptimizationEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOICE_CALL_OPTIMIZATION_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_VOICE_CALL_OPTIMIZATION_ENABLED, value).apply()

    var isFamilySafeEnabled: Boolean
        get() = prefs.getBoolean(KEY_FAMILY_SAFE_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_FAMILY_SAFE_ENABLED, value).apply()

    var familySafePinHash: String?
        get() = decrypt(prefs.getString(KEY_FAMILY_SAFE_PIN_HASH, null))
        set(value) = prefs.edit().putString(KEY_FAMILY_SAFE_PIN_HASH, encrypt(value)).apply()

    fun hasFamilySafePin(): Boolean = !familySafePinHash.isNullOrBlank()

    fun verifyFamilySafePin(inputPin: String): Boolean {
        return FamilySafePinHelper.verifyPin(inputPin, familySafePinHash)
    }

    var isAutoServerMode: Boolean
        get() = prefs.getBoolean("is_auto_server_mode", true)
        set(value) = prefs.edit().putBoolean("is_auto_server_mode", value).apply()

    var speedTestPayloadMB: Double
        get() = prefs.getFloat("speed_test_payload_mb", 1.0f).toDouble()
        set(value) = prefs.edit().putFloat("speed_test_payload_mb", value.toFloat()).apply()

    var lastHourlySpeedTestAtMs: Long
        get() = prefs.getLong(KEY_LAST_HOURLY_SPEED_TEST_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_HOURLY_SPEED_TEST_AT, value).apply()

    var cachedShareUrl: String?
        get() = prefs.getString(KEY_CACHED_SHARE_URL, null)
        set(value) = prefs.edit().putString(KEY_CACHED_SHARE_URL, value).apply()

    var nodeMetricsCacheJson: String?
        get() = prefs.getString(KEY_NODE_METRICS_CACHE, null)
        set(value) = prefs.edit().putString(KEY_NODE_METRICS_CACHE, value).apply()

    var isWarpEnabled: Boolean
        get() = prefs.getBoolean(KEY_WARP_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_WARP_ENABLED, value).apply()

    var isPsiphonEnabled: Boolean
        get() = prefs.getBoolean(KEY_PSIPHON_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_PSIPHON_ENABLED, value).apply()

    var psiphonServices: Set<com.asanvpn.app.service.v2ray.PsiphonService>
        get() {
            if (!prefs.contains(KEY_PSIPHON_SERVICES)) {
                return if (isUnlimitedTier) {
                    com.asanvpn.app.service.v2ray.PsiphonService.DEFAULT_NON_GEMINI_SERVICES
                } else {
                    com.asanvpn.app.service.v2ray.PsiphonService.DEFAULT_SERVICES
                }
            }
            val stored = prefs.getStringSet(KEY_PSIPHON_SERVICES, emptySet()) ?: emptySet()
            val parsed = com.asanvpn.app.service.v2ray.PsiphonService.fromIds(stored)
            if (isUnlimitedTier && parsed == setOf(com.asanvpn.app.service.v2ray.PsiphonService.GEMINI)) {
                return com.asanvpn.app.service.v2ray.PsiphonService.DEFAULT_NON_GEMINI_SERVICES
            }
            return parsed
        }
        set(value) {
            prefs.edit()
                .putStringSet(KEY_PSIPHON_SERVICES, value.map { it.id }.toSet())
                .apply()
        }

    var warpConfig: com.asanvpn.app.data.models.WarpConfig?
        get() {
            val raw = prefs.getString(KEY_WARP_CONFIG_JSON, null) ?: return null
            return try {
                com.google.gson.Gson().fromJson(raw, com.asanvpn.app.data.models.WarpConfig::class.java)
            } catch (_: Exception) {
                null
            }
        }
        set(value) {
            if (value == null) {
                prefs.edit().remove(KEY_WARP_CONFIG_JSON).apply()
            } else {
                prefs.edit().putString(KEY_WARP_CONFIG_JSON, com.google.gson.Gson().toJson(value)).apply()
            }
        }

    var cachedGeminiGuardNodesJson: String?
        get() = prefs.getString(KEY_CACHED_GEMINI_GUARD_NODES, null)
        set(value) {
            if (value == null) {
                prefs.edit().remove(KEY_CACHED_GEMINI_GUARD_NODES).apply()
            } else {
                prefs.edit().putString(KEY_CACHED_GEMINI_GUARD_NODES, value).apply()
            }
        }

    var lastWorkingGuardPort: Int
        get() = prefs.getInt(KEY_LAST_WORKING_GUARD_PORT, 0)
        set(value) = prefs.edit().putInt(KEY_LAST_WORKING_GUARD_PORT, value).apply()

    var subscriptionTier: String
        get() = prefs.getString(KEY_SUBSCRIPTION_TIER, "normal")?.lowercase() ?: "normal"
        set(value) {
            val norm = when (value.trim().lowercase()) {
                "vip" -> "vip"
                "unlimited" -> "unlimited"
                else -> "normal"
            }
            prefs.edit().putString(KEY_SUBSCRIPTION_TIER, norm).apply()
        }

    val isUnlimitedTier: Boolean
        get() = subscriptionTier == "unlimited"

    var isTelemetryEnabled: Boolean
        get() = prefs.getBoolean(KEY_TELEMETRY_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_TELEMETRY_ENABLED, value).apply()

    var telemetrySamplePercent: Int
        get() = prefs.getInt(KEY_TELEMETRY_SAMPLE_PERCENT, 25).coerceIn(0, 100)
        set(value) = prefs.edit().putInt(KEY_TELEMETRY_SAMPLE_PERCENT, value.coerceIn(0, 100)).apply()

    var telemetryMinIntervalSec: Int
        get() = prefs.getInt(KEY_TELEMETRY_MIN_INTERVAL_SEC, 1800).coerceIn(60, 86400)
        set(value) = prefs.edit().putInt(KEY_TELEMETRY_MIN_INTERVAL_SEC, value.coerceIn(60, 86400)).apply()

    var lastTelemetrySentAtMs: Long
        get() = prefs.getLong(KEY_LAST_TELEMETRY_SENT_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_TELEMETRY_SENT_AT, value).apply()

    var isAetherEnabled: Boolean
        get() = prefs.getBoolean(KEY_AETHER_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_AETHER_ENABLED, value).apply()

    var isAetherH2FallbackEnabled: Boolean
        get() = prefs.getBoolean(KEY_AETHER_H2_FALLBACK, false)
        set(value) = prefs.edit().putBoolean(KEY_AETHER_H2_FALLBACK, value).apply()

    var aetherH2FallbackAtMs: Long
        get() = prefs.getLong(KEY_AETHER_H2_FALLBACK_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_AETHER_H2_FALLBACK_AT, value).apply()

    fun shouldUseStickyAetherH2(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!isAetherH2FallbackEnabled) return false
        val savedAt = aetherH2FallbackAtMs
        return savedAt <= 0L || (nowMs - savedAt) < 6L * 3_600_000L
    }

    var isAutoConnectOnBootEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CONNECT_ON_BOOT, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CONNECT_ON_BOOT, value).apply()

    var isTransitionKillSwitchEnabled: Boolean
        get() = prefs.getBoolean(KEY_TRANSITION_KILL_SWITCH, true)
        set(value) = prefs.edit().putBoolean(KEY_TRANSITION_KILL_SWITCH, value).apply()

    var isTlsFragmentFallbackEnabled: Boolean
        get() = prefs.getBoolean(KEY_TLS_FRAGMENT_FALLBACK, true)
        set(value) = prefs.edit().putBoolean(KEY_TLS_FRAGMENT_FALLBACK, value).apply()

    var isEconomyMode: Boolean
        get() = prefs.getBoolean(KEY_ECONOMY_MODE, defaultIsTv)
        set(value) = prefs.edit().putBoolean(KEY_ECONOMY_MODE, value).apply()

    var lastNotificationCheckAtMs: Long
        get() = prefs.getLong(KEY_LAST_NOTIF_CHECK_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_NOTIF_CHECK_AT, value).apply()

    var hasAskedNotificationPermission: Boolean
        get() = prefs.getBoolean(KEY_NOTIF_PERMISSION_ASKED, false)
        set(value) = prefs.edit().putBoolean(KEY_NOTIF_PERMISSION_ASKED, value).apply()

    var lastSeenPanelsVersion: Long
        get() = prefs.getLong(KEY_LAST_SEEN_PANELS_VERSION, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_SEEN_PANELS_VERSION, value).apply()

    val seenNotificationIds: List<String>
        get() {
            val raw = prefs.getString(KEY_SEEN_NOTIFICATION_IDS, "").orEmpty()
            if (raw.isBlank()) return emptyList()
            return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        }

    fun markNotificationsSeen(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val merged = LinkedHashSet<String>()
        merged.addAll(seenNotificationIds)
        ids.forEach { id ->
            val clean = id.trim()
            if (clean.isNotEmpty()) {
                merged.remove(clean)
                merged.add(clean)
            }
        }
        val capped = if (merged.size > MAX_SEEN_NOTIFICATION_IDS) {
            merged.toList().takeLast(MAX_SEEN_NOTIFICATION_IDS)
        } else {
            merged.toList()
        }
        prefs.edit().putString(KEY_SEEN_NOTIFICATION_IDS, capped.joinToString(",")).apply()
    }

    fun setPendingRevocation(status: String, message: String) {
        prefs.edit()
            .putString(KEY_PENDING_REVOKED_STATUS, status)
            .putString(KEY_PENDING_REVOKED_MESSAGE, message)
            .apply()
    }

    fun peekPendingRevocation(): Pair<String, String>? {
        val status = prefs.getString(KEY_PENDING_REVOKED_STATUS, null) ?: return null
        val message = prefs.getString(KEY_PENDING_REVOKED_MESSAGE, null)
            ?: defaultRevocationMessage(status)
        return status to message
    }

    fun consumePendingRevocation(): Pair<String, String>? {
        val current = peekPendingRevocation() ?: return null
        prefs.edit()
            .remove(KEY_PENDING_REVOKED_STATUS)
            .remove(KEY_PENDING_REVOKED_MESSAGE)
            .apply()
        return current
    }

    fun clearAllForRevocation(status: String, message: String) {
        clearAll()
        setPendingRevocation(status, message)
    }

    /**
     * Clears only authentication, subscription, and cached server node session state while preserving
     * user app settings (split-tunnel whitelist, toggle preferences, theme, speedtest payload,
     * Family-Safe lock, and economy/auto preferences) across PIN switches, revocations, and updates.
     */
    fun clearAll() {
        prefs.edit()
            .remove(KEY_PIN)
            .remove(KEY_USER_NAME)
            .remove(KEY_DAYS_LEFT)
            .remove(KEY_TRAFFIC_TOTAL)
            .remove(KEY_TRAFFIC_REMAINING)
            .remove(KEY_IS_CONNECTED)
            .remove(KEY_IS_ADMIN)
            .remove(KEY_V2RAY_CONFIG)
            .remove("cached_nodes_json")
            .remove(KEY_CACHED_GEMINI_GUARD_NODES)
            .remove(KEY_LAST_WORKING_GUARD_PORT)
            .remove(KEY_SUBSCRIPTION_TIER)
            .remove(KEY_CACHED_SHARE_URL)
            .remove(KEY_WARP_CONFIG_JSON)
            .remove(KEY_SERVER_REMARK)
            .remove(KEY_SERVER_PING)
            .remove(KEY_LAST_TELEMETRY_SENT_AT)
            .remove(KEY_LAST_HOURLY_SPEED_TEST_AT)
            .remove(KEY_LAST_GEO_RULES_CHECK)
            .remove(KEY_NODE_METRICS_CACHE)
            .remove(KEY_FAILED_ATTEMPTS)
            .remove(KEY_LOCKOUT_UNTIL)
            .remove(KEY_PENDING_REVOKED_STATUS)
            .remove(KEY_PENDING_REVOKED_MESSAGE)
            .remove(KEY_LAST_SEEN_PANELS_VERSION)
            .apply()
        NodeMetricsCache.clearAll()
    }
}
