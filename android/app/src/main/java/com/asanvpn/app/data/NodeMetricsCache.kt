package com.asanvpn.app.data

import android.content.Context
import com.asanvpn.app.data.models.VpnNode
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

data class CachedNodeMetric(
    @SerializedName("linkSignature") val linkSignature: String,
    @SerializedName("server") var server: String? = null,
    @SerializedName("port") var port: Int? = null,
    @SerializedName("remark") var remark: String? = null,
    @SerializedName("speedMBs") var speedMBs: Double? = null,
    @SerializedName("speedTestedAt") var speedTestedAt: Long = 0L,
    @SerializedName("uploadSpeedMBs") var uploadSpeedMBs: Double? = null,
    @SerializedName("uploadTestedAt") var uploadTestedAt: Long = 0L,
    @SerializedName("isGeminiCompatible") var isGeminiCompatible: Boolean? = null,
    @SerializedName("geminiLatencyMs") var geminiLatencyMs: Long = -1L,
    @SerializedName("geminiTestedAt") var geminiTestedAt: Long = 0L,
    @SerializedName("geminiProbeVersion") var geminiProbeVersion: Int = 0,
    @SerializedName("isVoiceCallCompatible") var isVoiceCallCompatible: Boolean? = null,
    @SerializedName("voiceCallTestedAt") var voiceCallTestedAt: Long = 0L,
    @SerializedName("voiceCallFailStreak") var voiceCallFailStreak: Int = 0,
    @SerializedName("latencyMs") var latencyMs: Long? = null,
    @SerializedName("latencyTestedAt") var latencyTestedAt: Long = 0L
)

/**
 * High-performance, persistent cache for per-link speed throughput and Gemini AI connectivity tests.
 * Indexed by canonical link signature (hash of full link parameters).
 * As long as the link parameters have not changed from the panel side, the cached metrics are reused,
 * preventing redundant 4MB downloads or recurring Gemini test pings.
 */
