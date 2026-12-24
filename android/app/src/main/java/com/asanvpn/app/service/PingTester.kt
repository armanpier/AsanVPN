package com.asanvpn.app.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import com.asanvpn.app.data.models.VpnNode
import com.asanvpn.app.service.v2ray.V2RayConfigBuilder
import com.asanvpn.app.service.v2ray.V2RayCoreManager
import com.asanvpn.app.util.AppLogger
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import libv2ray.Libv2ray
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

object PingTester {

    private const val TAG = "PingTester"
    private const val TEST_URL_PRIMARY = "https://cp.cloudflare.com/generate_204"
    private const val TEST_URL_FALLBACK = "https://www.gstatic.com/generate_204"
    private const val TEST_URL_HTTP = "http://www.google.com/gen_204"
    private const val SPEED_TEST_URL_PRIMARY = "https://speed.cloudflare.com/__down?bytes=1000000"
    private const val SPEED_TEST_URL_FALLBACK = "https://speedtest.tele2.net/1MB.zip"
    private const val SPEED_TEST_URL_LIGHTWEIGHT = "https://speed.cloudflare.com/__down?bytes=500000"
    private const val GEMINI_TEST_URL = "https://gemini.google.com/app"
    private const val YOUTUBE_SW_GEO_URL = "https://www.youtube.com/sw.js_data"
    private const val GOOGLE_SEARCH_DOMAIN_URL = "https://www.google.com/searchdomaincheck?format=domain&type=chrome"
    private const val CLOUDFLARE_TRACE_URL = "https://cloudflare.com/cdn-cgi/trace"
    private const val PSIPHON_DIRECT_IP_TRACE_URL = "https://1.1.1.1/cdn-cgi/trace"
    private const val PSIPHON_DIRECT_IP_TRACE_FALLBACK_URL = "https://1.0.0.1/cdn-cgi/trace"

    const val BENCHMARK_GRACE_AFTER_PROBE_MS = 5000L
    const val CONNECTED_BENCHMARK_MAX_PAYLOAD_MB = 1.5
    const val CONNECTED_QUICK_EVAL_PAYLOAD_MB = 2.0
    const val CONNECTED_QUICK_EVAL_BYTES = 2_097_152L

    internal val nativeProbeConcurrency: Int by lazy {
        val is32BitArm = try {
            com.asanvpn.app.util.DeviceMemoryHelper.is32BitArmDevice()
        } catch (_: Throwable) {
            false
        }
        if (com.asanvpn.app.BuildConfig.IS_TV_EDITION || is32BitArm) 1 else 2
    }

    private val nativeProbeExecutor = java.util.concurrent.Executors.newFixedThreadPool(4) { r ->
        Thread(r, "NativeOutboundProbe").apply { isDaemon = true }
    }
    private val nativeProbePermits = java.util.concurrent.Semaphore(nativeProbeConcurrency)
    private val benchmarkMutex = Mutex()
    private val aetherProbeMutex = Mutex()
    private val activeBackgroundProbeCount = AtomicInteger(0)

    @Volatile
    var isManualSpeedTestActive: Boolean = false

    const val HOURLY_SPEED_TEST_INTERVAL_MS = 3_600_000L
    const val AUTO_SPEED_TEST_TOP_LIMIT = 10
    const val HOURLY_SPEED_TEST_PAYLOAD_MB = 1.0

