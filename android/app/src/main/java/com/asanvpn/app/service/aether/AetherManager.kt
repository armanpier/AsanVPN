package com.asanvpn.app.service.aether

import android.content.Context
import android.util.Log
import com.asanvpn.app.util.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToLong

enum class AetherConnectionStatus {
    INACTIVE,
    CONNECTING,
    VALIDATING,
    CONNECTED,
    DEGRADED,
    ERROR
}

enum class AetherDegradeReason(val labelFa: String) {
    NONE(""),
    STARTUP_TIMEOUT("تایم‌اوت در اتصال اولیه"),
    BINARY_MISSING("باینری Aether یافت نشد"),
    INSTABILITY("ناپایداری یا قطع پکت بالا"),
    SLOW_SPEED("سرعت بسیار پایین")
}

/**
 * Pure policy engine governing Aether Priority #1 execution, instability/slow-speed
 * degradation detection, exponential cooldowns, and hysteresis recovery promotion.
 */
object AetherFailoverPolicy {
    const val MAX_ACCEPTABLE_LATENCY_MS = 2200L
    const val MIN_RECOVERY_PROMOTE_LATENCY_MS = 1800L
    const val MIN_ACCEPTABLE_SPEED_MBS = 0.20
    const val MIN_RECOVERY_PROMOTE_SPEED_MBS = 0.40
    const val CONSECUTIVE_PING_FAIL_THRESHOLD = 2
    const val CONSECUTIVE_HIGH_LATENCY_THRESHOLD = 3
    const val CONSECUTIVE_SLOW_SPEED_THRESHOLD = 2
    const val BASE_COOLDOWN_MS = 180_000L // 3 min initial dwell/cooldown on panel fallback
    const val MAX_COOLDOWN_MS = 1_800_000L // 30 min max backoff cap

    data class HealthSnapshot(
        val latencyMs: Long,
        val speedMBs: Double? = null
    )

    data class HealthEvaluation(
        val shouldFallbackToPanel: Boolean,
        val reason: AetherDegradeReason,
        val nextConsecutiveFails: Int,
        val nextHighLatencyStreak: Int,
        val nextSlowSpeedStreak: Int
    )

    fun evaluateActiveHealth(
        snapshot: HealthSnapshot,
        prevConsecutiveFails: Int,
        prevHighLatencyStreak: Int,
        prevSlowSpeedStreak: Int
    ): HealthEvaluation {
        if (snapshot.latencyMs <= 0L) {
            val fails = prevConsecutiveFails + 1
            return HealthEvaluation(
                shouldFallbackToPanel = fails >= CONSECUTIVE_PING_FAIL_THRESHOLD,
                reason = if (fails >= CONSECUTIVE_PING_FAIL_THRESHOLD) AetherDegradeReason.INSTABILITY else AetherDegradeReason.NONE,
                nextConsecutiveFails = fails,
                nextHighLatencyStreak = prevHighLatencyStreak,
                nextSlowSpeedStreak = prevSlowSpeedStreak
            )
        }

        val highLatStreak = if (snapshot.latencyMs > MAX_ACCEPTABLE_LATENCY_MS) {
            prevHighLatencyStreak + 1
        } else {
            0
        }

        val slowStreak = when {
            snapshot.speedMBs == null -> prevSlowSpeedStreak
            snapshot.speedMBs < MIN_ACCEPTABLE_SPEED_MBS -> prevSlowSpeedStreak + 1
            else -> 0
        }

        return when {
            highLatStreak >= CONSECUTIVE_HIGH_LATENCY_THRESHOLD -> HealthEvaluation(
                shouldFallbackToPanel = true,
                reason = AetherDegradeReason.INSTABILITY,
                nextConsecutiveFails = 0,
                nextHighLatencyStreak = highLatStreak,
                nextSlowSpeedStreak = slowStreak
            )
            slowStreak >= CONSECUTIVE_SLOW_SPEED_THRESHOLD -> HealthEvaluation(
                shouldFallbackToPanel = true,
                reason = AetherDegradeReason.SLOW_SPEED,
                nextConsecutiveFails = 0,
                nextHighLatencyStreak = highLatStreak,
                nextSlowSpeedStreak = slowStreak
            )
            else -> HealthEvaluation(
                shouldFallbackToPanel = false,
                reason = AetherDegradeReason.NONE,
                nextConsecutiveFails = 0,
                nextHighLatencyStreak = highLatStreak,
                nextSlowSpeedStreak = slowStreak
            )
        }
    }

