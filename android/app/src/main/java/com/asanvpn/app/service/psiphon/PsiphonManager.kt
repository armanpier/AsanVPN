package com.asanvpn.app.service.psiphon

import android.content.Context
import android.util.Log
import com.asanvpn.app.service.PingTester
import com.asanvpn.app.util.AppLogger
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean

enum class PsiphonConnectionStatus {
    INACTIVE,
    CONNECTING,
    CONNECTED,
    SWITCHING,
    ERROR
}

/**
 * Manages the standalone native Psiphon tunnel-core binary (libpsiphon.so) for Gemini-only
 * residential IP routing without conflicting with libv2ray.aar's libgojni.so.
 *
 * Psiphon connects upstream through the active Xray HTTP proxy (127.0.0.1:10809) so it works
 * reliably even on restricted ISPs, and exposes a local SOCKS5 proxy (127.0.0.1:10810)
 * consumed by Xray's "psiphon-gemini" outbound.
 */
object PsiphonManager {
    private const val TAG = "PsiphonManager"
    const val DEFAULT_SOCKS_PORT = 10810
    const val UPSTREAM_XRAY_HTTP_PORT = 10811
    // Strictly prefer US first, then CA fallback (and Auto only if both fail) so Gemini always works reliably
    private val PREFERRED_EGRESS_REGIONS = listOf("US", "CA", "")
    private val EEA_COUNTRY_CODES = setOf(
        "AT", "BE", "BG", "HR", "CY", "CZ", "DK", "EE", "FI", "FR", "DE", "GR", "HU",
        "IS", "IE", "IT", "LV", "LI", "LT", "LU", "MT", "NL", "NO", "PL", "PT", "RO",
        "SK", "SI", "ES", "SE", "CH", "GB"
    )
    private const val SERVER_LIST_ASSET_TAG = "non_eea_v4"
    private val DEFAULT_TUNNEL_PROTOCOLS = listOf("OSSH", "SSH", "TLS-OSSH", "FRONTED-MEEK-OSSH", "UNFRONTED-MEEK-OSSH")
    private val FALLBACK_TUNNEL_PROTOCOLS = listOf("SSH", "OSSH", "TLS-OSSH", "FRONTED-MEEK-OSSH", "UNFRONTED-MEEK-OSSH")
    private const val UPSTREAM_READY_TIMEOUT_MS = 2500L
    private const val CONNECT_WATCHDOG_TIMEOUT_MS = 18000L
    private const val CONNECT_PROGRESS_EXTEND_MS = 12000L
    private const val UPSTREAM_ERROR_SWITCH_THRESHOLD = 3
    private const val SWITCH_COOLDOWN_MS = 6000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val isStartingOrRunning = AtomicBoolean(false)
    private val processLock = Any()
    private val sessionEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    private val consecutiveUpstreamErrors = java.util.concurrent.atomic.AtomicInteger(0)
    private val consecutiveNoTunnelSessions = java.util.concurrent.atomic.AtomicInteger(0)
    private val connectingEventsInEpoch = java.util.concurrent.atomic.AtomicInteger(0)
    private val emptyIterationsInEpoch = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    var lastLaunchAtMs: Long = 0L
        private set

    @Volatile
    var activeTunnelCount: Int = 0
        private set

    @Volatile
    var lastTunnelEstablishedAtMs: Long = 0L
        private set

    val shouldRunNow: Boolean
        get() = shouldRun

    @Volatile
    private var process: Process? = null

    @Volatile
    private var shouldRun: Boolean = false

    @Volatile
    private var retryJob: kotlinx.coroutines.Job? = null

    @Volatile
    private var verifyJob: kotlinx.coroutines.Job? = null

    @Volatile
    private var connectWatchdogJob: kotlinx.coroutines.Job? = null

    @Volatile
    private var protocolFallbackMode: Boolean = false

    @Volatile
    private var lastSwitchAtMs: Long = 0L