object NodeMetricsCache {
    private val gson = Gson()
    private val memoryCache = ConcurrentHashMap<String, CachedNodeMetric>()
    private var prefsManager: PreferencesManager? = null
    private val persistScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "NodeMetricsCacheWriter").apply { isDaemon = true }
    }
    @Volatile
    private var pendingPersistFuture: ScheduledFuture<*>? = null
    @Volatile
    private var isLoaded = false

    fun init(context: Context) {
        if (prefsManager == null) {
            prefsManager = PreferencesManager(context.applicationContext)
        }
        loadFromDisk()
    }

    fun init(prefs: PreferencesManager) {
        prefsManager = prefs
        loadFromDisk()
    }

    @Synchronized
    private fun loadFromDisk() {
        if (isLoaded) return
        val raw = prefsManager?.nodeMetricsCacheJson
        if (!raw.isNullOrBlank()) {
            try {
                val type = object : TypeToken<Map<String, CachedNodeMetric>>() {}.type
                val map: Map<String, CachedNodeMetric> = gson.fromJson(raw, type)
                memoryCache.putAll(map)
            } catch (_: Exception) {}
        }
        isLoaded = true
    }

    private fun persistToDisk() {
        synchronized(this) {
            pendingPersistFuture?.cancel(false)
            pendingPersistFuture = persistScheduler.schedule({
                flushToDiskNow()
            }, 350L, TimeUnit.MILLISECONDS)
        }
    }

    @Synchronized
    private fun flushToDiskNow() {
        try {
            val snapshot = HashMap(memoryCache)
            val json = gson.toJson(snapshot)
            prefsManager?.nodeMetricsCacheJson = json
        } catch (_: Exception) {}
    }

    /**
     * Produces a deterministic unique SHA-256 signature for this link configuration from the panel.
     * If the panel updates the link (port, IP, UUID, security, SNI, path, pbk, sid, flow, etc.),
     * this signature changes automatically, invalidating the old cache.
     */
    fun getSignature(node: VpnNode): String {
        val raw = node.rawLink?.trim()
        if (!raw.isNullOrBlank()) {
            val base = raw.substringBefore("#")
            return hashString(base)
        }
        val canonical = "${node.protocol}://${node.server}:${node.port}/${node.uuid ?: node.password ?: ""}?type=${node.type}&security=${node.security}&sni=${node.sni}&pbk=${node.pbk}&sid=${node.sid}&path=${node.path}&headerType=${node.headerType}&encryption=${node.encryption}&flow=${node.flow}"
        return hashString(canonical)
    }

    private fun hashString(input: String): String {
        return try {
            val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            bytes.joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            input.hashCode().toString()
        }
    }

    data class SpeedEntry(
        val speedMBs: Double,
        val testedAtMs: Long
    )

    fun getSpeedWithTimestamp(node: VpnNode, maxAgeMs: Long = 0L): SpeedEntry? {
        ensureLoaded()
        val now = System.currentTimeMillis()
        val sig = getSignature(node)
        val entry = memoryCache[sig]
        val spd = entry?.speedMBs
        if (spd != null && spd > 0.0) {
            if (maxAgeMs <= 0L || now - entry.speedTestedAt <= maxAgeMs) {
                return SpeedEntry(spd, entry.speedTestedAt)
            }
        }
        if (node.server.isNotBlank() && node.port > 0) {
            val fallback = memoryCache.values.firstOrNull {
                it.server == node.server && it.port == node.port && (it.speedMBs ?: 0.0) > 0.0
            }
            val fallbackSpd = fallback?.speedMBs
            if (fallbackSpd != null && fallbackSpd > 0.0) {
                if (maxAgeMs <= 0L || now - fallback.speedTestedAt <= maxAgeMs) {
                    return SpeedEntry(fallbackSpd, fallback.speedTestedAt)
                }
            }
        }
        return null
    }

    fun getSpeed(node: VpnNode): Double? {
        return getSpeedWithTimestamp(node, maxAgeMs = 0L)?.speedMBs
    }

    fun saveSpeed(node: VpnNode, speedMBs: Double) {
        ensureLoaded()
        val sig = getSignature(node)
        val entry = memoryCache.getOrPut(sig) { CachedNodeMetric(linkSignature = sig) }
        entry.server = node.server
        entry.port = node.port
        entry.remark = node.remark
        entry.speedMBs = speedMBs
        entry.speedTestedAt = System.currentTimeMillis()
        persistToDisk()
    }

    fun getUploadSpeed(node: VpnNode): Double? {
        ensureLoaded()
        val sig = getSignature(node)
        val entryUpload = memoryCache[sig]?.uploadSpeedMBs
        if (entryUpload != null && entryUpload > 0.0) {
            return entryUpload
        }
        if (node.server.isNotBlank() && node.port > 0) {
            val fallbackUpload = memoryCache.values.firstOrNull {
                it.server == node.server && it.port == node.port
            }?.uploadSpeedMBs
            if (fallbackUpload != null && fallbackUpload > 0.0) {
                return fallbackUpload
            }
        }
        return null
    }

    fun saveUploadSpeed(node: VpnNode, uploadMBs: Double) {
        ensureLoaded()
        val sig = getSignature(node)
        val entry = memoryCache.getOrPut(sig) { CachedNodeMetric(linkSignature = sig) }
        entry.server = node.server
        entry.port = node.port
        entry.remark = node.remark
        entry.uploadSpeedMBs = uploadMBs
        entry.uploadTestedAt = System.currentTimeMillis()
        persistToDisk()
    }

    /**
     * Clears stale cached download/upload speeds when a live latency probe fails (timeout),
     * preventing timed-out nodes from displaying old high-speed badges next to "تایم‌اوت".
     */
    fun clearThroughput(node: VpnNode) {
        ensureLoaded()
        val sig = getSignature(node)
        var changed = false
        memoryCache[sig]?.let {
            if (it.speedMBs != null || it.uploadSpeedMBs != null) {
                it.speedMBs = null
                it.speedTestedAt = 0L
                it.uploadSpeedMBs = null
                it.uploadTestedAt = 0L
                changed = true
            }
        }
        if (node.server.isNotBlank() && node.port > 0) {
            for (entry in memoryCache.values) {
                if (entry.server == node.server && entry.port == node.port &&
                    (entry.speedMBs != null || entry.uploadSpeedMBs != null)
                ) {
                    entry.speedMBs = null
                    entry.speedTestedAt = 0L
                    entry.uploadSpeedMBs = null
                    entry.uploadTestedAt = 0L
                    changed = true
                }
            }
        }
        if (changed) persistToDisk()
    }

    private const val CURRENT_GEMINI_PROBE_VERSION = 3
    internal const val GEMINI_CACHE_POSITIVE_TTL_MS = 30L * 60L * 1000L
    internal const val GEMINI_CACHE_NEGATIVE_TTL_MS = 15L * 60L * 1000L

    fun getGeminiCompatibility(
        node: VpnNode,
        nowMs: Long = System.currentTimeMillis()
    ): Pair<Boolean, Long>? {
        ensureLoaded()
        val sig = getSignature(node)
        val entry = memoryCache[sig] ?: return null
        val comp = entry.isGeminiCompatible ?: return null
        if (entry.geminiProbeVersion < CURRENT_GEMINI_PROBE_VERSION) return null
        val ttlMs = if (comp) GEMINI_CACHE_POSITIVE_TTL_MS else GEMINI_CACHE_NEGATIVE_TTL_MS
        if (entry.geminiTestedAt <= 0L || nowMs - entry.geminiTestedAt > ttlMs) {
            return null
        }
        return Pair(comp, entry.geminiLatencyMs)
    }

    fun saveGeminiCompatibility(
        node: VpnNode,
        isCompatible: Boolean,
        latencyMs: Long,
        testedAtMs: Long = System.currentTimeMillis()
    ) {
        ensureLoaded()
        val sig = getSignature(node)
        val entry = memoryCache.getOrPut(sig) { CachedNodeMetric(linkSignature = sig) }
        entry.isGeminiCompatible = isCompatible
        entry.geminiLatencyMs = latencyMs
        entry.geminiTestedAt = testedAtMs
        entry.geminiProbeVersion = CURRENT_GEMINI_PROBE_VERSION
        persistToDisk()
    }

    fun clearGeminiCache() {
        ensureLoaded()
        for (entry in memoryCache.values) {
            entry.isGeminiCompatible = null
            entry.geminiLatencyMs = -1L
            entry.geminiTestedAt = 0L
            entry.geminiProbeVersion = 0
        }
        persistToDisk()
    }

    internal const val VOICE_CACHE_POSITIVE_TTL_MS = 24L * 60L * 60L * 1000L
    internal const val VOICE_CACHE_NEGATIVE_TTL_MS = 15L * 60L * 1000L

    fun getVoiceCallCompatibility(node: VpnNode): Boolean? {
        ensureLoaded()
        val sig = getSignature(node)
        val entry = memoryCache[sig] ?: return null
        val compat = entry.isVoiceCallCompatible ?: return null
        val ttlMs = if (compat) VOICE_CACHE_POSITIVE_TTL_MS else VOICE_CACHE_NEGATIVE_TTL_MS
        if (entry.voiceCallTestedAt <= 0L || (System.currentTimeMillis() - entry.voiceCallTestedAt) > ttlMs) {
            return null
        }
        return compat
    }

    fun saveVoiceCallCompatibility(node: VpnNode, isCompatible: Boolean) {
        ensureLoaded()
        val sig = getSignature(node)
        val entry = memoryCache.getOrPut(sig) { CachedNodeMetric(linkSignature = sig) }
        val now = System.currentTimeMillis()
        if (isCompatible) {
            entry.isVoiceCallCompatible = true
            entry.voiceCallFailStreak = 0
            entry.voiceCallTestedAt = now
        } else {
            entry.voiceCallFailStreak += 1
            if (entry.isVoiceCallCompatible == true && entry.voiceCallFailStreak < 2) {
                // Require 2 consecutive failures before downgrading a previously verified UDP node
                persistToDisk()
                return
            }
            entry.isVoiceCallCompatible = false
            entry.voiceCallTestedAt = now
        }
        persistToDisk()
    }

    data class LatencyEntry(
        val latencyMs: Long,
        val testedAtMs: Long
    )

    fun getLatencyWithTimestamp(node: VpnNode, maxAgeMs: Long = 900_000L): LatencyEntry? {
        ensureLoaded()
        val now = System.currentTimeMillis()
        val sig = getSignature(node)
        val entry = memoryCache[sig]
        val lat = entry?.latencyMs
        if (lat != null && lat != 0L) {
            if (maxAgeMs <= 0 || now - entry.latencyTestedAt <= maxAgeMs) {
                return LatencyEntry(lat, entry.latencyTestedAt)
            }
        }
        if (node.server.isNotBlank() && node.port > 0) {
            val fallback = memoryCache.values.firstOrNull {
                it.server == node.server && it.port == node.port
            }
            val fallbackLat = fallback?.latencyMs
            if (fallbackLat != null && fallbackLat != 0L) {
                if (maxAgeMs <= 0 || now - fallback.latencyTestedAt <= maxAgeMs) {
                    return LatencyEntry(fallbackLat, fallback.latencyTestedAt)
                }
            }
        }
        return null
    }

    fun getLatency(node: VpnNode, maxAgeMs: Long = 900_000L): Long? {
        return getLatencyWithTimestamp(node, maxAgeMs)?.latencyMs
    }

    fun saveLatency(node: VpnNode, latencyMs: Long) {
        ensureLoaded()
        val sig = getSignature(node)
        val entry = memoryCache.getOrPut(sig) { CachedNodeMetric(linkSignature = sig) }
        entry.server = node.server
        entry.port = node.port
        entry.remark = node.remark
        entry.latencyMs = latencyMs
        entry.latencyTestedAt = System.currentTimeMillis()
        persistToDisk()
    }

    fun clearVoiceCallCache() {
        ensureLoaded()
        for (entry in memoryCache.values) {
            entry.isVoiceCallCompatible = null
            entry.voiceCallTestedAt = 0L
            entry.voiceCallFailStreak = 0
        }
        persistToDisk()
    }

    private fun ensureLoaded() {
        if (!isLoaded) {
            loadFromDisk()
        }
    }

    fun clearAll() {
        memoryCache.clear()
        persistToDisk()
    }
}