    fun computeCooldownMs(failureStreak: Int): Long {
        if (failureStreak <= 1) return BASE_COOLDOWN_MS
        val shift = (failureStreak - 1).coerceAtMost(3)
        return (BASE_COOLDOWN_MS shl shift).coerceAtMost(MAX_COOLDOWN_MS)
    }

    fun shouldAttemptRecoveryProbe(
        aetherEnabled: Boolean,
        isCurrentlyOnFallback: Boolean,
        nowMs: Long,
        cooldownUntilMs: Long
    ): Boolean {
        return aetherEnabled && isCurrentlyOnFallback && nowMs >= cooldownUntilMs
    }

    fun isRecoveryCandidateHealthy(latencyMs: Long, speedMBs: Double?): Boolean {
        if (latencyMs !in 1L..MIN_RECOVERY_PROMOTE_LATENCY_MS) return false
        if (speedMBs != null && speedMBs < MIN_RECOVERY_PROMOTE_SPEED_MBS) return false
        return true
    }
}

/**
 * Manages the bundled Rust Aether WARP-over-MASQUE core (`libaether.so`) as an isolated
 * local SOCKS5 proxy subprocess (`127.0.0.1:10819`), including end-to-end data-plane
 * verification and gateway cache clearing on stale-endpoint failure.
 */
object AetherManager {

    private const val TAG = "AetherManager"
    const val DEFAULT_SOCKS_PORT = 10819
    const val DEFAULT_HTTP_PORT = 10820
    const val STARTUP_WAIT_TIMEOUT_MS = 22_000L
    const val AETHER_PROTOCOL = "aether"
    const val FREE_PANEL_ID = "free"
    const val FREE_PANEL_NAME = "رایگان (Free)"
    const val AETHER_VIRTUAL_REMARK = "serverless"
    private const val LEGACY_AETHER_REMARK = "⚡ Aether Free (خارج از ایران)"

    fun isAetherRemark(remark: String?): Boolean {
        val clean = remark?.trim() ?: return false
        return clean.equals(AETHER_VIRTUAL_REMARK, ignoreCase = true) ||
            clean.equals(LEGACY_AETHER_REMARK, ignoreCase = true)
    }

    fun isAetherNode(node: com.asanvpn.app.data.models.VpnNode?): Boolean {
        if (node == null) return false
        return node.protocol.equals(AETHER_PROTOCOL, ignoreCase = true) ||
            node.panelId.equals(FREE_PANEL_ID, ignoreCase = true) ||
            isAetherRemark(node.remark)
    }

