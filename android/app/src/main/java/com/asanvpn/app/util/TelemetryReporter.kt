package com.asanvpn.app.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.asanvpn.app.BuildConfig
import com.asanvpn.app.data.PreferencesManager
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import java.security.MessageDigest

data class PanelTelemetrySummary(
    @SerializedName("panelId") val panelId: String,
    @SerializedName("panelName") val panelName: String,
    @SerializedName("priority") val priority: Int,
    @SerializedName("testedCount") val testedCount: Int,
    @SerializedName("okCount") val okCount: Int,
    @SerializedName("failCount") val failCount: Int,
    @SerializedName("bestLatencyMs") val bestLatencyMs: Long,
    @SerializedName("stages") val stages: Map<String, Int>
)

data class DiagnosticReportPayload(
    @SerializedName("cohortId") val cohortId: String,
    @SerializedName("ts") val ts: Long,
    @SerializedName("sig") val sig: String,
    @SerializedName("eventType") val eventType: String,
    @SerializedName("appVersion") val appVersion: String,
    @SerializedName("versionCode") val versionCode: Int,
    @SerializedName("edition") val edition: String,
    @SerializedName("androidSdk") val androidSdk: Int,
    @SerializedName("abi") val abi: String,
    @SerializedName("networkType") val networkType: String,
    @SerializedName("tier") val tier: String,
    @SerializedName("autoServer") val autoServer: Boolean,
    @SerializedName("geminiOpt") val geminiOpt: Boolean,
    @SerializedName("voiceOpt") val voiceOpt: Boolean,
    @SerializedName("psiphonOpt") val psiphonOpt: Boolean,
    @SerializedName("panelSummary") val panelSummary: List<PanelTelemetrySummary>,
    @SerializedName("failedNodes") val failedNodes: List<Map<String, Any>>,
    @SerializedName("recentLogs") val recentLogs: List<String>
)

/**
 * Privacy-safe client telemetry builder & sampler.
 * Ensures only anonymized diagnostic signals (cohort hash, panel pass/fail counts,
 * transport failure stage, and sanitized log excerpts) are shipped from a sampled subset
 * or on explicit panel/connection failures — NEVER raw PINs, IPs, UUIDs, or user URLs.
 */
object TelemetryReporter {
    private val gson = Gson()