    private val sharedBaseHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .build()
    }

    fun onCoreRestarted() {
        runCatching { liveProxyHttpClient.connectionPool.evictAll() }
        runCatching { sharedBaseHttpClient.connectionPool.evictAll() }
    }

    @Volatile
    var lastBackgroundProbeCompletedAtMs: Long = 0L
        private set

    fun isBackgroundProbeActive(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (activeBackgroundProbeCount.get() > 0) return true
        val completedAt = lastBackgroundProbeCompletedAtMs
        return completedAt > 0L && (nowMs - completedAt) in 0L until BENCHMARK_GRACE_AFTER_PROBE_MS
    }

    fun resolveConnectedSafePayloadMB(requestedPayloadMB: Double, isVpnTunnelActive: Boolean): Double {
        val normalized = requestedPayloadMB.coerceAtLeast(0.5)
        return if (isVpnTunnelActive) normalized.coerceAtMost(CONNECTED_BENCHMARK_MAX_PAYLOAD_MB) else normalized
    }

    internal fun isNativeProbeAllowedForNode(node: VpnNode, is32BitArm: Boolean = com.asanvpn.app.util.DeviceMemoryHelper.is32BitArmDevice()): Boolean {
        if (is32BitArm && node.protocol.equals("wireguard", ignoreCase = true)) {
            return false
        }
        return true
    }

    fun measureNativeDelayWithStrictTimeout(configJson: String, url: String, timeoutMs: Long): Long {
        if (com.asanvpn.app.util.DeviceMemoryHelper.is32BitArmDevice() &&
            configJson.contains("\"wireguard\"", ignoreCase = true)
        ) {
            return -1L
        }
        val acquireBudget = (timeoutMs * 2).coerceAtLeast(6000L)
        if (!nativeProbePermits.tryAcquire(acquireBudget, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            return -1L
        }
        val future = nativeProbeExecutor.submit<Long> {
            try {
                Libv2ray.measureOutboundDelay(configJson, url)
            } catch (_: Exception) {
                -1L
            } finally {
                // Release permit ONLY when the blocking CGO/JNI call actually exits, preventing pool starvation.
                nativeProbePermits.release()
            }
        }
        return try {
            future.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            future.cancel(false)
            -1L
        } catch (_: Exception) {
            -1L
        }
    }

    data class GeminiCheckResult(
        val isSuccess: Boolean,
        val latencyMs: Long,
        val message: String
    )

    data class UdpCheckResult(
        val isSuccess: Boolean,
        val latencyMs: Long,
        val message: String
    )

    data class WarpCheckResult(
        val isConnected: Boolean,
        val exitIp: String? = null,
        val countryCode: String? = null,
        val latencyMs: Long = 0L,
        val message: String
    )

    data class PsiphonCheckResult(
        val isConnected: Boolean,
        val exitIp: String? = null,
        val countryCode: String? = null,
        val latencyMs: Long = 0L,
        val message: String
    )

    fun isNetworkAvailable(context: Context?): Boolean {
        if (context == null) return true
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private val BLOCKED_GEMINI_COUNTRY_CODES = setOf(
        "IR", "RU", "CN", "HK", "MO", "BY", "CU", "KP", "SY", "SD", "SS",
        "AF", "MM", "LY", "SO", "YE",
        "TR", "AM", "AZ", "UZ", "KZ", "TM", "TJ", "KG"
    )

    private val SEARCH_DOMAIN_TO_COUNTRY = mapOf(
        ".google.ru" to "RU",
        ".google.by" to "BY",
        ".google.cn" to "CN",
        ".google.com.hk" to "HK",
        ".google.com.mo" to "MO",
        ".google.com.tr" to "TR",
        ".google.am" to "AM",
        ".google.az" to "AZ",
        ".google.co.uz" to "UZ",
        ".google.kz" to "KZ",
        ".google.tm" to "TM",
        ".google.com.tj" to "TJ",
        ".google.kg" to "KG",
        ".google.com.af" to "AF",
        ".google.com.mm" to "MM",
        ".google.com.cu" to "CU",
        ".google.com.ly" to "LY",
        ".google.so" to "SO"
    )

    enum class GeminiBadgeState {
        VERIFIED,
        BLOCKED,
        UNVERIFIED
    }

    /**
     * Resolves the honest Gemini UI badge state for a node.
     * NEVER marks an untested node as VERIFIED solely from server remark country hints.
     */
    fun resolveGeminiBadgeState(node: VpnNode): GeminiBadgeState {
        if (isGeminiRestrictedNode(node)) return GeminiBadgeState.BLOCKED
        val cached = com.asanvpn.app.data.NodeMetricsCache.getGeminiCompatibility(node)
        return when (cached?.first) {
            true -> GeminiBadgeState.VERIFIED
            false -> GeminiBadgeState.BLOCKED
            null -> GeminiBadgeState.UNVERIFIED
        }
    }

    internal fun normalizeRemark(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return try {
            java.text.Normalizer.normalize(raw, java.text.Normalizer.Form.NFKC).lowercase().trim()
        } catch (_: Exception) {
            raw.lowercase().trim()
        }
    }

    /**
     * Checks whether a node uses a transport that natively handles bidirectional UDP/WebRTC streams
     * (WireGuard, Hysteria/Hysteria2, TUIC, or VLESS TCP + XTLS-Vision).
     */
    fun isNativeUdpTransport(node: VpnNode): Boolean {
        val proto = node.protocol.lowercase().trim()
        val type = (node.type ?: "").lowercase().trim()
        val flow = (node.flow ?: "").lowercase().trim()
        if (proto in listOf("wireguard", "hysteria", "hysteria2", "hy2", "tuic")) return true
        if (proto == "vless" && (type.isEmpty() || type == "tcp") && flow.contains("vision")) return true
        return false
    }

    /**
     * Checks whether a node relies on HTTP-tunneled / unverified transport (XHTTP, SplitHTTP, WS, gRPC)
     * that frequently drops Agora/WebRTC UDP packets unless empirically verified by STUN.
     */
    fun isVoiceCallUnverifiedHttpTransport(node: VpnNode): Boolean {
        if (com.asanvpn.app.data.NodeMetricsCache.getVoiceCallCompatibility(node) == true) return false
        if (isNativeUdpTransport(node)) return false
        val type = (node.type ?: "").lowercase().trim()
        return type in listOf("xhttp", "splithttp", "ws", "websocket", "grpc", "httpupgrade", "h2", "http")
    }

    /**
     * Checks if a node fails UDP relaying or causes silent audio in Clubhouse, Discord, and Voice calls.
     * Any node that failed live STUN UDP verification (cached == false), Fastly CDN nodes,
     * and known UDP-broken relays are restricted.
     */
    fun isVoiceCallRestrictedNode(node: VpnNode): Boolean {
        val rem = normalizeRemark(node.remark)
        val srv = (node.server ?: "").lowercase().trim()

        val cached = com.asanvpn.app.data.NodeMetricsCache.getVoiceCallCompatibility(node)
        if (cached == false) return true

        if (rem.contains("fastly") || srv.contains("fastly") || srv.startsWith("151.101.") || srv.startsWith("146.75.")) {
            return true
        }
        if (srv.contains("gdtyum.g44mozgh.ir") || srv.contains("par237.ramzshadi.ir")) {
            return true
        }
        return false
    }

    /**
     * Checks if a node is verified (cached STUN == true) or uses a native UDP transport
     * (WireGuard, Hysteria2, TUIC, VLESS TCP+Vision) that reliably carries Clubhouse/WebRTC audio.
     * NEVER returns true blindly for unverified XHTTP/WS nodes!
     */
    fun isVoiceCallPreferredNode(node: VpnNode): Boolean {
        val cached = com.asanvpn.app.data.NodeMetricsCache.getVoiceCallCompatibility(node)
        if (cached == false) return false
        if (cached == true) return true
        if (isVoiceCallRestrictedNode(node)) return false
        return isNativeUdpTransport(node)
    }

    /**
     * Checks if a node failed live Gemini verification in cache OR resides in a region/domain
     * where Google Gemini (Web / Android App / AI Studio) is restricted, blocked, or triggers 403/404.
     * Applies NFKC Unicode normalization so stylized GoGuard remarks (e.g. "𝘛𝘶𝘳𝘬𝘦𝘺", "𝘏𝘰𝘯𝘨 𝘒𝘰𝘯𝘨") match accurately.
     */
    fun isGeminiRestrictedNode(node: VpnNode): Boolean {
        val cached = com.asanvpn.app.data.NodeMetricsCache.getGeminiCompatibility(node)
        if (cached?.first == false) return true

        val rem = normalizeRemark(node.remark)
        val srv = (node.server ?: "").lowercase().trim()

        if (srv.contains("ira.singbox.ir")) return true

        val restrictedPatterns = listOf(
            "turkey", "türkiye", "turkiye", "🇹🇷", "tr ", "tr-", "tr_", "istanbul", "ankara", "ترکیه",
            "iran", "ir ", "ir-", "ir_", "🇮🇷", "ایران", "tehran", "mashhad",
            "russia", "ru ", "ru-", "ru_", "🇷🇺", "روسیه", "moscow", "saint petersburg", "novosibirsk",
            "china", "cn ", "cn-", "cn_", "🇨🇳", "چین", "beijing", "shanghai", "guangzhou",
            "hong kong", "hongkong", "hk ", "hk-", "hk_", "🇭🇰", "هنگ کنگ", "هنگ‌کنگ",
            "macau", "mo ", "🇲🇴",
            "belarus", "by ", "by-", "by_", "🇧🇾", "minsk", "بلاروس",
            "armenia", "am ", "am-", "am_", "🇦🇲", "yerevan", "ارمنستان",
            "azerbaijan", "az ", "az-", "az_", "🇦🇿", "baku", "آذربایجان",
            "kazakhstan", "kz ", "kz-", "kz_", "🇰🇿", "قزاقستان",
            "uzbekistan", "uz ", "uz-", "uz_", "🇺🇿", "tashkent", "ازبکستان",
            "turkmenistan", "🇹🇲", "tajikistan", "🇹🇯", "kyrgyzstan", "🇰🇬",
            "syria", "🇸🇾", "cuba", "🇨🇺", "north korea", "🇰🇵", "sudan", "🇸🇩"
        )
        return restrictedPatterns.any { rem.contains(it) || srv.contains(it) }
    }

    /**
     * Checks if a node is verified compatible in cache or located in high-compatibility Gemini regions
     * (USA, Germany, UK, France, Netherlands, Canada, Nordic/EU, Japan, Australia).
     * Applies NFKC Unicode normalization for stylized remarks (e.g. "🇺🇸 𝘜𝘯𝘪𝘵𝘦𝘥 𝘚𝘵𝘢𝘵𝘦𝘴").
     */
    fun isGeminiPreferredNode(node: VpnNode): Boolean {
        val cached = com.asanvpn.app.data.NodeMetricsCache.getGeminiCompatibility(node)
        if (cached?.first == false) return false
        if (cached?.first == true) return true
        if (isGeminiRestrictedNode(node)) return false

        val rem = normalizeRemark(node.remark)
        val preferredPatterns = listOf(
            "usa", "us ", "us-", "us_", "us1", "us2", "united states", "آمریکا", "america", "🇺🇸",
            "new york", "los angeles", "dallas", "chicago", "seattle", "miami", "ashburn", "virginia",
            "germany", "de ", "de-", "de_", "آلمان", "deutschland", "frankfurt", "nuremberg", "🇩🇪",
            "uk", "gb ", "gb-", "gb_", "london", "انگلیس", "united kingdom", "بریتانیا", "🇬🇧",
            "france", "fr ", "fr-", "fr_", "paris", "marseille", "فرانسه", "🇫🇷",
            "netherlands", "netherland", "nl ", "nl-", "nl_", "amsterdam", "هلند", "🇳🇱",
            "canada", "ca ", "ca-", "ca_", "toronto", "montreal", "کانادا", "🇨🇦",
            "norway", "no ", "no-", "no_", "oslo", "نروژ", "🇳🇴",
            "sweden", "se ", "se-", "se_", "stockholm", "سوئد", "🇸🇪",
            "switzerland", "ch ", "ch-", "ch_", "zurich", "سوئیس", "🇨🇭",
            "denmark", "dk ", "dk-", "dk_", "copenhagen", "دانمارک", "🇩🇰",
            "finland", "fi ", "fi-", "fi_", "helsinki", "فنلاند", "🇫🇮",
            "ireland", "ie ", "ie-", "ie_", "dublin", "ایرلند", "🇮🇪",
            "austria", "at ", "at-", "at_", "vienna", "اتریش", "🇦🇹",
            "japan", "jp ", "jp-", "jp_", "tokyo", "ژاپن", "🇯🇵",
            "australia", "au ", "au-", "au_", "sydney", "استرالیا", "🇦🇺",
            "singapore", "sg ", "sg-", "sg_", "سنگاپور", "🇸🇬"
        )
        return preferredPatterns.any { rem.contains(it) }
    }

    /**
     * Computes strict compatibility rank for active special modes (Voice Call / Gemini).
     * Higher rank ALWAYS outranks raw download speed or latency when special modes are enabled:
     * - Both Voice & Gemini ON:
     *     3 = preferred/verified for BOTH Voice and Gemini (not restricted by either)
     *     2 = preferred/verified for ONE and non-restricted for both
     *     1 = non-restricted by either (unverified)
     *     0 = restricted by either Voice or Gemini
     * - Only one of Voice or Gemini ON:
     *     2 = preferred/verified for the active mode (not restricted)
     *     1 = non-restricted (unverified)
     *     0 = restricted by the active mode
     * - Both OFF: 0 (neutral)
     */
    fun getSpecialModeCompatibilityRank(
        node: VpnNode,
        isGeminiEnabled: Boolean,
        isVoiceEnabled: Boolean
    ): Int {
        if (!isGeminiEnabled && !isVoiceEnabled) return 0
        if (isGeminiEnabled && isGeminiRestrictedNode(node)) return 0
        if (isVoiceEnabled && isVoiceCallRestrictedNode(node)) return 0

        val gemOk = if (isGeminiEnabled) isGeminiPreferredNode(node) else false
        val voiceOk = if (isVoiceEnabled) isVoiceCallPreferredNode(node) else false

        return when {
            isGeminiEnabled && isVoiceEnabled -> when {
                gemOk && voiceOk -> 3
                gemOk || voiceOk -> 2
                else -> 1
            }
            isGeminiEnabled -> if (gemOk) 2 else 1
            else -> if (voiceOk) 2 else 1
        }
    }

    internal fun getTargetCompatibilityRank(isGeminiEnabled: Boolean, isVoiceEnabled: Boolean): Int {
        return when {
            isGeminiEnabled && isVoiceEnabled -> 3
            isGeminiEnabled || isVoiceEnabled -> 2
            else -> 0
        }
    }

    internal fun nodeSpeedKey(node: VpnNode): String {
        val rem = node.remark.trim()
        return if (rem.isNotBlank()) "${node.server}:${node.port}|$rem" else "${node.server}:${node.port}"
    }

    object AutoSelectConfig {
        const val CACHE_TTL_MS = 30 * 60_000L
        const val FAIL_PENALTY_TTL_MS = 5 * 60_000L
        const val PHASE1_PER_PANEL = 3
        const val PHASE1_MAX_TOTAL = 12
        const val PHASE2_PER_PANEL = 4
        const val PHASE2_MAX_TOTAL = 16
        const val PHASE3_CANDIDATES = 5
        const val PHASE3_MAX_DELAY_MS = 600L
        const val PHASE3_DIVERSITY_WINDOW_MS = 80L
        const val DELAY_TIMEOUT_MS = 2_500L
        const val SPEED_PAYLOAD_BYTES = 512 * 1024L
        const val SWITCH_COOLDOWN_MS = 3 * 60_000L
        const val BUSY_TRAFFIC_THRESHOLD_BPS = 1000 * 1024L // User override: > 1000 KB/s over last 3s
    }

    internal fun isTunnelTagNode(node: VpnNode): Boolean {
        val rem = normalizeRemark(node.remark)
        return rem.contains("tunnel") || rem.contains("تانل") || rem.contains("relay") || rem.contains("تونل")
    }

    internal fun compositeAutoSelectScore(realDelayMs: Long, speedMBps: Double): Double {
        val safeDelay = realDelayMs.coerceAtLeast(50L).toDouble()
        return (speedMBps.coerceAtLeast(0.0) * 100.0) / Math.pow(safeDelay, 0.35)
    }

    internal fun shouldSwitchAutoSelect(
        activeDelayMs: Long,
        activeSpeedMBps: Double,
        candDelayMs: Long,
        candSpeedMBps: Double
    ): Boolean {
        if (candDelayMs <= 0L || candSpeedMBps <= 0.0) return false
        if (activeSpeedMBps <= 0.0) return true

        val speedUpgrade = (candSpeedMBps >= activeSpeedMBps * 1.25) &&
            (candSpeedMBps - activeSpeedMBps >= 0.5)
        val latencyRescue = (activeDelayMs > 300L) &&
            (candDelayMs < activeDelayMs * 0.6) &&
            (candSpeedMBps >= activeSpeedMBps * 0.9)
        val scoreBetter = compositeAutoSelectScore(candDelayMs, candSpeedMBps) >
            compositeAutoSelectScore(activeDelayMs, activeSpeedMBps) * 1.15
        return (speedUpgrade || latencyRescue) && scoreBetter
    }

    internal fun isSafeToProbeOrSwitch(
        isLowMemory: Boolean,
        isInCall: Boolean,
        recentThroughputBps: Long,
        lastSwitchAtMs: Long,
        nowMs: Long
    ): Boolean {
        if (isLowMemory) return false
        if (isInCall) return false
        if (recentThroughputBps > AutoSelectConfig.BUSY_TRAFFIC_THRESHOLD_BPS) return false
        if (lastSwitchAtMs > 0L && (nowMs - lastSwitchAtMs) < AutoSelectConfig.SWITCH_COOLDOWN_MS) return false
        return true
    }

    suspend fun sampleRecentThroughputBps(windowMs: Long = 3000L): Long = withContext(Dispatchers.IO) {
        val uid = android.os.Process.myUid()
        val rx0 = android.net.TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L)
        val tx0 = android.net.TrafficStats.getUidTxBytes(uid).coerceAtLeast(0L)
        delay(windowMs.coerceIn(500L, 5000L))
        val rx1 = android.net.TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L)
        val tx1 = android.net.TrafficStats.getUidTxBytes(uid).coerceAtLeast(0L)
        val deltaBytes = ((rx1 - rx0).coerceAtLeast(0L) + (tx1 - tx0).coerceAtLeast(0L))
        (deltaBytes * 1000L) / windowMs.coerceAtLeast(500L)
    }

    fun checkDeviceSafeForProbe(context: Context): Boolean {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            val memInfo = android.app.ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            if (memInfo.lowMemory) return false
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            val mode = audio?.mode ?: android.media.AudioManager.MODE_NORMAL
            if (mode == android.media.AudioManager.MODE_IN_CALL ||
                mode == android.media.AudioManager.MODE_IN_COMMUNICATION
            ) return false
            true
        } catch (_: Exception) {
            true
        }
    }

    /**
     * Pure Phase-1 candidate selector (no raw TCP-ms sorting):
     * Per panel: picks up to 2 fresh cached winners (composite score / lowest realDelay)
     * plus 1 exploration node (preferring direct non-tunnel nodes, max 1 tunnel node on cold start).
     */
    internal fun selectPhase1CandidatesForTier(
        nodes: List<VpnNode>,
        cachedLatencyProvider: (VpnNode) -> Long?,
        cachedLatencyAtProvider: (VpnNode) -> Long,
        cachedSpeedProvider: (VpnNode) -> Double?,
        nowMs: Long = System.currentTimeMillis(),
        perPanelQuota: Int = AutoSelectConfig.PHASE1_PER_PANEL,
        maxTotal: Int = AutoSelectConfig.PHASE1_MAX_TOTAL
    ): List<VpnNode> {
        if (nodes.isEmpty()) return emptyList()
        val byPanel = nodes.groupBy { it.panelId ?: it.panelName ?: "default" }
        val panelIds = byPanel.keys.toList()
        val picked = mutableListOf<VpnNode>()
        val pickedKeys = mutableSetOf<String>()

        fun tryAdd(n: VpnNode): Boolean {
            if (picked.size >= maxTotal) return false
            val key = nodeSpeedKey(n)
            if (pickedKeys.add(key)) {
                picked.add(n)
                return true
            }
            return false
        }

        val perPanelLeftovers = mutableMapOf<String, MutableList<VpnNode>>()
        for (pid in panelIds) {
            val panelNodes = byPanel[pid] ?: continue
            val freshWinners = panelNodes.filter { n ->
                val lat = cachedLatencyProvider(n) ?: 0L
                val testedAt = cachedLatencyAtProvider(n)
                lat in 1L..2500L && testedAt > 0L && (nowMs - testedAt) <= AutoSelectConfig.CACHE_TTL_MS
            }.sortedWith(
                compareByDescending<VpnNode> { n ->
                    val spd = cachedSpeedProvider(n) ?: 0.0
                    val lat = cachedLatencyProvider(n) ?: 2500L
                    if (spd > 0.0) compositeAutoSelectScore(lat, spd) else 0.0
                }.thenBy { cachedLatencyProvider(it) ?: Long.MAX_VALUE }
            )

            val freshFailedKeys = panelNodes.filter { n ->
                val lat = cachedLatencyProvider(n) ?: 0L
                val testedAt = cachedLatencyAtProvider(n)
                lat < 0L && testedAt > 0L && (nowMs - testedAt) <= AutoSelectConfig.FAIL_PENALTY_TTL_MS
            }.map { nodeSpeedKey(it) }.toSet()

            val selectedForPanel = mutableListOf<VpnNode>()
            val chosenKeys = mutableSetOf<String>()
            // 1) Up to 2 fresh cached proven winners (if available)
            for (w in freshWinners.take(2)) {
                if (selectedForPanel.size < perPanelQuota && chosenKeys.add(nodeSpeedKey(w))) {
                    selectedForPanel.add(w)
                }
            }
            // 2) Explore / cold-start: prefer direct (non-tunnel) nodes, max 1 tunnel node
            var tunnelCount = selectedForPanel.count { isTunnelTagNode(it) }
            val explorePool = panelNodes.filter {
                val k = nodeSpeedKey(it)
                k !in chosenKeys && k !in freshFailedKeys
            }.sortedWith(
                compareBy<VpnNode> { isTunnelTagNode(it) }
                    .thenByDescending { isHighThroughputPreferredTransport(it) }
            )
            val leftovers = mutableListOf<VpnNode>()
            for (cand in explorePool) {
                val isTun = isTunnelTagNode(cand)
                if (selectedForPanel.size < perPanelQuota && (!isTun || tunnelCount < 1)) {
                    selectedForPanel.add(cand)
                    chosenKeys.add(nodeSpeedKey(cand))
                    if (isTun) tunnelCount++
                } else {
                    leftovers.add(cand)
                }
            }
            // 3) If still under quota (panel only has tunnel nodes), allow remaining non-failed nodes
            if (selectedForPanel.size < perPanelQuota) {
                val it = leftovers.iterator()
                while (it.hasNext() && selectedForPanel.size < perPanelQuota) {
                    val cand = it.next()
                    selectedForPanel.add(cand)
                    chosenKeys.add(nodeSpeedKey(cand))
                    it.remove()
                }
            }
            perPanelLeftovers[pid] = leftovers
            for (n in selectedForPanel) {
                if (picked.size < maxTotal) tryAdd(n)
            }
        }

        // Round-robin backfill up to maxTotal if fewer than 4 panels or small panels
        var added = true
        while (picked.size < maxTotal && added) {
            added = false
            for (pid in panelIds) {
                if (picked.size >= maxTotal) break
                val list = perPanelLeftovers[pid] ?: continue
                if (list.isNotEmpty()) {
                    if (tryAdd(list.removeAt(0))) added = true
                }
            }
        }
        return picked
    }

    /**
     * Pure Phase-2 background real-delay expansion selector:
     * Excludes Phase-1 nodes and fresh failure penalties; picks up to 4 untested/stale nodes per panel.
     */
    internal fun selectPhase2BackgroundCandidates(
        nodes: List<VpnNode>,
        alreadyTestedKeys: Set<String>,
        cachedLatencyProvider: (VpnNode) -> Long?,
        cachedLatencyAtProvider: (VpnNode) -> Long,
        nowMs: Long = System.currentTimeMillis(),
        perPanelQuota: Int = AutoSelectConfig.PHASE2_PER_PANEL,
        maxTotal: Int = AutoSelectConfig.PHASE2_MAX_TOTAL
    ): List<VpnNode> {
        val eligible = nodes.filter { n ->
            val key = nodeSpeedKey(n)
            if (key in alreadyTestedKeys) return@filter false
            val lat = cachedLatencyProvider(n) ?: 0L
            val at = cachedLatencyAtProvider(n)
            if (lat < 0L && at > 0L && (nowMs - at) <= AutoSelectConfig.FAIL_PENALTY_TTL_MS) return@filter false
            true
        }
        val byPanel = eligible.groupBy { it.panelId ?: it.panelName ?: "default" }
        val result = mutableListOf<VpnNode>()
        val seen = mutableSetOf<String>()
        val panelQueues = byPanel.mapValues { (_, list) ->
            list.sortedWith(
                compareBy<VpnNode> { n ->
                    val lat = cachedLatencyProvider(n) ?: 0L
                    val at = cachedLatencyAtProvider(n)
                    if (lat > 0L && at > 0L && (nowMs - at) <= AutoSelectConfig.CACHE_TTL_MS) 1 else 0
                }.thenBy { isTunnelTagNode(it) }
                    .thenBy { cachedLatencyProvider(it)?.takeIf { d -> d > 0L } ?: 9999L }
            ).take(perPanelQuota).toMutableList()
        }
        var progressed = true
        while (result.size < maxTotal && progressed) {
            progressed = false
            for ((_, queue) in panelQueues) {
                if (result.size >= maxTotal) break
                if (queue.isNotEmpty()) {
                    val n = queue.removeAt(0)
                    if (seen.add(nodeSpeedKey(n))) {
                        result.add(n)
                        progressed = true
                    }
                }
            }
        }
        return result
    }

    /**
     * Pure Phase-3 candidate selector: active node + top 4 by real HTTP-204 latency (1..600 ms),
     * encouraging panel diversity (>= 2 panels when within 80 ms of best).
     */
    internal fun selectPhase3SpeedCandidates(
        tierNodes: List<VpnNode>,
        activeNode: VpnNode,
        maxCandidates: Int = AutoSelectConfig.PHASE3_CANDIDATES
    ): List<VpnNode> {
        val activeKey = nodeSpeedKey(activeNode)
        val sortedValid = tierNodes
            .filter { it.latencyMs in 1L..AutoSelectConfig.PHASE3_MAX_DELAY_MS && nodeSpeedKey(it) != activeKey }
            .sortedBy { it.latencyMs }
        val result = mutableListOf(activeNode)
        val usedKeys = mutableSetOf(activeKey)
        val activePanel = activeNode.panelId ?: activeNode.panelName ?: "default"
        val usedPanels = mutableSetOf(activePanel)

        if (sortedValid.isNotEmpty() && result.size < maxCandidates) {
            val bestLat = sortedValid.first().latencyMs
            val diverseCand = sortedValid.firstOrNull {
                val p = it.panelId ?: it.panelName ?: "default"
                p !in usedPanels && (it.latencyMs - bestLat) <= AutoSelectConfig.PHASE3_DIVERSITY_WINDOW_MS
            }
            if (diverseCand != null && usedKeys.add(nodeSpeedKey(diverseCand))) {
                result.add(diverseCand)
                usedPanels.add(diverseCand.panelId ?: diverseCand.panelName ?: "default")
            }
        }
        for (c in sortedValid) {
            if (result.size >= maxCandidates) break
            if (usedKeys.add(nodeSpeedKey(c))) {
                result.add(c)
            }
        }
        return result
    }

    /**
     * Pure winner selection enforcing strict precedence:
     *   Special Mode Compatibility Rank  >  Download Throughput Speed (MB/s).
     * - Never downgrades compatibility rank for higher speed.
     * - Upgrades immediately to a strictly higher compatibility rank even at lower speed.
     * - Within equal compatibility rank, switches only if speed improves by >= 25% and >= 0.5 MB/s.
     */
    internal fun selectSpeedOptimizationWinner(
        orderedCandidates: List<VpnNode>,
        activeNode: VpnNode,
        speedResults: Map<String, Double>,
        compatRanks: Map<String, Int>
    ): VpnNode? {
        val activeKey = nodeSpeedKey(activeNode)
        val activeSpeed = speedResults[activeKey] ?: 0.0
        val activeRank = compatRanks[activeKey] ?: 0

        val bestCandidate = orderedCandidates
            .filter { (speedResults[nodeSpeedKey(it)] ?: 0.0) > 0.0 }
            .maxWithOrNull(
                compareBy<VpnNode> { compatRanks[nodeSpeedKey(it)] ?: 0 }
                    .thenBy { speedResults[nodeSpeedKey(it)] ?: 0.0 }
            ) ?: return null

        val bestKey = nodeSpeedKey(bestCandidate)
        if (bestKey == activeKey) return null

        val bestRank = compatRanks[bestKey] ?: 0
        val bestSpeed = speedResults[bestKey] ?: 0.0

        if (bestRank < activeRank) return null
        if (bestRank > activeRank) return bestCandidate

        return if ((bestSpeed > activeSpeed * 1.25) && (bestSpeed - activeSpeed >= 0.5)) {
            bestCandidate
        } else {
            null
        }
    }

    /**
     * Pure winner selection for quick connected Auto-Switch evaluation combining
     * filter compatibility rank + 2 MB throughput + realDelay with anti-flap hysteresis.
     */
    internal fun selectConnectedAutoSwitchWinner(
        orderedCandidates: List<VpnNode>,
        activeNode: VpnNode,
        speedResults: Map<String, Double>,
        delayResults: Map<String, Long>,
        compatRanks: Map<String, Int>,
        isVoiceCallEnabled: Boolean = false
    ): VpnNode? {
        val activeKey = nodeSpeedKey(activeNode)
        val activeSpeed = speedResults[activeKey] ?: 0.0
        val activeDelay = delayResults[activeKey] ?: activeNode.latencyMs
        val activeRank = compatRanks[activeKey] ?: 0
        val activeBlockedByVoice = isVoiceCallEnabled && isVoiceCallRestrictedNode(activeNode)

        fun compositeScore(node: VpnNode): Double {
            val key = nodeSpeedKey(node)
            val spd = speedResults[key] ?: 0.0
            val dly = (delayResults[key] ?: node.latencyMs).let { if (it > 0L) it else 2500L }
            return (spd * 10.0) - (dly / 50.0)
        }

        val viable = orderedCandidates.filter { n ->
            val key = nodeSpeedKey(n)
            val spd = speedResults[key] ?: 0.0
            val dly = delayResults[key] ?: n.latencyMs
            spd > 0.0 || dly > 0L
        }
        val bestCandidate = viable.maxWithOrNull(
            compareBy<VpnNode> { compatRanks[nodeSpeedKey(it)] ?: 0 }
                .thenBy { compositeScore(it) }
        ) ?: return null

        val bestKey = nodeSpeedKey(bestCandidate)
        if (bestKey == activeKey) return null

        val bestRank = compatRanks[bestKey] ?: 0
        val bestSpeed = speedResults[bestKey] ?: 0.0
        val bestDelay = delayResults[bestKey] ?: bestCandidate.latencyMs

        if (activeBlockedByVoice || activeRank == 0 && bestRank > 0 || activeSpeed <= 0.0) {
            return if (bestSpeed > 0.0 || bestDelay > 0L) bestCandidate else null
        }
        if (bestRank < activeRank) return null
        if (bestRank > activeRank) return bestCandidate

        val throughputGain = (bestSpeed >= activeSpeed * 1.25) && (bestSpeed - activeSpeed >= 0.4)
        val latencyGain = (bestSpeed >= activeSpeed * 0.85) &&
            activeDelay > 0L && bestDelay > 0L && (activeDelay - bestDelay >= 80L)
        return if (throughputGain || latencyGain) bestCandidate else null
    }

    internal enum class ProbeFailureStage(val code: String) {
        NO_NETWORK("no_network"),
        INVALID_ENDPOINT("invalid_endpoint"),
        TCP_UNREACHABLE("tcp_unreachable"),
        MISSING_CREDENTIALS("missing_credentials"),
        CONFIG_BUILD_FAILED("config_build_failed"),
        PROXY_HTTP_FAILED("proxy_http_failed"),
        CONNECTED_PROXY_FAILED("connected_proxy_failed")
    }

    internal fun isUdpProxyProtocol(node: VpnNode): Boolean {
        val proto = node.protocol.lowercase().trim()
        return proto in listOf("wireguard", "hysteria", "hysteria2", "hy2", "tuic") ||
            node.type.equals("udp", ignoreCase = true)
    }

    internal fun hasValidWireGuardCredentials(node: VpnNode): Boolean {
        val raw = node.rawLink ?: ""
        val q = if (raw.contains("?")) raw.substringAfter("?").substringBefore("#") else ""
        val hasSecret = !node.uuid.isNullOrBlank() || !node.password.isNullOrBlank() ||
            q.contains("secretKey=", ignoreCase = true) || q.contains("privateKey=", ignoreCase = true)
        val hasPub = !node.pbk.isNullOrBlank() ||
            q.contains("publicKey=", ignoreCase = true) || q.contains("publickey=", ignoreCase = true)
        return hasSecret && hasPub
    }

    internal suspend fun evaluateNodeDelayProbe(
        node: VpnNode,
        networkAvailable: Boolean,
        isTunnelRunning: Boolean,
        tcpCheck: suspend (String, Int, Int) -> Long,
        connectedProbe: suspend (VpnNode, Long) -> Long,
        disconnectedProbe: suspend (VpnNode, Long) -> Pair<Long, ProbeFailureStage?>,
        timeoutMs: Long = 6500L
    ): Pair<Long, ProbeFailureStage?> {
        if (!networkAvailable) return -1L to ProbeFailureStage.NO_NETWORK
        if (node.server.isBlank() || node.port <= 0) return -1L to ProbeFailureStage.INVALID_ENDPOINT

        val proto = node.protocol.lowercase().trim()
        if (proto == "wireguard" && !hasValidWireGuardCredentials(node)) {
            return -1L to ProbeFailureStage.MISSING_CREDENTIALS
        }

        // Fail fast when a TCP-based relay/server isn't even accepting TCP connections,
        // WITHOUT ever treating open TCP as a passing proxy delay.
        val isUdpProto = isUdpProxyProtocol(node)
        if (!isUdpProto) {
            val tcp = tcpCheck(node.server, node.port, timeoutMs.toInt().coerceIn(1000, 1800))
            if (tcp <= 0L) {
                return -1L to ProbeFailureStage.TCP_UNREACHABLE
            }
        }

        if (isTunnelRunning) {
            val connectedDelay = connectedProbe(node, timeoutMs.coerceIn(1500L, 4500L))
            return if (connectedDelay > 0L) {
                connectedDelay to null
            } else {
                -1L to ProbeFailureStage.CONNECTED_PROXY_FAILED
            }
        }

        return disconnectedProbe(node, timeoutMs)
    }

    /**
     * Measures single-candidate real HTTP delay through a stripped ephemeral Xray outbound config
     * (<2MB RAM, no geosite/geoip) safely while the main VPN tunnel is connected.
     * Never falls back to raw TCP handshakes so dead upstream/out-of-quota links fail cleanly.
     */
    suspend fun measureConnectedCandidateRealDelay(
        node: VpnNode,
        timeoutMs: Long = 2500L
    ): Long = withContext(Dispatchers.IO) {
        val proto = node.protocol.lowercase().trim()
        if (proto == "wireguard" && !hasValidWireGuardCredentials(node)) {
            return@withContext -1L
        }
        val isUdpProto = isUdpProxyProtocol(node)
        if (!isUdpProto) {
            val tcp = testTcpLatency(node.server, node.port, timeoutMs.toInt().coerceIn(1000, 1800))
            if (tcp <= 0L) {
                return@withContext -1L
            }
        }
        val minimalConfig = try {
            V2RayConfigBuilder.buildMinimalProbeConfig(node)
        } catch (_: Exception) {
            return@withContext -1L
        }
        val effectiveTimeout = timeoutMs.coerceIn(2000L, 5000L)
        val d1 = measureNativeDelayWithStrictTimeout(minimalConfig, TEST_URL_FALLBACK, effectiveTimeout)
        if (d1 > 0L) return@withContext d1
        val retryTimeout = effectiveTimeout.coerceIn(2000L, 4500L)
        val d2 = measureNativeDelayWithStrictTimeout(minimalConfig, TEST_URL_PRIMARY, retryTimeout)
        if (d2 > 0L) return@withContext d2
        -1L
    }

    private fun isPreferredGeminiGuardNode(node: VpnNode, preferredGuardNodes: List<VpnNode>): Boolean {
        val srv = node.server.trim()
        if (preferredGuardNodes.any { it.server.trim().equals(srv, ignoreCase = true) && it.port == node.port }) {
            return true
        }
        return com.asanvpn.app.data.NodeMetricsCache.getGeminiCompatibility(node)?.first == true
    }

    internal fun orderGoGuardCandidatesForGemini(
        nodes: List<VpnNode>,
        geminiRequested: Boolean,
        preferredGuardNodes: List<VpnNode> = emptyList()
    ): List<VpnNode> {
        if (!geminiRequested) return nodes
        val compatible = nodes.filter { !isGeminiRestrictedNode(it) }
        val pool = compatible.ifEmpty { nodes }
        return pool.sortedWith(
            compareByDescending<VpnNode> { isPreferredGeminiGuardNode(it, preferredGuardNodes) }
                .thenByDescending { isGeminiPreferredNode(it) }
                .thenBy { if (it.latencyMs > 0L) it.latencyMs else Long.MAX_VALUE }
        )
    }

    enum class NormalFallbackDecision {
        STAY_ON_CURRENT,
        SWITCH_TO_HIGHER_NON_XUI,
        SWITCH_TO_HEALTHY_XUI,
        FALLBACK_TO_GOGUARD
    }

    data class NormalFallbackEvaluationResult(
        val decision: NormalFallbackDecision,
        val targetNode: VpnNode? = null
    )

    /**
     * Evaluates the strict `normal` (عادی) fallback rule when Auto-Switch is ON:
     * 1. Non-3X-UI higher-priority panels (e.g. PasarGuard) win whenever any link connects.
     * 2. 3X-UI links stay/win whenever at least one tested 3X-UI link has latency <= 600ms AND speed >= 0.2 MB/s.
     * 3. GoGuard fallback is triggered ONLY when ALL non-3X-UI higher-priority links fail AND
     *    ALL evaluated 3X-UI links failed, timed out, exceed 600ms, or measure < 0.2 MB/s.
     */
    suspend fun evaluateNormal3xuiHealthAndFallback(
        context: Context,
        allNodes: List<VpnNode>,
        activeNode: VpnNode,
        isGeminiOptimizationEnabled: Boolean = false,
        enforceGeminiOnGoGuard: Boolean = isGeminiOptimizationEnabled,
        isVoiceCallOptimizationEnabled: Boolean = false,
        preferredGuardNodes: List<VpnNode> = emptyList(),
        forceFreshProbe: Boolean = false
    ): NormalFallbackEvaluationResult = withContext(Dispatchers.IO) {
        if (allNodes.isEmpty() || !isNetworkAvailable(context)) {
            return@withContext NormalFallbackEvaluationResult(NormalFallbackDecision.STAY_ON_CURRENT)
        }

        V2RayCoreManager.initCore(context.applicationContext)
        com.asanvpn.app.data.NodeMetricsCache.init(context.applicationContext)

        val usable = allNodes.filter { isUsableEgressNode(it) }.ifEmpty { allNodes }
        val goGuardNodes = usable.filter { com.asanvpn.app.util.PriorityManager.isGoGuardNode(it) }
        val minGoGuardPrio = goGuardNodes.mapNotNull { it.panelPriority }.minOrNull() ?: Int.MAX_VALUE
        val higherNonXui = usable.filter {
            !com.asanvpn.app.util.PriorityManager.isGoGuardNode(it) &&
                !com.asanvpn.app.util.PriorityManager.is3xuiNode(it) &&
                (it.panelPriority ?: 1) < minGoGuardPrio
        }
        val xuiNodes = usable.filter { com.asanvpn.app.util.PriorityManager.is3xuiNode(it) }
        val tunnelActive = V2RayCoreManager.isRunning

        suspend fun probeNodeDelay(node: VpnNode): Long {
            val isSameActive = node.remark.trim().equals(activeNode.remark.trim(), ignoreCase = true) ||
                (node.server == activeNode.server && node.port == activeNode.port)
            val delay = if (tunnelActive && isSameActive) {
                testConnectedRealLatency(timeoutMs = 2600L, context = context, node = node)
            } else if (tunnelActive) {
                measureConnectedCandidateRealDelay(node, timeoutMs = 2600L)
            } else {
                measureRealDelay(node, timeoutMs = 3500L, context = context)
            }
            node.latencyMs = delay
            com.asanvpn.app.data.NodeMetricsCache.saveLatency(node, delay)
            return delay
        }

        // 1. Check higher-priority non-3X-UI panels (e.g., PasarGuard)
        if (higherNonXui.isNotEmpty()) {
            val orderedHigher = higherNonXui.sortedBy { if (it.latencyMs > 0L) it.latencyMs else Long.MAX_VALUE }
            for (cand in orderedHigher.take(6)) {
                if (!isActive) return@withContext NormalFallbackEvaluationResult(NormalFallbackDecision.STAY_ON_CURRENT)
                if (isVoiceCallOptimizationEnabled && isVoiceCallRestrictedNode(cand)) continue
                if (isGeminiOptimizationEnabled && isGeminiRestrictedNode(cand)) continue
                val d = probeNodeDelay(cand)
                if (d > 0L) {
                    val isAlreadyActive = cand.remark.trim().equals(activeNode.remark.trim(), ignoreCase = true)
                    return@withContext if (isAlreadyActive) {
                        NormalFallbackEvaluationResult(NormalFallbackDecision.STAY_ON_CURRENT)
                    } else {
                        NormalFallbackEvaluationResult(NormalFallbackDecision.SWITCH_TO_HIGHER_NON_XUI, cand)
                    }
                }
            }
        }

        // 2. Evaluate 3X-UI links against strict thresholds: latency <= 600ms AND speed >= 0.2 MB/s
        if (xuiNodes.isNotEmpty()) {
            val activeIsXui = com.asanvpn.app.util.PriorityManager.is3xuiNode(activeNode)
            val xuiOrdered = buildList {
                if (activeIsXui) add(activeNode)
                xuiNodes
                    .filter { !(it.server == activeNode.server && it.port == activeNode.port && it.remark.equals(activeNode.remark, true)) }
                    .sortedBy { if (it.latencyMs > 0L) it.latencyMs else Long.MAX_VALUE }
                    .take(4)
                    .forEach { add(it) }
            }

            var bestHealthyXui: VpnNode? = null
            for (cand in xuiOrdered) {
                if (!isActive) return@withContext NormalFallbackEvaluationResult(NormalFallbackDecision.STAY_ON_CURRENT)
                if (isVoiceCallOptimizationEnabled && isVoiceCallRestrictedNode(cand)) continue
                if (isGeminiOptimizationEnabled && isGeminiRestrictedNode(cand)) continue
                val d = probeNodeDelay(cand)
                if (d <= 0L || d > com.asanvpn.app.util.PriorityManager.NORMAL_3XUI_MAX_LATENCY_MS) {
                    continue
                }
                val isSameActive = tunnelActive && (cand.remark.trim().equals(activeNode.remark.trim(), ignoreCase = true) ||
                    (cand.server == activeNode.server && cand.port == activeNode.port))
                val cachedSpeed = if (!forceFreshProbe && !isSameActive) {
                    cand.downloadSpeedMBs?.takeIf { it > 0.0 } ?: com.asanvpn.app.data.NodeMetricsCache.getSpeed(cand)
                } else null
                val measuredSpeed = cachedSpeed ?: measureDownloadSpeed(
                    node = cand,
                    payloadMB = 0.5,
                    timeoutMs = 5500L,
                    isActiveNode = isSameActive
                ) ?: 0.0
                cand.downloadSpeedMBs = measuredSpeed
                if (measuredSpeed > 0.0) {
                    com.asanvpn.app.data.NodeMetricsCache.saveSpeed(cand, measuredSpeed)
                }
                if (measuredSpeed >= com.asanvpn.app.util.PriorityManager.NORMAL_3XUI_MIN_SPEED_MBS) {
                    if (bestHealthyXui == null || measuredSpeed > (bestHealthyXui.downloadSpeedMBs ?: 0.0)) {
                        bestHealthyXui = cand
                    }
                    // Active 3X-UI passes both <= 600ms and >= 0.2 MB/s: stay cleanly!
                    if (isSameActive) {
                        return@withContext NormalFallbackEvaluationResult(NormalFallbackDecision.STAY_ON_CURRENT)
                    }
                }
            }

            if (bestHealthyXui != null) {
                return@withContext NormalFallbackEvaluationResult(NormalFallbackDecision.SWITCH_TO_HEALTHY_XUI, bestHealthyXui)
            }
        }

        // 3. Both non-3X-UI higher panels failed AND all evaluated 3X-UI links failed / >600ms / <0.2 MB/s:
        // GoGuard fallback is NOW eligible (when GoGuard nodes exist).
        if (goGuardNodes.isNotEmpty()) {
            val activeIsGoGuard = com.asanvpn.app.util.PriorityManager.isGoGuardNode(activeNode)
            val orderedGoGuard = orderGoGuardCandidatesForGemini(goGuardNodes, enforceGeminiOnGoGuard, preferredGuardNodes)
            val chosen = testPanelLinksForFastest(
                nodes = orderedGoGuard,
                isGeminiOptimizationEnabled = enforceGeminiOnGoGuard,
                isVoiceCallOptimizationEnabled = isVoiceCallOptimizationEnabled,
                preferredGuardNodes = preferredGuardNodes
            )
            if (chosen != null) {
                val sameActive = activeIsGoGuard && chosen.server == activeNode.server && chosen.port == activeNode.port
                return@withContext if (sameActive) {
                    NormalFallbackEvaluationResult(NormalFallbackDecision.STAY_ON_CURRENT)
                } else {
                    AppLogger.logUser("⚠️ لینک‌های اصلی کند یا غیرفعال هستند؛ سوییچ خودکار به مسیر پشتیبان (${chosen.remark})...")
                    NormalFallbackEvaluationResult(NormalFallbackDecision.FALLBACK_TO_GOGUARD, chosen)
                }
            }
        }

        NormalFallbackEvaluationResult(NormalFallbackDecision.STAY_ON_CURRENT)
    }

    /**
     * Quick 3-phase link evaluation executed when user turns Auto-Switch ON while VPN is connected:
     * 0. Filter active Priority tier by active special modes (Voice/UDP, Gemini).
     * 1. RealDelay triage across top 8 candidates + active node using stripped minimal probe config.
     * 2. Sequential 2.0 MB download speedtest across top 4 lowest-delay candidates + active node baseline.
     * 3. Composite filter + speed + latency scoring with anti-flap hysteresis.
     */
    suspend fun evaluateConnectedAutoSwitchQuick(
        context: Context,
        nodes: List<VpnNode>,
        activeNode: VpnNode,
        isGeminiOptimizationEnabled: Boolean = false,
        isVoiceCallOptimizationEnabled: Boolean = false,
        subscriptionTier: String = "normal",
        enforceGeminiOnGoGuard: Boolean = isGeminiOptimizationEnabled,
        preferredGuardNodes: List<VpnNode> = emptyList(),
        onNodeDelayTested: (VpnNode, Long) -> Unit = { _, _ -> },
        onNodeSpeedTested: (VpnNode, Double) -> Unit = { _, _ -> }
    ): VpnNode? = withContext(Dispatchers.IO) {
        if (nodes.isEmpty() || !isNetworkAvailable(context)) return@withContext null

        V2RayCoreManager.initCore(context.applicationContext)
        com.asanvpn.app.data.NodeMetricsCache.init(context.applicationContext)

        val usable = nodes.filter { isUsableEgressNode(it) }.ifEmpty { nodes }
        val activeIsGoGuard = com.asanvpn.app.util.PriorityManager.isGoGuardNode(activeNode)
        val activeTierPool = com.asanvpn.app.util.PriorityManager.filterNodesForActiveTier(
            nodes = usable,
            subscriptionTier = subscriptionTier,
            allowNormalGoGuardFallback = activeIsGoGuard
        ).ifEmpty { usable }
        val poolContainsGoGuard = activeTierPool.any { com.asanvpn.app.util.PriorityManager.isGoGuardNode(it) }
        val effectiveGemFilter = isGeminiOptimizationEnabled || (enforceGeminiOnGoGuard && poolContainsGoGuard)

        // Phase 0: Prune & order by active filters
        val filterPool = when {
            effectiveGemFilter && isVoiceCallOptimizationEnabled ->
                activeTierPool.filter { !isGeminiRestrictedNode(it) && !isVoiceCallRestrictedNode(it) }
            effectiveGemFilter ->
                activeTierPool.filter { !isGeminiRestrictedNode(it) }
            isVoiceCallOptimizationEnabled ->
                activeTierPool.filter { !isVoiceCallRestrictedNode(it) }
            else -> activeTierPool
        }.ifEmpty { activeTierPool }

        val rankedPool = filterPool.sortedWith(
            compareByDescending<VpnNode> {
                if (com.asanvpn.app.util.PriorityManager.isGoGuardNode(it) && enforceGeminiOnGoGuard && isPreferredGeminiGuardNode(it, preferredGuardNodes)) 1 else 0
            }.thenByDescending {
                getSpecialModeCompatibilityRank(it, effectiveGemFilter, isVoiceCallOptimizationEnabled)
            }.thenByDescending {
                isHighThroughputPreferredTransport(it)
            }.thenBy {
                if (it.latencyMs > 0L) it.latencyMs else Long.MAX_VALUE
            }
        )

        val activeKey = nodeSpeedKey(activeNode)
        val phase1Pool = mutableListOf(activeNode)
        for (c in rankedPool) {
            if (nodeSpeedKey(c) != activeKey && phase1Pool.none { it.server == c.server && it.port == c.port && it.remark == c.remark }) {
                phase1Pool.add(c)
                if (phase1Pool.size >= 8) break
            }
        }

        val delayResults = mutableMapOf<String, Long>()
        val compatRanks = mutableMapOf<String, Int>()
        val speedResults = mutableMapOf<String, Double>()

        AppLogger.logUser("🔍 ارزیابی سریع پینگ واقعی ${phase1Pool.size} لینک برگزیده...")

        // Phase 1: RealDelay triage (active node via live proxy, candidates via stripped minimal probe config)
        for (node in phase1Pool) {
            if (!isActive) return@withContext null
            val key = nodeSpeedKey(node)
            val isSameActive = (key == activeKey) || (node.server == activeNode.server && node.port == activeNode.port && node.remark.equals(activeNode.remark, ignoreCase = true))
            val delay = if (isSameActive && V2RayCoreManager.isRunning) {
                testConnectedRealLatency(timeoutMs = 2500L, context = context, node = node)
            } else {
                measureConnectedCandidateRealDelay(node, timeoutMs = 2500L)
            }
            delayResults[key] = delay
            if (delay > 0L) {
                node.latencyMs = delay
                com.asanvpn.app.data.NodeMetricsCache.saveLatency(node, delay)
                onNodeDelayTested(node, delay)
            }
            compatRanks[key] = getSpecialModeCompatibilityRank(node, isGeminiOptimizationEnabled, isVoiceCallOptimizationEnabled)
        }

        // Select top 4 lowest-delay responsive candidates + activeNode for 2 MB speedtest
        val shortlisted = mutableListOf(activeNode)
        phase1Pool
            .filter { nodeSpeedKey(it) != activeKey && (delayResults[nodeSpeedKey(it)] ?: -1L) > 0L }
            .sortedWith(
                compareByDescending<VpnNode> { compatRanks[nodeSpeedKey(it)] ?: 0 }
                    .thenBy { delayResults[nodeSpeedKey(it)] ?: Long.MAX_VALUE }
            )
            .take(4)
            .forEach { shortlisted.add(it) }

        // Phase 2: Sequential 2.0 MB download speedtest under benchmarkMutex
        if (V2RayCoreManager.isRunning && benchmarkMutex.isLocked) {
            Log.i(TAG, "benchmarkMutex busy during connected quick auto-switch; selecting by realDelay + compat")
            return@withContext selectConnectedAutoSwitchWinner(
                orderedCandidates = phase1Pool,
                activeNode = activeNode,
                speedResults = speedResults,
                delayResults = delayResults,
                compatRanks = compatRanks,
                isVoiceCallEnabled = isVoiceCallOptimizationEnabled
            )
        }

        benchmarkMutex.withLock {
            activeBackgroundProbeCount.incrementAndGet()
            try {
                val url2Mb = "https://speed.cloudflare.com/__down?bytes=$CONNECTED_QUICK_EVAL_BYTES"
                for ((idx, node) in shortlisted.withIndex()) {
                    if (!isActive) return@withContext null
                    val key = nodeSpeedKey(node)
                    val isSameActive = (key == activeKey) || (node.server == activeNode.server && node.port == activeNode.port && node.remark.equals(activeNode.remark, ignoreCase = true))
                    AppLogger.logUser("⚡ [${idx + 1}/${shortlisted.size}] تست سرعت ۲ مگابایتی [${node.remark}]...")

                    var measuredMBs: Double? = null
                    if (isSameActive && V2RayCoreManager.isRunning) {
                        measuredMBs = withTimeoutOrNull(11_000L) {
                            measureDownloadSpeedViaLocalProxy(url2Mb, CONNECTED_QUICK_EVAL_PAYLOAD_MB, 9500L)
                        } ?: withTimeoutOrNull(6000L) {
                            measureDownloadSpeedViaLocalProxy(SPEED_TEST_URL_LIGHTWEIGHT, 0.5, 5000L)
                        }
                    } else if (node.protocol.lowercase() != "wireguard") {
                        val minimalConfig = runCatching { V2RayConfigBuilder.buildMinimalProbeConfig(node) }.getOrNull()
                        if (minimalConfig != null) {
                            val d2 = measureNativeDelayWithStrictTimeout(minimalConfig, url2Mb, 10_000L)
                            if (d2 > 0L) {
                                measuredMBs = CONNECTED_QUICK_EVAL_PAYLOAD_MB / (d2 / 1000.0)
                            } else {
                                val dLite = measureNativeDelayWithStrictTimeout(minimalConfig, SPEED_TEST_URL_LIGHTWEIGHT, 5500L)
                                if (dLite > 0L) {
                                    measuredMBs = 0.5 / (dLite / 1000.0)
                                }
                            }
                        }
                    } else {
                        val cachedWgSpeed = com.asanvpn.app.data.NodeMetricsCache.getSpeed(node)
                        if (cachedWgSpeed != null && cachedWgSpeed > 0.0) measuredMBs = cachedWgSpeed
                    }

                    if (measuredMBs != null && measuredMBs > 0.0) {
                        speedResults[key] = measuredMBs
                        node.downloadSpeedMBs = measuredMBs
                        com.asanvpn.app.data.NodeMetricsCache.saveSpeed(node, measuredMBs)
                        onNodeSpeedTested(node, measuredMBs)
                        val rounded = (measuredMBs * 10).toInt() / 10.0
                        AppLogger.logUser("✅ سرعت ۲ مگابایتی [${node.remark}]: $rounded MB/s")
                    } else {
                        speedResults[key] = 0.0
                    }

                    lastBackgroundProbeCompletedAtMs = System.currentTimeMillis()
                    if (idx < shortlisted.lastIndex) {
                        kotlinx.coroutines.delay(200L)
                    }
                }
            } finally {
                lastBackgroundProbeCompletedAtMs = System.currentTimeMillis()
                activeBackgroundProbeCount.decrementAndGet()
            }
        }

        // Phase 3: Score & return winner (or check strict normal fallback if higher-prio / 3X-UI degraded)
        val tierWinner = selectConnectedAutoSwitchWinner(
            orderedCandidates = shortlisted,
            activeNode = activeNode,
            speedResults = speedResults,
            delayResults = delayResults,
            compatRanks = compatRanks,
            isVoiceCallEnabled = isVoiceCallOptimizationEnabled
        )
        if (com.asanvpn.app.util.PriorityManager.isNormalTier(subscriptionTier)) {
            val candidateToCheck = tierWinner ?: activeNode
            val candKey = nodeSpeedKey(candidateToCheck)
            val candDelay = delayResults[candKey] ?: candidateToCheck.latencyMs
            val candSpeed = speedResults[candKey] ?: candidateToCheck.downloadSpeedMBs
            if (activeIsGoGuard ||
                (com.asanvpn.app.util.PriorityManager.is3xuiNode(candidateToCheck) &&
                    !com.asanvpn.app.util.PriorityManager.is3xuiNodeHealthyForNormal(
                        candidateToCheck.copy(latencyMs = candDelay),
                        candSpeed
                    ))
            ) {
                val normalEval = evaluateNormal3xuiHealthAndFallback(
                    context = context,
                    allNodes = usable,
                    activeNode = activeNode,
                    isGeminiOptimizationEnabled = isGeminiOptimizationEnabled,
                    enforceGeminiOnGoGuard = enforceGeminiOnGoGuard,
                    isVoiceCallOptimizationEnabled = isVoiceCallOptimizationEnabled,
                    preferredGuardNodes = preferredGuardNodes,
                    forceFreshProbe = false
                )
                if (normalEval.decision != NormalFallbackDecision.STAY_ON_CURRENT && normalEval.targetNode != null) {
                    return@withContext normalEval.targetNode
                }
            }
        }
        tierWinner
    }

    /**
     * Connects IMMEDIATELY to the first verified working link (fast connect),
     * while continuing in the background to evaluate all candidates to switch
     * to the fastest one without keeping the user waiting.
     */
    /**
     * Priority-based Waterfall / Cascade Connect & Optimize:
     * 1. Groups candidate nodes strictly by panel priority (Priority 1 = highest, Priority 2 = next, etc.).
     * 2. Tests the highest-priority panel (Priority 1) first using REAL HTTP 204 tunnel delay.
     * 3. If ANY node in Priority 1 succeeds with a valid real delay (> 0):
     *    - Connects immediately to it (fast connect).
     *    - Optimizes within Priority 1 only.
     *    - HALTS the cascade completely (does NOT touch lower priority panels).
     * 4. If and ONLY if ALL nodes in Priority 1 fail/timeout (blocked/down):
     *    - Cascades to Priority 2, runs real delay testing on Priority 2 nodes.
     * 5. Repeats down the cascade for Priority 3, etc.
     */
    @JvmOverloads
    suspend fun connectFastAndOptimize(
        context: Context? = null,
        nodes: List<VpnNode>,
        isGeminiOptimizationEnabled: Boolean = false,
        isVoiceCallOptimizationEnabled: Boolean = false,
        onFirstOkNode: suspend (VpnNode) -> Unit,
        onFastestNodeFound: suspend (VpnNode) -> Unit,
        onNodePinged: (suspend (VpnNode, Long) -> Unit)? = null,
        subscriptionTier: String = "normal",
        enforceGeminiOnGoGuard: Boolean = isGeminiOptimizationEnabled,
        preferredGuardNodes: List<VpnNode> = emptyList()
    ) = withContext(Dispatchers.IO) {
        if (nodes.isEmpty()) return@withContext
        context?.let {
            V2RayCoreManager.initCore(it)
            com.asanvpn.app.data.NodeMetricsCache.init(it)
        }

        if (nodes.size == 1) {
            val single = nodes[0]
            if (isVoiceCallOptimizationEnabled && isVoiceCallRestrictedNode(single)) {
                AppLogger.logUser("⚠️ سرور [${single.remark}] فاقد پشتیبانی از تماس صوتی و UDP است.")
                return@withContext
            }
            val delay = measureRealDelay(single, 5000L)
            if (delay > 0) {
                single.latencyMs = delay
                com.asanvpn.app.data.NodeMetricsCache.saveLatency(single, delay)
                onNodePinged?.invoke(single, delay)
                if (isGeminiOptimizationEnabled) {
                    val cached = com.asanvpn.app.data.NodeMetricsCache.getGeminiCompatibility(single)
                    val gDelay = if (cached != null) {
                        if (cached.first) {
                            val lat = if (cached.second > 0) cached.second else delay
                            AppLogger.logUser("⚡ سرور [${single.remark}] سازگار با Gemini تایید شد (${lat}ms - از کش)")
                            lat
                        } else {
                            AppLogger.logUser("⚠️ سرور [${single.remark}] فاقد دسترسی به Gemini (ثبت در کش)")
                            -1L
                        }
                    } else {
                        val d = measureGeminiDelay(single, 4000L)
                        if (d <= 0) {
                            if (isGeminiRestrictedNode(single)) {
                                com.asanvpn.app.data.NodeMetricsCache.saveGeminiCompatibility(single, false, -1L)
                            }
                            AppLogger.logUser("⚠️ سرور [${single.remark}] در بررسی اولیه Gemini پاسخ نداد")
                        } else {
                            // Do NOT mark cached true here: measureGeminiDelay only tests transport reachability;
                            // real GeoIP/1060 verification happens live in testLiveGeminiConnectivity() after connecting.
                            AppLogger.logUser("🔍 اتصال اولیه شبکه به Gemini روی [${single.remark}] برقرار شد (${d}ms)؛ تایید نهایی پس از اتصال انجام می‌شود")
                        }
                        d
                    }
                    if (gDelay <= 0) return@withContext
                }
                single.latencyMs = delay
                onFirstOkNode(single)
                onFastestNodeFound(single)
            } else {
                AppLogger.logUser("⚠️ سرور [${single.remark}] پاسخ نداد.")
            }
            return@withContext
        }

        val usableNodes = nodes.filter { isUsableEgressNode(it) }
        val candidatePool = if (usableNodes.isNotEmpty()) usableNodes else nodes
        val isNormalAccount = com.asanvpn.app.util.PriorityManager.isNormalTier(subscriptionTier)

        // Group candidate nodes by panel priority; for `normal` accounts, ALWAYS test non-GoGuard tiers
        // completely before considering GoGuard fallback tiers.
        val priorityTiersList: List<Pair<Int, List<VpnNode>>> = if (isNormalAccount) {
            val nonGgTiers = candidatePool
                .filterNot { com.asanvpn.app.util.PriorityManager.isGoGuardNode(it) }
                .groupBy { it.panelPriority ?: 1 }
                .toSortedMap()
                .toList()
            val ggTiers = candidatePool
                .filter { com.asanvpn.app.util.PriorityManager.isGoGuardNode(it) }
                .groupBy { it.panelPriority ?: 3 }
                .toSortedMap()
                .toList()
            nonGgTiers + ggTiers
        } else {
            candidatePool.groupBy { it.panelPriority ?: 1 }.toSortedMap().toList()
        }
        val firstTierKey = priorityTiersList.firstOrNull()?.first ?: 1

        val firstConnected = AtomicBoolean(false)
        val hasSatisfiedSpecialOption = AtomicBoolean(false)
        val targetCompatRank = getTargetCompatibilityRank(isGeminiOptimizationEnabled || enforceGeminiOnGoGuard, isVoiceCallOptimizationEnabled)
        val bestCompatRank = java.util.concurrent.atomic.AtomicInteger(Int.MIN_VALUE)
        val bestHighThroughput = AtomicBoolean(false)
        val bestLatency = java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE)
        var bestNode: VpnNode? = null
        val fallbackBasicNodeRef = java.util.concurrent.atomic.AtomicReference<VpnNode?>(null)
        val slowXuiFallbackRef = java.util.concurrent.atomic.AtomicReference<VpnNode?>(null)

        // WATERFALL CASCADE LOOP:
        for ((tier, tierNodes) in priorityTiersList) {
            val isGoGuardTier = tierNodes.all { com.asanvpn.app.util.PriorityManager.isGoGuardNode(it) }
            if (isNormalAccount && isGoGuardTier && firstConnected.get()) {
                return@withContext
            }
            val tierGeminiEnabled = if (isGoGuardTier) (isGeminiOptimizationEnabled || enforceGeminiOnGoGuard) else isGeminiOptimizationEnabled
            val tierTargetRank = getTargetCompatibilityRank(tierGeminiEnabled, isVoiceCallOptimizationEnabled)
            if (!tierGeminiEnabled && !isVoiceCallOptimizationEnabled) {
                hasSatisfiedSpecialOption.set(true)
            }
            val tierPanels = tierNodes.mapNotNull { it.panelName?.trim() }.filter { it.isNotBlank() }.distinct()
            val tierName = when {
                isNormalAccount && isGoGuardTier -> "سرور پشتیبان"
                tierPanels.isEmpty() -> "پنل اولویت $tier"
                tierPanels.size == 1 -> tierPanels.first()
                tierPanels.size == 2 -> "${tierPanels[0]} و ${tierPanels[1]}"
                else -> "${tierPanels.take(2).joinToString("، ")} و ..."
            }
            val isTopPriority = (tier == firstTierKey)
            val tcpTimeout = if (isTopPriority) 2500 else 1200
            val realDelayTimeout = if (isTopPriority) 7000L else 3500L

            Log.i(TAG, "==> [Priority Cascade] Testing Priority Tier $tier ($tierName) with ${tierNodes.size} candidate nodes (timeout: ${realDelayTimeout}ms)...")
            AppLogger.logUser("🔍 بررسی سرورهای $tierName...")
            AppLogger.logAdmin("Testing Tier $tier ($tierName) with ${tierNodes.size} nodes")

            val needsSpecialOption = (tierGeminiEnabled || isVoiceCallOptimizationEnabled)

            val candidatePoolForTier = if (needsSpecialOption) {
                when {
                    tierGeminiEnabled && isVoiceCallOptimizationEnabled -> {
                        tierNodes.filter { !isGeminiRestrictedNode(it) && !isVoiceCallRestrictedNode(it) }
                    }
                    tierGeminiEnabled -> {
                        tierNodes.filter { !isGeminiRestrictedNode(it) }
                    }
                    isVoiceCallOptimizationEnabled -> {
                        tierNodes.filter { !isVoiceCallRestrictedNode(it) }
                    }
                    else -> tierNodes
                }
            } else {
                tierNodes
            }

            // If this tier has no compatible nodes for the requested option:
            if (candidatePoolForTier.isEmpty()) {
                Log.w(TAG, "Tier $tier ($tierName) has 0 compatible nodes for active filters. Cascading to next priority tier...")
                AppLogger.logUser("⚠️ سرورهای $tierName با فیلتر انتخابی سازگار نیستند؛ بررسی پنل بعدی...")
                if (fallbackBasicNodeRef.get() == null && !firstConnected.get()) {
                    for (basicNode in tierNodes.take(3)) {
                        val basicDelay = measureRealDelay(basicNode, 2500L)
                        if (basicDelay > 0) {
                            basicNode.latencyMs = basicDelay
                            synchronized(fallbackBasicNodeRef) {
                                val cur = fallbackBasicNodeRef.get()
                                if (cur == null || basicDelay < cur.latencyMs) {
                                    fallbackBasicNodeRef.set(basicNode)
                                }
                            }
                            break
                        }
                    }
                }
                continue
            }

            // Phase 1: Binary TCP reachability filter ONLY (never sort by TCP handshake ms — avoids Iranian relay-edge tunnel trap!)
            val tcpResults = candidatePoolForTier.map { node ->
                async {
                    val isUdpProto = node.protocol.lowercase() in listOf("wireguard", "hysteria", "hysteria2", "hy2", "tuic") ||
                            node.type.equals("udp", ignoreCase = true)
                    val reachable = if (isUdpProto) true else testTcpLatency(node.server, node.port, tcpTimeout) > 0
                    Pair(node, reachable)
                }
            }.awaitAll()

            val reachablePool = tcpResults.filter { it.second }.map { it.first }
            val phase1BasePool = if (reachablePool.isNotEmpty()) reachablePool else candidatePoolForTier
            val maxPerTier = if (needsSpecialOption && !isTopPriority) 12 else AutoSelectConfig.PHASE1_MAX_TOTAL
            val phase1Pool = if (tierGeminiEnabled || isVoiceCallOptimizationEnabled) {
                phase1BasePool.sortedWith(
                    compareByDescending<VpnNode> { isGoGuardTier && isPreferredGeminiGuardNode(it, preferredGuardNodes) }
                        .thenByDescending { tierGeminiEnabled && isGeminiPreferredNode(it) }
                        .thenByDescending { isVoiceCallOptimizationEnabled && isVoiceCallPreferredNode(it) }
                )
            } else {
                phase1BasePool
            }

            // Seed with cached proven winners (<=30 min realDelay/speed) + 1 explore node per panel (max 1 tunnel on cold start)
            val tierCandidatesToTest = selectPhase1CandidatesForTier(
                nodes = phase1Pool,
                cachedLatencyProvider = { com.asanvpn.app.data.NodeMetricsCache.getLatency(it, maxAgeMs = 0L) },
                cachedLatencyAtProvider = { com.asanvpn.app.data.NodeMetricsCache.getLatencyWithTimestamp(it, maxAgeMs = 0L)?.testedAtMs ?: 0L },
                cachedSpeedProvider = { com.asanvpn.app.data.NodeMetricsCache.getSpeedWithTimestamp(it, maxAgeMs = AutoSelectConfig.CACHE_TTL_MS)?.speedMBs },
                perPanelQuota = AutoSelectConfig.PHASE1_PER_PANEL,
                maxTotal = maxPerTier
            )

            val testSemaphore = Semaphore(2)
            val tierStartMs = System.currentTimeMillis()
            val tierSuccessCount = java.util.concurrent.atomic.AtomicInteger(0)
            // Probe high-throughput TLS/XHTTP transport nodes BEFORE legacy nodes so initial connect starts fast
            val (highThruCandidates, standardCandidates) = tierCandidatesToTest.partition {
                isHighThroughputPreferredTransport(it)
            }
            for (batch in listOf(highThruCandidates, standardCandidates)) {
                if (batch.isEmpty()) continue
                val fastEnough = firstConnected.get() &&
                    (hasSatisfiedSpecialOption.get() || bestCompatRank.get() >= tierTargetRank) &&
                    ((tierSuccessCount.get() >= 3 && bestLatency.get() < 200L) ||
                        (bestHighThroughput.get()) ||
                        (System.currentTimeMillis() - tierStartMs >= AutoSelectConfig.DELAY_TIMEOUT_MS))
                if (fastEnough) {
                    break
                }
                // Test Real Delay via Libv2ray HTTP 204 on this tier's Phase-1 candidates (safe concurrency=2)
                val phase1DelayTimeout = if (isTopPriority) AutoSelectConfig.DELAY_TIMEOUT_MS.coerceAtLeast(3500L) else realDelayTimeout
                coroutineScope {
                    batch.forEach { node ->
                        launch {
                        val realDelay = testSemaphore.withPermit {
                            measureRealDelay(node, phase1DelayTimeout)
                        }
                        node.latencyMs = realDelay
                        if (realDelay > 0) {
                            tierSuccessCount.incrementAndGet()
                            com.asanvpn.app.data.NodeMetricsCache.saveLatency(node, realDelay)
                            onNodePinged?.invoke(node, realDelay)

                            // Enforce 3X-UI > 600ms check on normal accounts BEFORE accepting Tier 1/2 so GoGuard fallback stays possible
                            if (isNormalAccount &&
                                com.asanvpn.app.util.PriorityManager.is3xuiNode(node) &&
                                realDelay > com.asanvpn.app.util.PriorityManager.NORMAL_3XUI_MAX_LATENCY_MS
                            ) {
                                Log.w(TAG, "Tier $tier 3X-UI node [${node.remark}] latency ${realDelay}ms > ${com.asanvpn.app.util.PriorityManager.NORMAL_3XUI_MAX_LATENCY_MS}ms; deferring to fallback check")
                                synchronized(slowXuiFallbackRef) {
                                    val curSlow = slowXuiFallbackRef.get()
                                    if (curSlow == null || realDelay < curSlow.latencyMs) {
                                        slowXuiFallbackRef.set(node)
                                    }
                                }
                                return@launch
                            }

                            var isNodeOptionCompatible = true
                            if (tierGeminiEnabled) {
                                val cached = com.asanvpn.app.data.NodeMetricsCache.getGeminiCompatibility(node)
                                val geminiDelay = if (cached != null) {
                                    if (cached.first) {
                                        val lat = if (cached.second > 0) cached.second else realDelay
                                        Log.i(TAG, "Tier $tier cached Gemini OK: [${node.remark}] (${lat}ms)")
                                        AppLogger.logUser("⚡ [${node.remark}] سازگار با Gemini (استفاده از کش: ${lat}ms)")
                                        lat
                                    } else {
                                        Log.i(TAG, "Tier $tier cached Gemini failed: [${node.remark}]")
                                        AppLogger.logUser("⚠️ [${node.remark}] فاقد دسترسی به Gemini (ثبت در کش - رد شد)")
                                        -1L
                                    }
                                } else {
                                    val measured = measureGeminiDelay(node, realDelayTimeout)
                                    if (measured <= 0) {
                                        if (isGeminiRestrictedNode(node)) {
                                            com.asanvpn.app.data.NodeMetricsCache.saveGeminiCompatibility(node, false, -1L)
                                        }
                                        Log.w(TAG, "Tier $tier candidate [${node.remark}] timed out or failed initial Gemini probe.")
                                        AppLogger.logUser("⚠️ سرور [${node.remark}] در بررسی اولیه Gemini پاسخ نداد")
                                        -1L
                                    } else {
                                        measured
                                    }
                                }

                                if (geminiDelay <= 0) {
                                    isNodeOptionCompatible = false
                                }
                            }

                            if (isVoiceCallOptimizationEnabled && isVoiceCallRestrictedNode(node)) {
                                isNodeOptionCompatible = false
                            }

                            if (!isNodeOptionCompatible) {
                                synchronized(fallbackBasicNodeRef) {
                                    val cur = fallbackBasicNodeRef.get()
                                    if (cur == null || realDelay < cur.latencyMs) {
                                        fallbackBasicNodeRef.set(node)
                                    }
                                }
                                return@launch
                            }

                            // This node passed pre-filters and real delay!
                            val nodeRank = getSpecialModeCompatibilityRank(
                                node = node,
                                isGeminiEnabled = tierGeminiEnabled,
                                isVoiceEnabled = isVoiceCallOptimizationEnabled
                            )
                            val nodeHighThroughput = isHighThroughputPreferredTransport(node) && realDelay <= 2500L
                            Log.i(TAG, "Tier $tier Verified OK: [${node.remark}] -> REAL latency: ${realDelay}ms (compatRank=$nodeRank/$tierTargetRank, hiThru=$nodeHighThroughput)")
                            AppLogger.logLinkTest(node.remark, realDelay, isSuccess = true)

                            var actionType = 0 // 0=none, 1=first, 2=higherCompat, 3=higherTransport, 4=faster
                            var prevRemark = "unknown"
                            var prevLat = 0L
                            var prevRank = Int.MIN_VALUE
                            synchronized(firstConnected) {
                                if (firstConnected.compareAndSet(false, true)) {
                                    bestNode = node
                                    bestCompatRank.set(nodeRank)
                                    bestHighThroughput.set(nodeHighThroughput)
                                    bestLatency.set(realDelay)
                                    if (nodeRank >= tierTargetRank) {
                                        hasSatisfiedSpecialOption.set(true)
                                    }
                                    actionType = 1
                                } else {
                                    val currentRank = bestCompatRank.get()
                                    val currentHighThroughput = bestHighThroughput.get()
                                    val higherCompat = nodeRank > currentRank
                                    val higherTransport = (nodeRank == currentRank) && nodeHighThroughput && !currentHighThroughput
                                    val sameTierAndFaster = (nodeRank == currentRank) && (nodeHighThroughput == currentHighThroughput) && (realDelay < bestLatency.get() - 25L)
                                    if (higherCompat || higherTransport || sameTierAndFaster) {
                                        prevRemark = bestNode?.remark ?: "unknown"
                                        prevLat = bestLatency.get()
                                        prevRank = currentRank
                                        bestNode = node
                                        bestCompatRank.set(nodeRank)
                                        bestHighThroughput.set(nodeHighThroughput)
                                        bestLatency.set(realDelay)
                                        if (nodeRank >= tierTargetRank) {
                                            hasSatisfiedSpecialOption.set(true)
                                        }
                                        actionType = when {
                                            higherCompat -> 2
                                            higherTransport -> 3
                                            else -> 4
                                        }
                                    }
                                }
                            }

                            when (actionType) {
                                1 -> {
                                    Log.i(TAG, ">> [Cascade SUCCESS] Connecting immediately to compatible Tier $tier server [${node.remark}] (${realDelay}ms)")
                                    AppLogger.logUser("🚀 انتخاب سرور پایدار [${node.remark}]")
                                    AppLogger.logAdmin("Cascade SUCCESS. Assigned node [${node.remark}]")
                                    onFirstOkNode(node)
                                }
                                2 -> {
                                    Log.i(TAG, ">> Upgrading to strictly higher compatibility server [${node.remark}] (rank=$nodeRank > $prevRank)")
                                    AppLogger.logUser("✨ سوییچ خودکار به سرور سازگارتر: [${node.remark}] (${realDelay}ms)")
                                    AppLogger.logAdmin("Cascade OPTIMIZE: [${node.remark}] (${realDelay}ms vs $prevRemark ${prevLat}ms)")
                                    onFastestNodeFound(node)
                                }
                                3 -> {
                                    Log.i(TAG, ">> [Cascade OPTIMIZE] Switching to high-throughput server [${node.remark}] (${realDelay}ms vs throttled $prevRemark ${prevLat}ms)")
                                    AppLogger.logUser("⚡ سوییچ خودکار به سرور پرسرعت: [${node.remark}] (${realDelay}ms)")
                                    AppLogger.logAdmin("Cascade OPTIMIZE high-throughput: [${node.remark}] (${realDelay}ms vs $prevRemark ${prevLat}ms)")
                                    onFastestNodeFound(node)
                                }
                                4 -> {
                                    Log.i(TAG, ">> [Cascade OPTIMIZE] Faster server found in Priority Tier $tier [${node.remark}] (${realDelay}ms vs $prevRemark ${prevLat}ms) -> Switching")
                                    AppLogger.logUser("⚡ تعویض به سرور سریع‌تر: [${node.remark}] (${realDelay}ms)")
                                    AppLogger.logAdmin("Cascade OPTIMIZE: [${node.remark}] (${realDelay}ms vs $prevRemark ${prevLat}ms)")
                                    onFastestNodeFound(node)
                                }
                            }
                        } else {
                            node.latencyMs = -1L
                            com.asanvpn.app.data.NodeMetricsCache.saveLatency(node, -1L)
                            onNodePinged?.invoke(node, -1L)
                            Log.d(TAG, "Tier $tier candidate failed: [${node.remark}]")
                            AppLogger.logLinkTest(node.remark, -1L, isSuccess = false)
                        }
                    }
                }
                }
            }

            // If user is connected AND special option is fully satisfied, stop cascade!
            if (firstConnected.get() && (hasSatisfiedSpecialOption.get() || bestCompatRank.get() >= tierTargetRank)) {
                Log.i(TAG, ">> [Cascade HALTED] Connected to compatible server in Priority Tier $tier ($tierName). Cascade complete.")
                AppLogger.logUser("✅ اتصال به سرورهای $tierName نهایی شد")
                AppLogger.logAdmin(">> [Cascade HALTED] Tier $tier successful.")
                return@withContext
            }

            Log.w(TAG, ">> [Cascade FAILOVER] Priority Tier $tier yielded no compatible working node. Cascading to next tier...")
            AppLogger.logUser("⚠️ سرور سازگار در $tierName یافت نشد. در حال بررسی اولویت بعدی...")
            AppLogger.logAdmin(">> [Cascade FAILOVER] Tier $tier skipped/timed out. Cascading to next tier.")
        }

        // Fallback if higher-prio / GoGuard failed cleanly, e.g. slow (>600ms) 3X-UI node or incompatible basic node
        val lastResort = fallbackBasicNodeRef.get() ?: slowXuiFallbackRef.get()
        if (!firstConnected.get() && lastResort != null) {
            firstConnected.set(true)
            AppLogger.logUser("⚠️ سرور اصلی با شرایط ایده‌آل یافت نشد؛ اتصال اضطراری به [${lastResort.remark}] برقرار شد.")
            AppLogger.logAdmin("Cascade fallback to reachable node [${lastResort.remark}]")
            onFirstOkNode(lastResort)
            return@withContext
        }

        // If ALL priority tiers failed real delay test, NEVER fake a connection! Keep disconnected.
        if (!firstConnected.get()) {
            Log.w(TAG, ">> [Cascade EXHAUSTED] All nodes across all tiers failed real delay test.")
            AppLogger.logUser("❌ هیچ سرور فعالی پاسخ نداد. لطفاً وضعیت اینترنت را بررسی نمایید.")
            AppLogger.logAdmin("Cascade EXHAUSTED. All candidate nodes timed out.")
        }
    }

    /**
     * Finds the fastest, verified working proxy using REALTIME HTTP roundtrip latency
     * through the V2Ray/Xray tunnel rather than a simple TCP handshake, adhering strictly
     * to panel waterfall priority.
     */
    internal fun isHighThroughputPreferredTransport(node: VpnNode): Boolean {
        val net = node.type?.lowercase() ?: ""
        val sec = node.security?.lowercase() ?: ""
        return node.port == 2082 || (net in listOf("xhttp", "splithttp") && sec == "tls")
    }

    suspend fun findFastestNode(context: Context? = null, nodes: List<VpnNode>): VpnNode = withContext(Dispatchers.IO) {
        if (nodes.isEmpty()) throw IllegalArgumentException("Node list is empty")
        if (nodes.size == 1) return@withContext nodes[0]

        context?.let { V2RayCoreManager.initCore(it) }

        val usableNodes = nodes.filter { isUsableEgressNode(it) }
        val candidatePool = if (usableNodes.isNotEmpty()) usableNodes else nodes

        val priorityTiers = candidatePool
            .groupBy { it.panelPriority ?: 1 }
            .toSortedMap()

        val semaphore = Semaphore(6)

        // Waterfall cascade: test each priority tier in order
        for ((tier, tierNodes) in priorityTiers) {
            val tierName = tierNodes.firstOrNull()?.panelName ?: "اولویت $tier"
            val isTopPriority = (tier == priorityTiers.firstKey())
            val tcpTimeout = if (isTopPriority) 2500 else 1200
            val realDelayTimeout = if (isTopPriority) 7000L else 3500L

            Log.i(TAG, "findFastestNode: Checking Priority Tier $tier ($tierName, ${tierNodes.size} nodes, timeout: ${realDelayTimeout}ms)")

            val tcpResults = tierNodes.map { node ->
                async {
                    val isUdpProto = node.protocol.lowercase() in listOf("hysteria", "hysteria2", "hy2") ||
                            node.type.equals("udp", ignoreCase = true)
                    val tcp = if (isUdpProto) 50L else testTcpLatency(node.server, node.port, tcpTimeout)
                    Pair(node, tcp)
                }
            }.awaitAll()

            val responsive = tcpResults.filter { it.second > 0 }.sortedBy { it.second }.map { it.first }
            val poolToTest = if (responsive.isNotEmpty()) responsive.take(8) else tierNodes.take(8)

            val realResults = poolToTest.map { node ->
                async {
                    semaphore.withPermit {
                        val realDelay = measureRealDelay(node, realDelayTimeout)
                        node.latencyMs = realDelay
                        Pair(node, realDelay)
                    }
                }
            }.awaitAll()

            val workingNode = realResults.filter { it.second > 0 }
                .sortedWith(
                    compareByDescending<Pair<VpnNode, Long>> {
                        isHighThroughputPreferredTransport(it.first) && it.second <= 2500L
                    }.thenBy { it.second }
                )
                .firstOrNull()
            if (workingNode != null) {
                Log.i(TAG, "findFastestNode: Selected fastest verified proxy in Priority Tier $tier: [${workingNode.first.remark}] with REAL delay ${workingNode.second}ms")
                return@withContext workingNode.first
            }

            Log.w(TAG, "findFastestNode: All nodes in Priority Tier $tier failed real delay test. Cascading to next tier...")
        }

        val fallback = candidatePool[0]
        Log.w(TAG, "findFastestNode: No proxy passed real delay test across all tiers; using fallback [${fallback.remark}]")
        return@withContext fallback
    }

    /**
     * Backward compatible overload without context
     */
    suspend fun findFastestNode(nodes: List<VpnNode>): VpnNode {
        return findFastestNode(null, nodes)
    }

    /**
     * Auto-Failover Cascade when a link drops:
     * 1. Groups candidate nodes strictly by panel (prioritizing the current panel first, then by priority).
     * 2. Tests ALL links in the panel (no raw TCP prescan to avoid false negatives in filtered networks).
     * 3. As soon as ONE link connects with valid real delay (> 0):
     *    - Chooses it immediately!
     *    - Halts testing for that panel.
     *    - Returns the chosen link.
     * 4. If all links in the panel fail/timeout:
     *    - Goes to the next panel and tests all its links, and so on.
     */
    @JvmOverloads
    internal fun filterFailoverCandidatePool(
        allNodes: List<VpnNode>,
        currentNodeRemark: String?,
        restrictToSamePanelOnly: Boolean = false,
        excludeRemarks: Set<String> = emptySet(),
        subscriptionTier: String = "normal",
        isManualMode: Boolean = restrictToSamePanelOnly
    ): List<VpnNode> {
        val normalizedCurrent = (currentNodeRemark ?: "").trim()
        val normalizedExcluded = excludeRemarks.map { it.trim().lowercase() }.toSet()
        val isNormalManual = isManualMode && com.asanvpn.app.util.PriorityManager.isNormalTier(subscriptionTier)
        val tierFilteredAll = if (isNormalManual) {
            com.asanvpn.app.util.PriorityManager.filterUiVisibleNodes(allNodes, subscriptionTier)
        } else {
            allNodes
        }
        val usable = tierFilteredAll.filter {
            val r = it.remark.trim()
            isUsableEgressNode(it) &&
                !r.equals(normalizedCurrent, ignoreCase = true) &&
                r.lowercase() !in normalizedExcluded
        }
        val basePool = if (usable.isNotEmpty()) usable else tierFilteredAll.filter {
            val r = it.remark.trim()
            !r.equals(normalizedCurrent, ignoreCase = true) &&
                r.lowercase() !in normalizedExcluded
        }

        val activeNode = allNodes.firstOrNull { it.remark.trim().equals(normalizedCurrent, ignoreCase = true) }
        val activePanelId = activeNode?.panelId?.trim()?.takeIf { it.isNotBlank() }
        val activePanelName = activeNode?.panelName?.trim()?.takeIf { it.isNotBlank() }

        return if (restrictToSamePanelOnly && (activePanelId != null || activePanelName != null)) {
            basePool.filter { node ->
                when {
                    activePanelId != null && !node.panelId.isNullOrBlank() -> node.panelId.trim().equals(activePanelId, ignoreCase = true)
                    activePanelName != null && !node.panelName.isNullOrBlank() -> node.panelName.trim().equals(activePanelName, ignoreCase = true)
                    else -> false
                }
            }
        } else {
            basePool
        }
    }

    @JvmOverloads
    suspend fun findNextWorkingNodeCascade(
        allNodes: List<VpnNode>,
        currentNodeRemark: String?,
        isGeminiOptimizationEnabled: Boolean = false,
        isVoiceCallOptimizationEnabled: Boolean = false,
        restrictToSamePanelOnly: Boolean = false,
        excludeRemarks: Set<String> = emptySet(),
        onStatusLog: (String) -> Unit = {},
        subscriptionTier: String = "normal",
        isManualMode: Boolean = restrictToSamePanelOnly,
        enforceGeminiOnGoGuard: Boolean = isGeminiOptimizationEnabled,
        preferredGuardNodes: List<VpnNode> = emptyList()
    ): VpnNode? = withContext(Dispatchers.IO) {
        val candidatePool = filterFailoverCandidatePool(
            allNodes = allNodes,
            currentNodeRemark = currentNodeRemark,
            restrictToSamePanelOnly = restrictToSamePanelOnly,
            excludeRemarks = excludeRemarks,
            subscriptionTier = subscriptionTier,
            isManualMode = isManualMode
        )
        if (candidatePool.isEmpty()) {
            Log.w(TAG, "findNextWorkingNodeCascade: No candidate nodes found (restrictSamePanel=$restrictToSamePanelOnly)")
            return@withContext null
        }

        data class PanelGroup(
            val priority: Int,
            val identifier: String,
            val name: String,
            val isGoGuard: Boolean,
            val nodes: List<VpnNode>
        )

        val isNormalAccount = com.asanvpn.app.util.PriorityManager.isNormalTier(subscriptionTier)
        val groupedPanels = candidatePool
            .groupBy { (it.panelPriority ?: 1) to (it.panelId ?: it.panelName ?: "default") }
            .map { (key, nodes) ->
                val isGg = nodes.all { com.asanvpn.app.util.PriorityManager.isGoGuardNode(it) }
                val rawName = nodes.firstOrNull()?.panelName ?: "پنل اولویت ${key.first}"
                PanelGroup(
                    priority = key.first,
                    identifier = key.second,
                    name = if (isNormalAccount && isGg) "سرور پشتیبان" else rawName,
                    isGoGuard = isGg,
                    nodes = nodes
                )
            }

        // For `normal` accounts: always check non-GoGuard panels (non-3X-UI then 3X-UI) strictly before GoGuard!
        val orderedPanels = if (isNormalAccount) {
            groupedPanels.sortedWith(
                compareBy<PanelGroup> { it.isGoGuard }
                    .thenBy { it.priority }
                    .thenBy { it.nodes.any { n -> com.asanvpn.app.util.PriorityManager.is3xuiNode(n) } }
            )
        } else {
            groupedPanels.sortedBy { it.priority }
        }

        Log.i(TAG, "findNextWorkingNodeCascade: Starting failover search across ${orderedPanels.size} panels...")

        var deferredXuiFallback: VpnNode? = null
        for (panel in orderedPanels) {
            if (isNormalAccount && panel.isGoGuard && isManualMode) continue
            val panelName = panel.name
            val panelNodes = panel.nodes
            val panelGeminiEnabled = if (panel.isGoGuard) (isGeminiOptimizationEnabled || enforceGeminiOnGoGuard) else isGeminiOptimizationEnabled
            Log.i(TAG, ">> Failover: Testing ALL ${panelNodes.size} links in panel [$panelName] (Priority ${panel.priority}) for fastest candidate...")
            onStatusLog("🔍 بررسی تمام سرورهای $panelName برای یافتن سریع‌ترین...")

            val chosenNode = testPanelLinksForFastest(
                nodes = panelNodes,
                isGeminiOptimizationEnabled = panelGeminiEnabled,
                isVoiceCallOptimizationEnabled = isVoiceCallOptimizationEnabled,
                preferredGuardNodes = if (panel.isGoGuard) preferredGuardNodes else emptyList()
            )

            if (chosenNode != null) {
                val isNormalXui = isNormalAccount && !isManualMode && com.asanvpn.app.util.PriorityManager.is3xuiNode(chosenNode)
                if (isNormalXui) {
                    val cachedSpd = chosenNode.downloadSpeedMBs?.takeIf { it > 0.0 }
                        ?: com.asanvpn.app.data.NodeMetricsCache.getSpeed(chosenNode)
                    val tooHighLatency = chosenNode.latencyMs > com.asanvpn.app.util.PriorityManager.NORMAL_3XUI_MAX_LATENCY_MS
                    val tooSlowSpeed = cachedSpd != null && cachedSpd < com.asanvpn.app.util.PriorityManager.NORMAL_3XUI_MIN_SPEED_MBS
                    if (tooHighLatency || tooSlowSpeed) {
                        if (deferredXuiFallback == null) deferredXuiFallback = chosenNode
                        Log.w(TAG, ">> Failover: Deferring degraded 3X-UI [${chosenNode.remark}] (lat=${chosenNode.latencyMs}ms, spd=$cachedSpd) until fallback panels checked")
                        onStatusLog("⚠️ لینک‌های $panelName کند هستند (تاخیر ${chosenNode.latencyMs}ms)؛ بررسی مسیر بعدی...")
                        continue
                    }
                }
                Log.i(TAG, ">> Failover SUCCESS: Connected to fastest [${chosenNode.remark}] (${chosenNode.latencyMs}ms) in panel [$panelName]")
                return@withContext chosenNode
            }

            Log.w(TAG, ">> Failover: All ${panelNodes.size} links in panel [$panelName] failed. Moving to next panel...")
            onStatusLog("⚠️ هیچ‌یک از سرورهای $panelName پاسخ ندادند. در حال بررسی پنل بعدی...")
        }

        if (deferredXuiFallback != null) {
            Log.w(TAG, "findNextWorkingNodeCascade: GoGuard unavailable; using reachable slower 3X-UI fallback [${deferredXuiFallback.remark}]")
            return@withContext deferredXuiFallback
        }
        Log.w(TAG, "findNextWorkingNodeCascade: No responsive candidate found across all ${orderedPanels.size} panels")
        null
    }

    private suspend fun testPanelLinksForFastest(
        nodes: List<VpnNode>,
        isGeminiOptimizationEnabled: Boolean,
        isVoiceCallOptimizationEnabled: Boolean = false,
        preferredGuardNodes: List<VpnNode> = emptyList()
    ): VpnNode? = coroutineScope {
        val candidateNodes = when {
            isGeminiOptimizationEnabled && isVoiceCallOptimizationEnabled -> {
                val nonRestricted = nodes.filter { !isGeminiRestrictedNode(it) && !isVoiceCallRestrictedNode(it) }
                nonRestricted.sortedWith(
                    compareByDescending<VpnNode> { isPreferredGeminiGuardNode(it, preferredGuardNodes) }
                        .thenByDescending { isGeminiPreferredNode(it) && isVoiceCallPreferredNode(it) }
                        .thenByDescending { isVoiceCallPreferredNode(it) }
                        .thenByDescending { isGeminiPreferredNode(it) }
                )
            }
            isGeminiOptimizationEnabled -> {
                val nonRestricted = nodes.filter { !isGeminiRestrictedNode(it) }
                nonRestricted.sortedWith(
                    compareByDescending<VpnNode> { isPreferredGeminiGuardNode(it, preferredGuardNodes) }
                        .thenByDescending { isGeminiPreferredNode(it) }
                )
            }
            isVoiceCallOptimizationEnabled -> {
                val nonRestricted = nodes.filter { !isVoiceCallRestrictedNode(it) }
                nonRestricted.sortedWith(
                    compareByDescending<VpnNode> { isVoiceCallPreferredNode(it) }
                        .thenByDescending { !isVoiceCallUnverifiedHttpTransport(it) }
                )
            }
            else -> nodes
        }

        if (candidateNodes.isEmpty()) return@coroutineScope null

        // Step 1: Parallel TCP pre-scan for all candidates in this panel to instantly filter out dead servers
        val tcpResults = candidateNodes.map { node ->
            async {
                val isUdpProto = node.protocol.lowercase() in listOf("hysteria", "hysteria2", "hy2", "wireguard", "tuic") ||
                        node.type.equals("udp", ignoreCase = true)
                val tcp = if (isUdpProto) 50L else testTcpLatency(node.server, node.port, 1200)
                Pair(node, tcp)
            }
        }.awaitAll()

        val responsive = tcpResults.filter { it.second > 0 }.sortedWith(
            when {
                isGeminiOptimizationEnabled && isVoiceCallOptimizationEnabled -> {
                    compareByDescending<Pair<VpnNode, Long>> { isGeminiPreferredNode(it.first) && isVoiceCallPreferredNode(it.first) }
                        .thenByDescending { isVoiceCallPreferredNode(it.first) }
                        .thenByDescending { isGeminiPreferredNode(it.first) }
                        .thenBy { it.second }
                }
                isGeminiOptimizationEnabled -> {
                    compareByDescending<Pair<VpnNode, Long>> { isGeminiPreferredNode(it.first) }
                        .thenBy { it.second }
                }
                isVoiceCallOptimizationEnabled -> {
                    compareByDescending<Pair<VpnNode, Long>> { isVoiceCallPreferredNode(it.first) }
                        .thenByDescending { !isVoiceCallUnverifiedHttpTransport(it.first) }
                        .thenBy { it.second }
                }
                else -> compareBy { it.second }
            }
        ).map { it.first }
        val isConnectedFailover = V2RayCoreManager.isRunning
        val poolToTest = if (responsive.isNotEmpty()) {
            responsive.take(if (isConnectedFailover) 4 else 6)
        } else {
            candidateNodes.take(4)
        }
        val probeTimeoutMs = if (isConnectedFailover) 2600L else 3500L

        // Step 2: Test real end-to-end HTTP proxy delay concurrently on the top responsive candidates
        val responsiveNodes = java.util.Collections.synchronizedList(mutableListOf<VpnNode>())
        val firstWorkingFound = java.util.concurrent.atomic.AtomicBoolean(false)
        val jobs = poolToTest.map { node ->
            launch {
                val delay = measureRealDelay(node, timeoutMs = probeTimeoutMs)
                if (delay > 0) {
                    if (isGeminiOptimizationEnabled) {
                        val cached = com.asanvpn.app.data.NodeMetricsCache.getGeminiCompatibility(node)
                        val isGeminiOk = if (cached != null) {
                            cached.first
                        } else {
                            val measured = measureGeminiDelay(node, 2200L)
                            if (measured <= 0) {
                                if (isGeminiRestrictedNode(node)) {
                                    com.asanvpn.app.data.NodeMetricsCache.saveGeminiCompatibility(node, false, -1L)
                                }
                                false
                            } else true
                        }
                        if (!isGeminiOk) return@launch
                    }

                    node.latencyMs = delay
                    com.asanvpn.app.data.NodeMetricsCache.saveLatency(node, delay)
                    responsiveNodes.add(node)
                    firstWorkingFound.set(true)
                    AppLogger.logLinkTest(node.remark, delay, isSuccess = true)
                } else {
                    node.latencyMs = -1L
                    com.asanvpn.app.data.NodeMetricsCache.saveLatency(node, -1L)
                    AppLogger.logLinkTest(node.remark, -1L, isSuccess = false)
                }
            }
        }

        // Wait with grace period: if a fast node succeeds, allow 400ms for other competing candidates, then proceed!
        // When connected failover runs serialized minimal probes on a dead panel, give probes time to finish instead of aborting early.
        val waitBudgetMs = if (isConnectedFailover) 7500L else 4800L
        val startTime = System.currentTimeMillis()
        while (System.currentTimeMillis() - startTime < waitBudgetMs) {
            if (firstWorkingFound.get()) {
                kotlinx.coroutines.delay(400L)
                break
            }
            if (jobs.all { it.isCompleted }) break
            kotlinx.coroutines.delay(100L)
        }
        jobs.forEach { if (!it.isCompleted) it.cancel() }

        // Strictly prefer highest special-mode compatibility rank, then verified Gemini Guard match, then high-throughput TLS, then lowest latency
        val fastest = responsiveNodes.sortedWith(
            compareByDescending<VpnNode> {
                getSpecialModeCompatibilityRank(it, isGeminiOptimizationEnabled, isVoiceCallOptimizationEnabled)
            }.thenByDescending {
                if (isGeminiOptimizationEnabled && preferredGuardNodes.isNotEmpty()) isPreferredGeminiGuardNode(it, preferredGuardNodes) else false
            }.thenByDescending {
                isHighThroughputPreferredTransport(it) && it.latencyMs <= 2500L
            }.thenBy { it.latencyMs }
        ).firstOrNull()
        if (fastest != null) {
            Log.i(TAG, "Failover: Selected fastest link [${fastest.remark}] with latency ${fastest.latencyMs}ms (out of ${responsiveNodes.size} responsive nodes in panel)")
        }
        fastest
    }

    @JvmOverloads
    suspend fun findNextBestNode(
        nodes: List<VpnNode>,
        currentNodeRemark: String?,
        isGeminiOptimizationEnabled: Boolean = false,
        isVoiceCallOptimizationEnabled: Boolean = false,
        subscriptionTier: String = "normal",
        isManualMode: Boolean = false,
        enforceGeminiOnGoGuard: Boolean = isGeminiOptimizationEnabled,
        preferredGuardNodes: List<VpnNode> = emptyList()
    ): VpnNode? {
        return findNextWorkingNodeCascade(
            allNodes = nodes,
            currentNodeRemark = currentNodeRemark,
            isGeminiOptimizationEnabled = isGeminiOptimizationEnabled,
            isVoiceCallOptimizationEnabled = isVoiceCallOptimizationEnabled,
            subscriptionTier = subscriptionTier,
            isManualMode = isManualMode,
            enforceGeminiOnGoGuard = enforceGeminiOnGoGuard,
            preferredGuardNodes = preferredGuardNodes
        )
    }

    /**
     * Measures true end-to-end HTTP round-trip latency through the proxy tunnel using Libv2ray.
     * Tries primary Cloudflare endpoint first, and automatically falls back to Google generate_204
     * if primary times out or is blocked.
     * Also incorporates intelligent TCP handshake fallback to prevent false negative timeouts.
     * Returns true latency in milliseconds if working, or -1L if broken/blocked.
     */
    suspend fun measureRealDelay(node: VpnNode, timeoutMs: Long = 6500L, context: Context? = null): Long = withContext(Dispatchers.IO) {
        if (com.asanvpn.app.service.aether.AetherManager.isAetherNode(node)) {
            if (context != null && !isNetworkAvailable(context)) {
                return@withContext -1L
            }
            val probeDelay = if (context != null && com.asanvpn.app.service.aether.AetherManager.isBinaryAvailable(context)) {
                aetherProbeMutex.withLock {
                    com.asanvpn.app.service.aether.AetherManager.ensureReadyWithEscalation(
                        context = context,
                        isProbeOnly = true
                    )
                }
            } else {
                val aetherPort = com.asanvpn.app.service.aether.AetherManager.activeSocksPort
                val psiphonPort = com.asanvpn.app.service.psiphon.PsiphonManager.activeSocksPort
                when {
                    com.asanvpn.app.service.psiphon.PsiphonManager.isConnected && com.asanvpn.app.service.aether.AetherManager.isRunningHealthy() ->
                        com.asanvpn.app.service.aether.AetherManager.verifyEndToEndSocksConnectivity(psiphonPort, timeoutMs.coerceAtLeast(3500L))
                    com.asanvpn.app.service.aether.AetherManager.isRunningHealthy() ->
                        com.asanvpn.app.service.aether.AetherManager.verifyEndToEndSocksConnectivity(aetherPort, timeoutMs.coerceAtLeast(3500L))
                    else -> -1L
                }
            }
            if (probeDelay > 0L) {
                com.asanvpn.app.data.NodeMetricsCache.saveLatency(node, probeDelay)
                return@withContext probeDelay
            }
            // Preserve recent valid latency (< 3 min) instead of poisoning UI on transient jitter
            val cached = com.asanvpn.app.data.NodeMetricsCache.getLatencyWithTimestamp(node)
            if (cached != null && cached.latencyMs > 0L &&
                (System.currentTimeMillis() - cached.testedAtMs) < 180_000L
            ) {
                return@withContext cached.latencyMs
            }
            com.asanvpn.app.data.NodeMetricsCache.saveLatency(node, -1L)
            return@withContext -1L
        }

        val networkUp = if (context != null) isNetworkAvailable(context) else true
        val tunnelRunning = V2RayCoreManager.isRunning

        val (resultDelay, failureStage) = evaluateNodeDelayProbe(
            node = node,
            networkAvailable = networkUp,
            isTunnelRunning = tunnelRunning,
            tcpCheck = { host, port, tMs -> testTcpLatency(host, port, tMs) },
            connectedProbe = { target, tMs -> measureConnectedCandidateRealDelay(target, tMs) },
            disconnectedProbe = { target, tMs ->
                if (!isNativeProbeAllowedForNode(target)) {
                    Log.w(TAG, "Skipping native Libv2ray delay probe for 32-bit WireGuard [${target.remark}] to prevent gVisor unwind crash")
                    return@evaluateNodeDelayProbe -1L to ProbeFailureStage.PROXY_HTTP_FAILED
                }
                val configJson = try {
                    V2RayConfigBuilder.buildTestConfig(target)
                } catch (_: Exception) {
                    return@evaluateNodeDelayProbe -1L to ProbeFailureStage.CONFIG_BUILD_FAILED
                }
                val effectiveTimeout = tMs.coerceIn(1000L, 6500L)
                val d1 = measureNativeDelayWithStrictTimeout(configJson, TEST_URL_FALLBACK, effectiveTimeout)
                Log.d(TAG, "measureOutboundDelay fallback [${target.remark}]: $d1")
                if (d1 > 0L) {
                    return@evaluateNodeDelayProbe d1 to null
                }

                val d2 = measureNativeDelayWithStrictTimeout(configJson, TEST_URL_PRIMARY, effectiveTimeout)
                Log.d(TAG, "measureOutboundDelay primary [${target.remark}]: $d2")
                if (d2 > 0L) {
                    d2 to null
                } else {
                    // Never fall back to raw TCP handshake: if relay TCP is open while upstream panel/account
                    // is out of traffic or disabled, returning fake TCP ping blocks failover cascade.
                    Log.w(TAG, "measureRealDelay: [${target.remark}] HTTP proxy probe failed (d1=$d1, d2=$d2); marking unreachable (-1L)")
                    -1L to ProbeFailureStage.PROXY_HTTP_FAILED
                }
            },
            timeoutMs = timeoutMs
        )

        AppLogger.recordProbeOutcome(node, resultDelay, failureStage?.code)
        resultDelay
    }

    private fun measureDownloadSpeedViaLocalProxy(
        urlStr: String,
        payloadMB: Double,
        timeoutMs: Long
    ): Double? {
        return try {
            val httpProxy = java.net.Proxy(
                java.net.Proxy.Type.HTTP,
                java.net.InetSocketAddress.createUnresolved("127.0.0.1", 10809)
            )
            val client = sharedBaseHttpClient.newBuilder()
                .proxy(httpProxy)
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMs + 2000L, TimeUnit.MILLISECONDS)
                .build()
            val req = Request.Builder().url(urlStr).build()
            val startNs = System.nanoTime()
            var totalBytes = 0L
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val stream = resp.body?.byteStream() ?: return null
                val buffer = ByteArray(16384)
                while (true) {
                    val read = stream.read(buffer)
                    if (read <= 0) break
                    totalBytes += read
                }
            }
            val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.05)
            val measuredMB = if (totalBytes > 0L) totalBytes / (1024.0 * 1024.0) else payloadMB
            measuredMB / elapsedSec
        } catch (_: Exception) {
            null
        }
    }

    internal fun selectTopLowLatencyNodes(
        nodes: List<VpnNode>,
        limit: Int = AUTO_SPEED_TEST_TOP_LIMIT,
        isGeminiEnabled: Boolean = false,
        isVoiceEnabled: Boolean = false
    ): List<VpnNode> {
        if (nodes.isEmpty() || limit <= 0) return emptyList()
        val usable = nodes.filter { isUsableEgressNode(it) }.ifEmpty { nodes }
        val responsive = usable.filter { it.latencyMs > 0L }
        if (responsive.isEmpty()) return emptyList()

        val sorted = if (isGeminiEnabled || isVoiceEnabled) {
            responsive.sortedWith(
                compareByDescending<VpnNode> {
                    getSpecialModeCompatibilityRank(it, isGeminiEnabled, isVoiceEnabled)
                }.thenByDescending {
                    isHighThroughputPreferredTransport(it) && it.latencyMs <= 2500L
                }.thenBy { it.latencyMs }
            )
        } else {
            responsive.sortedWith(
                compareByDescending<VpnNode> {
                    isHighThroughputPreferredTransport(it) && it.latencyMs <= 2500L
                }.thenBy { it.latencyMs }
            )
        }
        return sorted.take(limit)
    }

    suspend fun testAllNodesLatency(
        nodes: List<VpnNode>,
        timeoutMs: Long = 3000L,
        concurrency: Int = 4,
        context: Context? = null,
        onNodePinged: (VpnNode, Long) -> Unit = { _, _ -> }
    ): List<VpnNode> = withContext(Dispatchers.IO) {
        if (nodes.isEmpty()) return@withContext emptyList()
        context?.let {
            V2RayCoreManager.initCore(it)
            com.asanvpn.app.data.NodeMetricsCache.init(it)
        }
        if (context != null && !isNetworkAvailable(context)) {
            return@withContext nodes
        }

        val sem = Semaphore(concurrency.coerceIn(1, 6))
        coroutineScope {
            nodes.map { node ->
                async {
                    val delay = sem.withPermit {
                        measureRealDelay(node, timeoutMs = timeoutMs, context = context)
                    }
                    node.latencyMs = delay
                    com.asanvpn.app.data.NodeMetricsCache.saveLatency(node, delay)
                    onNodePinged(node, delay)
                    node
                }
            }.awaitAll()
        }
    }

    suspend fun measureDownloadSpeed(
        node: VpnNode,
        payloadMB: Double = 1.0,
        timeoutMs: Long = 7000L,
        isActiveNode: Boolean = false
    ): Double? = withContext(Dispatchers.IO) {
        val isTunnelActive = V2RayCoreManager.isRunning
        if (com.asanvpn.app.service.aether.AetherManager.isAetherNode(node)) {
            val bytes = (resolveConnectedSafePayloadMB(payloadMB, isTunnelActive) * 1024 * 1024).toLong().coerceAtLeast(100_000L)
            val portToTest = when {
                com.asanvpn.app.service.psiphon.PsiphonManager.isConnected && com.asanvpn.app.service.aether.AetherManager.isRunningHealthy() ->
                    com.asanvpn.app.service.psiphon.PsiphonManager.activeSocksPort
                com.asanvpn.app.service.aether.AetherManager.isRunningHealthy() ->
                    com.asanvpn.app.service.aether.AetherManager.activeSocksPort
                else -> return@withContext if (isTunnelActive && isActiveNode) {
                    measureDownloadSpeedViaLocalProxy("https://speed.cloudflare.com/__down?bytes=$bytes", payloadMB, timeoutMs)
                } else null
            }
            val speed = com.asanvpn.app.service.aether.AetherManager.measureSocksDownloadSpeedMBs(
                socksPort = portToTest,
                payloadBytes = bytes,
                timeoutMs = timeoutMs.coerceAtLeast(8000L)
            )
            if (speed != null && speed > 0.0) {
                node.downloadSpeedMBs = speed
                com.asanvpn.app.data.NodeMetricsCache.saveSpeed(node, speed)
            }
            return@withContext speed
        }
        val effectivePayloadMB = resolveConnectedSafePayloadMB(payloadMB, isTunnelActive)
        val bytes = (effectivePayloadMB * 1024 * 1024).toLong().coerceAtLeast(100_000L)
        val attempts = buildList {
            add(Triple("https://speed.cloudflare.com/__down?bytes=$bytes", effectivePayloadMB, timeoutMs))
            if (effectivePayloadMB > 0.5) {
                add(Triple("https://speed.cloudflare.com/__down?bytes=500000", 0.5, minOf(timeoutMs, 4500L)))
            }
        }

        if (isTunnelActive && isActiveNode) {
            for ((url, attemptMB, attemptTimeoutMs) in attempts) {
                if (!isActive) return@withContext null
                val speedMBs = withTimeoutOrNull(attemptTimeoutMs + 1000L) {
                    measureDownloadSpeedViaLocalProxy(url, attemptMB, attemptTimeoutMs)
                }
                if (speedMBs != null && speedMBs > 0.0) {
                    node.downloadSpeedMBs = speedMBs
                    com.asanvpn.app.data.NodeMetricsCache.saveSpeed(node, speedMBs)
                    return@withContext speedMBs
                }
            }
            return@withContext null
        }

        val configJson = try {
            V2RayConfigBuilder.buildTestConfig(node)
        } catch (_: Exception) {
            return@withContext null
        }

        activeBackgroundProbeCount.incrementAndGet()
        try {
            for ((url, attemptMB, attemptTimeoutMs) in attempts) {
                if (!isActive) return@withContext null
                val delay = measureNativeDelayWithStrictTimeout(configJson, url, attemptTimeoutMs)
                if (delay > 0) {
                    val speedMBs = attemptMB / (delay / 1000.0)
                    node.downloadSpeedMBs = speedMBs
                    com.asanvpn.app.data.NodeMetricsCache.saveSpeed(node, speedMBs)
                    return@withContext speedMBs
                }
            }
            null
        } finally {
            lastBackgroundProbeCompletedAtMs = System.currentTimeMillis()
            activeBackgroundProbeCount.decrementAndGet()
        }
    }

    suspend fun measureUploadSpeed(
        node: VpnNode? = null,
        payloadMB: Double = 1.0,
        timeoutMs: Long = 15000L,
        isActiveNode: Boolean = false
    ): Double? = withContext(Dispatchers.IO) {
        val effectiveMB = payloadMB.coerceIn(0.5, 5.0)
        val totalBytes = (effectiveMB * 1024 * 1024).toLong().coerceAtLeast(100_000L)
        val mediaType = "application/octet-stream".toMediaType()
        val streamingBody = object : okhttp3.RequestBody() {
            override fun contentType() = mediaType
            override fun contentLength() = totalBytes
            override fun writeTo(sink: okio.BufferedSink) {
                val chunk = ByteArray(65536) { 0x58.toByte() }
                var remaining = totalBytes
                while (remaining > 0L) {
                    val toWrite = minOf(remaining, chunk.size.toLong()).toInt()
                    sink.write(chunk, 0, toWrite)
                    remaining -= toWrite
                }
            }
        }

        fun runUploadOverProxy(proxy: java.net.Proxy): Double? {
            return try {
                val client = sharedBaseHttpClient.newBuilder()
                    .proxy(proxy)
                    .connectTimeout(timeoutMs.coerceAtLeast(5000L), TimeUnit.MILLISECONDS)
                    .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .callTimeout(timeoutMs + 3000L, TimeUnit.MILLISECONDS)
                    .build()

                val request = Request.Builder()
                    .url("https://speed.cloudflare.com/__up")
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/120.0.0.0 Safari/537.36")
                    .header("Origin", "https://speed.cloudflare.com")
                    .header("Referer", "https://speed.cloudflare.com/")
                    .post(streamingBody)
                    .build()

                val t0 = System.nanoTime()
                client.newCall(request).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val elapsedSec = ((System.nanoTime() - t0) / 1_000_000_000.0).coerceAtLeast(0.05)
                        val speedMBs = effectiveMB / elapsedSec
                        if (node != null) {
                            node.uploadSpeedMBs = speedMBs
                            com.asanvpn.app.data.NodeMetricsCache.saveUploadSpeed(node, speedMBs)
                        }
                        return speedMBs
                    }
                }
                null
            } catch (e: Exception) {
                Log.d(TAG, "measureUploadSpeed failed on proxy $proxy: ${e.message}")
                null
            }
        }

        fun saveAndReturn(up: Double?): Double? {
            if (up != null && up > 0.0 && node != null) {
                node.uploadSpeedMBs = up
                com.asanvpn.app.data.NodeMetricsCache.saveUploadSpeed(node, up)
            }
            return up
        }

        if (node != null && com.asanvpn.app.service.aether.AetherManager.isAetherNode(node)) {
            val port = when {
                com.asanvpn.app.service.psiphon.PsiphonManager.isConnected && com.asanvpn.app.service.aether.AetherManager.isRunningHealthy() ->
                    com.asanvpn.app.service.psiphon.PsiphonManager.activeSocksPort
                com.asanvpn.app.service.aether.AetherManager.isRunningHealthy() ->
                    com.asanvpn.app.service.aether.AetherManager.activeSocksPort
                else -> return@withContext null
            }
            return@withContext saveAndReturn(
                runUploadOverProxy(java.net.Proxy(java.net.Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port)))
            )
        }

        if (V2RayCoreManager.isRunning && (node == null || isActiveNode)) {
            val up = runUploadOverProxy(java.net.Proxy(java.net.Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 10809)))
                ?: runUploadOverProxy(java.net.Proxy(java.net.Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 10808)))
            return@withContext saveAndReturn(up)
        }

        // True per-node upload benchmark via temporary non-TUN CoreController HTTP proxy when disconnected
        if (node != null && !V2RayCoreManager.isRunning) {
            if (!isNativeProbeAllowedForNode(node)) {
                return@withContext null
            }
            val freePort = try {
                java.net.ServerSocket(0).use { it.localPort }
            } catch (_: Exception) {
                0
            }
            if (freePort > 0) {
                var ephemeralCtrl: libv2ray.CoreController? = null
                try {
                    val testCfg = V2RayConfigBuilder.buildLocalHttpProxyTestConfig(node, freePort)
                    ephemeralCtrl = Libv2ray.newCoreController(object : libv2ray.CoreCallbackHandler {
                        override fun startup(): Long = 0L
                        override fun shutdown(): Long = 0L
                        override fun onEmitStatus(p0: Long, p1: String?): Long = 0L
                    })
                    ephemeralCtrl.startLoop(testCfg, 0)
                    kotlinx.coroutines.delay(350L)
                    return@withContext saveAndReturn(
                        runUploadOverProxy(
                            java.net.Proxy(java.net.Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", freePort))
                        )
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Per-node upload CoreController error for [${node.remark}]: ${e.message}")
                } finally {
                    runCatching { ephemeralCtrl?.stopLoop() }
                }
            }
        }
        null
    }

    /**
     * Tests download throughput (MB/s) of candidate nodes in the background sequentially without disconnecting.
     * Uses a lightweight payload per server (tested strictly one-by-one).
     * Takes up to [limit] candidate nodes (strictly 5 by default).
     * If Gemini mode is enabled, only candidate nodes passing Gemini verification are considered.
     * Returns a candidate node if it is significantly faster (at least 25% and >= 0.5 MB/s) than the active node,
     * or null if the active node is already best or testing cannot find a better candidate.
     */
    /**
     * Combined Post-Connect Optimization Cycle (Phase 2 + Phase 3):
     * - Phase 2: Real-delay expansion on up to 16 untested/stale Tier-1 nodes (concurrency=2, 2.5s timeout).
     * - Phase 3: Safe sequential (concurrency=1, 512 KB) speedtest on active + top 4 fastest real-delay nodes
     *            (hydrated from NodeMetricsCache), gated by low-memory, active call, 3s throughput <= 1000 KB/s,
     *            and 3-minute switch cooldown.
     */
    suspend fun runPostConnectOptimizationCycle(
        context: Context,
        tierNodes: List<VpnNode>,
        activeNode: VpnNode,
        alreadyTestedNodes: List<VpnNode> = emptyList(),
        isGeminiOptimizationEnabled: Boolean,
        isVoiceCallOptimizationEnabled: Boolean,
        lastSwitchAtMs: Long,
        allowSwitch: Boolean = true,
        onNodePinged: (suspend (VpnNode, Long) -> Unit)? = null,
        onNodeSpeedTested: ((VpnNode, Double) -> Unit)? = null
    ): VpnNode? = withContext(Dispatchers.IO) {
        if (tierNodes.isEmpty()) return@withContext null
        com.asanvpn.app.data.NodeMetricsCache.init(context.applicationContext)

        val eligibleTier = tierNodes.filter { n ->
            isUsableEgressNode(n) &&
                (!isGeminiOptimizationEnabled || !isGeminiRestrictedNode(n)) &&
                (!isVoiceCallOptimizationEnabled || !isVoiceCallRestrictedNode(n))
        }.ifEmpty { tierNodes }

        val alreadyTestedKeys = alreadyTestedNodes.map { nodeSpeedKey(it) }.toSet()

        // Phase 2: Background real-delay expansion (up to 16 nodes, concurrency=2)
        val phase2Targets = selectPhase2BackgroundCandidates(
            nodes = eligibleTier,
            alreadyTestedKeys = alreadyTestedKeys,
            cachedLatencyProvider = { com.asanvpn.app.data.NodeMetricsCache.getLatency(it, maxAgeMs = 0L) },
            cachedLatencyAtProvider = { com.asanvpn.app.data.NodeMetricsCache.getLatencyWithTimestamp(it, maxAgeMs = 0L)?.testedAtMs ?: 0L }
        )
        if (phase2Targets.isNotEmpty() && checkDeviceSafeForProbe(context)) {
            val sem = Semaphore(2)
            coroutineScope {
                phase2Targets.forEach { node ->
                    launch {
                        if (!isActive) return@launch
                        val d = sem.withPermit {
                            measureConnectedCandidateRealDelay(node, AutoSelectConfig.DELAY_TIMEOUT_MS)
                        }
                        node.latencyMs = d
                        com.asanvpn.app.data.NodeMetricsCache.saveLatency(node, d)
                        onNodePinged?.invoke(node, d)
                    }
                }
            }
        }

        if (!isActive) return@withContext null

        // Hydrate ALL Tier-1 nodes from NodeMetricsCache (fixes raw latencyMs=0 -> 9999L bug!)
        val hydratedTier = eligibleTier.map { node ->
            val latEntry = com.asanvpn.app.data.NodeMetricsCache.getLatencyWithTimestamp(node, maxAgeMs = AutoSelectConfig.CACHE_TTL_MS)
            val spdEntry = com.asanvpn.app.data.NodeMetricsCache.getSpeedWithTimestamp(node, maxAgeMs = AutoSelectConfig.CACHE_TTL_MS)
            val bestLat = when {
                node.latencyMs > 0L -> node.latencyMs
                latEntry != null && latEntry.latencyMs > 0L -> latEntry.latencyMs
                else -> node.latencyMs
            }
            val bestSpd = spdEntry?.speedMBs ?: node.downloadSpeedMBs
            node.copy(latencyMs = bestLat, downloadSpeedMBs = bestSpd)
        }
        val activeKey = nodeSpeedKey(activeNode)
        val hydratedActive = hydratedTier.firstOrNull { nodeSpeedKey(it) == activeKey } ?: activeNode.copy(
            latencyMs = com.asanvpn.app.data.NodeMetricsCache.getLatency(activeNode, maxAgeMs = AutoSelectConfig.CACHE_TTL_MS)?.takeIf { it > 0L } ?: activeNode.latencyMs,
            downloadSpeedMBs = com.asanvpn.app.data.NodeMetricsCache.getSpeedWithTimestamp(activeNode, maxAgeMs = AutoSelectConfig.CACHE_TTL_MS)?.speedMBs ?: activeNode.downloadSpeedMBs
        )

        // Phase 3: Select active + top 4 fastest real-delay nodes (with panel diversity)
        val phase3Candidates = selectPhase3SpeedCandidates(hydratedTier, hydratedActive)
        if (phase3Candidates.size <= 1) return@withContext null

        // Safety gate: low-RAM, active call, 3s throughput <= 1000 KB/s, 3m cooldown
        val nowMs = System.currentTimeMillis()
        val recentBps = sampleRecentThroughputBps(3000L)
        val safeDevice = checkDeviceSafeForProbe(context)
        val canProbe = safeDevice && recentBps <= AutoSelectConfig.BUSY_TRAFFIC_THRESHOLD_BPS
        val canSwitch = allowSwitch && isSafeToProbeOrSwitch(
            isLowMemory = !safeDevice,
            isInCall = false,
            recentThroughputBps = recentBps,
            lastSwitchAtMs = lastSwitchAtMs,
            nowMs = nowMs
        )

        val speeds = mutableMapOf<String, Double>()
        val delays = mutableMapOf<String, Long>()
        for (cand in phase3Candidates) {
            val k = nodeSpeedKey(cand)
            if (cand.latencyMs > 0L) delays[k] = cand.latencyMs
            val cachedSpd = com.asanvpn.app.data.NodeMetricsCache.getSpeedWithTimestamp(cand, maxAgeMs = AutoSelectConfig.CACHE_TTL_MS)?.speedMBs
            if (cachedSpd != null && cachedSpd > 0.0) {
                speeds[k] = cachedSpd
                onNodeSpeedTested?.invoke(cand, cachedSpd)
            }
        }

        // Sequential 512 KB speedtests (concurrency = 1) only when device/network is not busy
        if (canProbe && !benchmarkMutex.isLocked) {
            benchmarkMutex.withLock {
                activeBackgroundProbeCount.incrementAndGet()
                try {
                    val payloadMB = AutoSelectConfig.SPEED_PAYLOAD_BYTES / (1024.0 * 1024.0)
                    val speedUrl = "https://speed.cloudflare.com/__down?bytes=${AutoSelectConfig.SPEED_PAYLOAD_BYTES}"
                    for (cand in phase3Candidates) {
                        if (!isActive) return@withContext null
                        val k = nodeSpeedKey(cand)
                        if ((speeds[k] ?: 0.0) > 0.0) continue
                        val measured = if (k == activeKey && V2RayCoreManager.isRunning) {
                            withTimeoutOrNull(7000L) {
                                measureDownloadSpeedViaLocalProxy(speedUrl, payloadMB, 6000L)
                            }
                        } else if (!V2RayCoreManager.isRunning || checkDeviceSafeForProbe(context)) {
                            val cfg = try {
                                V2RayConfigBuilder.buildMinimalProbeConfig(cand)
                            } catch (_: Exception) {
                                null
                            }
                            if (cfg != null) {
                                val dMs = measureNativeDelayWithStrictTimeout(cfg, speedUrl, 6000L)
                                if (dMs > 0L) payloadMB / (dMs / 1000.0) else null
                            } else null
                        } else null

                        if (measured != null && measured > 0.0) {
                            speeds[k] = measured
                            com.asanvpn.app.data.NodeMetricsCache.saveSpeed(cand, measured)
                            onNodeSpeedTested?.invoke(cand.copy(downloadSpeedMBs = measured), measured)
                        }
                        lastBackgroundProbeCompletedAtMs = System.currentTimeMillis()
                    }
                } finally {
                    lastBackgroundProbeCompletedAtMs = System.currentTimeMillis()
                    activeBackgroundProbeCount.decrementAndGet()
                }
            }
        }

        if (!canSwitch) return@withContext null

        val activeDelay = delays[activeKey] ?: hydratedActive.latencyMs
        val activeSpeed = speeds[activeKey] ?: hydratedActive.downloadSpeedMBs ?: 0.0
        var bestWinner: VpnNode? = null
        var bestScore = compositeAutoSelectScore(activeDelay, activeSpeed)
        for (cand in phase3Candidates) {
            val k = nodeSpeedKey(cand)
            if (k == activeKey) continue
            val cDelay = delays[k] ?: cand.latencyMs
            val cSpeed = speeds[k] ?: 0.0
            if (shouldSwitchAutoSelect(activeDelay, activeSpeed, cDelay, cSpeed)) {
                val sc = compositeAutoSelectScore(cDelay, cSpeed)
                if (sc > bestScore) {
                    bestScore = sc
                    bestWinner = cand.copy(latencyMs = cDelay, downloadSpeedMBs = cSpeed)
                }
            }
        }
        bestWinner
    }

    suspend fun benchmarkCandidateThroughput(
        candidates: List<VpnNode>,
        activeNode: VpnNode,
        isGeminiOptimizationEnabled: Boolean = false,
        isVoiceCallOptimizationEnabled: Boolean = false,
        forceRefresh: Boolean = false,
        targetPayloadMB: Double = 5.0,
        limit: Int = 5,
        timeoutPerNodeMs: Long = 15000L,
        onNodeSpeedTested: ((VpnNode, Double) -> Unit)? = null
    ): VpnNode? = withContext(Dispatchers.IO) {
        if (candidates.isEmpty()) return@withContext null

        val isTunnelRunningAtStart = V2RayCoreManager.isRunning
        if (isTunnelRunningAtStart && benchmarkMutex.isLocked) {
            Log.i(TAG, "Skipping overlapping throughput benchmark while another benchmark is active on live tunnel")
            return@withContext null
        }

        benchmarkMutex.withLock {
            activeBackgroundProbeCount.incrementAndGet()
            try {
                val isTunnelActive = V2RayCoreManager.isRunning
                val effectiveTargetPayloadMB = resolveConnectedSafePayloadMB(targetPayloadMB, isTunnelActive)
                Log.i(TAG, "Starting sequential download throughput benchmark on ${candidates.size} nodes (payload=${effectiveTargetPayloadMB}MB, tunnelActive=$isTunnelActive)...")
                AppLogger.logUser("📊 شروع تست سرعت دانلود سرورها به صورت نوبتی در پس‌زمینه...")

                // unique node key -> speed (MB/s) & compatibility rank
                val speedResults = mutableMapOf<String, Double>()
                val compatRanks = mutableMapOf<String, Int>()

                // Ensure activeNode is evaluated first as baseline, followed by compatibility-prioritized candidates (up to limit)
                val prioritizedCandidates = if (isGeminiOptimizationEnabled || isVoiceCallOptimizationEnabled) {
                    candidates.sortedWith(
                        compareByDescending<VpnNode> {
                            getSpecialModeCompatibilityRank(it, isGeminiOptimizationEnabled, isVoiceCallOptimizationEnabled)
                        }.thenBy { if (it.latencyMs > 0) it.latencyMs else 9999L }
                    )
                } else {
                    candidates
                }

                val orderedCandidates = mutableListOf<VpnNode>()
                orderedCandidates.add(activeNode)
                for (c in prioritizedCandidates) {
                    val isSame = (c.remark.isNotBlank() && c.remark == activeNode.remark && c.panelId == activeNode.panelId) ||
                            (c.server == activeNode.server && c.port == activeNode.port)
                    if (!isSame && orderedCandidates.size < limit) {
                        if (orderedCandidates.none { it.server == c.server && it.port == c.port && it.remark == c.remark }) {
                            orderedCandidates.add(c)
                        }
                    }
                }

                // Sequential one-by-one testing
                for ((index, node) in orderedCandidates.withIndex()) {
                    if (!isActive) return@withContext null
                    val key = nodeSpeedKey(node)

                    // 1. ALWAYS enforce Voice & Gemini compatibility BEFORE checking cached speed!
                    if (isVoiceCallOptimizationEnabled && isVoiceCallRestrictedNode(node)) {
                        Log.w(TAG, "Speed test candidate [${node.remark}] skipped: voice call / UDP restricted")
                        AppLogger.logUser("⚠️ سرور [${node.remark}] فاقد پشتیبانی از تماس صوتی و UDP (رد شد)")
                        speedResults[key] = 0.0
                        compatRanks[key] = 0
                        continue
                    }

                    if (isGeminiOptimizationEnabled) {
                        val cachedGemini = com.asanvpn.app.data.NodeMetricsCache.getGeminiCompatibility(node)
                        val geminiDelay = if (!forceRefresh && cachedGemini != null) {
                            if (cachedGemini.first) cachedGemini.second else -1L
                        } else {
                            val delay = measureGeminiDelay(node, 3000L)
                            if (delay <= 0 && isGeminiRestrictedNode(node)) {
                                com.asanvpn.app.data.NodeMetricsCache.saveGeminiCompatibility(node, false, -1L)
                            }
                            delay
                        }
                        if (geminiDelay <= 0) {
                            AppLogger.logUser("⚠️ سرور [${node.remark}] فاقد دسترسی کامل به Gemini (رد شد)")
                            speedResults[key] = 0.0
                            compatRanks[key] = 0
                            continue
                        }
                    }

                    compatRanks[key] = getSpecialModeCompatibilityRank(
                        node = node,
                        isGeminiEnabled = isGeminiOptimizationEnabled,
                        isVoiceEnabled = isVoiceCallOptimizationEnabled
                    )

                    // Skip nodes that timed out or are unreachable
                    if (node.latencyMs < 0) {
                        Log.i(TAG, "Speed test candidate [${node.remark}] skipped: latency timed out")
                        speedResults[key] = 0.0
                        continue
                    }

                    // 2. Check cached download speed only AFTER confirming filter compatibility
                    if (!forceRefresh) {
                        val cachedSpeed = com.asanvpn.app.data.NodeMetricsCache.getSpeed(node)
                        if (cachedSpeed != null && cachedSpeed > 0.0) {
                            val roundedCached = (cachedSpeed * 10).toInt() / 10.0
                            node.downloadSpeedMBs = cachedSpeed
                            speedResults[key] = cachedSpeed
                            Log.i(TAG, "Using cached throughput for [${node.remark}]: ${roundedCached} MB/s (unchanged from panel)")
                            AppLogger.logUser("⚡ سرعت ذخیره‌شده [${node.remark}]: ${roundedCached} MB/s (از کش)")
                            onNodeSpeedTested?.invoke(node, cachedSpeed)
                            continue
                        }
                    }

                    val isActiveNodeCandidate = (node.remark.isNotBlank() && node.remark.equals(activeNode.remark, ignoreCase = true) && node.panelId == activeNode.panelId) ||
                            (node.server == activeNode.server && node.port == activeNode.port)
                    val tunnelCurrentlyRunning = V2RayCoreManager.isRunning

                    if (tunnelCurrentlyRunning && !isActiveNodeCandidate) {
                        Log.i(TAG, "Skipping ephemeral throughput probe for non-active candidate [${node.remark}] while live tunnel is active")
                        continue
                    }

                    AppLogger.logUser("⏳ [${index + 1}/${orderedCandidates.size}] در حال سنجش سرعت دانلود [${node.remark}]...")

                    val currentPayloadMB = resolveConnectedSafePayloadMB(effectiveTargetPayloadMB, tunnelCurrentlyRunning)
                    val bytes = (currentPayloadMB * 1024 * 1024).toLong().coerceAtLeast(200_000L)
                    val endpoints = listOf(
                        Pair("https://speed.cloudflare.com/__down?bytes=$bytes", currentPayloadMB),
                        Pair(SPEED_TEST_URL_PRIMARY, 1.0),
                        Pair(SPEED_TEST_URL_LIGHTWEIGHT, 0.5)
                    )

                    var measuredSpeedMBs: Double? = null
                    var measuredDurationMs: Long = 0L

                    if (tunnelCurrentlyRunning) {
                        // Measure active node directly through the live 127.0.0.1:10809 proxy (zero ephemeral Go cores).
                        for ((url, payloadMB) in endpoints) {
                            if (!isActive) return@withContext null
                            val t0 = System.currentTimeMillis()
                            val speed = withTimeoutOrNull(8000L) {
                                measureDownloadSpeedViaLocalProxy(url, payloadMB, 7000L)
                            }
                            if (speed != null && speed > 0.0) {
                                measuredSpeedMBs = speed
                                measuredDurationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                                break
                            }
                        }
                    } else {
                        val configJson = try {
                            V2RayConfigBuilder.buildTestConfig(node)
                        } catch (e: Exception) {
                            null
                        }
                        if (configJson == null) continue

                        for ((url, payloadMB) in endpoints) {
                            if (!isActive) return@withContext null
                            val delay = measureNativeDelayWithStrictTimeout(configJson, url, 6000L).let { if (it > 0) it else null }
                            if (delay != null && delay > 0) {
                                measuredDurationMs = delay
                                measuredSpeedMBs = payloadMB / (delay / 1000.0)
                                break
                            }
                        }
                    }

                    if (measuredSpeedMBs != null && measuredSpeedMBs > 0.0) {
                        val speedMBs = measuredSpeedMBs
                        val roundedSpeed = (speedMBs * 10).toInt() / 10.0
                        node.downloadSpeedMBs = speedMBs
                        speedResults[key] = speedMBs
                        // Save to persistent cache so future runs reuse this result as long as link is unchanged
                        com.asanvpn.app.data.NodeMetricsCache.saveSpeed(node, speedMBs)
                        onNodeSpeedTested?.invoke(node, speedMBs)
                        Log.i(TAG, "Throughput test [${node.remark}]: ${roundedSpeed} MB/s (${measuredDurationMs}ms) - Saved to cache")
                        AppLogger.logUser("⚡ نتیجه دانلود [${node.remark}]: ${roundedSpeed} MB/s (ذخیره در کش)")
                    } else {
                        Log.w(TAG, "Throughput test [${node.remark}] timed out or failed")
                        speedResults[key] = 0.0
                        AppLogger.logUser("⚠️ سنجش دانلود [${node.remark}] ناموفق بود")
                    }

                    lastBackgroundProbeCompletedAtMs = System.currentTimeMillis()
                    if (V2RayCoreManager.isRunning && index < orderedCandidates.lastIndex) {
                        kotlinx.coroutines.delay(300L)
                    }
                }

                val activeKey = nodeSpeedKey(activeNode)
                val activeSpeed = speedResults[activeKey] ?: 0.0
                val winner = selectSpeedOptimizationWinner(
                    orderedCandidates = orderedCandidates,
                    activeNode = activeNode,
                    speedResults = speedResults,
                    compatRanks = compatRanks
                )

                if (winner != null) {
                    val bestSpeed = speedResults[nodeSpeedKey(winner)] ?: 0.0
                    val roundedBest = (bestSpeed * 10).toInt() / 10.0
                    val roundedActive = (activeSpeed * 10).toInt() / 10.0
                    val bestRank = compatRanks[nodeSpeedKey(winner)] ?: 0
                    val activeRank = compatRanks[activeKey] ?: 0
                    if (bestRank > activeRank) {
                        Log.i(TAG, "Compatibility Priority Winner: [${winner.remark}] (rank $bestRank > $activeRank, speed ${roundedBest} MB/s)")
                        AppLogger.logUser("✨ سرور [${winner.remark}] به دلیل سازگاری کامل با فیلتر فعال انتخاب شد (${roundedBest} MB/s)")
                    } else {
                        Log.i(TAG, "Throughput Winner: [${winner.remark}] (${roundedBest} MB/s vs active [${activeNode.remark}] ${roundedActive} MB/s)")
                        AppLogger.logUser("🚀 سرور [${winner.remark}] با سرعت ${roundedBest} MB/s انتخاب شد (سریع‌تر از سرور فعلی با ${roundedActive} MB/s)")
                    }
                    return@withContext winner
                }

                val roundedActive = (activeSpeed * 10).toInt() / 10.0
                AppLogger.logUser("✅ بررسی سرعت دانلود تکمیل شد: سرور فعلی [${activeNode.remark}] با سرعت ${roundedActive} MB/s در وضعیت مطلوب قرار دارد.")
                null
            } finally {
                lastBackgroundProbeCompletedAtMs = System.currentTimeMillis()
                activeBackgroundProbeCount.decrementAndGet()
            }
        }
    }

    /**
     * Hourly 1 MB download test in Auto-Select mode across the top 10 fastest low-latency links.
     * Ensures latency metrics exist before selecting top 10 links and persists results to [NodeMetricsCache].
     */
    suspend fun runHourlyAutoSpeedTestCycle(
        context: Context,
        force: Boolean = false,
        onFasterWinner: (suspend (VpnNode) -> Unit)? = null
    ): Int = withContext(Dispatchers.IO) {
        val prefs = com.asanvpn.app.data.PreferencesManager(context.applicationContext)
        if (!prefs.isAutoServerMode) return@withContext 0
        if (!isNetworkAvailable(context)) return@withContext 0

        val now = System.currentTimeMillis()
        if (!force && prefs.lastHourlySpeedTestAtMs > 0L &&
            (now - prefs.lastHourlySpeedTestAtMs) < HOURLY_SPEED_TEST_INTERVAL_MS
        ) {
            return@withContext 0
        }

        if (benchmarkMutex.isLocked) {
            Log.i(TAG, "Skipping hourly 1MB speed test: another benchmark is currently active")
            return@withContext 0
        }

        V2RayCoreManager.initCore(context.applicationContext)
        com.asanvpn.app.data.NodeMetricsCache.init(context.applicationContext)

        val repo = com.asanvpn.app.data.VpnRepository(context.applicationContext)
        val cachedNodes = repo.getCachedNodes()
        if (cachedNodes.isEmpty()) return@withContext 0

        val usable = cachedNodes.filter { isUsableEgressNode(it) }.ifEmpty { cachedNodes }
        val activeRemark = prefs.selectedServerRemark.trim()
        val currentActiveNode = usable.firstOrNull {
            activeRemark.isNotBlank() && it.remark.trim().equals(activeRemark, ignoreCase = true)
        }
        val activeIsGoGuard = currentActiveNode != null && com.asanvpn.app.util.PriorityManager.isGoGuardNode(currentActiveNode)
        val activeTierPool = com.asanvpn.app.util.PriorityManager.filterNodesForActiveTier(
            nodes = usable,
            subscriptionTier = prefs.subscriptionTier,
            allowNormalGoGuardFallback = activeIsGoGuard
        ).ifEmpty { usable }

        for (node in activeTierPool) {
            if (node.latencyMs == 0L) {
                com.asanvpn.app.data.NodeMetricsCache.getLatency(node, maxAgeMs = 0L)?.let { cachedLat ->
                    node.latencyMs = cachedLat
                }
            }
        }

        val responsiveCount = activeTierPool.count { it.latencyMs > 0L }
        if (responsiveCount < minOf(3, activeTierPool.size)) {
            testAllNodesLatency(
                nodes = activeTierPool.take(25),
                timeoutMs = 3000L,
                concurrency = 4,
                context = context.applicationContext
            )
        }

        val guardNodes = if (prefs.isUnlimitedTier) emptyList() else repo.getCachedGeminiGuardNodes()
        val enforceGemGoGuard = !prefs.isUnlimitedTier && prefs.isGeminiOptimizationEnabled
        val poolHasGoGuard = activeTierPool.any { com.asanvpn.app.util.PriorityManager.isGoGuardNode(it) }
        val gemOn = (prefs.isGeminiOptimizationEnabled && guardNodes.isEmpty()) || (enforceGemGoGuard && poolHasGoGuard)
        val voiceOn = prefs.isVoiceCallOptimizationEnabled
        val top10 = selectTopLowLatencyNodes(
            nodes = activeTierPool,
            limit = AUTO_SPEED_TEST_TOP_LIMIT,
            isGeminiEnabled = gemOn,
            isVoiceEnabled = voiceOn
        ).ifEmpty { activeTierPool.take(AUTO_SPEED_TEST_TOP_LIMIT) }

        if (top10.isEmpty()) return@withContext 0

        val activeNode = activeTierPool.firstOrNull {
            activeRemark.isNotBlank() && it.remark.trim().equals(activeRemark, ignoreCase = true)
        } ?: currentActiveNode ?: top10.first()

        var testedCount = 0
        benchmarkMutex.withLock {
            activeBackgroundProbeCount.incrementAndGet()
            try {
                prefs.lastHourlySpeedTestAtMs = System.currentTimeMillis()
                AppLogger.logUser("⏱️ شروع تست ساعتی سرعت ۱ مگابایتی برای ${top10.size} لینک کم‌تاخیرتر در پس‌زمینه...")

                val speedResults = mutableMapOf<String, Double>()
                val compatRanks = mutableMapOf<String, Int>()

                for ((index, node) in top10.withIndex()) {
                    if (!isActive || !isNetworkAvailable(context)) break
                    val isActiveCandidate = (activeRemark.isNotBlank() && node.remark.trim().equals(activeRemark, ignoreCase = true)) ||
                            (node.server == activeNode.server && node.port == activeNode.port)
                    val speed = measureDownloadSpeed(
                        node = node,
                        payloadMB = HOURLY_SPEED_TEST_PAYLOAD_MB,
                        timeoutMs = 7000L,
                        isActiveNode = isActiveCandidate
                    )
                    val key = nodeSpeedKey(node)
                    compatRanks[key] = getSpecialModeCompatibilityRank(node, gemOn, voiceOn)
                    if (speed != null && speed > 0.0) {
                        speedResults[key] = speed
                        testedCount++
                        val rounded = (speed * 10).toInt() / 10.0
                        Log.i(TAG, "Hourly 1MB test [${node.remark}] (${node.latencyMs}ms): $rounded MB/s")
                    } else {
                        speedResults[key] = 0.0
                    }
                    lastBackgroundProbeCompletedAtMs = System.currentTimeMillis()
                    if (index < top10.lastIndex) {
                        kotlinx.coroutines.delay(200L)
                    }
                }

                if (V2RayCoreManager.isRunning && prefs.isSpeedOptimizationEnabled && prefs.isAutoServerMode && onFasterWinner != null) {
                    val winner = selectSpeedOptimizationWinner(
                        orderedCandidates = top10,
                        activeNode = activeNode,
                        speedResults = speedResults,
                        compatRanks = compatRanks
                    )
                    val targetCheck = winner ?: activeNode
                    val targetSpeed = speedResults[nodeSpeedKey(targetCheck)] ?: targetCheck.downloadSpeedMBs
                    val needNormalFallbackEval = com.asanvpn.app.util.PriorityManager.isNormalTier(prefs.subscriptionTier) && (
                        activeIsGoGuard ||
                            (com.asanvpn.app.util.PriorityManager.is3xuiNode(targetCheck) &&
                                !com.asanvpn.app.util.PriorityManager.is3xuiNodeHealthyForNormal(targetCheck, targetSpeed))
                        )
                    if (needNormalFallbackEval) {
                        val eval = evaluateNormal3xuiHealthAndFallback(
                            context = context,
                            allNodes = usable,
                            activeNode = activeNode,
                            isGeminiOptimizationEnabled = (prefs.isGeminiOptimizationEnabled && guardNodes.isEmpty()),
                            enforceGeminiOnGoGuard = enforceGemGoGuard,
                            isVoiceCallOptimizationEnabled = voiceOn,
                            preferredGuardNodes = guardNodes,
                            forceFreshProbe = true
                        )
                        if (eval.decision != NormalFallbackDecision.STAY_ON_CURRENT && eval.targetNode != null) {
                            onFasterWinner(eval.targetNode)
                        } else if (winner != null && !com.asanvpn.app.util.PriorityManager.isGoGuardNode(winner)) {
                            onFasterWinner(winner)
                        }
                    } else if (winner != null) {
                        onFasterWinner(winner)
                    }
                }
            } finally {
                lastBackgroundProbeCompletedAtMs = System.currentTimeMillis()
                activeBackgroundProbeCount.decrementAndGet()
            }
        }
        testedCount
    }

    /**
     * Parses `loc=XX` country code from Cloudflare's `/cdn-cgi/trace` response.
     */
    internal fun extractCloudflareTraceCountry(traceBody: String?): String? {
        if (traceBody.isNullOrBlank()) return null
        for (line in traceBody.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("loc=")) {
                val code = trimmed.removePrefix("loc=").trim().uppercase()
                if (code.length == 2 && code.all { it.isLetter() }) return code
            }
        }
        return null
    }

    private fun decodeBase64Compact(input: String): ByteArray? {
        val table = IntArray(128) { -1 }
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        for (i in alphabet.indices) table[alphabet[i].code] = i
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (ch in input) {
            if (ch == '=') break
            val code = ch.code
            if (code >= 128) return null
            val v = table[code]
            if (v < 0) return null
            buffer = (buffer shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer ushr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }

    private fun readProtobufVarint(bytes: ByteArray, start: Int): Pair<Long, Int>? {
        var idx = start
        var shift = 0
        var result = 0L
        while (idx < bytes.size && shift <= 63) {
            val b = bytes[idx++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return Pair(result, idx)
            shift += 7
        }
        return null
    }

    /**
     * Decodes YouTube `VisitorData` protobuf (`Cgt...`) and extracts field 6 -> nested field 1,
     * which holds Google's true GFE IP geolocation ISO-3166 country code (independent of Accept-Language).
     */
    internal fun extractVisitorDataCountry(token: String?): String? {
        if (token.isNullOrBlank()) return null
        return try {
            val unquoted = java.net.URLDecoder.decode(token.trim(), "UTF-8")
            var b64 = unquoted.replace('-', '+').replace('_', '/')
                .replace(Regex("[^A-Za-z0-9+/=]"), "")
                .trimEnd('=')
            if (b64.length % 4 == 1) b64 = b64.dropLast(1)
            if (b64.length < 16) return null
            val raw = decodeBase64Compact(b64) ?: return null
            var i = 0
            while (i < raw.size) {
                val (tag, afterTag) = readProtobufVarint(raw, i) ?: break
                val fieldNum = (tag ushr 3).toInt()
                val wireType = (tag and 0x07).toInt()
                i = afterTag
                when (wireType) {
                    0 -> {
                        val (_, next) = readProtobufVarint(raw, i) ?: break
                        i = next
                    }
                    1 -> i += 8
                    2 -> {
                        val (len, afterLen) = readProtobufVarint(raw, i) ?: break
                        val end = afterLen + len.toInt()
                        if (len < 0 || end > raw.size) break
                        if (fieldNum == 6) {
                            var j = afterLen
                            while (j < end) {
                                val (subTag, afterSubTag) = readProtobufVarint(raw, j) ?: break
                                val subField = (subTag ushr 3).toInt()
                                val subWire = (subTag and 0x07).toInt()
                                j = afterSubTag
                                when (subWire) {
                                    0 -> {
                                        val (_, nextSub) = readProtobufVarint(raw, j) ?: break
                                        j = nextSub
                                    }
                                    1 -> j += 8
                                    2 -> {
                                        val (subLen, afterSubLen) = readProtobufVarint(raw, j) ?: break
                                        val subEnd = afterSubLen + subLen.toInt()
                                        if (subLen < 0 || subEnd > end) break
                                        if (subField == 1 && subLen == 2L) {
                                            val cc = String(raw, afterSubLen, 2, Charsets.US_ASCII)
                                            if (cc.all { it in 'A'..'Z' }) return cc
                                        }
                                        j = subEnd
                                    }
                                    5 -> j += 4
                                    else -> break
                                }
                            }
                        }
                        i = end
                    }
                    5 -> i += 4
                    else -> break
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Parses Google's true internal ISO-3166 country code (from VisitorData protobuf, NOT Accept-Language
     * `metaArr[1]` which always echoes `"US"`) and observed client exit IP from `https://www.youtube.com/sw.js_data`.
     */
    internal fun extractYouTubeSwGeoInfo(rawBody: String?): Pair<String?, String?> {
        if (rawBody.isNullOrBlank()) return Pair(null, null)
        return try {
            val cleaned = rawBody.trim().let { body ->
                if (body.startsWith(")]}'")) {
                    val nlIdx = body.indexOf('\n')
                    if (nlIdx >= 0) body.substring(nlIdx + 1).trim() else body.removePrefix(")]}'").trim()
                } else {
                    body
                }
            }
            val root = com.google.gson.JsonParser.parseString(cleaned).asJsonArray
            if (root.size() == 0) return Pair(null, null)
            val topEntry = root[0].asJsonArray
            if (topEntry.size() < 3) return Pair(null, null)
            val adrPayload = topEntry[2].asJsonArray
            if (adrPayload.size() == 0) return Pair(null, null)
            val innerArr = adrPayload[0].asJsonArray
            if (innerArr.size() == 0) return Pair(null, null)
            val metaArr = innerArr[0].asJsonArray
            var country: String? = null
            for (idx in (metaArr.size() - 1) downTo 0) {
                val elem = metaArr[idx]
                if (elem.isJsonPrimitive && elem.asJsonPrimitive.isString) {
                    val parsed = extractVisitorDataCountry(elem.asString)
                    if (parsed != null) {
                        country = parsed
                        break
                    }
                }
            }
            val observedIp = if (metaArr.size() > 3 && metaArr[3].isJsonPrimitive) {
                metaArr[3].asString.trim().takeIf { it.isNotBlank() }
            } else {
                null
            }
            Pair(country, observedIp)
        } catch (_: Exception) {
            Pair(null, null)
        }
    }

    /**
     * Maps `https://www.google.com/searchdomaincheck?format=domain&type=chrome` ccTLD output
     * (e.g. `.google.ru`, `.google.com.hk`, `.google.com`) to `(domain, isoCountryCode)`.
     */
    internal fun extractGoogleSearchDomainCountry(rawBody: String?): Pair<String?, String?> {
        if (rawBody.isNullOrBlank()) return Pair(null, null)
        val domain = rawBody.trim().lowercase().lineSequence()
            .firstOrNull { it.isNotBlank() }?.trim()
            ?: return Pair(null, null)
        if (!domain.contains("google.")) return Pair(null, null)
        val mapped = SEARCH_DOMAIN_TO_COUNTRY[domain]
            ?: when (domain) {
                ".google.com" -> "US"
                ".google.de" -> "DE"
                ".google.fr" -> "FR"
                ".google.nl" -> "NL"
                ".google.co.uk" -> "GB"
                ".google.ch" -> "CH"
                ".google.ca" -> "CA"
                ".google.co.jp" -> "JP"
                ".google.com.au" -> "AU"
                ".google.com.sg" -> "SG"
                ".google.ae" -> "AE"
                else -> {
                    val tld = domain.substringAfterLast('.', "").uppercase()
                    if (tld.length == 2 && tld.all { it.isLetter() } && tld != "CO") tld else null
                }
            }
        return Pair(domain, mapped)
    }

    private fun isBlockedGeminiRedirectOrUrl(urlOrLocation: String?): Boolean {
        if (urlOrLocation.isNullOrBlank()) return false
        val lower = urlOrLocation.lowercase()
        return lower.contains("/unavailable") ||
            lower.contains("/sorry/") ||
            lower.contains("not_supported") ||
            lower.contains("policies.google.com") ||
            lower.contains("1060")
    }

    /**
     * Evaluates all live HTTP/Google-GeoIP signals for Google Gemini compatibility.
     * Strictly rejects Google GeoIP blocked countries (`youtube.com/sw.js_data`, `google.com/searchdomaincheck`),
     * `/unavailable`, `/sorry/`, `1060`/`BardErrorInfo`, missing Wiz app shell (`boq_assistant-bard-web-server`),
     * HTTP 403/404, and legacy trace/API blockers.
     */
    internal fun evaluateGeminiVerdict(
        webStatusCode: Int,
        webFinalUrl: String,
        webBody: String,
        apiStatusCode: Int? = null,
        apiBody: String? = null,
        traceCountryCode: String? = null,
        latencyMs: Long,
        youtubeCountryCode: String? = null,
        searchDomain: String? = null,
        redirectLocation: String? = null,
        observedExitIp: String? = null,
        requireWizContext: Boolean = false
    ): GeminiCheckResult {
        val searchDomainCountry = extractGoogleSearchDomainCountry(searchDomain).second

        val detectedCountry = listOfNotNull(
            youtubeCountryCode?.trim()?.uppercase()?.takeIf { it.isNotEmpty() },
            searchDomainCountry?.trim()?.uppercase()?.takeIf { it.isNotEmpty() },
            traceCountryCode?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        ).firstOrNull()

        if (!youtubeCountryCode.isNullOrBlank() && youtubeCountryCode.trim().uppercase() in BLOCKED_GEMINI_COUNTRY_CODES) {
            return GeminiCheckResult(
                isSuccess = false,
                latencyMs = latencyMs,
                message = "موقعیت IP گوگل (${youtubeCountryCode.uppercase()}) در فهرست تحریم جمینای است (خطای 1060)"
            )
        }

        if (!searchDomainCountry.isNullOrBlank() && searchDomainCountry.trim().uppercase() in BLOCKED_GEMINI_COUNTRY_CODES) {
            return GeminiCheckResult(
                isSuccess = false,
                latencyMs = latencyMs,
                message = "منطقه گوگل خروجی سرور ($searchDomain / $searchDomainCountry) برای جمینای مسدود است (خطای 1060)"
            )
        }

        if (!traceCountryCode.isNullOrBlank() && traceCountryCode.trim().uppercase() in BLOCKED_GEMINI_COUNTRY_CODES) {
            return GeminiCheckResult(
                isSuccess = false,
                latencyMs = latencyMs,
                message = "موقعیت IP خروجی سرور ($traceCountryCode) توسط گوگل جمینای پشتیبانی نمی‌شود"
            )
        }

        if (isBlockedGeminiRedirectOrUrl(redirectLocation) || isBlockedGeminiRedirectOrUrl(webFinalUrl)) {
            return GeminiCheckResult(
                isSuccess = false,
                latencyMs = latencyMs,
                message = "مسیر سرور توسط گوگل محدود یا مسدود شده است (خطای 1060 / Sorry)"
            )
        }

        if (webStatusCode !in 200..299) {
            return GeminiCheckResult(
                isSuccess = false,
                latencyMs = latencyMs,
                message = "خطای دسترسی به جمینای (کد $webStatusCode - تحریم یا عدم پشتیبانی کشور)"
            )
        }

        val lowerBody = webBody.lowercase()
        val bodyBlockers = listOf(
            "isn't currently supported in your country",
            "not available in your country",
            "not available in this country",
            "isn't available in your region",
            "not available in your region",
            "not supported in your country",
            "gemini isn't available",
            "bard isn't available",
            "barderrorinfo",
            "error (1060)",
            "error 1060",
            "\"1060\"",
            "(1060)",
            "error 404 (not found)",
            "error 403 (forbidden)",
            "detected unusual traffic from your computer network",
            "در کشور شما در دسترس نیست",
            "در منطقه شما در دسترس نیست"
        )
        if (bodyBlockers.any { lowerBody.contains(it) }) {
            return GeminiCheckResult(
                isSuccess = false,
                latencyMs = latencyMs,
                message = "گوگل جمینای در کشور این سرور در دسترس نیست (خطای 1060)"
            )
        }

        if (requireWizContext) {
            if (youtubeCountryCode.isNullOrBlank() && searchDomainCountry.isNullOrBlank()) {
                return GeminiCheckResult(
                    isSuccess = false,
                    latencyMs = latencyMs,
                    message = "تایید موقعیت جغرافیایی گوگل (GeoIP) روی این سرور ناموفق بود"
                )
            }
            val isEuConsentGate = webFinalUrl.lowercase().contains("consent.google.com")
            val hasWizShell = lowerBody.contains("boq_gemini-web-uiserver") ||
                lowerBody.contains("boq_assistant-bard-web-server") ||
                lowerBody.contains("wiz_global_data") ||
                lowerBody.contains("bard-frontend")
            if (!hasWizShell && !isEuConsentGate) {
                return GeminiCheckResult(
                    isSuccess = false,
                    latencyMs = latencyMs,
                    message = "پاسخ دریافتی صفحه واقعی Gemini نیست (احتمال محدودیت منطقه‌ای یا کپچای گوگل)"
                )
            }
        }

        if (apiStatusCode != null) {
            val lowerApiBody = (apiBody ?: "").lowercase()
            if (apiStatusCode == 403 || apiStatusCode == 404 ||
                lowerApiBody.contains("location is not supported") ||
                lowerApiBody.contains("failed_precondition") ||
                lowerApiBody.contains("error 403") ||
                lowerApiBody.contains("error 404")
            ) {
                return GeminiCheckResult(
                    isSuccess = false,
                    latencyMs = latencyMs,
                    message = "خطای منطقه یا عدم مجوز API جمینای (کد $apiStatusCode)"
                )
            }
        }

        val ipSuffix = if (!observedExitIp.isNullOrBlank() && observedExitIp.contains(":")) " • IPv6" else ""
        return GeminiCheckResult(
            isSuccess = true,
            latencyMs = latencyMs,
            message = "اتصال پایدار و تایید‌شده برای Gemini (${latencyMs}ms${if (!detectedCountry.isNullOrBlank()) " • $detectedCountry" else ""}$ipSuffix)"
        )
    }

    /**
     * Pre-connect Gemini latency probe. Note: Libv2ray.measureOutboundDelay only checks transport reachability;
     * final strict 403/404/country-block enforcement happens live via testLiveGeminiConnectivity() once connected!
     */
    suspend fun measureGeminiDelay(node: VpnNode, timeoutMs: Long = 4000L): Long = withContext(Dispatchers.IO) {
        if (isGeminiRestrictedNode(node)) {
            Log.w(TAG, "measureGeminiDelay: Node [${node.remark}] is restricted. Rejecting.")
            return@withContext -1L
        }

        // Reuse verified compatibility while the active VPN tunnel is up so we don't churn native Go cores unnecessarily.
        val cachedCompat = com.asanvpn.app.data.NodeMetricsCache.getGeminiCompatibility(node)
        if (V2RayCoreManager.isRunning && cachedCompat != null) {
            return@withContext if (cachedCompat.first) cachedCompat.second.coerceAtLeast(1L) else -1L
        }

        // When primary tunnel is running, use a lightweight single-outbound ephemeral Xray probe
        // serialized on nativeProbePermits instead of raw TCP (which falsely passes dead relays).
        val isTunnelActive = V2RayCoreManager.isRunning
        if (!isUdpProxyProtocol(node)) {
            val tcp = testTcpLatency(node.server, node.port, 1800)
            if (tcp <= 0L) return@withContext -1L
        } else if (node.protocol.lowercase().trim() == "wireguard" && !hasValidWireGuardCredentials(node)) {
            return@withContext -1L
        }

        val configJson = try {
            if (isTunnelActive) V2RayConfigBuilder.buildMinimalProbeConfig(node)
            else V2RayConfigBuilder.buildTestConfig(node)
        } catch (e: Exception) {
            return@withContext -1L
        }

        activeBackgroundProbeCount.incrementAndGet()
        try {
            val effectiveTimeout = timeoutMs.coerceAtMost(3500L).coerceAtLeast(1000L)
            val d1 = measureNativeDelayWithStrictTimeout(configJson, GEMINI_TEST_URL, effectiveTimeout)
            if (d1 > 0) return@withContext d1
            val d2 = measureNativeDelayWithStrictTimeout(configJson, YOUTUBE_SW_GEO_URL, effectiveTimeout)
            if (d2 > 0) d2 else -1L
        } finally {
            lastBackgroundProbeCompletedAtMs = System.currentTimeMillis()
            activeBackgroundProbeCount.decrementAndGet()
        }
    }

    /**
     * Parses https://cloudflare.com/cdn-cgi/trace output and strictly verifies
     * that traffic actually exited through Cloudflare WARP (warp=on/plus + valid IP).
     */
    internal fun evaluateWarpTrace(traceBody: String?, latencyMs: Long = 0L): WarpCheckResult {
        if (traceBody.isNullOrBlank()) {
            return WarpCheckResult(
                isConnected = false,
                latencyMs = latencyMs,
                message = "پاسخ معتبری از Cloudflare WARP Trace دریافت نشد"
            )
        }
        val fields = traceBody.lineSequence()
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx > 0) line.substring(0, idx).trim() to line.substring(idx + 1).trim() else null
            }
            .toMap()
        val warpFlag = fields["warp"]?.lowercase()
        val exitIp = fields["ip"]?.takeIf { it.isNotBlank() }
        val country = fields["loc"]?.takeIf { it.isNotBlank() }
        val isWarpActive = (warpFlag == "on" || warpFlag == "plus") && exitIp != null
        return if (isWarpActive) {
            val locSuffix = country?.let { " | $it" } ?: ""
            WarpCheckResult(
                isConnected = true,
                exitIp = exitIp,
                countryCode = country,
                latencyMs = latencyMs,
                message = "WARP متصل ($exitIp$locSuffix)"
            )
        } else {
            WarpCheckResult(
                isConnected = false,
                exitIp = exitIp,
                countryCode = country,
                latencyMs = latencyMs,
                message = "عبور از WARP برقرار نیست (warp=${warpFlag ?: "نامشخص"}, ip=${exitIp ?: "نامشخص"})"
            )
        }
    }

    /**
     * Live empirical verification that Cloudflare WARP outbound (warp-gemini) is actually
     * carrying traffic through the active tunnel by querying cloudflare.com/cdn-cgi/trace
     * over local Xray HTTP proxy (127.0.0.1:10809).
     */
    suspend fun testLiveWarpConnectivity(timeoutMs: Long = 5000L): WarpCheckResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        if (!V2RayCoreManager.isRunning) {
            return@withContext WarpCheckResult(
                isConnected = false,
                latencyMs = 0L,
                message = "تونل VPN فعال نیست"
            )
        }
        val httpProxy = java.net.Proxy(
            java.net.Proxy.Type.HTTP,
            java.net.InetSocketAddress.createUnresolved("127.0.0.1", 10809)
        )
        val warpClient = sharedBaseHttpClient.newBuilder()
            .proxy(httpProxy)
            .connectTimeout(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs + 1000L, java.util.concurrent.TimeUnit.MILLISECONDS)
            .build()
        return@withContext try {
            val req = Request.Builder()
                .url(CLOUDFLARE_TRACE_URL)
                .header("User-Agent", "AsanVPN-WarpCheck/1.0")
                .build()
            warpClient.newCall(req).execute().use { resp ->
                val latency = System.currentTimeMillis() - start
                val body = resp.body?.string()
                if (!resp.isSuccessful) {
                    WarpCheckResult(
                        isConnected = false,
                        latencyMs = latency,
                        message = "خطای HTTP ${resp.code} در بررسی WARP"
                    )
                } else {
                    evaluateWarpTrace(body, latency)
                }
            }
        } catch (e: Exception) {
            val latency = System.currentTimeMillis() - start
            WarpCheckResult(
                isConnected = false,
                latencyMs = latency,
                message = "خطا در اتصال WARP: ${e.message ?: "تایم‌اوت"}"
            )
        }
    }

    internal fun evaluatePsiphonTrace(traceBody: String?, latencyMs: Long = 0L): PsiphonCheckResult {
        if (traceBody.isNullOrBlank()) {
            return PsiphonCheckResult(
                isConnected = false,
                latencyMs = latencyMs,
                message = "پاسخ معتبری از Psiphon دریافت نشد"
            )
        }
        val fields = traceBody.lineSequence()
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx > 0) line.substring(0, idx).trim() to line.substring(idx + 1).trim() else null
            }
            .toMap()
        val exitIp = fields["ip"]?.takeIf { it.isNotBlank() }
        val country = fields["loc"]?.takeIf { it.isNotBlank() }
        return if (exitIp != null) {
            val locSuffix = country?.let { " | $it" } ?: ""
            PsiphonCheckResult(
                isConnected = true,
                exitIp = exitIp,
                countryCode = country,
                latencyMs = latencyMs,
                message = "Psiphon متصل ($exitIp$locSuffix)"
            )
        } else {
            PsiphonCheckResult(
                isConnected = false,
                latencyMs = latencyMs,
                message = "آی‌پی خروجی Psiphon دریافت نشد"
            )
        }
    }

    internal fun isSocksGeneralFailure(t: Throwable?): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            val msg = cur.message?.lowercase() ?: ""
            if (msg.contains("socks server general failure") || msg.contains("general failure")) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    private suspend fun awaitPsiphonReadyIfConnecting(maxWaitMs: Long) {
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            val psiphon = com.asanvpn.app.service.psiphon.PsiphonManager
            if (psiphon.isConnected) return
            val st = psiphon.statusState.value
            if (st != com.asanvpn.app.service.psiphon.PsiphonConnectionStatus.CONNECTING &&
                st != com.asanvpn.app.service.psiphon.PsiphonConnectionStatus.SWITCHING
            ) {
                return
            }
            kotlinx.coroutines.delay(150L)
        }
    }

    /**
     * Probes Psiphon's local SOCKS5 proxy directly (127.0.0.1:socksPort) to verify
     * live residential exit IP and latency for automatic slow-server failover.
     */
    suspend fun testLivePsiphonConnectivity(
        socksPort: Int = com.asanvpn.app.service.psiphon.PsiphonManager.activeSocksPort,
        timeoutMs: Long = 5500L
    ): PsiphonCheckResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        if (!V2RayCoreManager.isRunning) {
            return@withContext PsiphonCheckResult(
                isConnected = false,
                latencyMs = 0L,
                message = "ابتدا به یک سرور متصل شوید"
            )
        }
        val initialStatus = com.asanvpn.app.service.psiphon.PsiphonManager.statusState.value
        val effectiveTimeoutMs = timeoutMs.coerceIn(4500L, 7000L)
        val waitBudgetMs = if (initialStatus == com.asanvpn.app.service.psiphon.PsiphonConnectionStatus.CONNECTING ||
            initialStatus == com.asanvpn.app.service.psiphon.PsiphonConnectionStatus.SWITCHING
        ) {
            maxOf(effectiveTimeoutMs, 18_000L)
        } else {
            effectiveTimeoutMs
        }
        awaitPsiphonReadyIfConnecting(waitBudgetMs)
        if (!com.asanvpn.app.service.psiphon.PsiphonManager.isConnected) {
            val st = com.asanvpn.app.service.psiphon.PsiphonManager.statusState.value
            if (st == com.asanvpn.app.service.psiphon.PsiphonConnectionStatus.CONNECTING ||
                st == com.asanvpn.app.service.psiphon.PsiphonConnectionStatus.SWITCHING
            ) {
                return@withContext PsiphonCheckResult(
                    isConnected = false,
                    latencyMs = System.currentTimeMillis() - start,
                    message = "Psiphon هنوز در حال برقراری تانل است؛ چند ثانیه بعد دوباره امتحان کنید"
                )
            }
        }
        val socksProxy = java.net.Proxy(
            java.net.Proxy.Type.SOCKS,
            java.net.InetSocketAddress("127.0.0.1", socksPort)
        )
        val psiphonClient = sharedBaseHttpClient.newBuilder()
            .proxy(socksProxy)
            .connectionPool(okhttp3.ConnectionPool(0, 1, java.util.concurrent.TimeUnit.MILLISECONDS))
            .connectTimeout(effectiveTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            .readTimeout(effectiveTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            .callTimeout(effectiveTimeoutMs + 1500L, java.util.concurrent.TimeUnit.MILLISECONDS)
            .build()

        fun executeSingleTarget(targetUrl: String): PsiphonCheckResult {
            // Query literal Cloudflare IPs over SOCKS5 to avoid local bypassed DNS lookups (Iran ISP sinkhole IPs -> SOCKS general failure)
            val req = Request.Builder()
                .url(targetUrl)
                .header("User-Agent", "AsanVPN-PsiphonCheck/1.0")
                .header("Connection", "close")
                .build()
            psiphonClient.newCall(req).execute().use { resp ->
                val latency = System.currentTimeMillis() - start
                val body = resp.body?.string()
                return if (!resp.isSuccessful) {
                    PsiphonCheckResult(
                        isConnected = false,
                        latencyMs = latency,
                        message = "خطای HTTP ${resp.code} در بررسی Psiphon"
                    )
                } else {
                    evaluatePsiphonTrace(body, latency)
                }
            }
        }

        val probeTargets = listOf(PSIPHON_DIRECT_IP_TRACE_URL, PSIPHON_DIRECT_IP_TRACE_FALLBACK_URL)
        var lastError: Exception? = null
        var lastHttpResult: PsiphonCheckResult? = null
        for ((idx, targetUrl) in probeTargets.withIndex()) {
            try {
                val res = executeSingleTarget(targetUrl)
                if (res.isConnected) return@withContext res
                lastHttpResult = res
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "Psiphon probe target #$idx ($targetUrl) failed: ${e.message}")
                if (isSocksGeneralFailure(e)) {
                    kotlinx.coroutines.delay(900L)
                    awaitPsiphonReadyIfConnecting(3500L)
                } else {
                    kotlinx.coroutines.delay(350L)
                }
            }
        }
        // Final retry on primary after transient upstream stall recovery
        if (!com.asanvpn.app.service.psiphon.PsiphonManager.isConnected) {
            kotlinx.coroutines.delay(400L)
            awaitPsiphonReadyIfConnecting(4500L)
        }
        return@withContext try {
            executeSingleTarget(PSIPHON_DIRECT_IP_TRACE_URL)
        } catch (retryEx: Exception) {
            val latency = System.currentTimeMillis() - start
            val err = retryEx.message ?: lastError?.message ?: lastHttpResult?.message ?: "تایم‌اوت"
            PsiphonCheckResult(
                isConnected = false,
                latencyMs = latency,
                message = "خطا در اتصال Psiphon: $err"
            )
        }
    }

    /**
     * Live empirical test from the active connected tunnel directly to Google Gemini & GeoIP Trace.
     * Strictly routes through local Xray HTTP proxy (127.0.0.1:10809) with unresolved hostname so Xray handles
     * remote DNS resolution (avoiding Java SOCKS5 local DNS leaks on bypassed app process) and shares OkHttp pools.
     */
    suspend fun testLiveGeminiConnectivity(
        timeoutMs: Long = 9500L,
        activeNode: VpnNode? = null
    ): GeminiCheckResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        if (!V2RayCoreManager.isRunning) {
            return@withContext GeminiCheckResult(
                isSuccess = false,
                latencyMs = 0L,
                message = "ابتدا به یک سرور متصل شوید"
            )
        }

        val perReqTimeout = (timeoutMs * 7 / 10).coerceIn(3000L, 9000L)
        val perConnectTimeout = (perReqTimeout / 2).coerceIn(2500L, 4500L)
        val httpProxy = java.net.Proxy(
            java.net.Proxy.Type.HTTP,
            java.net.InetSocketAddress.createUnresolved("127.0.0.1", 10809)
        )
        val desktopUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        val noRedirectClient = sharedBaseHttpClient.newBuilder()
            .proxy(httpProxy)
            .connectTimeout(perConnectTimeout, TimeUnit.MILLISECONDS)
            .readTimeout(perReqTimeout, TimeUnit.MILLISECONDS)
            .callTimeout(perReqTimeout + 2000L, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        return@withContext withTimeoutOrNull(timeoutMs + 3000L) {
            try {
                coroutineScope {
                    // 1. Run Google's own GeoIP probes in parallel:
                    //    - youtube.com/sw.js_data gives Google's exact GFE country (`gl`) & observed exit IP
                    //    - google.com/searchdomaincheck returns local Google ccTLD (e.g. .google.ru / .google.com)
                    val ytGeoDeferred = async {
                        try {
                            val req = Request.Builder()
                                .url(YOUTUBE_SW_GEO_URL)
                                .header("User-Agent", desktopUa)
                                .header("Accept-Language", "en-US,en;q=0.9")
                                .build()
                            noRedirectClient.newCall(req).execute().use { resp ->
                                if (resp.isSuccessful) extractYouTubeSwGeoInfo(resp.body?.string()) else Pair(null, null)
                            }
                        } catch (_: Exception) {
                            Pair(null, null)
                        }
                    }

                    val searchDomainDeferred = async {
                        try {
                            val req = Request.Builder()
                                .url(GOOGLE_SEARCH_DOMAIN_URL)
                                .header("User-Agent", desktopUa)
                                .build()
                            noRedirectClient.newCall(req).execute().use { resp ->
                                if (resp.isSuccessful) resp.body?.string()?.trim() else null
                            }
                        } catch (_: Exception) {
                            null
                        }
                    }

                    // 2. Probe Gemini Web endpoint (/app) hop-by-hop with manual redirect inspection (no blind auto-redirect)
                    var currentUrl = GEMINI_TEST_URL
                    var webCode = 0
                    var webBody = ""
                    var blockedRedirect: String? = null
                    for (hop in 0 until 4) {
                        val req = Request.Builder()
                            .url(currentUrl)
                            .header("User-Agent", desktopUa)
                            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                            .header("Accept-Language", "en-US,en;q=0.9")
                            .build()
                        var nextUrl: String? = null
                        noRedirectClient.newCall(req).execute().use { resp ->
                            webCode = resp.code
                            currentUrl = resp.request.url.toString()
                            if (webCode in 300..399) {
                                val loc = resp.header("Location")
                                if (!loc.isNullOrBlank()) {
                                    val resolved = resp.request.url.resolve(loc)?.toString() ?: loc
                                    if (isBlockedGeminiRedirectOrUrl(resolved)) {
                                        blockedRedirect = resolved
                                    } else {
                                        nextUrl = resolved
                                    }
                                }
                            } else {
                                webBody = resp.body?.string() ?: ""
                            }
                        }
                        if (blockedRedirect != null || nextUrl == null) break
                        currentUrl = nextUrl!!
                    }

                    val (ytCountry, observedExitIp) = ytGeoDeferred.await()
                    val searchDomain = searchDomainDeferred.await()
                    val latency = System.currentTimeMillis() - start

                    if (!ytCountry.isNullOrBlank() || !observedExitIp.isNullOrBlank()) {
                        AppLogger.logUser("🌐 تشخیص موقعیت گوگل برای [${activeNode?.remark ?: "سرور"}]: کشور=${ytCountry ?: "?"}، دامنه=${searchDomain ?: "?"}")
                    }

                    evaluateGeminiVerdict(
                        webStatusCode = webCode,
                        webFinalUrl = currentUrl,
                        webBody = webBody,
                        apiStatusCode = null,
                        apiBody = null,
                        traceCountryCode = null,
                        latencyMs = latency,
                        youtubeCountryCode = ytCountry,
                        searchDomain = searchDomain,
                        redirectLocation = blockedRedirect,
                        observedExitIp = observedExitIp,
                        requireWizContext = true
                    )
                }
            } catch (e: Exception) {
                val latency = System.currentTimeMillis() - start
                GeminiCheckResult(
                    isSuccess = false,
                    latencyMs = latency,
                    message = "خطا در برقراری ارتباط با گوگل جمینای (${e.message ?: "تایم‌اوت"})"
                )
            }
        } ?: GeminiCheckResult(
            isSuccess = false,
            latencyMs = System.currentTimeMillis() - start,
            message = "تایم‌اوت در بررسی دسترسی Gemini"
        )
    }

    /**
     * Builds a 20-byte RFC 5389 STUN Binding Request with magic cookie 0x2112A442 and a 12-byte transaction ID.
     */
    internal fun buildStunBindingRequest(txId: ByteArray): ByteArray {
        require(txId.size == 12) { "STUN transaction ID must be 12 bytes" }
        return byteArrayOf(
            0x00, 0x01, // Binding Request
            0x00, 0x00, // Message Length = 0
            0x21, 0x12, 0xA4.toByte(), 0x42 // Magic Cookie
        ) + txId
    }

    /**
     * Validates a raw UDP payload wrapped in a SOCKS5 UDP header (ATYP=1 IPv4 / ATYP=3 domain / ATYP=4 IPv6)
     * and checks that the inner payload is a valid STUN Binding Success Response (0x0101) matching [txId].
     */
    internal fun parseSocks5StunResponse(packet: ByteArray, length: Int, txId: ByteArray): Boolean {
        if (length < 28 || txId.size != 12) return false
        val headerLen = when (packet[3].toInt() and 0xFF) {
            0x01 -> 4 + 4 + 2       // IPv4
            0x04 -> 4 + 16 + 2      // IPv6
            0x03 -> 4 + 1 + (packet[4].toInt() and 0xFF) + 2 // Domain
            else -> return false
        }
        if (length < headerLen + 20) return false
        val msgTypeHigh = packet[headerLen].toInt() and 0xFF
        val msgTypeLow = packet[headerLen + 1].toInt() and 0xFF
        val cookieOk = packet[headerLen + 4] == 0x21.toByte() &&
            packet[headerLen + 5] == 0x12.toByte() &&
            packet[headerLen + 6] == 0xA4.toByte() &&
            packet[headerLen + 7] == 0x42.toByte()
        if (msgTypeHigh != 0x01 || msgTypeLow != 0x01 || !cookieOk) return false
        for (i in 0 until 12) {
            if (packet[headerLen + 8 + i] != txId[i]) return false
        }
        return true
    }

    internal fun parseSocks5RelayPort(assocResp: ByteArray, length: Int): Int {
        if (length < 10 || assocResp[1] != 0x00.toByte()) return -1
        val portOffset = when (assocResp[3].toInt() and 0xFF) {
            0x01 -> 8
            0x04 -> 20
            else -> return -1
        }
        if (length < portOffset + 2) return -1
        val port = ((assocResp[portOffset].toInt() and 0xFF) shl 8) or (assocResp[portOffset + 1].toInt() and 0xFF)
        return if (port > 0) port else -1
    }

    /**
     * Live empirical bidirectional UDP test THROUGH the active VPN Xray proxy (127.0.0.1:10808).
     * Uses RFC 1928 SOCKS5 `UDP ASSOCIATE` + RFC 5389 STUN Binding Request on WebRTC high ports (19302 & 3478).
     * Never uses port 53 (which Xray dns-out hijacks to TCP DoH) and never bypasses TUN with a bare DatagramSocket!
     */
    suspend fun testLiveUdpConnectivity(timeoutMs: Long = 4500L): UdpCheckResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        if (!V2RayCoreManager.isRunning) {
            return@withContext UdpCheckResult(
                isSuccess = false,
                latencyMs = 0L,
                message = "ابتدا به یک سرور متصل شوید"
            )
        }

        // 3-ASN, multi-port STUN pool (Google 19302, Cloudflare 3478, Twilio/AWS 3478) so
        // port-specific transit/DC UDP filters on one ASN never cause false negatives.
        val stunTargets = listOf(
            Pair(byteArrayOf(74, 125, 250.toByte(), 129.toByte()), 19302),
            Pair(byteArrayOf(162.toByte(), 159.toByte(), 207.toByte(), 1), 3478),
            Pair(byteArrayOf(34.toByte(), 203.toByte(), 251.toByte(), 210.toByte()), 3478)
        )

        var socksTcp: Socket? = null
        var udpSocket: java.net.DatagramSocket? = null
        try {
            val perAttemptTimeout = timeoutMs.toInt().coerceIn(2400, 6000)
            socksTcp = Socket()
            socksTcp.connect(InetSocketAddress("127.0.0.1", 10808), 1800)
            socksTcp.soTimeout = perAttemptTimeout

            val out = socksTcp.getOutputStream()
            val inp = socksTcp.getInputStream()

            // SOCKS5 No-Auth Greeting
            out.write(byteArrayOf(0x05, 0x01, 0x00))
            out.flush()
            val greetResp = ByteArray(2)
            if (inp.read(greetResp) < 2 || greetResp[0] != 0x05.toByte() || greetResp[1] != 0x00.toByte()) {
                return@withContext UdpCheckResult(false, System.currentTimeMillis() - start, "خطا در اتصال به پروکسی SOCKS5 داخلی")
            }

            // SOCKS5 UDP ASSOCIATE (CMD = 0x03, ATYP = 0x01, 0.0.0.0:0)
            out.write(byteArrayOf(0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
            out.flush()
            val assocResp = ByteArray(32)
            var totalRead = 0
            while (totalRead < 10) {
                val r = inp.read(assocResp, totalRead, assocResp.size - totalRead)
                if (r <= 0) break
                totalRead += r
            }
            if (totalRead < 10 || assocResp[1] != 0x00.toByte()) {
                return@withContext UdpCheckResult(false, System.currentTimeMillis() - start, "پروکسی UDP Associate برقرار نشد")
            }
            val expectedLen = when (assocResp[3].toInt() and 0xFF) {
                0x04 -> 22
                0x01 -> 10
                else -> 10
            }
            while (totalRead < expectedLen) {
                val r = inp.read(assocResp, totalRead, assocResp.size - totalRead)
                if (r <= 0) break
                totalRead += r
            }

            val relayPort = parseSocks5RelayPort(assocResp, totalRead)
            if (relayPort <= 0) {
                return@withContext UdpCheckResult(false, System.currentTimeMillis() - start, "پورت رله UDP نامعتبر است")
            }

            udpSocket = java.net.DatagramSocket()
            // Always send to 127.0.0.1 loopback regardless of wildcard BND.ADDR (0.0.0.0 / ::)
            val loopback = java.net.InetAddress.getByName("127.0.0.1")

            for ((targetIpBytes, targetPort) in stunTargets) {
                val portBytes = byteArrayOf(((targetPort shr 8) and 0xFF).toByte(), (targetPort and 0xFF).toByte())
                for (attemptIdx in 0 until 2) {
                    // Attempt 0 gives fast response budget (1300ms); Attempt 1 allows up to 2400ms for XHTTP cold-start
                    udpSocket.soTimeout = if (attemptIdx == 0) 1300 else (perAttemptTimeout / 2).coerceIn(1800, 2600)
                    val txId = ByteArray(12)
                    java.security.SecureRandom().nextBytes(txId)
                    val stunReq = buildStunBindingRequest(txId)
                    val socksUdpPacket = byteArrayOf(0x00, 0x00, 0x00, 0x01) + targetIpBytes + portBytes + stunReq

                    try {
                        udpSocket.send(java.net.DatagramPacket(socksUdpPacket, socksUdpPacket.size, loopback, relayPort))
                        val recvBuf = ByteArray(512)
                        val recvPkt = java.net.DatagramPacket(recvBuf, recvBuf.size)
                        udpSocket.receive(recvPkt)

                        if (parseSocks5StunResponse(recvPkt.data, recvPkt.length, txId)) {
                            val latency = System.currentTimeMillis() - start
                            return@withContext UdpCheckResult(
                                isSuccess = true,
                                latencyMs = latency,
                                message = "پروتکل UDP/STUN فعال و تایید شد (${latency}ms - صدای کلاب‌هاوس بدون مشکل است)"
                            )
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        // Retry with extended cold-start timeout or fall through to next ASN/port STUN target
                    }
                }
            }

            val latency = System.currentTimeMillis() - start
            return@withContext UdpCheckResult(
                isSuccess = false,
                latencyMs = latency,
                message = "تایم‌اوت UDP/STUN (این سرور بسته‌های صوتی کلاب‌هاوس را عبور نمی‌دهد)"
            )
        } catch (e: Exception) {
            val latency = System.currentTimeMillis() - start
            return@withContext UdpCheckResult(
                isSuccess = false,
                latencyMs = latency,
                message = "خطا در تست UDP: ${e.message ?: "نامشخص"}"
            )
        } finally {
            try { udpSocket?.close() } catch (_: Exception) {}
            try { socksTcp?.close() } catch (_: Exception) {}
        }
    }

    /**
     * Measures the live realtime latency of the active connection while the VPN is ON.
     * Accurately tests round-trip HTTP connectivity through the active V2Ray core proxy (127.0.0.1:10809).
     * Strictly traverses the active tunnel so dead Xray cores are never masked by bypassed TCP handshakes.
     */
    suspend fun testConnectedRealLatency(
        timeoutMs: Long = 3500L,
        context: Context? = null,
        node: VpnNode? = null
    ): Long = withContext(Dispatchers.IO) {
        if (context != null && !isNetworkAvailable(context)) {
            return@withContext -1L
        }
        if (!V2RayCoreManager.isRunning) {
            return@withContext -1L
        }

        val probeTimeout = timeoutMs.coerceIn(1000L, 4500L)

        // 1. Fresh-socket HTTP proxy probe through Xray http-in (127.0.0.1:10809):
        //    Probe primary non-Google endpoint (cp.cloudflare.com) FIRST so primary VPN health checks
        //    never collide with or wait on Psiphon Gemini routing.
        val fastTimeout = probeTimeout.coerceAtMost(2200L)
        val p1 = withTimeoutOrNull(fastTimeout + 300L) {
            probeOkHttpProxy(TEST_URL_PRIMARY, fastTimeout, forceFreshSocket = true)
        } ?: -1L
        if (p1 > 0) return@withContext p1

        val p2 = withTimeoutOrNull(fastTimeout + 300L) {
            probeOkHttpProxy("http://cp.cloudflare.com/generate_204", fastTimeout, forceFreshSocket = true)
        } ?: -1L
        if (p2 > 0) return@withContext p2

        // 2. Bounded native core delay fallback in case local HTTP inbound was temporarily busy
        val boundedDelayTimeout = probeTimeout.coerceAtMost(2500L)
        val d1 = withTimeoutOrNull(boundedDelayTimeout + 300L) {
            V2RayCoreManager.measureDelay(TEST_URL_PRIMARY, timeoutMs = boundedDelayTimeout)
        } ?: -1L
        if (d1 > 0) return@withContext d1

        -1L
    }

    private val liveProxyHttpClient: OkHttpClient by lazy {
        sharedBaseHttpClient.newBuilder()
            .proxy(java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress.createUnresolved("127.0.0.1", 10809)))
            .connectTimeout(2000L, java.util.concurrent.TimeUnit.MILLISECONDS)
            .readTimeout(2000L, java.util.concurrent.TimeUnit.MILLISECONDS)
            .callTimeout(2500L, java.util.concurrent.TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private fun probeOkHttpProxy(urlStr: String, timeoutMs: Long, forceFreshSocket: Boolean = false): Long {
        val start = System.currentTimeMillis()
        return try {
            val reqBuilder = Request.Builder()
                .url(urlStr)
                .header("User-Agent", "Mozilla/5.0")
                .header("Cache-Control", "no-cache")
            if (forceFreshSocket) {
                reqBuilder.header("Connection", "close")
            }
            val req = reqBuilder.build()

            val call = if (timeoutMs != 2500L) {
                liveProxyHttpClient.newBuilder()
                    .connectTimeout(timeoutMs.coerceAtMost(2000L), java.util.concurrent.TimeUnit.MILLISECONDS)
                    .readTimeout(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .callTimeout(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .build()
                    .newCall(req)
            } else {
                liveProxyHttpClient.newCall(req)
            }

            call.execute().use { resp ->
                if (resp.isSuccessful || resp.code in 200..399) {
                    val duration = System.currentTimeMillis() - start
                    if (duration > 0) duration else 1L
                } else {
                    -1L
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "probeOkHttpProxy $urlStr failed: ${e.javaClass.simpleName} - ${e.message}")
            -1L
        }
    }

    /**
     * Tests real latency for candidate nodes in the background.
     * Invokes [onNodePinged] as each node completes testing, and updates [NodeMetricsCache].
     * Never hangs or blocks; uses strict 2500ms timeout per node with parallel evaluation.
     */
    suspend fun pingTopCandidateNodes(
        nodes: List<VpnNode>,
        limit: Int = 25,
        isGeminiOptimizationEnabled: Boolean = false,
        isVoiceCallOptimizationEnabled: Boolean = false,
        context: Context? = null,
        onNodePinged: (VpnNode, Long) -> Unit = { _, _ -> }
    ): List<Pair<VpnNode, Long>> = withContext(Dispatchers.IO) {
        if (nodes.isEmpty()) return@withContext emptyList()

        if (context != null && !isNetworkAvailable(context)) {
            val timedOut = nodes.take(limit).map { node ->
                node.latencyMs = -1L
                com.asanvpn.app.data.NodeMetricsCache.saveLatency(node, -1L)
                onNodePinged(node, -1L)
                Pair(node, -1L)
            }
            return@withContext timedOut
        }

        val filtered = when {
            isGeminiOptimizationEnabled && isVoiceCallOptimizationEnabled -> {
                nodes.sortedWith(
                    compareByDescending<VpnNode> { !isGeminiRestrictedNode(it) && !isVoiceCallRestrictedNode(it) }
                        .thenByDescending { isGeminiPreferredNode(it) && isVoiceCallPreferredNode(it) }
                        .thenByDescending { isGeminiPreferredNode(it) }
                )
            }
            isGeminiOptimizationEnabled -> {
                nodes.sortedWith(
                    compareByDescending<VpnNode> { !isGeminiRestrictedNode(it) }
                        .thenByDescending { isGeminiPreferredNode(it) }
                )
            }
            isVoiceCallOptimizationEnabled -> {
                nodes.sortedWith(
                    compareByDescending<VpnNode> { !isVoiceCallRestrictedNode(it) }
                        .thenByDescending { isVoiceCallPreferredNode(it) }
                )
            }
            else -> nodes
        }

        val distinctPanels = filtered.map { it.panelId ?: it.panelName ?: "default" }.distinct()
        val rawCandidates = if (distinctPanels.size > 1) {
            val byPanel = filtered.groupBy { it.panelId ?: it.panelName ?: "default" }
            val interleaved = mutableListOf<VpnNode>()
            val maxLen = byPanel.values.maxOfOrNull { it.size } ?: 0
            for (i in 0 until maxLen) {
                for (pId in distinctPanels) {
                    val list = byPanel[pId] ?: continue
                    if (i < list.size) interleaved.add(list[i])
                }
            }
            interleaved.take(limit)
        } else {
            filtered.take(limit)
        }
        val aetherNode = filtered.firstOrNull { com.asanvpn.app.service.aether.AetherManager.isAetherNode(it) }
        val candidates = if (aetherNode != null) {
            val withoutAether = rawCandidates.filterNot { com.asanvpn.app.service.aether.AetherManager.isAetherNode(it) }
            listOf(aetherNode) + withoutAether.take((limit - 1).coerceAtLeast(0))
        } else {
            rawCandidates
        }
        val semaphore = Semaphore(3)

        val results = coroutineScope {
            candidates.map { node ->
                async {
                    val delay = semaphore.withPermit {
                        measureRealDelay(node, timeoutMs = 6000L, context = context)
                    }
                    node.latencyMs = delay
                    com.asanvpn.app.data.NodeMetricsCache.saveLatency(node, delay)
                    onNodePinged(node, delay)
                    Pair(node, delay)
                }
            }.awaitAll()
        }

        results
    }

    fun isUsableEgressNode(node: VpnNode): Boolean {
        if (com.asanvpn.app.service.aether.AetherManager.isAetherNode(node)) {
            return true
        }
        // Exclude dummy or informational nodes (such as remarks with 👤, 📊, ⌛ or localhost/null IP)
        if (node.server == "127.0.0.1" || node.server == "0.0.0.0" || node.server.equals("localhost", ignoreCase = true) ||
            (node.server == "1.1.1.1" && node.port == 1080) || node.port <= 0) {
            return false
        }
        val remark = node.remark.trim()
        if (remark.startsWith("👤") || remark.startsWith("📊") || remark.startsWith("⌛") || remark.startsWith("⏳")) {
            return false
        }
        val lowerRemark = remark.lowercase()
        if (lowerRemark.contains("mkhatab")) {
            return false
        }

        // If node has Reality public key (pbk), it is an encrypted Reality tunnel, NOT plaintext!
        if (!node.pbk.isNullOrBlank()) {
            return true
        }

        val proto = node.protocol.lowercase().trim()
        if (proto in listOf("wireguard", "hysteria", "hysteria2", "hy2", "tuic")) {
            return true
        }

        // VLESS post-quantum native encryption (e.g. mlkem768x25519plus...) encrypts payload even when security=none
        val enc = node.encryption?.lowercase()?.trim()
        if (proto == "vless" && !enc.isNullOrBlank() && enc != "none") {
            return true
        }

        // Plaintext nodes (security=none) cannot bypass DPI filtering
        val sec = node.security?.lowercase()?.trim() ?: "none"
        if (sec in listOf("wireguard", "reality", "tls")) {
            return true
        }
        if (sec == "none" || sec.isEmpty()) {
            return false
        }
        return true
    }

    private fun testTcpLatency(host: String, port: Int, timeoutMs: Int): Long {
        val start = System.currentTimeMillis()
        return try {
            Socket().use { socket ->
                AsanVpnService.protectSocket(socket)
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                System.currentTimeMillis() - start
            }
        } catch (e: Exception) {
            -1L // Timed out or connection refused
        }
    }
}
