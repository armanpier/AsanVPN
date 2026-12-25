package com.asanvpn.app.data

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import com.asanvpn.app.data.models.ConnectRequest
import com.asanvpn.app.data.models.ConnectResponse
import com.asanvpn.app.data.models.UserInfo
import com.asanvpn.app.data.models.VpnNode
import com.asanvpn.app.service.AsanVpnService
import com.asanvpn.app.util.AppLogger
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class AuthRevokedException(val status: String, override val message: String) : Exception(message)

object CloudflareEdgeTester {
    private val candidateIps = listOf(
        "162.159.153.4",
        "162.159.152.4",
        "162.159.138.1",
        "162.159.143.1",
        "141.101.121.1",
        "141.101.122.1",
        "188.114.97.7",
        "188.114.96.7",
        "104.16.132.229",
        "104.16.133.229",
        "198.41.214.162",
        "108.162.193.1"
    )

    @Volatile
    private var cachedWorkingIps: List<InetAddress>? = null
    private var lastCheckTime = 0L

    fun getWorkingCloudflareIps(hostname: String): List<InetAddress> {
        val now = System.currentTimeMillis()
        val cached = cachedWorkingIps
        if (cached != null && now - lastCheckTime < 180_000L) {
            return cached
        }

        val responsive = Collections.synchronizedList(mutableListOf<Pair<String, Long>>())
        val threads = candidateIps.map { ip ->
            Thread {
                val start = System.currentTimeMillis()
                try {
                    Socket().use { s ->
                        s.connect(InetSocketAddress(ip, 443), 400)
                        val elapsed = System.currentTimeMillis() - start
                        responsive.add(Pair(ip, elapsed))
                    }
                } catch (_: Exception) {}
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(450) }

        val sortedIps = if (responsive.isNotEmpty()) {
            responsive.sortedBy { it.second }.map { it.first }
        } else {
            listOf("162.159.153.4", "162.159.138.1", "141.101.121.1", "188.114.97.7")
        }

        val result = sortedIps.mapNotNull { ipStr ->
            try {
                InetAddress.getByAddress(hostname, InetAddress.getByName(ipStr).address)
            } catch (_: Exception) {
                null
            }
        }

        cachedWorkingIps = result
        lastCheckTime = now
        return result
    }
}

class VpnRepository(private val context: Context) {

    private val prefs = PreferencesManager(context)
    private val gson = Gson()

    companion object {
        internal val REVOKED_STATUSES = setOf(
            "invalid_pin",
            "disabled",
            "expired",
            "deleted",
            "device_locked",
            "traffic_exhausted"
        )

        var lastDebugLog: String
            get() = AppLogger.getAdminLog()
            set(_) {}

        fun getBootstrapNodes(): List<VpnNode> {
            return listOf(
                VpnNode(
                    protocol = "vless",
                    remark = "🇳🇴 Norway (سرور راه‌انداز)",
                    server = "netshield.officialvpn.shop",
                    port = 20125,
                    uuid = "7e1a90d4-1f7c-48be-9b3f-1d8f6d7a4c9e",
                    type = "tcp",
                    security = "reality",
                    sni = "speedtest.net",
                    pbk = "1A8VfHw1l9sN0pX8zK3mQ7rT2vY4bC6xZ9jL5wP8dE",
                    sid = "6a",
                    spx = "/",
                    flow = "xtls-rprx-vision"
                ),
                VpnNode(
                    protocol = "vless",
                    remark = "🇨🇿 Czechia (سرور راه‌انداز)",
                    server = "netshield.officialvpn.shop",
                    port = 20014,
                    uuid = "7e1a90d4-1f7c-48be-9b3f-1d8f6d7a4c9e",
                    type = "tcp",
                    security = "reality",
                    sni = "speedtest.net",
                    pbk = "1A8VfHw1l9sN0pX8zK3mQ7rT2vY4bC6xZ9jL5wP8dE",
                    sid = "6a",
                    spx = "/",
                    flow = "xtls-rprx-vision"
                )
            )
        }
    }

    /**
     * Resilient DNS that uses tested clean Cloudflare Edge IPs or ArvanCloud Edge IPs to bypass Iranian ISP poisoning
     */
    private class ResilientDns : Dns {
        private val arvanEdgeIps by lazy {
            listOf(
                "185.143.234.134",
                "185.143.233.134",
                "185.143.234.133",
                "185.143.233.133",
                "185.143.232.133",
                "185.143.235.133",
                "37.32.3.52",
                "37.32.3.77",
                "37.32.3.137"
            ).mapNotNull { ip ->
                try { InetAddress.getByName(ip) } catch (_: Exception) { null }
            }
        }