    @Volatile
    var activeSocksPort: Int = DEFAULT_SOCKS_PORT
        private set

    @Volatile
    var isConnected: Boolean = false
        private set

    @Volatile
    var currentRegion: String? = null
        private set

    private val _statusState = MutableStateFlow(PsiphonConnectionStatus.INACTIVE)
    val statusState: StateFlow<PsiphonConnectionStatus> = _statusState.asStateFlow()

    private val _statusMessageFlow = MutableStateFlow<String?>(null)
    val statusMessageFlow: StateFlow<String?> = _statusMessageFlow.asStateFlow()

    @Volatile
    private var lastContext: Context? = null

    @Volatile
    var lastUpstreamPort: Int = UPSTREAM_XRAY_HTTP_PORT
        private set

    @Volatile
    private var regionIndex: Int = 0

    @Volatile
    private var preferFastestAnyRegion: Boolean = false

    suspend fun awaitConnected(timeoutMs: Long = 20_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (shouldRun && System.currentTimeMillis() < deadline) {
            if (isConnected) return true
            if (_statusState.value == PsiphonConnectionStatus.ERROR) return false
            kotlinx.coroutines.delay(250L)
        }
        return isConnected
    }

    internal fun selectTunnelProtocols(useFallback: Boolean): List<String> =
        if (useFallback) FALLBACK_TUNNEL_PROTOCOLS else DEFAULT_TUNNEL_PROTOCOLS

    internal fun buildConfigJson(
        dataDirPath: String,
        upstreamHttpPort: Int,
        socksPort: Int,
        targetRegion: String,
        useFallbackProtocols: Boolean
    ): JsonObject = JsonObject().apply {
        addProperty("PropagationChannelId", "FFFFFFFFFFFFFFFF")
        addProperty("SponsorId", "FFFFFFFFFFFFFFFF")
        addProperty("DataRootDirectory", dataDirPath)
        addProperty("LocalSocksProxyPort", socksPort)
        addProperty("LocalHttpProxyPort", 0)
        if (upstreamHttpPort > 0) {
            addProperty("UpstreamProxyURL", "http://127.0.0.1:$upstreamHttpPort")
        }
        // Prefer US/CA/SG/AU so Gemini features are never EEA-restricted (1060)
        addProperty("EgressRegion", targetRegion)
        addProperty("EstablishTunnelTimeoutSeconds", 0)
        addProperty("ConnectionWorkerPoolSize", 4)
        // Maintain 2 parallel Psiphon tunnels with balanced 10s/6s SSH keepalive: survives
        // 2-5s international TCP jitter bursts without killing active Gemini streams while still
        // detecting and replacing stalled upstream Xray sockets well before 40+ second hangs.
        addProperty("TunnelPoolSize", 2)
        addProperty("SSHKeepAlivePeriodicTimeoutMilliseconds", 10000)
        addProperty("SSHKeepAliveProbeTimeoutMilliseconds", 6000)
        addProperty("SSHKeepAliveResumeProbeTimeoutMilliseconds", 4000)
        addProperty("ServerEntryIteratorMaxMoveToFront", 2)
        add("LimitTunnelProtocols", JsonArray().apply {
            selectTunnelProtocols(useFallbackProtocols).forEach { add(it) }
        })
        // Use bundled non_eea_v4 server list directly so tunneled DSL/tactics never stall initial SSH/OSSH verification
        addProperty("DisableDSLFetcher", true)
        addProperty("DisableTactics", true)
        addProperty("EmitDiagnosticNotices", true)
        addProperty("ClientPlatform", "Android")
        addProperty("ClientVersion", "90")
    }

