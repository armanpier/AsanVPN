package com.asanvpn.app.util

import com.asanvpn.app.data.models.VpnNode
import com.asanvpn.app.data.models.cleanNodeRemark
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ProbeDiagnosticRecord(
    val timestampMs: Long,
    val panelId: String,
    val panelName: String,
    val panelPriority: Int,
    val remark: String,
    val protocol: String,
    val transport: String,
    val port: Int,
    val latencyMs: Long,
    val success: Boolean,
    val failureStage: String?
)

/**
 * Dual-Tier Security Logger for AsanVPN:
 * - Simple Users: Only see high-level connection progress, errors/warnings, and friendly link remarks.
 *   NO panel URLs, NO IPs, NO ports, NO tokens, and NO raw config bodies are ever exposed.
 * - Admin Mode: Only visible to administrators with admin code/credentials, providing full technical diagnostics.
 */
object AppLogger {
    private val userLogs = mutableListOf<String>()
    private val adminLogs = mutableListOf<String>()
    private val probeRecords = mutableListOf<ProbeDiagnosticRecord>()
    private const val MAX_LOG_ENTRIES = 100
    private const val MAX_PROBE_RECORDS = 80
    private val _logVersion = MutableStateFlow(0L)
    val logVersion: StateFlow<Long> = _logVersion.asStateFlow()

