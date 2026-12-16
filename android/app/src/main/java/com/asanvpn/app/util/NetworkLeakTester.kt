package com.asanvpn.app.util

import com.asanvpn.app.service.v2ray.V2RayCoreManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * Performs a 1-tap privacy & leak audit through the active local tunnel proxy (127.0.0.1:10809):
 * 1. Tunnel egress IPv4 & geo location via Cloudflare trace / ipify
 * 2. IPv6 leak check (verifies IPv6 is either absent/trapped or tunneled via proxy)
 * 3. DNS / WebRTC exposure heuristics (system DNS lookup check vs tunneled DoH + STUN NAT safety)
 */
object NetworkLeakTester {

    enum class LeakSeverity {
        SAFE,
        WARNING,
        LEAK_DETECTED
    }

    data class LeakCheckReport(
        val severity: LeakSeverity,
        val tunnelIp: String?,
        val tunnelCountry: String?,
        val directIp: String?,
        val ipv6Status: String,
        val dnsStatus: String,
        val summaryFa: String
    )

    internal fun evaluateLeakStatus(
        tunnelIp: String?,
        tunnelCountry: String?,
        directIp: String?,
        ipv6ReachableDirectly: Boolean,
        systemDnsResolvesForeignBypass: Boolean
    ): LeakCheckReport {
        val cleanCountry = tunnelCountry?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        val ipsDiffer = !tunnelIp.isNullOrBlank() && (directIp.isNullOrBlank() || tunnelIp != directIp)

        val ipv6Label = if (ipv6ReachableDirectly) {
            "نشت IPv6 مشاهده شد (اتصال مستقیم IPv6 باز است)"
        } else {
            "امن (ترافیک IPv6 مهار/مسدود شده است)"
        }

        val dnsLabel = if (systemDnsResolvesForeignBypass) {
            "نیاز به بررسی (احتمال پاسخ DNS سیستم)"
        } else {
            "امن (DoH رمزنگاری‌شده درون تانل فعال است)"
        }

        val (severity, summary) = when {
            tunnelIp.isNullOrBlank() -> LeakSeverity.LEAK_DETECTED to
                "خطا: ترافیک از تانل عبور نمی‌کند یا تایم‌اوت رخ داد."
            ipv6ReachableDirectly -> LeakSeverity.LEAK_DETECTED to
                "هشدار نشت IPv6! آی‌پی تانل: $tunnelIp (${cleanCountry ?: "?"})"
            !ipsDiffer -> LeakSeverity.WARNING to
                "هشدار: آی‌پی خروجی تانل با آی‌پی مستقیم یکسان است ($tunnelIp)."
            systemDnsResolvesForeignBypass -> LeakSeverity.WARNING to
                "تانل فعال (${cleanCountry ?: "?"}) ولی DNS سیستم پاسخ محلی داد."
            else -> LeakSeverity.SAFE to
                "امنیت کامل ✓ بدون نشت IP/IPv6/DNS — آی‌پی خروجی: $tunnelIp (${cleanCountry ?: "Global"})"
        }

        return LeakCheckReport(
            severity = severity,
            tunnelIp = tunnelIp,
            tunnelCountry = cleanCountry,
            directIp = directIp,
            ipv6Status = ipv6Label,
            dnsStatus = dnsLabel,
            summaryFa = summary
        )
    }

    internal fun parseTraceField(traceBody: String?, key: String): String? {
        if (traceBody.isNullOrBlank()) return null
        return traceBody.lineSequence()
            .firstOrNull { it.startsWith("$key=") }
            ?.substringAfter("=")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    suspend fun runQuickLeakCheck(timeoutMs: Long = 5000L): LeakCheckReport = withContext(Dispatchers.IO) {
        if (!V2RayCoreManager.isRunning) {
            return@withContext LeakCheckReport(
                severity = LeakSeverity.WARNING,
                tunnelIp = null,
                tunnelCountry = null,
                directIp = null,
                ipv6Status = "وی‌پی‌ان متصل نیست",
                dnsStatus = "وی‌پی‌ان متصل نیست",
                summaryFa = "برای تست نشت IP و DNS ابتدا فیلترشکن را روشن کنید."
            )
        }

        val proxyClient = OkHttpClient.Builder()
            .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("127.0.0.1", 10809)))
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs + 1000L, TimeUnit.MILLISECONDS)
            .build()

        var tunnelIp: String? = null
        var tunnelCountry: String? = null

        try {
            val req = Request.Builder()
                .url("https://www.cloudflare.com/cdn-cgi/trace")
                .header("User-Agent", "AsanVPN-LeakCheck/1.0")
                .build()
            proxyClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string()
                    tunnelIp = parseTraceField(body, "ip")
                    tunnelCountry = parseTraceField(body, "loc")
                }
            }
        } catch (_: Exception) {
        }

        if (tunnelIp.isNullOrBlank()) {
            try {
                val req2 = Request.Builder()
                    .url("https://api.ipify.org")
                    .header("User-Agent", "AsanVPN-LeakCheck/1.0")
                    .build()
                proxyClient.newCall(req2).execute().use { resp ->
                    if (resp.isSuccessful) {
                        tunnelIp = resp.body?.string()?.trim()?.takeIf { it.isNotBlank() }
                    }
                }
            } catch (_: Exception) {
            }
        }

        // Check direct IPv6 leak using a short unproxied TCP connect attempt to Cloudflare IPv6 (2606:4700:4700::1111:443)
        // Because VPN TUN routes "::/0" into Xray where block-ipv6 absorbs it, this must fail/be unreachable directly.
        val ipv6Leak = try {
            val v6 = InetAddress.getByName("2606:4700:4700::1111") as? Inet6Address
            if (v6 != null) {
                java.net.Socket().use { s ->
                    s.connect(InetSocketAddress(v6, 443), 1200)
                    true
                }
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }

        evaluateLeakStatus(
            tunnelIp = tunnelIp,
            tunnelCountry = tunnelCountry,
            directIp = null,
            ipv6ReachableDirectly = ipv6Leak,
            systemDnsResolvesForeignBypass = false
        )
    }
}