    fun createFreeAetherNode(
        latencyMs: Long = 0L,
        downloadSpeedMBs: Double? = null,
        uploadSpeedMBs: Double? = null
    ): com.asanvpn.app.data.models.VpnNode {
        return com.asanvpn.app.data.models.VpnNode(
            protocol = AETHER_PROTOCOL,
            remark = AETHER_VIRTUAL_REMARK,
            server = "127.0.0.1",
            port = DEFAULT_SOCKS_PORT,
            latencyMs = latencyMs,
            panelId = FREE_PANEL_ID,
            panelName = FREE_PANEL_NAME,
            panelPriority = 1,
            downloadSpeedMBs = downloadSpeedMBs,
            uploadSpeedMBs = uploadSpeedMBs
        )
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val processLock = Any()
    private val lifecycleMutex = Mutex()
    private val sessionEpoch = AtomicLong(0L)
    private val isStartingOrRunning = AtomicBoolean(false)

    @Volatile
    private var idleStopJob: Job? = null

    @Volatile
    private var process: Process? = null

    @Volatile
    private var monitorJob: Job? = null

    @Volatile
    var shouldRun: Boolean = false
        private set

    @Volatile
    var activeSocksPort: Int = DEFAULT_SOCKS_PORT
        private set

    @Volatile
    var activeHttpPort: Int = DEFAULT_HTTP_PORT
        private set

    @Volatile
    var isConnected: Boolean = false
        private set

    @Volatile
    var isDataPlaneVerified: Boolean = false
        private set

    @Volatile
    var activeGateway: String? = null
        private set

    @Volatile
    var exitIp: String? = null
        private set

    @Volatile
    var lastLatencyMs: Long = 0L
        private set

    @Volatile
    var lastSpeedMBs: Double? = null
        private set

    @Volatile
    var lastLaunchAtMs: Long = 0L
        private set

    @Volatile
    var isSessionOwnerActive: Boolean = false

    private val _statusState = MutableStateFlow(AetherConnectionStatus.INACTIVE)
    val statusState: StateFlow<AetherConnectionStatus> = _statusState.asStateFlow()

    private val _statusMessageFlow = MutableStateFlow<String?>(null)
    val statusMessageFlow: StateFlow<String?> = _statusMessageFlow.asStateFlow()

    internal fun buildCommandArgs(
        binaryPath: String,
        socksPort: Int,
        configFilePath: String,
        forceFreshScan: Boolean,
        httpPort: Int = DEFAULT_HTTP_PORT,
        useH2: Boolean = false,
        scanMode: String = "balanced"
    ): List<String> {
        val args = mutableListOf(
            binaryPath,
            "--masque",
            "--bind", "127.0.0.1:$socksPort",
            "--masque-config", configFilePath,
            "--scan", scanMode,
            "-4"
        )
        if (httpPort > 0) {
            args.add("--http-proxy")
            args.add("127.0.0.1:$httpPort")
        }
        if (forceFreshScan) {
            args.add("--no-quick-reconnect")
        } else {
            args.add("--quick-reconnect")
        }
        if (useH2) {
            args.add("--h2")
        }
        return args
    }

    internal fun clearLastConnCache(configDir: File) {
        configDir.listFiles { _, name ->
            name.contains("lastconn", ignoreCase = true)
        }?.forEach {
            runCatching { it.delete() }
        }
    }

    fun isBinaryAvailable(context: Context): Boolean {
        return File(context.applicationInfo.nativeLibraryDir, "libaether.so").exists()
    }

    fun isRunningHealthy(): Boolean {
        val proc = process
        val alive = proc != null && runCatching { proc.isAlive }.getOrDefault(false)
        return shouldRun && alive && isConnected && isDataPlaneVerified
    }

    fun start(
        context: Context,
        socksPort: Int = DEFAULT_SOCKS_PORT,
        httpPort: Int = DEFAULT_HTTP_PORT,
        forceFreshScan: Boolean = false,
        useH2: Boolean = false,
        forceRestart: Boolean = false
    ) {
        val appCtx = context.applicationContext
        idleStopJob?.cancel()
        idleStopJob = null
        activeSocksPort = socksPort
        activeHttpPort = httpPort
        shouldRun = true

        val existing = process
        val existingAlive = existing != null && runCatching { existing.isAlive }.getOrDefault(false)
        val curStatus = _statusState.value
        if (!forceRestart && isStartingOrRunning.get() &&
            (existingAlive || curStatus == AetherConnectionStatus.CONNECTING || curStatus == AetherConnectionStatus.VALIDATING)
        ) {
            return
        }

        // Synchronously transition status before launching coroutine so awaitReadyAndVerify()
        // never observes a stale ERROR/DEGRADED state from an earlier stopped session.
        isStartingOrRunning.set(true)
        isConnected = false
        isDataPlaneVerified = false
        _statusState.value = AetherConnectionStatus.CONNECTING
        _statusMessageFlow.value = "در حال راه‌اندازی serverless..."

        val epoch = sessionEpoch.incrementAndGet()
        scope.launch {
            launchProcess(appCtx, socksPort, httpPort, forceFreshScan, useH2, epoch)
        }
    }

    private suspend fun launchProcess(
        appCtx: Context,
        socksPort: Int,
        httpPort: Int,
        forceFreshScan: Boolean,
        useH2: Boolean,
        expectedEpoch: Long
    ) {
        val procToWatch: Process
        val configDir = File(appCtx.filesDir, "aether").apply { if (!exists()) mkdirs() }
        if (forceFreshScan) {
            clearLastConnCache(configDir)
        }
        val configFile = File(configDir, "masque.toml")
        val binFile = File(appCtx.applicationInfo.nativeLibraryDir, "libaether.so")

        synchronized(processLock) {
            if (!shouldRun || sessionEpoch.get() != expectedEpoch) return
            stopProcessLocked()
            if (!binFile.exists()) {
                isStartingOrRunning.set(false)
                isConnected = false
                isDataPlaneVerified = false
                _statusState.value = AetherConnectionStatus.ERROR
                _statusMessageFlow.value = "باینری Aether در دستگاه یافت نشد"
                AppLogger.logUser("❌ فایل هسته Aether (${binFile.name}) یافت نشد")
                return
            }

            isStartingOrRunning.set(true)
            isConnected = false
            isDataPlaneVerified = false
            activeGateway = null
            exitIp = null
            lastLaunchAtMs = System.currentTimeMillis()
            _statusState.value = AetherConnectionStatus.CONNECTING
            _statusMessageFlow.value = "در حال راه‌اندازی serverless..."
            AppLogger.logUser("⚡ در حال راه‌اندازی سرور رایگان serverless...")

            val cmd = buildCommandArgs(
                binaryPath = binFile.absolutePath,
                socksPort = socksPort,
                configFilePath = configFile.absolutePath,
                forceFreshScan = forceFreshScan,
                httpPort = httpPort,
                useH2 = useH2
            )
            val pb = ProcessBuilder(cmd).apply {
                directory(configDir)
                redirectErrorStream(true)
                environment().remove("GOMEMLIMIT")
                environment().remove("GOGC")
                environment()["RUST_LOG"] = "info"
                environment()["HOME"] = configDir.absolutePath
                val memProfile = com.asanvpn.app.util.DeviceMemoryHelper.resolveProfile(appCtx)
                environment()["AETHER_PERF_PROFILE"] = if (memProfile.totalRamMiB in 1L..com.asanvpn.app.util.DeviceMemoryHelper.LOW_RAM_THRESHOLD_MIB) "low" else "medium"
            }

            procToWatch = try {
                pb.start()
            } catch (e: Exception) {
                isStartingOrRunning.set(false)
                _statusState.value = AetherConnectionStatus.ERROR
                _statusMessageFlow.value = "خطا در اجرای Aether: ${e.message}"
                Log.e(TAG, "Failed to start libaether.so", e)
                return
            }
            process = procToWatch
        }

        monitorJob?.cancel()
        monitorJob = scope.launch {
            readProcessOutput(procToWatch, expectedEpoch, configDir)
        }
    }

    private suspend fun readProcessOutput(proc: Process, expectedEpoch: Long, configDir: File) {
        val socksRegex = Regex("""socks5\s+server\s+listening""", RegexOption.IGNORE_CASE)
        val gwRegex = Regex("""selected\s+MASQUE\s+gateway\s+(\S+)""", RegexOption.IGNORE_CASE)
        val exitRegex = Regex("""masque\s+exit:\s*([0-9a-fA-F.:]+)""", RegexOption.IGNORE_CASE)
        try {
            BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                while (shouldRun && sessionEpoch.get() == expectedEpoch) {
                    val line = reader.readLine() ?: break
                    val lower = line.lowercase()
                    if (lower.contains("warn") || lower.contains("error") ||
                        lower.contains("masque") || lower.contains("exit") ||
                        lower.contains("listening") || lower.contains("cached gateway") ||
                        lower.contains("ended:")
                    ) {
                        Log.w(TAG, "[core] $line")
                    }

                    gwRegex.find(line)?.groupValues?.getOrNull(1)?.let { gw ->
                        activeGateway = gw
                        if (_statusState.value == AetherConnectionStatus.CONNECTING) {
                            _statusState.value = AetherConnectionStatus.VALIDATING
                            _statusMessageFlow.value = "در حال تایید ارتباط Aether ($gw)..."
                        }
                    }

                    exitRegex.find(line)?.groupValues?.getOrNull(1)?.let { ip ->
                        exitIp = ip
                    }

                    if (lower.contains("validating masque data-plane")) {
                        _statusState.value = AetherConnectionStatus.VALIDATING
                    }

                    if (socksRegex.containsMatchIn(line)) {
                        val realDelay = verifyEndToEndSocksConnectivity(activeSocksPort, timeoutMs = 4000L)
                        if (realDelay > 0L && shouldRun && sessionEpoch.get() == expectedEpoch) {
                            lastLatencyMs = realDelay
                            isDataPlaneVerified = true
                            isConnected = true
                            _statusState.value = AetherConnectionStatus.CONNECTED
                            val gwSuffix = activeGateway?.let { " | $it" } ?: ""
                            _statusMessageFlow.value = "Aether متصل (${realDelay}ms$gwSuffix)"
                            AppLogger.logUser("⚡ Aether (MASQUE) آماده و تایید شد (${realDelay}ms$gwSuffix)")
                        } else if (shouldRun && sessionEpoch.get() == expectedEpoch) {
                            // Keep VALIDATING while awaitReadyAndVerify polls up to stage timeout instead of aborting early at 4s
                            _statusState.value = AetherConnectionStatus.VALIDATING
                            _statusMessageFlow.value = "در حال تثبیت مسیر اینترنت Aether..."
                        }
                    } else if (lower.contains("reconnecting") || lower.contains("tunnel exited") || lower.contains("tunnel lost")) {
                        isDataPlaneVerified = false
                        isConnected = false
                        if (_statusState.value != AetherConnectionStatus.INACTIVE) {
                            _statusState.value = AetherConnectionStatus.DEGRADED
                            _statusMessageFlow.value = "اتصال Aether ناپایدار شد؛ در حال بررسی..."
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Aether output reader error: ${e.message}")
        } finally {
            val exitCode = runCatching { proc.waitFor() }.getOrDefault(-1)
            isStartingOrRunning.set(false)
            isConnected = false
            isDataPlaneVerified = false
            if (shouldRun && sessionEpoch.get() == expectedEpoch) {
                _statusState.value = AetherConnectionStatus.ERROR
                _statusMessageFlow.value = "هسته Aether متوقف شد ($exitCode)"
                Log.w(TAG, "libaether.so exited unexpectedly with code=$exitCode")
            }
        }
    }

    /**
     * Awaits SOCKS listener AND performs an empirical external HTTPS 204 test through Aether SOCKS5.
     * Prevents the stale-gateway false-positive observed where Aether opened 127.0.0.1:1819 yet timed out to Google.
     */
    suspend fun awaitReadyAndVerify(timeoutMs: Long = STARTUP_WAIT_TIMEOUT_MS): Long {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (shouldRun && System.currentTimeMillis() < deadline) {
            if (isRunningHealthy()) {
                return lastLatencyMs.takeIf { it > 0L } ?: 150L
            }
            val cur = _statusState.value
            if (cur == AetherConnectionStatus.ERROR || cur == AetherConnectionStatus.DEGRADED) {
                return -1L
            }
            val procAlive = process?.let { runCatching { it.isAlive }.getOrDefault(false) } ?: false
            if (isPortOpen("127.0.0.1", activeSocksPort)) {
                val livePing = verifyEndToEndSocksConnectivity(activeSocksPort, timeoutMs = 3500L)
                if (livePing > 0L && shouldRun) {
                    lastLatencyMs = livePing
                    isDataPlaneVerified = true
                    isConnected = true
                    _statusState.value = AetherConnectionStatus.CONNECTED
                    val gwSuffix = activeGateway?.let { " | $it" } ?: ""
                    _statusMessageFlow.value = "serverless متصل (${livePing}ms$gwSuffix)"
                    return livePing
                }
                delay(900L)
            } else if (!procAlive && cur != AetherConnectionStatus.CONNECTING) {
                return -1L
            } else {
                delay(250L)
            }
        }
        // Last chance synchronous check if listener just came up right near deadline
        if (shouldRun && isPortOpen("127.0.0.1", activeSocksPort)) {
            val ping = verifyEndToEndSocksConnectivity(activeSocksPort, timeoutMs = 3500L)
            if (ping > 0L) {
                lastLatencyMs = ping
                isDataPlaneVerified = true
                isConnected = true
                _statusState.value = AetherConnectionStatus.CONNECTED
                _statusMessageFlow.value = "serverless متصل (${ping}ms)"
                return ping
            }
        }
        return -1L
    }

    /**
     * Runs unified WARP-over-MASQUE startup escalation (cached/normal -> fresh scan -> HTTP/2)
     * shared identically by latency probes and VPN service startup, keeping probed daemons warm
     * for 45 seconds so manual or Auto+Eco connects start immediately.
     */
    suspend fun ensureReadyWithEscalation(
        context: Context,
        isProbeOnly: Boolean,
        forceFreshScan: Boolean = false
    ): Long {
        if (!isBinaryAvailable(context)) return -1L
        val appCtx = context.applicationContext
        val prefs = com.asanvpn.app.data.PreferencesManager(appCtx)

        val escalationEpoch = sessionEpoch.get()
        return lifecycleMutex.withLock {
            if (sessionEpoch.get() != escalationEpoch) return@withLock -1L
            idleStopJob?.cancel()
            idleStopJob = null

            if (!forceFreshScan && isRunningHealthy()) {
                val fastPing = verifyEndToEndSocksConnectivity(activeSocksPort, timeoutMs = 4000L)
                if (fastPing > 0L) {
                    if (isProbeOnly && !isSessionOwnerActive) scheduleIdleStop(45_000L)
                    return@withLock fastPing
                }
            }

            val stickyH2 = prefs.shouldUseStickyAetherH2()
            val stages = buildList {
                add(Triple(forceFreshScan, stickyH2, if (isProbeOnly) 12_000L else 18_000L))
                if (!forceFreshScan) {
                    add(Triple(true, stickyH2, if (isProbeOnly) 15_000L else 24_000L))
                }
                if (!stickyH2) {
                    add(Triple(true, true, if (isProbeOnly) 15_000L else 22_000L))
                }
            }

            for ((index, stage) in stages.withIndex()) {
                if (sessionEpoch.get() != escalationEpoch) return@withLock -1L
                val (freshScan, useH2, stageTimeout) = stage
                if (isProbeOnly && isSessionOwnerActive && isRunningHealthy()) {
                    val activePing = verifyEndToEndSocksConnectivity(activeSocksPort, timeoutMs = 3500L)
                    if (activePing > 0L) return@withLock activePing
                }
                if (freshScan) {
                    clearLastConnCache(File(appCtx.filesDir, "aether"))
                }
                start(
                    context = appCtx,
                    socksPort = DEFAULT_SOCKS_PORT,
                    httpPort = DEFAULT_HTTP_PORT,
                    forceFreshScan = freshScan,
                    useH2 = useH2,
                    forceRestart = index > 0 || freshScan || !isRunningHealthy()
                )
                val ping = awaitReadyAndVerify(timeoutMs = stageTimeout)
                if (sessionEpoch.get() != escalationEpoch) return@withLock -1L
                if (ping > 0L) {
                    if (useH2) {
                        prefs.isAetherH2FallbackEnabled = true
                        prefs.aetherH2FallbackAtMs = System.currentTimeMillis()
                    }
                    if (isProbeOnly && !isSessionOwnerActive) {
                        scheduleIdleStop(45_000L)
                    }
                    return@withLock ping
                }
            }

            if (!isSessionOwnerActive) {
                stop()
            }
            return@withLock -1L
        }
    }

    private fun scheduleIdleStop(delayMs: Long = 45_000L) {
        idleStopJob?.cancel()
        idleStopJob = scope.launch {
            delay(delayMs)
            lifecycleMutex.withLock {
                if (!isSessionOwnerActive) {
                    stop()
                }
            }
        }
    }

    private fun isPortOpen(host: String, port: Int): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), 150)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    internal fun resolveProbeProxy(socksPort: Int): Proxy {
        val loopback = InetAddress.getByAddress("127.0.0.1", byteArrayOf(127, 0, 0, 1))
        if (socksPort == activeSocksPort && activeHttpPort > 0 && isPortOpen("127.0.0.1", activeHttpPort)) {
            return Proxy(Proxy.Type.HTTP, InetSocketAddress(loopback, activeHttpPort))
        }
        return Proxy(Proxy.Type.SOCKS, InetSocketAddress(loopback, socksPort))
    }

    internal fun buildProbeUrls(proxy: Proxy): List<String> {
        return if (proxy.type() == Proxy.Type.HTTP) {
            listOf(
                "https://cp.cloudflare.com/generate_204",
                "https://www.google.com/generate_204"
            )
        } else {
            // OkHttp resolves hostnames locally for Proxy.Type.SOCKS; prioritize literal-IP probe first
            // so ISP DNS poisoning/timeouts cannot break end-to-end SOCKS5 verification.
            listOf(
                "https://1.1.1.1/cdn-cgi/trace",
                "https://1.0.0.1/cdn-cgi/trace",
                "https://cp.cloudflare.com/generate_204"
            )
        }
    }

    fun verifyEndToEndSocksConnectivity(socksPort: Int = activeSocksPort, timeoutMs: Long = 4500L): Long {
        if (!isPortOpen("127.0.0.1", socksPort)) {
            Log.w(TAG, "verifyEndToEndSocksConnectivity: port 127.0.0.1:$socksPort not open")
            return -1L
        }
        val probeProxy = resolveProbeProxy(socksPort)
        val client = OkHttpClient.Builder()
            .proxy(probeProxy)
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs + 1000L, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()

        val probeUrls = buildProbeUrls(probeProxy)
        for (url in probeUrls) {
            val start = System.currentTimeMillis()
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36")
                    .header("Connection", "close")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful || resp.code in 200..399) {
                        val ms = (System.currentTimeMillis() - start).coerceAtLeast(1L)
                        lastLatencyMs = ms
                        return ms
                    }
                    Log.w(TAG, "Aether probe $url via ${probeProxy.type()} returned HTTP ${resp.code}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Aether probe $url via ${probeProxy.type()} failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        return -1L
    }

    /**
     * Lightweight throughput check (~512KB chunk) through Aether's SOCKS5 listener so very slow
     * links (< 0.20 MB/s) trigger clean automatic fallback to AsanVPN panel nodes.
     */
    fun measureSocksDownloadSpeedMBs(
        socksPort: Int = activeSocksPort,
        payloadBytes: Long = 524_288L,
        timeoutMs: Long = 8000L
    ): Double? {
        if (!isPortOpen("127.0.0.1", socksPort)) return null
        val probeProxy = resolveProbeProxy(socksPort)
        val client = OkHttpClient.Builder()
            .proxy(probeProxy)
            .connectTimeout(4000L, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs + 2000L, TimeUnit.MILLISECONDS)
            .build()
        val start = System.currentTimeMillis()
        return try {
            val req = Request.Builder()
                .url("https://speed.cloudflare.com/__down?bytes=$payloadBytes")
                .header("User-Agent", "AsanVPN-AetherSpeed/1.0")
                .header("Connection", "close")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body ?: return null
                var totalRead = 0L
                val buf = ByteArray(16384)
                body.byteStream().use { stream ->
                    while (true) {
                        val n = stream.read(buf)
                        if (n <= 0) break
                        totalRead += n
                    }
                }
                val elapsedSec = ((System.currentTimeMillis() - start).coerceAtLeast(1L)) / 1000.0
                val mbPerSec = ((totalRead / (1024.0 * 1024.0)) / elapsedSec * 100.0).roundToLong() / 100.0
                lastSpeedMBs = mbPerSec
                mbPerSec
            }
        } catch (e: Exception) {
            Log.w(TAG, "Aether speed check failed via ${probeProxy.type()}: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    /**
     * Full promotion gate matching asymmetric hysteresis requirements:
     * 2/2 consecutive HTTP 204 checks <= 1800ms plus a 512KB download check >= 0.40 MB/s.
     */
    fun verifyPromotionGate(socksPort: Int = activeSocksPort): Pair<Long, Double?>? {
        val p1 = verifyEndToEndSocksConnectivity(socksPort, timeoutMs = 2600L)
        if (p1 !in 1L..AetherFailoverPolicy.MIN_RECOVERY_PROMOTE_LATENCY_MS) return null
        val p2 = verifyEndToEndSocksConnectivity(socksPort, timeoutMs = 2600L)
        if (p2 !in 1L..AetherFailoverPolicy.MIN_RECOVERY_PROMOTE_LATENCY_MS) return null
        val avgPing = (p1 + p2) / 2L
        val speed = measureSocksDownloadSpeedMBs(socksPort, payloadBytes = 524_288L, timeoutMs = 6000L)
        if (speed != null && speed < AetherFailoverPolicy.MIN_RECOVERY_PROMOTE_SPEED_MBS) {
            return null
        }
        lastLatencyMs = avgPing
        if (speed != null) lastSpeedMBs = speed
        return avgPing to speed
    }

    fun markDegraded(reason: AetherDegradeReason, fallbackRemark: String? = null) {
        _statusState.value = AetherConnectionStatus.DEGRADED
        val suffix = fallbackRemark?.let { " ← سوییچ به [$it]" } ?: ""
        _statusMessageFlow.value = "Aether ${reason.labelFa}$suffix"
    }

    private fun stopProcessLocked() {
        val old = process
        process = null
        monitorJob?.cancel()
        monitorJob = null
        if (old != null) {
            runCatching { old.destroy() }
            runCatching {
                if (old.isAlive) old.destroyForcibly()
            }
        }
    }

    fun stop() {
        idleStopJob?.cancel()
        idleStopJob = null
        isSessionOwnerActive = false
        shouldRun = false
        sessionEpoch.incrementAndGet()
        synchronized(processLock) {
            stopProcessLocked()
        }
        isStartingOrRunning.set(false)
        isConnected = false
        isDataPlaneVerified = false
        activeGateway = null
        exitIp = null
        lastLatencyMs = 0L
        lastSpeedMBs = null
        _statusState.value = AetherConnectionStatus.INACTIVE
        _statusMessageFlow.value = null
    }
}