    fun computeCohortId(deviceId: String): String {
        val raw = "AsanTelemetryCohort:${deviceId.trim()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) {
            hex.append(String.format("%02x", b))
        }
        return hex.toString().take(12)
    }

    fun isCohortSampled(cohortId: String, samplePercent: Int): Boolean {
        val pct = samplePercent.coerceIn(0, 100)
        if (pct <= 0) return false
        if (pct >= 100) return true
        val prefix = cohortId.filter { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }.take(8)
        if (prefix.isBlank()) return false
        val bucket = (prefix.toLong(16) and 0x7FFF_FFFFL) % 100L
        return bucket < pct
    }

    fun shouldSendTelemetry(
        enabled: Boolean,
        samplePercent: Int,
        minIntervalSec: Int,
        lastSentAtMs: Long,
        nowMs: Long,
        cohortId: String,
        eventType: String,
        hasPanelOutageSignal: Boolean
    ): Boolean {
        if (!enabled || samplePercent <= 0) return false
        val isCriticalOutage = hasPanelOutageSignal || eventType in setOf(
            "connect_all_failed",
            "failover_exhausted",
            "panel_all_failed",
            "tunnel_stalled"
        )
        val cooldownMs = if (isCriticalOutage) {
            (minIntervalSec.coerceAtLeast(300) / 3).coerceAtLeast(300) * 1000L
        } else {
            minIntervalSec.coerceAtLeast(60) * 1000L
        }
        if (lastSentAtMs > 0L && (nowMs - lastSentAtMs) < cooldownMs) {
            return false
        }
        return isCriticalOutage || isCohortSampled(cohortId, samplePercent)
    }

    fun buildPanelSummaries(records: List<ProbeDiagnosticRecord>): List<PanelTelemetrySummary> {
        if (records.isEmpty()) return emptyList()
        return records.groupBy { it.panelId }.values.map { list ->
            val first = list.first()
            val okRecords = list.filter { it.success && it.latencyMs > 0L }
            val failRecords = list.filterNot { it.success }
            val stageCounts = mutableMapOf<String, Int>()
            for (rec in failRecords) {
                val st = rec.failureStage ?: "probe_failed"
                stageCounts[st] = (stageCounts[st] ?: 0) + 1
            }
            PanelTelemetrySummary(
                panelId = first.panelId,
                panelName = first.panelName,
                priority = first.panelPriority,
                testedCount = list.size,
                okCount = okRecords.size,
                failCount = failRecords.size,
                bestLatencyMs = okRecords.minOfOrNull { it.latencyMs } ?: -1L,
                stages = stageCounts
            )
        }.sortedBy { it.priority }
    }

    fun hasPanelOutage(summaries: List<PanelTelemetrySummary>): Boolean {
        return summaries.any { it.testedCount >= 2 && it.okCount == 0 && it.failCount >= 2 }
    }

    fun resolveNetworkType(context: Context): String {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return "unknown"
            @Suppress("DEPRECATION")
            val networks = cm.allNetworks
            val active = cm.activeNetwork
            val net = active ?: networks.firstOrNull { n ->
                val c = cm.getNetworkCapabilities(n)
                c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } ?: return "offline"
            val caps = cm.getNetworkCapabilities(net) ?: return "unknown"
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "other"
            }
        } catch (_: Exception) {
            "unknown"
        }
    }

    fun buildPayloadJson(
        cohortId: String,
        eventType: String,
        appVersion: String,
        versionCode: Int,
        edition: String,
        androidSdk: Int,
        abi: String,
        networkType: String,
        tier: String,
        autoServer: Boolean,
        geminiOpt: Boolean,
        voiceOpt: Boolean,
        psiphonOpt: Boolean,
        probeRecords: List<ProbeDiagnosticRecord>,
        recentLogs: List<String>,
        timestampSec: Long = SecuritySigner.currentEffectiveEpochSeconds()
    ): String {
        val summaries = buildPanelSummaries(probeRecords)
        val failedNodes = probeRecords
            .filter { !it.success }
            .takeLast(12)
            .map { rec ->
                mapOf(
                    "panel_id" to rec.panelId,
                    "remark" to rec.remark,
                    "transport" to rec.transport,
                    "port" to rec.port,
                    "stage" to (rec.failureStage ?: "probe_failed"),
                    "latency_ms" to rec.latencyMs
                )
            }

        val summaryMaps = summaries.take(10).map { s ->
            mapOf(
                "panel_id" to s.panelId,
                "panel_name" to s.panelName,
                "priority" to s.priority,
                "tested_count" to s.testedCount,
                "ok_count" to s.okCount,
                "fail_count" to s.failCount,
                "best_latency_ms" to s.bestLatencyMs,
                "stages" to s.stages
            )
        }

        val body = mapOf(
            "cohort_id" to cohortId,
            "ts" to timestampSec,
            "sig" to SecuritySigner.generateTelemetrySignature(cohortId, timestampSec),
            "event_type" to eventType,
            "app_version" to appVersion,
            "version_code" to versionCode,
            "edition" to edition,
            "android_sdk" to androidSdk,
            "abi" to abi,
            "network_type" to networkType,
            "tier" to tier,
            "auto_server" to autoServer,
            "gemini_opt" to geminiOpt,
            "voice_opt" to voiceOpt,
            "psiphon_opt" to psiphonOpt,
            "panel_summary" to summaryMaps,
            "failed_nodes" to failedNodes,
            "recent_logs" to recentLogs.takeLast(25)
        )
        return gson.toJson(body)
    }

    fun buildFromRuntime(
        context: Context,
        deviceId: String,
        eventType: String
    ): Pair<String, Boolean>? {
        val appCtx = context.applicationContext
        val prefs = PreferencesManager(appCtx)
        val cohortId = computeCohortId(deviceId)
        val probes = AppLogger.getRecentProbeRecords(1_800_000L)
        val summaries = buildPanelSummaries(probes)
        val hasOutage = hasPanelOutage(summaries)
        val nowMs = System.currentTimeMillis()
        if (!shouldSendTelemetry(
                enabled = prefs.isTelemetryEnabled,
                samplePercent = prefs.telemetrySamplePercent,
                minIntervalSec = prefs.telemetryMinIntervalSec,
                lastSentAtMs = prefs.lastTelemetrySentAtMs,
                nowMs = nowMs,
                cohortId = cohortId,
                eventType = eventType,
                hasPanelOutageSignal = hasOutage
            )
        ) {
            return null
        }

        val logs = AppLogger.getSanitizedTelemetryLogs(limit = 25, redactedDisplayName = prefs.userName)
        val primaryAbi = Build.SUPPORTED_ABIS.firstOrNull() ?: "universal"
        val edition = if (BuildConfig.IS_TV_EDITION) "tv" else "mobile"
        val json = buildPayloadJson(
            cohortId = cohortId,
            eventType = eventType,
            appVersion = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            edition = edition,
            androidSdk = Build.VERSION.SDK_INT,
            abi = primaryAbi,
            networkType = resolveNetworkType(appCtx),
            tier = prefs.subscriptionTier,
            autoServer = prefs.isAutoServerMode,
            geminiOpt = prefs.isGeminiOptimizationEnabled,
            voiceOpt = prefs.isVoiceCallOptimizationEnabled,
            psiphonOpt = prefs.isPsiphonEnabled,
            probeRecords = probes,
            recentLogs = logs
        )
        prefs.lastTelemetrySentAtMs = nowMs
        return json to hasOutage
    }
}