        override fun lookup(hostname: String): List<InetAddress> {
            if (hostname.contains("arvanedge.ir") || hostname == "asancloud.top" || hostname.endsWith(".asancloud.top")) {
                return try {
                    val sys = Dns.SYSTEM.lookup(hostname).filter { addr ->
                        val h = addr.hostAddress ?: ""
                        !h.startsWith("10.10.") && h != "127.0.0.1" && h != "0.0.0.0"
                    }
                    if (sys.isNotEmpty()) sys else arvanEdgeIps
                } catch (_: Exception) {
                    arvanEdgeIps
                }
            }

            if (hostname.contains("workers.dev") || hostname.contains("hi-deploy") ||
                hostname == "spareone.icu" || hostname == "onthepoint.live") {
                val cleanIps = CloudflareEdgeTester.getWorkingCloudflareIps(hostname)
                if (cleanIps.isNotEmpty()) {
                    return cleanIps
                }
            }

            return try {
                val systemAddresses = Dns.SYSTEM.lookup(hostname)
                val cleanSystem = systemAddresses.filter { addr ->
                    val host = addr.hostAddress ?: ""
                    !host.startsWith("10.10.") && host != "127.0.0.1" && host != "0.0.0.0"
                }
                if (cleanSystem.isNotEmpty()) cleanSystem else CloudflareEdgeTester.getWorkingCloudflareIps(hostname)
            } catch (e: Exception) {
                CloudflareEdgeTester.getWorkingCloudflareIps(hostname)
            }
        }
    }

    class Android7CompatTrustManager : X509TrustManager {
        private val defaultTrustManager: X509TrustManager by lazy {
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(null as KeyStore?)
            tmf.trustManagers.first { it is X509TrustManager } as X509TrustManager
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            defaultTrustManager.checkClientTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            defaultTrustManager.checkServerTrusted(chain, authType)
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = defaultTrustManager.acceptedIssuers
    }

    class Tls12SocketFactory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket = patch(delegate.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String, port: Int): Socket = patch(delegate.createSocket(host, port))
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = patch(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress, port: Int): Socket = patch(delegate.createSocket(host, port))
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket = patch(delegate.createSocket(address, port, localAddress, localPort))

        private fun patch(s: Socket): Socket {
            if (s is SSLSocket) {
                try {
                    s.enabledProtocols = arrayOf("TLSv1.2", "TLSv1.3")
                } catch (_: Exception) {
                    try { s.enabledProtocols = arrayOf("TLSv1.2") } catch (_: Exception) {}
                }
            }
            return s
        }
    }

    internal var workerEndpointsOverride: List<String>? = null
    internal var socketProtectorOverride: ((Socket) -> Unit)? = null
    internal var isVpnActiveOverride: (() -> Boolean)? = null
    internal var deviceIdOverride: String? = null

    internal class ProtectedSocketFactory(
        private val socketProtector: (Socket) -> Unit
    ) : SocketFactory() {
        private fun newProtectedSocket(): Socket = Socket().also { socketProtector(it) }

        override fun createSocket(): Socket = newProtectedSocket()

        override fun createSocket(host: String, port: Int): Socket =
            newProtectedSocket().apply { connect(InetSocketAddress(host, port)) }

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            newProtectedSocket().apply {
                bind(InetSocketAddress(localHost, localPort))
                connect(InetSocketAddress(host, port))
            }

        override fun createSocket(host: InetAddress, port: Int): Socket =
            newProtectedSocket().apply { connect(InetSocketAddress(host, port)) }

        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            newProtectedSocket().apply {
                bind(InetSocketAddress(localAddress, localPort))
                connect(InetSocketAddress(address, port))
            }
    }

    private fun buildHttpClient(
        useProtectedSockets: Boolean,
        connectTimeoutSec: Long = 12L,
        readTimeoutSec: Long = 20L
    ): OkHttpClient {
        val trustManager = Android7CompatTrustManager()
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf(trustManager), null)