    private fun waitForLocalPortReady(port: Int, expectedEpoch: Long, timeoutMs: Long = UPSTREAM_READY_TIMEOUT_MS): Boolean {
        if (port <= 0) return true
        val deadline = System.currentTimeMillis() + timeoutMs
        while (shouldRun && sessionEpoch.get() == expectedEpoch && System.currentTimeMillis() < deadline) {
            try {
                java.net.Socket().use { socket ->
                    socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 200)
                }
                return true
            } catch (_: Exception) {
                try {
                    Thread.sleep(100L)
                } catch (_: InterruptedException) {
                    return false
                }
            }
        }
        return false
    }

    private fun scheduleConnectWatchdog(expectedEpoch: Long, delayMs: Long = CONNECT_WATCHDOG_TIMEOUT_MS) {
        connectWatchdogJob?.cancel()
        connectWatchdogJob = scope.launch {
            kotlinx.coroutines.delay(delayMs)
            if (!shouldRun || sessionEpoch.get() != expectedEpoch || isConnected) return@launch
            protocolFallbackMode = true
            Log.w(TAG, "Psiphon connect watchdog fired after ${delayMs}ms (epoch=$expectedEpoch); enabling fallback protocols and switching")
            switchToFastestServer("عدم برقراری تانل اولیه")
        }
    }

    fun start(
        context: Context,
        upstreamHttpPort: Int = UPSTREAM_XRAY_HTTP_PORT,
        socksPort: Int = DEFAULT_SOCKS_PORT,
        forceRestart: Boolean = false,
        preferFastestAnyRegion: Boolean = false
    ) {
        val appCtx = context.applicationContext
        lastContext = appCtx
        lastUpstreamPort = upstreamHttpPort
        activeSocksPort = socksPort
        this.preferFastestAnyRegion = preferFastestAnyRegion
        shouldRun = true
        retryJob?.cancel()
        retryJob = null

        val existing = process
        val existingAlive = existing != null && try { existing.isAlive } catch (_: Exception) { false }
        if (!forceRestart && isStartingOrRunning.get() && existingAlive) {
            Log.i(TAG, "PsiphonManager.start: already running (socks=127.0.0.1:$activeSocksPort, connected=$isConnected)")
            return
        }
        if (forceRestart) {
            isConnected = false
            consecutiveUpstreamErrors.set(0)
        }
        connectWatchdogJob?.cancel()
        connectWatchdogJob = null
        val epoch = sessionEpoch.incrementAndGet()
        regionIndex = 0
        Log.i(TAG, "PsiphonManager.start(epoch=$epoch, upstream=127.0.0.1:$upstreamHttpPort, socks=$socksPort, forceRestart=$forceRestart)")

        scope.launch {
            if (!shouldRun || sessionEpoch.get() != epoch) return@launch
            launchProcess(appCtx, upstreamHttpPort, socksPort, isSwitch = false, forceRestart = forceRestart, expectedEpoch = epoch)
        }
    }

    private fun launchProcess(
        appCtx: Context,
        upstreamHttpPort: Int,
        socksPort: Int,
        isSwitch: Boolean,
        forceRestart: Boolean = false,
        expectedEpoch: Long = sessionEpoch.get()
    ) {
        val procToRead: Process
        val targetRegion: String
        synchronized(processLock) {
            if (!shouldRun || sessionEpoch.get() != expectedEpoch) return
            val existing = process
            val existingAlive = existing != null && try { existing.isAlive } catch (_: Exception) { false }
            if (!isSwitch && !forceRestart && isStartingOrRunning.get() && existingAlive) return
            stopProcessLocked()
            isStartingOrRunning.set(true)
            isConnected = false
            currentRegion = null
            lastLaunchAtMs = System.currentTimeMillis()
            consecutiveUpstreamErrors.set(0)
            connectingEventsInEpoch.set(0)
            emptyIterationsInEpoch.set(0)
            _statusState.value = if (isSwitch) PsiphonConnectionStatus.SWITCHING else PsiphonConnectionStatus.CONNECTING
            _statusMessageFlow.value = if (isSwitch) {
                "در حال سوییچ به سرور سریع‌تر Psiphon..."
            } else {
                "در حال اتصال خودکار به سریع‌ترین سرور Psiphon..."
            }
            if (!isSwitch) {
                AppLogger.logUser("🌀 در حال اتصال خودکار به سریع‌ترین سرور Psiphon برای Gemini...")
            }

            if (upstreamHttpPort > 0) {
                val ready = waitForLocalPortReady(upstreamHttpPort, expectedEpoch)
                if (!shouldRun || sessionEpoch.get() != expectedEpoch) {
                    isStartingOrRunning.set(false)
                    return
                }
                if (!ready) {
                    Log.w(TAG, "Upstream Xray HTTP port 127.0.0.1:$upstreamHttpPort not ready after ${UPSTREAM_READY_TIMEOUT_MS}ms; launching Psiphon anyway")
                }
            }

            val binFile = File(appCtx.applicationInfo.nativeLibraryDir, "libpsiphon.so")
            if (!binFile.exists()) {
                isStartingOrRunning.set(false)
                val err = "باینری Psiphon (${binFile.name}) در برنامه یافت نشد"
                _statusState.value = PsiphonConnectionStatus.ERROR
                _statusMessageFlow.value = err
                AppLogger.logUser("❌ خطای Psiphon: $err")
                return
            }
            if (!binFile.canExecute()) {
                binFile.setExecutable(true)
            }

            val dataDir = File(appCtx.filesDir, "psiphon_data").apply { mkdirs() }
            val serverListFile = File(dataDir, "server_list.txt")
            val versionFile = File(dataDir, "server_list.ver")
            try {
                val assetBytes = appCtx.assets.open("psiphon_server_list.txt").use { it.readBytes() }
                val expectedVer = "${SERVER_LIST_ASSET_TAG}_${assetBytes.size}"
                val currentVer = if (versionFile.exists()) versionFile.readText().trim() else ""
                if (!serverListFile.exists() || serverListFile.length() != assetBytes.size.toLong() || currentVer != expectedVer) {
                    // Purge stale BoltDB cache from older releases so curated non-EEA entries take effect immediately
                    dataDir.listFiles()?.forEach { f ->
                        if (f.name.startsWith("psiphon.boltdb") || f.name == "psiphon.datastore") {
                            f.deleteRecursively()
                        }
                    }
                    serverListFile.writeBytes(assetBytes)
                    versionFile.writeText(expectedVer)
                    Log.w(TAG, "Updated Psiphon server_list.txt (${assetBytes.size}B, tag=$expectedVer)")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to extract psiphon_server_list.txt: ${e.message}")
            }

            targetRegion = if (preferFastestAnyRegion) "" else PREFERRED_EGRESS_REGIONS[regionIndex % PREFERRED_EGRESS_REGIONS.size]
            val configFile = File(dataDir, "psiphon.config")
            val cfg = buildConfigJson(
                dataDirPath = dataDir.absolutePath,
                upstreamHttpPort = upstreamHttpPort,
                socksPort = socksPort,
                targetRegion = targetRegion,
                useFallbackProtocols = protocolFallbackMode
            )
            configFile.writeText(cfg.toString())

            try {
                val cmd = mutableListOf(binFile.absolutePath, "-config", configFile.absolutePath)
                if (serverListFile.exists() && serverListFile.length() > 0L) {
                    cmd.add("-serverList")
                    cmd.add(serverListFile.absolutePath)
                }
                Log.w(
                    TAG,
                    "Launching Psiphon (epoch=$expectedEpoch, region=${targetRegion.ifBlank { "Auto" }}, upstream=127.0.0.1:$upstreamHttpPort, socks=$socksPort, serverList=${serverListFile.length()}B)"
                )
                val pb = ProcessBuilder(cmd).apply {
                    directory(dataDir)
                    redirectErrorStream(true)
                    environment().remove("GOMEMLIMIT")
                    environment().remove("GOGC")
                }
                procToRead = pb.start()
                process = procToRead
                scheduleConnectWatchdog(expectedEpoch)
            } catch (e: Exception) {
                isStartingOrRunning.set(false)
                isConnected = false
                val msg = e.message ?: "خطا در اجرای Psiphon"
                Log.e(TAG, "Failed to start Psiphon process", e)
                _statusState.value = PsiphonConnectionStatus.ERROR
                _statusMessageFlow.value = msg
                AppLogger.logUser("❌ خطای اجرای Psiphon: $msg")
                return
            }
        }

        // Stream & parse JSON notices outside the lock
        try {
            BufferedReader(InputStreamReader(procToRead.inputStream)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    handleNoticeLine(line ?: continue, expectedEpoch)
                }
            }
        } catch (e: Exception) {
            if (isStartingOrRunning.get()) {
                Log.w(TAG, "Psiphon stdout reader ended: ${e.message}")
            }
        } finally {
            val exitCode = try {
                procToRead.waitFor()
            } catch (_: Exception) {
                -1
            }
            Log.i(
                TAG,
                "Psiphon process exited (epoch=$expectedEpoch, region=${targetRegion.ifBlank { "Auto" }}, code=$exitCode, shouldRun=$shouldRun)"
            )
            var triggerAutoRetry = false
            synchronized(processLock) {
                if (process === procToRead) {
                    val wasConnected = isConnected
                    process = null
                    isConnected = false
                    isStartingOrRunning.set(false)
                    if (!wasConnected && shouldRun) {
                        val fails = consecutiveNoTunnelSessions.incrementAndGet()
                        if (fails >= 2) {
                            File(appCtx.filesDir, "psiphon_data").listFiles()?.forEach { f ->
                                if (f.name.startsWith("psiphon.boltdb") || f.name == "psiphon.datastore") {
                                    f.deleteRecursively()
                                }
                            }
                            protocolFallbackMode = true
                            Log.w(TAG, "Purged Psiphon BoltDB after $fails failed connect attempts")
                        }
                    }
                    if (shouldRun &&
                        sessionEpoch.get() == expectedEpoch &&
                        _statusState.value != PsiphonConnectionStatus.INACTIVE
                    ) {
                        triggerAutoRetry = true
                        _statusState.value = PsiphonConnectionStatus.SWITCHING
                        _statusMessageFlow.value = "در حال اتصال خودکار به سرور جایگزین Psiphon..."
                    } else if (!shouldRun) {
                        _statusState.value = PsiphonConnectionStatus.INACTIVE
                        _statusMessageFlow.value = null
                    }
                }
            }
            if (triggerAutoRetry && shouldRun && sessionEpoch.get() == expectedEpoch) {
                retryJob?.cancel()
                retryJob = scope.launch {
                    kotlinx.coroutines.delay(1500L)
                    if (!shouldRun || sessionEpoch.get() != expectedEpoch) return@launch
                    regionIndex = (regionIndex + 1) % PREFERRED_EGRESS_REGIONS.size
                    val nextRegion = PREFERRED_EGRESS_REGIONS[regionIndex].ifBlank { "Auto" }
                    AppLogger.logUser("🔄 تلاش خودکار Psiphon با منطقه [$nextRegion]...")
                    launchProcess(appCtx, upstreamHttpPort, socksPort, isSwitch = true, expectedEpoch = expectedEpoch)
                }
            }
        }
    }

    private fun handleNoticeLine(line: String, expectedEpoch: Long = sessionEpoch.get()) {
        val trimmed = line.trim()
        if (!trimmed.startsWith("{")) {
            if (trimmed.isNotEmpty()) {
                Log.w(TAG, "Psiphon raw output: $trimmed")
            }
            return
        }
        try {
            val obj = JsonParser.parseString(trimmed).asJsonObject
            val noticeType = obj.get("noticeType")?.asString ?: return
            val data = obj.getAsJsonObject("data")
            when (noticeType) {
                "ListeningSocksProxyPort" -> {
                    val port = data?.get("port")?.asInt ?: 0
                    if (port > 0) {
                        activeSocksPort = port
                        Log.w(TAG, "Psiphon SOCKS5 listening on 127.0.0.1:$port")
                    }
                }
                "ClientRegion" -> {
                    val clientReg = data?.get("region")?.asString
                    if (!clientReg.isNullOrBlank()) {
                        Log.w(TAG, "Psiphon ClientRegion=$clientReg (upstream exit)")
                        if (!isConnected) {
                            scheduleConnectWatchdog(expectedEpoch, CONNECT_PROGRESS_EXTEND_MS)
                        }
                    }
                }
                "ConnectedServerRegion" -> {
                    val serverReg = data?.get("serverRegion")?.asString
                    if (!serverReg.isNullOrBlank()) {
                        currentRegion = serverReg
                        Log.w(TAG, "Psiphon ConnectedServerRegion=$serverReg")
                        if (!isConnected) {
                            scheduleConnectWatchdog(expectedEpoch, CONNECT_PROGRESS_EXTEND_MS)
                        }
                        if (isConnected && _statusState.value == PsiphonConnectionStatus.CONNECTING) {
                            _statusMessageFlow.value = "در حال تایید مسیر Psiphon ($serverReg)..."
                        }
                    }
                }
                "ActiveTunnel" -> {
                    val diagId = data?.get("diagnosticID")?.asString ?: ""
                    val proto = data?.get("protocol")?.asString ?: ""
                    Log.w(TAG, "Psiphon ActiveTunnel id=$diagId protocol=$proto region=$currentRegion")
                }
                "Tunnels" -> {
                    val count = data?.get("count")?.asInt ?: 0
                    activeTunnelCount = count
                    Log.w(TAG, "Psiphon Tunnels=$count (region=$currentRegion)")
                    if (count > 0) {
                        lastTunnelEstablishedAtMs = System.currentTimeMillis()
                        connectWatchdogJob?.cancel()
                        consecutiveUpstreamErrors.set(0)
                        consecutiveNoTunnelSessions.set(0)
                        isConnected = true
                        val reg = currentRegion?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
                        if (_statusState.value != PsiphonConnectionStatus.CONNECTED) {
                            _statusState.value = PsiphonConnectionStatus.CONNECTING
                            _statusMessageFlow.value = "در حال تایید مسیر Psiphon$reg..."
                            if (verifyJob?.isActive != true) {
                                scheduleLiveVerification(expectedEpoch)
                            }
                        }
                    } else {
                        isConnected = false
                        verifyJob?.cancel()
                        if (connectWatchdogJob?.isActive != true) {
                            scheduleConnectWatchdog(expectedEpoch)
                        }
                        if (_statusState.value != PsiphonConnectionStatus.INACTIVE &&
                            _statusState.value != PsiphonConnectionStatus.SWITCHING
                        ) {
                            _statusState.value = PsiphonConnectionStatus.CONNECTING
                            _statusMessageFlow.value = "در حال اتصال به سریع‌ترین سرور Psiphon..."
                        }
                    }
                }
                "ConnectingServer" -> {
                    connectingEventsInEpoch.incrementAndGet()
                    emptyIterationsInEpoch.set(0)
                    val region = data?.get("region")?.asString ?: ""
                    Log.i(TAG, "Psiphon ConnectingServer region=$region")
                }
                "UpstreamProxyError" -> {
                    val msg = data?.get("message")?.asString ?: "خطای مسیر بالادست"
                    val errCount = consecutiveUpstreamErrors.incrementAndGet()
                    Log.w(TAG, "Psiphon upstream error (#$errCount): $msg")
                    AppLogger.logAdmin("Psiphon upstream error: $msg")
                    if (!isConnected && errCount >= UPSTREAM_ERROR_SWITCH_THRESHOLD) {
                        protocolFallbackMode = true
                        switchToFastestServer("خطای مسیر بالادست")
                    }
                }
                "Error" -> {
                    val msg = data?.get("message")?.asString ?: "خطای Psiphon"
                    Log.e(TAG, "Psiphon error: $msg")
                    AppLogger.logAdmin("Psiphon error: $msg")
                }
                "Info" -> {
                    val msg = data?.get("message")?.asString ?: ""
                    if (msg.isNotBlank()) {
                        if (!isConnected &&
                            msg == "completed server entry iteration" &&
                            connectingEventsInEpoch.get() == 0 &&
                            emptyIterationsInEpoch.incrementAndGet() >= 2
                        ) {
                            Log.w(TAG, "Psiphon region has no dialable entries (epoch=$expectedEpoch); switching region immediately")
                            switchToFastestServer("سرور در دسترس برای منطقه انتخابی یافت نشد")
                        } else if (!isConnected &&
                            (msg == "stop establishing" ||
                                msg == "stopped establishing" ||
                                msg.startsWith("starting server context"))
                        ) {
                            scheduleConnectWatchdog(expectedEpoch, CONNECT_PROGRESS_EXTEND_MS)
                        }
                        if (!isConnected || com.asanvpn.app.BuildConfig.DEBUG) {
                            Log.d(TAG, "Psiphon Info: $msg")
                        }
                    }
                }
                "Exiting" -> {
                    isConnected = false
                    verifyJob?.cancel()
                    Log.w(TAG, "Psiphon notice Exiting")
                }
                "LocalProxyError" -> {
                    val msg = data?.get("message")?.asString ?: ""
                    if (msg.isNotBlank()) {
                        Log.w(TAG, "Psiphon LocalProxyError: $msg")
                    }
                }
                else -> {
                    if (com.asanvpn.app.BuildConfig.DEBUG && noticeType != "TotalBytesTransferred") {
                        val msg = data?.toString() ?: ""
                        if (msg.isNotBlank()) {
                            Log.d(TAG, "Psiphon notice [$noticeType]: $msg")
                        }
                    }
                }
            }
        } catch (_: Exception) {
            Log.d(TAG, trimmed)
        }
    }

    private fun scheduleLiveVerification(expectedEpoch: Long) {
        verifyJob?.cancel()
        verifyJob = scope.launch {
            kotlinx.coroutines.delay(300L)
            if (!shouldRun || !isConnected || sessionEpoch.get() != expectedEpoch) return@launch
            var res = PingTester.testLivePsiphonConnectivity(socksPort = activeSocksPort, timeoutMs = 5500L)
            var attempt = 1
            while (!res.isConnected && attempt < 3) {
                attempt++
                kotlinx.coroutines.delay(800L)
                if (!shouldRun || !isConnected || sessionEpoch.get() != expectedEpoch) return@launch
                res = PingTester.testLivePsiphonConnectivity(socksPort = activeSocksPort, timeoutMs = 5500L)
            }
            if (!shouldRun || sessionEpoch.get() != expectedEpoch) return@launch
            val cc = res.countryCode?.uppercase() ?: ""
            if (res.isConnected && cc !in EEA_COUNTRY_CODES && res.latencyMs <= 9000L) {
                if (!res.countryCode.isNullOrBlank()) currentRegion = res.countryCode
                updateVerifiedStatus(res.exitIp, res.countryCode, res.latencyMs)
                Log.w(TAG, "Psiphon VERIFIED: ip=${res.exitIp} cc=${res.countryCode} rtt=${res.latencyMs}ms")
                AppLogger.logUser("🌀 اتصال Psiphon تایید شد (${res.exitIp} | ${res.countryCode ?: "?"} | ${res.latencyMs}ms)")
            } else if (res.isConnected && cc in EEA_COUNTRY_CODES && regionIndex < PREFERRED_EGRESS_REGIONS.size - 1) {
                Log.w(TAG, "Psiphon landed in EEA ($cc), switching to non-EEA region")
                switchToFastestServer("منطقه $cc برای تنظیمات Gemini محدود است")
            } else if (res.isConnected) {
                // Slow or fallback region still passes traffic
                if (!res.countryCode.isNullOrBlank()) currentRegion = res.countryCode
                updateVerifiedStatus(res.exitIp, res.countryCode, res.latencyMs)
                Log.w(TAG, "Psiphon VERIFIED (fallback): ip=${res.exitIp} cc=${res.countryCode} rtt=${res.latencyMs}ms")
            } else {
                Log.w(TAG, "Psiphon SOCKS5 verification failed after $attempt attempts (${res.message}), auto-switching...")
                switchToFastestServer("عدم پاسخ SOCKS5 سایفون")
            }
        }
    }

    /**
     * Switches to another fast Psiphon server when the current server is slow or unreachable,
     * cycling preferred Gemini-supported regions (US -> CA -> Auto).
     */
    fun switchToFastestServer(reason: String) {
        val ctx = lastContext ?: return
        if (!shouldRun) return
        val now = System.currentTimeMillis()
        if (now - lastSwitchAtMs < SWITCH_COOLDOWN_MS) return
        lastSwitchAtMs = now
        isConnected = false
        val epoch = sessionEpoch.incrementAndGet()
        retryJob?.cancel()
        _statusState.value = PsiphonConnectionStatus.SWITCHING
        _statusMessageFlow.value = "در حال سوییچ خودکار Psiphon ($reason)..."
        scope.launch {
            if (!shouldRun || sessionEpoch.get() != epoch) return@launch
            regionIndex = (regionIndex + 1) % PREFERRED_EGRESS_REGIONS.size
            val nextRegion = PREFERRED_EGRESS_REGIONS[regionIndex].ifBlank { "Auto" }
            AppLogger.logUser("🔄 سوییچ خودکار سرور Psiphon به [$nextRegion] ($reason)...")
            launchProcess(ctx, lastUpstreamPort, activeSocksPort, isSwitch = true, expectedEpoch = epoch)
        }
    }

    fun updateVerifiedStatus(exitIp: String?, region: String?, latencyMs: Long) {
        val parts = mutableListOf<String>()
        if (!exitIp.isNullOrBlank()) parts.add(exitIp)
        val reg = region?.takeIf { it.isNotBlank() } ?: currentRegion
        if (!reg.isNullOrBlank()) parts.add(reg)
        if (latencyMs > 0L) parts.add("${latencyMs}ms")
        val suffix = if (parts.isNotEmpty()) parts.joinToString(" | ") else "تایید شده"
        _statusState.value = PsiphonConnectionStatus.CONNECTED
        _statusMessageFlow.value = "Psiphon متصل ($suffix)"
    }

    fun reportError(message: String) {
        _statusState.value = PsiphonConnectionStatus.ERROR
        _statusMessageFlow.value = message
    }

    private fun stopProcessLocked() {
        verifyJob?.cancel()
        verifyJob = null
        connectWatchdogJob?.cancel()
        connectWatchdogJob = null
        isStartingOrRunning.set(false)
        isConnected = false
        currentRegion = null
        try {
            process?.destroy()
        } catch (_: Exception) {
        }
        try {
            process?.destroyForcibly()
        } catch (_: Exception) {
        }
        process = null
    }

    fun stop() {
        shouldRun = false
        activeTunnelCount = 0
        val stopEpoch = sessionEpoch.incrementAndGet()
        retryJob?.cancel()
        retryJob = null
        verifyJob?.cancel()
        verifyJob = null
        connectWatchdogJob?.cancel()
        connectWatchdogJob = null
        protocolFallbackMode = false
        consecutiveUpstreamErrors.set(0)
        _statusState.value = PsiphonConnectionStatus.INACTIVE
        _statusMessageFlow.value = null
        scope.launch {
            synchronized(processLock) {
                if (sessionEpoch.get() == stopEpoch && !shouldRun) {
                    stopProcessLocked()
                    _statusState.value = PsiphonConnectionStatus.INACTIVE
                    _statusMessageFlow.value = null
                }
            }
        }
    }
}