    private val URI_REGEX = Regex("""(?i)\b(?:vless|vmess|trojan|ss|shadowsocks|hysteria2?|hy2|tuic|wireguard|wg)://\S+""")
    private val URL_REGEX = Regex("""(?i)https?://([a-zA-Z0-9.-]+)(?::\d+)?(?:/[^\s"'<>]*)?""")
    private val ALLOWED_DIAGNOSTIC_HOSTS = setOf(
        "cp.cloudflare.com",
        "www.gstatic.com",
        "www.google.com",
        "gemini.google.com",
        "www.youtube.com",
        "cloudflare.com",
        "speed.cloudflare.com"
    )
    private val UUID_REGEX = Regex("""\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b""")
    private val IPV4_REGEX = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}\b""")
    private val IPV6_REGEX = Regex("""(?<![0-9a-fA-F:])(?:[0-9a-fA-F]{0,4}:){2,7}[0-9a-fA-F]{0,4}(?![0-9a-fA-F:])""")
    private val SECRET_KV_REGEX = Regex("""(?i)\b(secretkey|publickey|privatekey|password|apikey|api_key|token|auth|pbk|sid|subid|uuid)\s*[:=]\s*[^\s,;}"']+""")
    private val QUERY_SECRET_REGEX = Regex("""(?i)([?&](?:token|key|secret|password|auth|pbk|sid|sub|uuid|id)=)[^&\s"']+""")
    private val SUB_PATH_REGEX = Regex("""(?i)/sub/[^\s"'/?#]+""")
    private val PIN_USER_REGEX = Regex("""(?i)\b(?:pin|tg|telegram|user)[_:= ]*\d{5,12}\b""")
    private val LONG_DIGITS_REGEX = Regex("""\b\d{8,12}\b""")

    @Synchronized
    fun logUser(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val entry = "[$time] $message"
        userLogs.add(entry)
        adminLogs.add(entry) // Admin log contains everything user sees + technical details
        trim()
        _logVersion.value = _logVersion.value + 1L
    }

    @Synchronized
    fun logAdmin(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val entry = "[$time] [ADMIN] $message"
        adminLogs.add(entry)
        trim()
        _logVersion.value = _logVersion.value + 1L
    }

    @Synchronized
    fun logLinkTest(remark: String, latencyMs: Long, isSuccess: Boolean) {
        val entry = if (isSuccess) {
            "⚡ [$remark] — پینگ: ${latencyMs}ms (موفق)"
        } else {
            "⚠️ [$remark] — پینگ: تایم‌اوت (ناموفق)"
        }
        logUser(entry)
    }

    @Synchronized
    fun recordProbeOutcome(node: VpnNode, latencyMs: Long, failureStage: String? = null) {
        val cleanedRemark = cleanNodeRemark(node.remark)
            .replace(PIN_USER_REGEX, "[USER]")
            .replace(IPV4_REGEX, "[IP]")
            .take(64)
        val proto = node.protocol.lowercase().trim().ifBlank { "unknown" }
        val typePart = node.type?.lowercase()?.trim()?.ifBlank { "tcp" } ?: "tcp"
        val secPart = node.security?.lowercase()?.trim()?.ifBlank { "none" } ?: "none"
        val transport = "$proto/$typePart/$secPart"
        val panelId = (node.panelId ?: "unknown").trim().ifBlank { "unknown" }
        val panelName = (node.panelName ?: panelId).trim().take(48)
        val rec = ProbeDiagnosticRecord(
            timestampMs = System.currentTimeMillis(),
            panelId = panelId,
            panelName = panelName,
            panelPriority = node.panelPriority ?: 1,
            remark = cleanedRemark.ifBlank { "node" },
            protocol = proto,
            transport = transport,
            port = node.port,
            latencyMs = latencyMs,
            success = latencyMs > 0L,
            failureStage = if (latencyMs > 0L) null else (failureStage ?: "probe_failed")
        )
        probeRecords.add(rec)
        while (probeRecords.size > MAX_PROBE_RECORDS) {
            probeRecords.removeAt(0)
        }
    }

    @Synchronized
    fun getRecentProbeRecords(maxAgeMs: Long = 1800_000L): List<ProbeDiagnosticRecord> {
        val cutoff = System.currentTimeMillis() - maxAgeMs
        return probeRecords.filter { it.timestampMs >= cutoff }
    }

    @Synchronized
    fun getSanitizedTelemetryLogs(limit: Int = 25, redactedDisplayName: String? = null): List<String> {
        if (adminLogs.isEmpty()) return emptyList()
        val slice = if (adminLogs.size > limit) adminLogs.takeLast(limit) else adminLogs.toList()
        return slice.map { sanitizeForTelemetry(it, redactedDisplayName) }
    }

    fun sanitizeForTelemetry(raw: String, redactedDisplayName: String? = null): String {
        var out = raw
        if (!redactedDisplayName.isNullOrBlank()) {
            val trimmedName = redactedDisplayName.trim()
            if (trimmedName.length >= 2 && trimmedName != "کاربر گرامی") {
                out = out.replace(trimmedName, "[USER]", ignoreCase = true)
            }
        }
        out = URI_REGEX.replace(out, "[URI]")
        out = URL_REGEX.replace(out) { match ->
            val host = match.groupValues.getOrNull(1)?.lowercase() ?: ""
            if (host in ALLOWED_DIAGNOSTIC_HOSTS) "https://$host/[...]" else "[URL]"
        }
        out = SUB_PATH_REGEX.replace(out, "/sub/[REDACTED]")
        out = QUERY_SECRET_REGEX.replace(out, "$1[REDACTED]")
        out = SECRET_KV_REGEX.replace(out, "$1=[REDACTED]")
        out = UUID_REGEX.replace(out, "[UUID]")
        out = IPV4_REGEX.replace(out, "[IP]")
        out = IPV6_REGEX.replace(out) { m ->
            // Avoid redacting simple HH:mm:ss timestamps like [12:34:56]
            val v = m.value
            if (Regex("""^\d{2}:\d{2}:\d{2}$""").matches(v)) v else "[IPV6]"
        }
        out = PIN_USER_REGEX.replace(out, "[USER_REF]")
        out = LONG_DIGITS_REGEX.replace(out, "[PIN]")
        return if (out.length > 220) out.take(217) + "..." else out
    }

    @Synchronized
    fun getUserLog(): String {
        return if (userLogs.isEmpty()) "گزارشی برای نمایش وجود ندارد." else userLogs.joinToString("\n")
    }

    @Synchronized
    fun getAdminLog(): String {
        return if (adminLogs.isEmpty()) "گزارشی برای نمایش وجود ندارد." else adminLogs.joinToString("\n")
    }

    @Synchronized
    fun clear() {
        userLogs.clear()
        adminLogs.clear()
        probeRecords.clear()
        _logVersion.value = _logVersion.value + 1L
    }

    private fun trim() {
        while (userLogs.size > MAX_LOG_ENTRIES) {
            userLogs.removeAt(0)
        }
        while (adminLogs.size > MAX_LOG_ENTRIES) {
            adminLogs.removeAt(0)
        }
    }
}