        val builder = OkHttpClient.Builder()
            .sslSocketFactory(Tls12SocketFactory(sslContext.socketFactory), trustManager)
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.CLEARTEXT))
            .dns(ResilientDns())
            .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)

        if (useProtectedSockets) {
            builder.socketFactory(
                ProtectedSocketFactory { socket ->
                    socketProtectorOverride?.invoke(socket) ?: AsanVpnService.protectSocket(socket)
                }
            )
        }
        return builder.build()
    }

    private val client: OkHttpClient by lazy { buildHttpClient(useProtectedSockets = false) }
    private val protectedClient: OkHttpClient by lazy {
        buildHttpClient(useProtectedSockets = true, connectTimeoutSec = 6L, readTimeoutSec = 10L)
    }

    private fun sec(encoded: String): String {
        return try {
            val bytes = try {
                android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)?.takeIf { it.isNotEmpty() }
            } catch (_: Throwable) {
                null
            } ?: java.util.Base64.getDecoder().decode(encoded)
            val decoded = ByteArray(bytes.size)
            val k = 0x5A
            for (i in bytes.indices) {
                decoded[i] = (bytes[i].toInt() xor k).toByte()
            }
            String(decoded, Charsets.UTF_8)
        } catch (_: Throwable) {
            encoded
        }
    }

    // Obfuscated endpoints to prevent static string extraction
    private val workerEndpoints by lazy {
        listOf(
            sec("Mi4uKilgdXU7KTs0OTY1Lz50LjUq"), // Primary Official Domain (https://asancloud.top - ArvanCloud CDN)
            sec("Mi4uKilgdXU7KTs0LCo0dz47KTI4NTsoPnQ7KDc7NCozPyh3NSIsKCJ0OygsOzQ/Pj0/dDMo"), // Backup ArvanCloud Edge Gateway (Iran Direct - Unblocked)
            sec("Mi4uKmB1dWJvdGhqaHRoam10a2tv"), // Direct VPS (http://85.202.207.115 - 100% DNS & SSL immune)
            sec("Mi4uKilgdXU7KTs0LCo0dy01KDE/KHQyM3c+Pyo2NSN0LTUoMT8oKXQ+Pyw="), // Cloudflare Worker (Fallback 1)
            sec("Mi4uKilgdXUpKjsoPzU0P3QzOS8="), // spareone.icu (Fallback 2)
            sec("Mi4uKilgdXU1NC4yPyo1MzQudDYzLD8=") // onthepoint.live (Fallback 3)
        )
    }

    private fun activeEndpoints(): List<String> = workerEndpointsOverride ?: workerEndpoints

    private fun isVpnRunning(): Boolean = isVpnActiveOverride?.invoke() ?: (AsanVpnService.serviceInstance != null)

    private fun clientsForRequest(): List<OkHttpClient> =
        if (isVpnRunning()) listOf(protectedClient, client) else listOf(client)

    private fun revocationException(status: String, messageFa: String?): AuthRevokedException {
        val msg = messageFa?.takeIf { it.isNotBlank() } ?: PreferencesManager.defaultRevocationMessage(status)
        return AuthRevokedException(status, msg)
    }

    private fun persistUserInfo(pin: String, info: UserInfo?) {
        info ?: return
        prefs.savedPin = pin
        prefs.userName = info.name ?: "کاربر گرامی"
        prefs.daysLeft = info.daysLeft ?: -1
        if (info.trafficTotalBytes != null) {
            prefs.trafficTotalBytes = info.trafficTotalBytes
        }
        if (info.trafficRemainingBytes != null) {
            val rem = if (info.trafficTotalBytes != null && info.trafficTotalBytes <= 0L) -1L else info.trafficRemainingBytes
            prefs.trafficRemainingBytes = rem
        }
        val rawTier = info.subscriptionTier?.trim()?.lowercase()
        prefs.subscriptionTier = when (rawTier) {
            "vip" -> "vip"
            "unlimited" -> "unlimited"
            else -> "normal"
        }
        prefs.supportPhone = info.supportPhone ?: "+989120000000"
        prefs.supportTelegram = info.supportTelegram ?: "AsanSupport"
        info.isAdmin?.let { prefs.isAdmin = it }
    }

    private fun executeSignedConnectCall(
        httpClient: OkHttpClient,
        url: String,
        pin: String,
        jsonPayload: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): Pair<Int, ConnectResponse?> {
        fun performOnce(): Triple<Int, ConnectResponse?, Boolean> {
            val timestamp = com.asanvpn.app.util.SecuritySigner.currentEffectiveEpochSeconds()
            val signature = com.asanvpn.app.util.SecuritySigner.generateSignature(pin, timestamp)
            val reqBuilder = Request.Builder()
                .url(url)
                .post(jsonPayload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .header("User-Agent", "AsanVPN-Android/1.0.0")
                .header("X-App-Signature", signature)
                .header("X-App-Timestamp", timestamp.toString())
            extraHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }

            httpClient.newCall(reqBuilder.build()).execute().use { response ->
                val responseStr = response.body?.string() ?: ""
                AppLogger.logAdmin("Worker HTTP ${response.code} (Response size: ${responseStr.length} bytes)")
                val parsed = try {
                    gson.fromJson(responseStr, ConnectResponse::class.java)
                } catch (_: Exception) {
                    null
                }
                val dateCalibrated = com.asanvpn.app.util.SecuritySigner.updateClockOffsetFromHttpDate(response.header("Date"))
                val bodyCalibrated = com.asanvpn.app.util.SecuritySigner.updateClockOffsetFromServerEpoch(parsed?.serverTime)
                return Triple(response.code, parsed, dateCalibrated || bodyCalibrated)
            }
        }

        val (firstCode, firstParsed, calibrated) = performOnce()
        if (firstCode == 403 && firstParsed?.status == "forbidden" && calibrated) {
            AppLogger.logAdmin("Clock drift detected on $url; synced offset=${com.asanvpn.app.util.SecuritySigner.clockOffsetSeconds}s and retrying")
            val (retryCode, retryParsed, _) = performOnce()
            return retryCode to retryParsed
        }
        return firstCode to firstParsed
    }

    @SuppressLint("HardwareIds")
    fun getDeviceId(): String {
        deviceIdOverride?.let { return it }
        return Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "UNKNOWN_DEVICE"
    }

    /**
     * Checks live PIN/session validity against backend without triggering failed-attempt rate limit lockout.
     * Bypasses an active (or dead) VPN TUN via ProtectedSocketFactory first so revocations are detected immediately.
     * Never falls back to cached nodes: returns Result.failure(AuthRevokedException) on revocation or a normal
     * failure on transient network unavailability.
     */
    data class SessionCheckMeta(val userInfo: UserInfo?, val panelsVersion: Long?)

    suspend fun checkSessionValidity(pin: String): Result<UserInfo?> =
        checkSessionValidityWithMeta(pin).map { it.userInfo }

    suspend fun checkSessionValidityWithMeta(pin: String): Result<SessionCheckMeta> = withContext(Dispatchers.IO) {
        val deviceId = getDeviceId()
        val payloadJson = gson.toJson(ConnectRequest(pin = pin, deviceId = deviceId))
        val headers = mapOf("X-Session-Check" to "1")

        var forbiddenMessageFa: String? = null
        for (httpClient in clientsForRequest()) {
            for (baseUrl in activeEndpoints()) {
                val maskedBase = baseUrl.replace(Regex("://[^/]+"), "://***")
                try {
                    var (code, parsed) = executeSignedConnectCall(
                        httpClient = httpClient,
                        url = "$baseUrl/api/v1/session/check",
                        pin = pin,
                        jsonPayload = payloadJson,
                        extraHeaders = headers
                    )
                    // Compatibility fallback if an edge/older mirror doesn't recognize /api/v1/session/check
                    if (code == 404 || code == 405) {
                        val fallbackRes = executeSignedConnectCall(
                            httpClient = httpClient,
                            url = "$baseUrl/api/v1/connect",
                            pin = pin,
                            jsonPayload = payloadJson,
                            extraHeaders = headers
                        )
                        code = fallbackRes.first
                        parsed = fallbackRes.second
                    }

                    if (code in 200..299 && parsed != null && (parsed.status == "valid" || parsed.status == "success")) {
                        prefs.failedPinAttempts = 0
                        prefs.lockoutUntil = 0L
                        persistUserInfo(pin, parsed.userInfo)
                        persistTelemetryConfig(parsed.telemetry)
                        return@withContext Result.success(SessionCheckMeta(parsed.userInfo, parsed.panelsVersion))
                    } else if (parsed != null && parsed.status in REVOKED_STATUSES) {
                        val revoked = revocationException(parsed.status, parsed.messageFa)
                        AppLogger.logUser("❌ وضعیت اشتراک: ${revoked.message}")
                        AppLogger.logAdmin("Session Check Revoked: HTTP $code | Status: ${parsed.status}")
                        return@withContext Result.failure(revoked)
                    } else if (parsed != null && parsed.status == "forbidden") {
                        forbiddenMessageFa = parsed.messageFa ?: "اعتبار زمانی یا امنیتی درخواست تایید نشد."
                        AppLogger.logAdmin("Session Check forbidden from $maskedBase: HTTP $code")
                    } else {
                        AppLogger.logAdmin("Session Check unexpected response from $maskedBase: HTTP $code | Status: ${parsed?.status}")
                    }
                } catch (e: Exception) {
                    AppLogger.logAdmin("Session Check transport error via $maskedBase: ${e.javaClass.simpleName}")
                }
            }
        }
        Result.failure(Exception(forbiddenMessageFa ?: "خطا در بررسی وضعیت اشتراک (عدم دسترسی به سرور)"))
    }

    suspend fun syncWithWorker(pin: String): Result<ConnectResponse> = withContext(Dispatchers.IO) {
        val deviceId = getDeviceId()
        val payloadJson = gson.toJson(ConnectRequest(pin = pin, deviceId = deviceId))

        AppLogger.logUser("📡 در حال استعلام وضعیت اشتراک...")
        val maskedPin = if (pin.length > 2) "***${pin.takeLast(2)}" else "***"
        val maskedDev = if (deviceId.length > 4) "***${deviceId.takeLast(4)}" else "***"
        AppLogger.logAdmin("Sync initiated for PIN: $maskedPin (Device: $maskedDev)")

        var rejectedStatus: String? = null
        var rejectionMessageFa: String? = null
        var forbiddenMessageFa: String? = null

        for (httpClient in clientsForRequest()) {
            for (baseUrl in activeEndpoints()) {
                val url = "$baseUrl/api/v1/connect"
                val maskedUrl = url.replace(Regex("://[^/]+"), "://***")
                AppLogger.logAdmin("Connecting to route: $maskedUrl")
                try {
                    val (code, parsed) = executeSignedConnectCall(
                        httpClient = httpClient,
                        url = url,
                        pin = pin,
                        jsonPayload = payloadJson
                    )

                    if (code in 200..299 && parsed?.status == "success") {
                        prefs.failedPinAttempts = 0
                        prefs.lockoutUntil = 0L
                        persistUserInfo(pin, parsed.userInfo)
                        persistTelemetryConfig(parsed.telemetry)
                        val cleanNodes = parsed.nodes?.let { cleanNodeRemarks(it) }
                        if (!cleanNodes.isNullOrEmpty()) {
                            prefs.cachedNodesJson = gson.toJson(cleanNodes)
                        }
                        if (parsed.panelsVersion != null && parsed.panelsVersion > prefs.lastSeenPanelsVersion) {
                            prefs.lastSeenPanelsVersion = parsed.panelsVersion
                        }
                        val cleanGuardNodes = parsed.geminiGuardNodes?.let { cleanNodeRemarks(it) }
                        if (cleanGuardNodes != null) {
                            prefs.cachedGeminiGuardNodesJson = gson.toJson(cleanGuardNodes)
                        }
                        if (parsed.warpConfig != null &&
                            parsed.warpConfig.secretKey.isNotBlank() &&
                            parsed.warpConfig.publicKey.isNotBlank()
                        ) {
                            prefs.warpConfig = parsed.warpConfig
                        }
                        val count = cleanNodes?.size ?: 0
                        AppLogger.logUser("✅ مشخصات اشتراک تایید شد (${count} سرور دریافت گردید)")
                        AppLogger.logAdmin("Connect SUCCESS. Received $count subscription nodes (Guard Gemini=${cleanGuardNodes?.size ?: -1}).")
                        return@withContext Result.success(parsed.copy(nodes = cleanNodes, geminiGuardNodes = cleanGuardNodes))
                    } else if (parsed != null && parsed.status in REVOKED_STATUSES) {
                        val revoked = revocationException(parsed.status, parsed.messageFa)
                        rejectedStatus = revoked.status
                        rejectionMessageFa = revoked.message
                        AppLogger.logUser("❌ وضعیت اشتراک: $rejectionMessageFa")
                        AppLogger.logAdmin("Auth Rejected: HTTP $code | Status: ${parsed.status}")
                        return@withContext Result.failure(revoked)
                    } else if (parsed != null && (code == 429 || parsed.status == "rate_limited")) {
                        val lockUntil = parsed.lockedUntilTimestamp ?: (System.currentTimeMillis() + ((parsed.retryAfterSeconds ?: 1800L) * 1000L))
                        prefs.lockoutUntil = lockUntil
                        prefs.failedPinAttempts = 3
                        rejectionMessageFa = parsed.messageFa ?: "تعداد تلاش‌ها بیش از حد مجاز است. لطفاً ۳۰ دقیقه دیگر تلاش کنید."
                        AppLogger.logUser("⚠️ محدودیت تلاش: بیش از حد مجاز")
                        AppLogger.logAdmin("Rate limited: HTTP $code | Status: ${parsed.status}")
                        return@withContext Result.failure(Exception(rejectionMessageFa))
                    } else if (parsed != null && parsed.status == "forbidden") {
                        forbiddenMessageFa = parsed.messageFa ?: "اعتبار زمانی درخواست منقضی شده است. لطفاً ساعت دستگاه را بررسی کنید."
                        AppLogger.logUser("⚠️ $forbiddenMessageFa")
                        AppLogger.logAdmin("Server returned forbidden ($code) from $maskedUrl")
                    } else {
                        AppLogger.logUser("⚠️ دریافت پاسخ غیرمنتظره از سرور ($code)")
                        AppLogger.logAdmin("Server returned non-success: HTTP $code | Status: ${parsed?.status}")
                    }
                } catch (e: Exception) {
                    AppLogger.logUser("⚠️ در حال ارزیابی مسیرهای ارتباطی شبکه...")
                    AppLogger.logAdmin("syncWithWorker error: ${e.javaClass.simpleName} - ${e.message?.replace(Regex("[0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+"), "***") ?: "unknown"}")
                }
            }
        }

        if (rejectedStatus != null) {
            Result.failure(AuthRevokedException(rejectedStatus, rejectionMessageFa ?: PreferencesManager.defaultRevocationMessage(rejectedStatus)))
        } else {
            // General network failure (VPN is OFF and panel blocked by ISP):
            // Fallback 1: Cached subscription nodes from previous session
            val cachedJson = prefs.cachedNodesJson
            if (!cachedJson.isNullOrBlank()) {
                val cached = try {
                    gson.fromJson(cachedJson, Array<VpnNode>::class.java).toList()
                } catch (_: Exception) { null }
                if (!cached.isNullOrEmpty()) {
                    AppLogger.logUser("🔄 استفاده از سرورهای کش‌شده از اتصال قبلی (${cached.size} سرور)")
                    AppLogger.logAdmin("Serving cached subscription nodes (${cached.size})")
                    return@withContext Result.success(
                        ConnectResponse(
                            status = "success",
                            messageFa = null,
                            supportPhone = prefs.supportPhone,
                            supportTelegram = prefs.supportTelegram,
                            retryAfterSeconds = null,
                            lockedUntilTimestamp = null,
                            userInfo = UserInfo(
                                name = prefs.userName,
                                daysLeft = prefs.daysLeft,
                                trafficRemainingBytes = prefs.trafficRemainingBytes,
                                trafficTotalBytes = prefs.trafficTotalBytes,
                                subscriptionTier = prefs.subscriptionTier,
                                supportPhone = prefs.supportPhone,
                                supportTelegram = prefs.supportTelegram,
                                isAdmin = prefs.isAdmin
                            ),
                            nodes = cached,
                            xrayConfig = null,
                            singboxConfig = null,
                            geminiGuardNodes = if (prefs.isUnlimitedTier) emptyList() else getCachedGeminiGuardNodes()
                        )
                    )
                }
            }

            // When no live connection is available and no cached nodes exist, report actual error
            // (never return fake success or dummy quota)
            AppLogger.logUser("❌ ${forbiddenMessageFa ?: "امکان برقراری ارتباط با سرور اشتراک وجود ندارد"}")
            AppLogger.logAdmin("syncWithWorker failed: ${forbiddenMessageFa ?: "No live connection and no cached nodes"}")
            return@withContext Result.failure(
                Exception(forbiddenMessageFa ?: "خطا در برقراری ارتباط با سرور. لطفاً اتصال اینترنت خود را بررسی کرده و مجدداً تلاش فرمایید.")
            )
        }
    }

    data class CheckLockoutResponse(
        val status: String? = null,
        val locked: Boolean? = null,
        @SerializedName("remaining_seconds") val remainingSeconds: Long? = null,
        @SerializedName("admin_unlocked") val adminUnlocked: Boolean? = null,
        @SerializedName("message_fa") val messageFa: String? = null
    )

    suspend fun checkLockout(pin: String): Result<Boolean> = withContext(Dispatchers.IO) {
        val deviceId = getDeviceId()
        val jsonPayload = gson.toJson(mapOf("pin" to pin, "device_id" to deviceId))
        val body = jsonPayload.toRequestBody("application/json".toMediaType())

        for (baseUrl in workerEndpoints) {
            val url = "$baseUrl/api/v1/check_lockout"
            try {
                val timestamp = com.asanvpn.app.util.SecuritySigner.currentEffectiveEpochSeconds()
                val signature = com.asanvpn.app.util.SecuritySigner.generateSignature(pin, timestamp)
                val req = Request.Builder()
                    .url(url)
                    .post(body)
                    .header("User-Agent", "AsanVPN-Android/1.0.0")
                    .header("X-App-Signature", signature)
                    .header("X-App-Timestamp", timestamp.toString())
                    .build()

                client.newCall(req).execute().use { response ->
                    val respStr = response.body?.string() ?: ""
                    if (response.isSuccessful) {
                        val parsed = try {
                            gson.fromJson(respStr, CheckLockoutResponse::class.java)
                        } catch (e: Exception) { null }

                        if (parsed?.adminUnlocked == true || parsed?.locked == false) {
                            prefs.lockoutUntil = 0L
                            prefs.failedPinAttempts = 0
                            AppLogger.logUser("🔓 قفل ۳۰ دقیقه‌ای با موفقیت برطرف شد")
                            AppLogger.logAdmin("Lockout cleared via check_lockout: HTTP ${response.code} | Status: ${parsed?.status}")
                            return@withContext Result.success(true)
                        } else {
                            if (parsed?.locked == true && (parsed.remainingSeconds ?: 0L) > 0L) {
                                prefs.lockoutUntil = System.currentTimeMillis() + (parsed.remainingSeconds!! * 1000L)
                            }
                            return@withContext Result.success(false)
                        }
                    }
                }
            } catch (e: Exception) {
                val maskedBaseUrl = baseUrl.replace(Regex("://[^/]+"), "://***")
                AppLogger.logAdmin("check_lockout error for $maskedBaseUrl: ${e.javaClass.simpleName}")
            }
        }
        Result.failure(Exception("خطا در ارتباط با سرور"))
    }

    private data class WarpEndpointResponse(
        val status: String? = null,
        @com.google.gson.annotations.SerializedName("warp_config")
        val warpConfig: com.asanvpn.app.data.models.WarpConfig? = null,
        val message: String? = null
    )

    /**
     * Provisions and caches the free Cloudflare WARP WireGuard profile from the backend
     * on first install / app startup (or when missing) so Gemini routing works immediately.
     */
    suspend fun ensureWarpProfileInitialized(forceRefresh: Boolean = false): Result<com.asanvpn.app.data.models.WarpConfig> =
        withContext(Dispatchers.IO) {
            val existing = prefs.warpConfig
            if (!forceRefresh && existing != null &&
                existing.secretKey.isNotBlank() && existing.publicKey.isNotBlank()
            ) {
                return@withContext Result.success(existing)
            }

            var lastError = "عدم پاسخگویی سرور برای ساخت پروفایل WARP"
            for (baseUrl in workerEndpoints) {
                try {
                    val req = Request.Builder()
                        .url("$baseUrl/api/v1/warp")
                        .get()
                        .build()
                    client.newCall(req).execute().use { resp ->
                        val raw = resp.body?.string() ?: ""
                        if (resp.isSuccessful) {
                            val parsed = gson.fromJson(raw, WarpEndpointResponse::class.java)
                            val wc = parsed?.warpConfig
                            if (wc != null && wc.secretKey.isNotBlank() && wc.publicKey.isNotBlank()) {
                                prefs.warpConfig = wc
                                return@withContext Result.success(wc)
                            }
                            lastError = parsed?.message ?: "پاسخ سرور فاقد کلیدهای معتبر WARP بود"
                        } else {
                            lastError = "خطای سرور (HTTP ${resp.code}) هنگام دریافت پروفایل WARP"
                        }
                    }
                } catch (e: Exception) {
                    lastError = "خطای شبکه در ساخت پروفایل WARP: ${e.message ?: "نامشخص"}"
                }
            }
            Result.failure(Exception(lastError))
        }

    private fun persistTelemetryConfig(cfg: com.asanvpn.app.data.models.TelemetryConfig?) {
        cfg ?: return
        prefs.isTelemetryEnabled = cfg.enabled
        prefs.telemetrySamplePercent = cfg.samplePercent
        prefs.telemetryMinIntervalSec = cfg.minIntervalSec
    }

    suspend fun uploadDiagnosticTelemetry(payloadJson: String): Boolean = withContext(Dispatchers.IO) {
        val body = payloadJson.toRequestBody("application/json; charset=utf-8".toMediaType())
        for (httpClient in clientsForRequest()) {
            for (baseUrl in activeEndpoints()) {
                try {
                    val req = Request.Builder()
                        .url("$baseUrl/api/v1/telemetry/logs")
                        .post(body)
                        .header("User-Agent", "AsanVPN-Android/1.0.0")
                        .build()
                    httpClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            return@withContext true
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }
        false
    }

    fun uploadTelemetryFireAndForget(eventType: String) {
        val deviceId = getDeviceId()
        val built = try {
            com.asanvpn.app.util.TelemetryReporter.buildFromRuntime(context, deviceId, eventType)
        } catch (_: Exception) {
            null
        } ?: return
        val payloadJson = built.first
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            runCatching { uploadDiagnosticTelemetry(payloadJson) }
        }
    }

    suspend fun fetchBroadcastNotifications(tier: String): List<com.asanvpn.app.util.BroadcastNotificationItem> =
        withContext(Dispatchers.IO) {
            if (com.asanvpn.app.BuildConfig.IS_TV_EDITION) return@withContext emptyList()
            val cleanTier = tier.trim().lowercase().let {
                if (it in setOf("normal", "vip", "unlimited")) it else "normal"
            }
            for (httpClient in clientsForRequest()) {
                for (baseUrl in activeEndpoints()) {
                    try {
                        val req = Request.Builder()
                            .url("$baseUrl/api/v1/notifications?edition=mobile&tier=$cleanTier")
                            .get()
                            .header("User-Agent", "AsanVPN-Android/${com.asanvpn.app.BuildConfig.VERSION_NAME}")
                            .header("X-Asan-Edition", "mobile")
                            .build()
                        httpClient.newCall(req).execute().use { resp ->
                            if (resp.isSuccessful) {
                                val raw = resp.body?.string()
                                if (!raw.isNullOrBlank()) {
                                    val parsed = gson.fromJson(
                                        raw,
                                        com.asanvpn.app.util.BroadcastNotificationsResponse::class.java
                                    )
                                    if (parsed?.success == true && parsed.edition.lowercase() != "tv") {
                                        return@withContext parsed.notifications ?: emptyList()
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            emptyList()
        }

    private fun cleanNodeRemarks(nodes: List<VpnNode>): List<VpnNode> =
        nodes.map { n ->
            val cr = com.asanvpn.app.data.models.cleanNodeRemark(n.remark)
            if (cr != n.remark) n.copy(remark = cr) else n
        }

    fun getCachedNodes(): List<VpnNode> {
        val cachedJson = prefs.cachedNodesJson
        if (!cachedJson.isNullOrBlank()) {
            return try {
                val nodes = gson.fromJson(cachedJson, Array<VpnNode>::class.java).toList()
                cleanNodeRemarks(nodes)
            } catch (_: Exception) {
                emptyList()
            }
        }
        return emptyList()
    }

    fun getCachedGeminiGuardNodes(preferredPort: Int = prefs.lastWorkingGuardPort): List<VpnNode> {
        val raw = prefs.cachedGeminiGuardNodesJson
        val baseList = if (raw != null) {
            if (raw.isBlank()) emptyList()
            else try {
                val nodes = gson.fromJson(raw, Array<VpnNode>::class.java).toList()
                cleanNodeRemarks(nodes).filter { !com.asanvpn.app.service.PingTester.isGeminiRestrictedNode(it) }
            } catch (_: Exception) {
                emptyList()
            }
        } else {
            getCachedNodes().filter {
                it.panelId == "panel_goguard_default" && !com.asanvpn.app.service.PingTester.isGeminiRestrictedNode(it)
            }
        }
        if (preferredPort <= 0 || baseList.size <= 1) return baseList
        val preferred = baseList.firstOrNull { it.port == preferredPort } ?: return baseList
        return listOf(preferred) + baseList.filterNot { it.port == preferredPort }
    }
}
