package com.asanvpn.app

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.lifecycle.lifecycleScope
import com.asanvpn.app.data.PreferencesManager
import com.asanvpn.app.data.VpnRepository
import com.asanvpn.app.data.models.ConnectionState
import com.asanvpn.app.service.AsanVpnService
import com.asanvpn.app.service.BroadcastNotificationWorker
import com.asanvpn.app.service.HourlySpeedTestWorker
import com.asanvpn.app.service.PingTester
import com.asanvpn.app.ui.components.UpdateDialog
import com.asanvpn.app.ui.components.ShareAppDialog
import com.asanvpn.app.ui.screens.ConnectScreen
import com.asanvpn.app.util.AppLogger
import com.asanvpn.app.util.BroadcastNotificationManager
import com.asanvpn.app.ui.screens.ExpiredScreen
import com.asanvpn.app.ui.screens.PinScreen
import com.asanvpn.app.ui.theme.AsanVpnTheme
import com.asanvpn.app.util.AppUpdateManager
import com.asanvpn.app.util.AppVersionInfo
import com.asanvpn.app.util.GeoAssetManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

class MainActivity : ComponentActivity() {

    private lateinit var prefs: PreferencesManager
    private lateinit var repository: VpnRepository

    private var currentPinState by mutableStateOf<String?>(null)
    private var currentUserName by mutableStateOf("کاربر گرامی")
    private var currentDaysLeft by mutableIntStateOf(-1)
    private var currentTrafficRemaining by mutableLongStateOf(25L * 1024 * 1024 * 1024)
    private var currentTrafficTotal by mutableLongStateOf(30L * 1024 * 1024 * 1024)
    private var currentSubscriptionTier by mutableStateOf("normal")
    private var currentServerRemark by mutableStateOf("🇩🇪 DE2 (سرور پیشنهادی)")
    private var currentServerPing by mutableLongStateOf(0L)
    private var connectionState by mutableStateOf(ConnectionState.DISCONNECTED)
    private var isDarkMode by mutableStateOf(false)
    private var isExpired by mutableStateOf(false)
    private var expiredReasonState by mutableStateOf("expired")
    private var isPinLoading by mutableStateOf(false)
    private var isPinSuccess by mutableStateOf(false)
    private var pinError by mutableStateOf<String?>(null)
    private var availableNodesState by mutableStateOf<List<com.asanvpn.app.data.models.VpnNode>>(emptyList())
    private var isAutoServerModeState by mutableStateOf(true)
    private var isEconomyModeState by mutableStateOf(false)
    private var isPingingNodesState by mutableStateOf(false)
    private var aetherPingVersionState by mutableIntStateOf(0)
    private var pingJob: Job? = null
    private var serverlessProbeJob: Job? = null
    @Volatile
    private var lastBackgroundAetherProbeAtMs: Long = 0L

    // In-App Auto Update & Share States
    private var availableUpdate by mutableStateOf<AppVersionInfo?>(null)
    private var showUpdateDialog by mutableStateOf(false)
    private var showShareDialog by mutableStateOf(false)
    private var isUpdateDownloading by mutableStateOf(false)
    private var updateDownloadProgress by mutableFloatStateOf(0f)
    private var updateDownloadedMb by mutableFloatStateOf(0f)
    private var updateTotalMb by mutableFloatStateOf(0f)
    private var updateDownloadError by mutableStateOf<String?>(null)
    private var isUpdateDownloadComplete by mutableStateOf(false)
    private var downloadedApkFile: File? = null

    // In / Out Traffic Statistics
    private var downloadTrafficState by mutableStateOf("۰ B")
    private var uploadTrafficState by mutableStateOf("۰ B")
    private var downloadSpeedState by mutableStateOf("")
    private var uploadSpeedState by mutableStateOf("")
    private var currentServerSpeedState by mutableStateOf<Double?>(null)
    private var warpStatusState by mutableStateOf(com.asanvpn.app.service.WarpConnectionStatus.INACTIVE)
    private var warpStatusMessageState by mutableStateOf<String?>(null)
    private var psiphonStatusState by mutableStateOf(com.asanvpn.app.service.psiphon.PsiphonConnectionStatus.INACTIVE)
    private var psiphonStatusMessageState by mutableStateOf<String?>(null)
    private var aetherStatusState by mutableStateOf(com.asanvpn.app.service.aether.AetherConnectionStatus.INACTIVE)
    private var aetherStatusMessageState by mutableStateOf<String?>(null)

    private var connectJob: Job? = null
    private var optimizationJob: Job? = null
    private var speedBenchmarkJob: Job? = null
    @Volatile
    private var lastAutoSwitchAtMs: Long = 0L
    private var quickAutoEvalJob: Job? = null
    private var trafficMonitorJob: Job? = null
    @Volatile
    private var isAppInForeground: Boolean = false
    private var foregroundLatencyJob: Job? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted && BroadcastNotificationManager.isMobileEligible(this)) {
            lifecycleScope.launch(Dispatchers.IO) {
                BroadcastNotificationManager.checkAndShowNotifications(
                    context = applicationContext,
                    minIntervalMs = 0L
                )
            }
        }
    }

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val activeCfg = prefs.activeV2RayConfig
            if (!activeCfg.isNullOrBlank()) {
                launchVpnTunnel(activeCfg)
            } else {
                handleToggleConnect()
            }
        } else {
            connectionState = ConnectionState.DISCONNECTED
            prefs.isConnected = false
            Toast.makeText(this, "مجوز اتصال برای روشن شدن برنامه الزامی است", Toast.LENGTH_LONG).show()
        }
    }

    internal companion object {
        fun resolveLaunchTunnelTimeoutMs(
            isEconomyMode: Boolean,
            isAutoServerMode: Boolean,
            selectedRemark: String?
        ): Long {
            val aetherSelected = com.asanvpn.app.service.aether.AetherManager.isAetherRemark(selectedRemark)
            return if (aetherSelected || (isAutoServerMode && isEconomyMode)) 70_000L else 25_000L
        }
    }

    private var launchTunnelWatcherJob: kotlinx.coroutines.Job? = null

    private fun launchVpnTunnel(configJson: String) {
        cancelBackgroundProbesForTunnelStability()
        launchTunnelWatcherJob?.cancel()
        startVpnServiceInternal(configJson)
        val timeoutMs = resolveLaunchTunnelTimeoutMs(
            isEconomyMode = prefs.isEconomyMode,
            isAutoServerMode = prefs.isAutoServerMode,
            selectedRemark = prefs.selectedServerRemark
        )
        launchTunnelWatcherJob = lifecycleScope.launch {
            var sawConnecting = false
            val terminalState = withTimeoutOrNull(timeoutMs) {
                AsanVpnService.tunnelStatusState.first { state ->
                    when (state) {
                        ConnectionState.CONNECTED, ConnectionState.RECOVERING -> true
                        ConnectionState.CONNECTING -> {
                            sawConnecting = true
                            false
                        }
                        ConnectionState.DISCONNECTED -> sawConnecting
                    }
                }
            }
            if (terminalState == ConnectionState.CONNECTED || terminalState == ConnectionState.RECOVERING) {
                startTrafficMonitoring()
            } else if (!AsanVpnService.isRunning && connectionState == ConnectionState.CONNECTING) {
                connectionState = ConnectionState.DISCONNECTED
                prefs.isConnected = false
                Toast.makeText(this@MainActivity, "عدم پاسخ سرویس VPN؛ لطفاً دوباره تلاش کنید", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        prefs = PreferencesManager(this)
        repository = VpnRepository(this)
        com.asanvpn.app.data.NodeMetricsCache.init(this)

        currentPinState = prefs.savedPin
        currentUserName = prefs.userName
        currentDaysLeft = prefs.daysLeft
        currentTrafficRemaining = prefs.trafficRemainingBytes
        currentTrafficTotal = prefs.trafficTotalBytes
        currentSubscriptionTier = prefs.subscriptionTier
        currentServerRemark = prefs.selectedServerRemark
        currentServerPing = prefs.selectedServerPing
        isDarkMode = prefs.isDarkMode
        if (!BuildConfig.IS_TV_EDITION) {
            runCatching { com.asanvpn.app.widget.AsanVpnWidgetUpdater.updateAll(this) }
        }
        isAutoServerModeState = prefs.isAutoServerMode
        isEconomyModeState = prefs.isEconomyMode && prefs.isAutoServerMode
        if (isTvMode()) {
            prefs.isPsiphonEnabled = false
        }
        if (isEconomyModeState && !AsanVpnService.isRunning &&
            com.asanvpn.app.service.aether.AetherManager.isBinaryAvailable(this)
        ) {
            val serverless = com.asanvpn.app.service.aether.AetherManager.createFreeAetherNode()
            prefs.selectedServerRemark = serverless.remark
            currentServerRemark = serverless.remark
            val cachedLat = com.asanvpn.app.data.NodeMetricsCache.getLatency(serverless) ?: 0L
            currentServerPing = cachedLat
            prefs.selectedServerPing = cachedLat
        }
        prefs.isAetherEnabled = false
        availableNodesState = repository.getCachedNodes()

        handleIncomingIntent(intent)

        if (AsanVpnService.isRunning) {
            connectionState = AsanVpnService.tunnelStatusState.value.takeIf { it != ConnectionState.DISCONNECTED }
                ?: ConnectionState.CONNECTED
            startTrafficMonitoring()
        }

        // Initialize V2Ray Core environment at startup
        com.asanvpn.app.service.v2ray.V2RayCoreManager.initCore(applicationContext)

        // Ensure Chocolate4Iran GeoIP/GeoSite assets are initialized
        GeoAssetManager.ensureAssetsInitialized(applicationContext)

        // Keep connection state strictly synchronized with verified VPN service tunnel status
        lifecycleScope.launch {
            AsanVpnService.tunnelStatusState.collect { status ->
                if (connectionState != ConnectionState.CONNECTING ||
                    status == ConnectionState.CONNECTED ||
                    status == ConnectionState.RECOVERING
                ) {
                    connectionState = status
                    if (status == ConnectionState.CONNECTED) {
                        startTrafficMonitoring()
                    } else if (status == ConnectionState.DISCONNECTED) {
                        stopTrafficMonitoring()
                    }
                }
            }
        }

        // Observe background service PIN revocation / expiry / device-lock disconnect events immediately
        lifecycleScope.launch {
            AsanVpnService.sessionRevokedFlow.collect { event ->
                handleRevokedSessionEvent(event.status, event.message)
            }
        }

        // Observe live Psiphon status for Gemini-only residential IP routing
        lifecycleScope.launch {
            com.asanvpn.app.service.psiphon.PsiphonManager.statusState.collect { status ->
                psiphonStatusState = status
            }
        }
        lifecycleScope.launch {
            com.asanvpn.app.service.psiphon.PsiphonManager.statusMessageFlow.collect { msg ->
                psiphonStatusMessageState = msg
            }
        }
        lifecycleScope.launch {
            com.asanvpn.app.service.aether.AetherManager.statusState.collect { status ->
                aetherStatusState = status
            }
        }
        lifecycleScope.launch {
            com.asanvpn.app.service.aether.AetherManager.statusMessageFlow.collect { msg ->
                aetherStatusMessageState = msg
            }
        }

        // Observe real-time server remark and ping from the VPN service (active in background and foreground)
        lifecycleScope.launch {
            AsanVpnService.currentServerRemarkFlow.collect { remark ->
                if (remark.isNotBlank()) {
                    val prevRemark = currentServerRemark
                    currentServerRemark = remark
                    prefs.selectedServerRemark = remark
                    val matchedNode = availableNodesState.firstOrNull {
                        it.remark.trim().equals(remark.trim(), ignoreCase = true) ||
                        (remark.isNotBlank() && (it.remark.contains(remark) || remark.contains(it.remark)))
                    }
                    if (matchedNode != null) {
                        currentServerSpeedState = matchedNode.downloadSpeedMBs ?: com.asanvpn.app.data.NodeMetricsCache.getSpeed(matchedNode)
                    }
                    if (prevRemark.isNotBlank() && !prevRemark.equals(remark, ignoreCase = true) && connectionState == ConnectionState.CONNECTED) {
                        Toast.makeText(this@MainActivity, "سوییچ خودکار به سرور [${remark}]", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        lifecycleScope.launch {
            AsanVpnService.currentServerPingFlow.collect { ping ->
                if (connectionState == ConnectionState.CONNECTED && ping != 0L) {
                    currentServerPing = ping
                    prefs.selectedServerPing = ping
                    val activeRemark = currentServerRemark
                    if (com.asanvpn.app.service.aether.AetherManager.isAetherRemark(activeRemark) && ping > 0L) {
                        com.asanvpn.app.data.NodeMetricsCache.saveLatency(
                            com.asanvpn.app.service.aether.AetherManager.createFreeAetherNode(),
                            ping
                        )
                        aetherPingVersionState++
                    }
                    if (activeRemark.isNotBlank()) {
                        availableNodesState = availableNodesState.map { n ->
                            val match = n.remark.trim().equals(activeRemark.trim(), ignoreCase = true) ||
                                (activeRemark.isNotBlank() && (n.remark.contains(activeRemark) || activeRemark.contains(n.remark)))
                            if (match) {
                                com.asanvpn.app.data.NodeMetricsCache.saveLatency(n, ping)
                                n.copy(latencyMs = ping)
                            } else n
                        }
                    }
                }
            }
        }

        // Initialize persistent link metrics cache (speed & Gemini results)
        com.asanvpn.app.data.NodeMetricsCache.init(this)

        // Schedule or cancel periodic 1-hour background 1 MB test for Auto-Select mode
        if (prefs.isAutoServerMode) {
            HourlySpeedTestWorker.schedule(applicationContext)
        } else {
            HourlySpeedTestWorker.cancel(applicationContext)
        }

        // Mobile-only broadcast notification polling & one-time Android 13+ permission prompt
        if (!isTvMode() && BroadcastNotificationManager.isMobileEligible(applicationContext)) {
            BroadcastNotificationManager.ensureChannel(applicationContext)
            BroadcastNotificationWorker.schedule(applicationContext)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !prefs.hasAskedNotificationPermission &&
                !BroadcastNotificationManager.hasNotificationPermission(applicationContext)
            ) {
                prefs.hasAskedNotificationPermission = true
                runCatching {
                    notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            lifecycleScope.launch(Dispatchers.IO) {
                BroadcastNotificationManager.checkAndShowNotifications(
                    context = applicationContext,
                    minIntervalMs = 60_000L
                )
            }
        } else {
            BroadcastNotificationWorker.cancel(applicationContext)
        }

        if (availableNodesState.isNotEmpty()) {
            availableNodesState = availableNodesState.map { node ->
                val speed = com.asanvpn.app.data.NodeMetricsCache.getSpeed(node)
                val lat = com.asanvpn.app.data.NodeMetricsCache.getLatency(node)
                var updated = node
                if (speed != null && speed > 0.0) updated = updated.copy(downloadSpeedMBs = speed)
                if (lat != null && lat > 0L && updated.latencyMs <= 0L) updated = updated.copy(latencyMs = lat)
                updated
            }
            val activeNode = availableNodesState.firstOrNull {
                it.remark.trim().equals(currentServerRemark.trim(), ignoreCase = true) ||
                (currentServerRemark.isNotBlank() && (it.remark.contains(currentServerRemark) || currentServerRemark.contains(it.remark)))
            }
            currentServerSpeedState = activeNode?.downloadSpeedMBs ?: activeNode?.let { com.asanvpn.app.data.NodeMetricsCache.getSpeed(it) }
            refreshTopNodesPing(triggerOptionChecks = true)
        }

        // Consume any pending background service revocation event before validating startup session
        val pendingRevocation = prefs.consumePendingRevocation()
        if (pendingRevocation != null) {
            handleRevokedSessionEvent(pendingRevocation.first, pendingRevocation.second)
        } else {
            // Immediate fetch of fresh links and session validation from server on every startup
            val initialPin = currentPinState ?: prefs.savedPin
            if (!initialPin.isNullOrBlank()) {
                validateUserSession(initialPin)
            }
        }

        // Automatic fast check for update on app startup
        lifecycleScope.launch {
            kotlinx.coroutines.delay(400L)
            triggerCheckForUpdate(manual = false)
        }

        // Background check for Chocolate4Iran routing rules after 5 seconds
        lifecycleScope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(5000L)
            GeoAssetManager.checkAndUpdateRules(applicationContext, force = false)
        }

        // Periodic background session validity check while app is open (every 5 minutes)
        lifecycleScope.launch {
            while (isActive) {
                kotlinx.coroutines.delay(AsanVpnService.SESSION_CHECK_INTERVAL_MS)
                val pin = currentPinState ?: prefs.savedPin
                if (!pin.isNullOrBlank()) {
                    validateSessionValidityOnly(pin)
                }
            }
        }

        // Periodic background update check while app is open (every 5 minutes)
        lifecycleScope.launch {
            while (isActive) {
                kotlinx.coroutines.delay(300_000L)
                if (!isUpdateDownloading && !showUpdateDialog) {
                    val result = AppUpdateManager.checkForUpdate(this@MainActivity)
                    result.onSuccess { info ->
                        if (info != null) {
                            availableUpdate = info
                            showUpdateDialog = true
                        }
                    }
                }
            }
        }

        setContent {
            AsanVpnTheme(isDark = isDarkMode) {
                val savedPin = currentPinState
                val (_, currentName) = remember { AppUpdateManager.getCurrentVersion(this@MainActivity) }

                when {
                    isExpired -> {
                        ExpiredScreen(
                            supportPhone = prefs.supportPhone,
                            reasonStatus = expiredReasonState,
                            onCallSupport = { makeSupportCall(prefs.supportPhone) },
                            onChangePin = {
                                disconnectVpnService()
                                prefs.clearAll()
                                currentPinState = null
                                isExpired = false
                                isPinSuccess = false
                                isPinLoading = false
                                pinError = null
                                connectionState = ConnectionState.DISCONNECTED
                            }
                        )
                    }
                    savedPin == null -> {
                        PinScreen(
                            isLoading = isPinLoading,
                            errorMessage = pinError,
                            isSuccess = isPinSuccess,
                            lockoutUntil = prefs.lockoutUntil,
                            appVersion = currentName,
                            newVersionAvailable = availableUpdate?.versionName,
                            isForceUpdate = availableUpdate?.forceUpdate == true,
                            isDarkMode = isDarkMode,
                            onToggleTheme = {
                                isDarkMode = !isDarkMode
                                prefs.isDarkMode = isDarkMode
                                if (!BuildConfig.IS_TV_EDITION) {
                                    runCatching { com.asanvpn.app.widget.AsanVpnWidgetUpdater.updateAll(this@MainActivity) }
                                }
                            },
                            onCheckUpdate = {
                                triggerCheckForUpdate(manual = true)
                            },
                            onShareClick = {
                                showShareDialog = true
                            },
                            onPinComplete = { enteredPin ->
                                verifyPinAndSetup(enteredPin)
                            },
                            onLockoutExpired = {
                                prefs.failedPinAttempts = 0
                                prefs.lockoutUntil = 0L
                                pinError = null
                            },
                            onCheckLockout = { pinToCheck, onDone ->
                                lifecycleScope.launch {
                                    val res = repository.checkLockout(pinToCheck.ifBlank { prefs.savedPin ?: "" })
                                    onDone()
                                    res.onSuccess { unlocked ->
                                        if (unlocked) {
                                            prefs.lockoutUntil = 0L
                                            prefs.failedPinAttempts = 0
                                            pinError = null
                                            Toast.makeText(this@MainActivity, "مسدودی با موفقیت برطرف شد. اکنون می‌توانید کد را وارد کنید.", Toast.LENGTH_LONG).show()
                                        } else {
                                            Toast.makeText(this@MainActivity, "حساب یا دستگاه هنوز در وضعیت مسدود است. لطفاً به مدیر اطلاع دهید.", Toast.LENGTH_SHORT).show()
                                        }
                                    }.onFailure {
                                        Toast.makeText(this@MainActivity, "خطا در اتصال به سرور جهت استعلام", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        )
                    }
                    else -> {
                        ConnectScreen(
                            userPin = savedPin ?: "",
                            userName = currentUserName,
                            daysLeft = currentDaysLeft,
                            trafficRemainingBytes = currentTrafficRemaining,
                            trafficTotalBytes = currentTrafficTotal,
                            subscriptionTier = currentSubscriptionTier,
                            serverRemark = currentServerRemark,
                            serverPing = currentServerPing,
                            currentServerSpeed = currentServerSpeedState,
                            connectionState = connectionState,
                            downloadTraffic = downloadTrafficState,
                            uploadTraffic = uploadTrafficState,
                            downloadSpeed = downloadSpeedState,
                            uploadSpeed = uploadSpeedState,
                            psiphonStatus = psiphonStatusState,
                            psiphonStatusMessage = psiphonStatusMessageState,
                            aetherStatus = aetherStatusState,
                            aetherStatusMessage = aetherStatusMessageState,
                            appVersion = currentName,
                            newVersionAvailable = availableUpdate?.versionName,
                            isDarkMode = isDarkMode,
                            availableNodes = availableNodesState,
                            isAutoServerMode = isAutoServerModeState,
                            isEconomyMode = isEconomyModeState,
                            isPingingNodes = isPingingNodesState,
                            aetherPingVersion = aetherPingVersionState,
                            onRefreshPing = { nodes -> refreshTopNodesPing(nodes) },
                            onNodeUpdated = { updatedNode ->
                                val key = PingTester.nodeSpeedKey(updatedNode)
                                availableNodesState = availableNodesState.map { n ->
                                    if (PingTester.nodeSpeedKey(n) == key ||
                                        (n.server == updatedNode.server && n.port == updatedNode.port && n.remark == updatedNode.remark)
                                    ) {
                                        n.copy(
                                            latencyMs = if (updatedNode.latencyMs != 0L) updatedNode.latencyMs else n.latencyMs,
                                            downloadSpeedMBs = updatedNode.downloadSpeedMBs ?: n.downloadSpeedMBs
                                        )
                                    } else n
                                }
                                if (updatedNode.remark.trim().equals(currentServerRemark.trim(), ignoreCase = true)) {
                                    if ((updatedNode.downloadSpeedMBs ?: 0.0) > 0.0) {
                                        currentServerSpeedState = updatedNode.downloadSpeedMBs
                                    }
                                    if (updatedNode.latencyMs != 0L && connectionState != ConnectionState.CONNECTED) {
                                        currentServerPing = updatedNode.latencyMs
                                    }
                                }
                            },
                            onToggleAutoServerMode = { isAuto ->
                                isAutoServerModeState = isAuto
                                prefs.isAutoServerMode = isAuto
                                if (isAuto) {
                                    HourlySpeedTestWorker.schedule(applicationContext)
                                    if (prefs.isEconomyMode && com.asanvpn.app.service.aether.AetherManager.isBinaryAvailable(this@MainActivity)) {
                                        isEconomyModeState = true
                                        val serverlessNode = com.asanvpn.app.service.aether.AetherManager.createFreeAetherNode()
                                        prefs.selectedServerRemark = serverlessNode.remark
                                        currentServerRemark = serverlessNode.remark
                                        val cachedPing = com.asanvpn.app.data.NodeMetricsCache.getLatency(serverlessNode) ?: 0L
                                        prefs.selectedServerPing = cachedPing
                                        currentServerPing = cachedPing
                                        currentServerSpeedState = com.asanvpn.app.data.NodeMetricsCache.getSpeed(serverlessNode)
                                        val configJson = buildV2RayConfig(serverlessNode)
                                        prefs.activeV2RayConfig = configJson
                                        if (connectionState == ConnectionState.CONNECTED || connectionState == ConnectionState.RECOVERING) {
                                            cancelBackgroundProbesForTunnelStability()
                                            Toast.makeText(this@MainActivity, "حالت اقتصادی (eco) فعال شد؛ اولویت با serverless...", Toast.LENGTH_SHORT).show()
                                            switchVpnConfigInternal(configJson)
                                        } else {
                                            refreshTopNodesPing(triggerOptionChecks = false)
                                            Toast.makeText(this@MainActivity, "حالت خودکار + اقتصادی (eco) فعال شد", Toast.LENGTH_SHORT).show()
                                        }
                                    } else {
                                        val autoNode = availableNodesState.firstOrNull {
                                            it.remark.trim().equals(currentServerRemark.trim(), ignoreCase = true) ||
                                            (currentServerRemark.isNotBlank() && (it.remark.contains(currentServerRemark) || currentServerRemark.contains(it.remark)))
                                        }
                                        currentServerSpeedState = autoNode?.downloadSpeedMBs ?: autoNode?.let { com.asanvpn.app.data.NodeMetricsCache.getSpeed(it) }
                                        startForegroundLatencyLoop()
                                        if (connectionState == ConnectionState.CONNECTED && availableNodesState.isNotEmpty()) {
                                            quickAutoEvalJob?.cancel()
                                            optimizationJob?.cancel()
                                            optimizationJob = null
                                            speedBenchmarkJob?.cancel()
                                            speedBenchmarkJob = null
                                            val baselineNode = autoNode ?: availableNodesState.first()
                                            Toast.makeText(
                                                this@MainActivity,
                                                "🔍 در حال ارزیابی سریع پینگ و سرعت ۲ مگابایتی لینک‌ها...",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                            quickAutoEvalJob = lifecycleScope.launch(Dispatchers.IO) {
                                                val guardNodes = if (isTvMode() || prefs.isUnlimitedTier) emptyList() else repository.getCachedGeminiGuardNodes()
                                                val winner = PingTester.evaluateConnectedAutoSwitchQuick(
                                                    context = applicationContext,
                                                    nodes = availableNodesState,
                                                    activeNode = baselineNode,
                                                    isGeminiOptimizationEnabled = shouldFilterPrimaryNodesForGemini(),
                                                    isVoiceCallOptimizationEnabled = prefs.isVoiceCallOptimizationEnabled,
                                                    subscriptionTier = prefs.subscriptionTier,
                                                    enforceGeminiOnGoGuard = shouldEnforceGeminiOnGoGuard(),
                                                    preferredGuardNodes = guardNodes,
                                                    onNodeDelayTested = { testedNode, delay ->
                                                        lifecycleScope.launch(Dispatchers.Main) {
                                                            applyNodeLatencyUpdate(testedNode, delay)
                                                        }
                                                    },
                                                    onNodeSpeedTested = { testedNode, speed ->
                                                        lifecycleScope.launch(Dispatchers.Main) {
                                                            val isCurrent = testedNode.remark.trim().equals(currentServerRemark.trim(), ignoreCase = true) ||
                                                                (testedNode.server == baselineNode.server && testedNode.port == baselineNode.port)
                                                            if (isCurrent) {
                                                                currentServerSpeedState = speed
                                                            }
                                                            availableNodesState = availableNodesState.map { n ->
                                                                val match = n.remark.trim().equals(testedNode.remark.trim(), ignoreCase = true) ||
                                                                    (n.server == testedNode.server && n.port == testedNode.port)
                                                                if (match) n.copy(downloadSpeedMBs = speed) else n
                                                            }
                                                        }
                                                    }
                                                )
                                                withContext(Dispatchers.Main) {
                                                    if (!prefs.isAutoServerMode || connectionState != ConnectionState.CONNECTED) return@withContext
                                                    if (winner != null) {
                                                        prefs.selectedServerRemark = winner.remark
                                                        currentServerRemark = winner.remark
                                                        if (winner.latencyMs > 0L) {
                                                            prefs.selectedServerPing = winner.latencyMs
                                                            currentServerPing = winner.latencyMs
                                                        }
                                                        currentServerSpeedState = winner.downloadSpeedMBs ?: com.asanvpn.app.data.NodeMetricsCache.getSpeed(winner)
                                                        val newConfig = buildV2RayConfig(winner)
                                                        prefs.activeV2RayConfig = newConfig
                                                        switchVpnConfigInternal(newConfig)
                                                        Toast.makeText(
                                                            this@MainActivity,
                                                            "🚀 سوییچ خودکار به سریع‌ترین سرور سازگار: [${winner.remark}]",
                                                            Toast.LENGTH_SHORT
                                                        ).show()
                                                    } else {
                                                        Toast.makeText(
                                                            this@MainActivity,
                                                            "سرور فعلی [${baselineNode.remark}] بهترین گزینه موجود است ✅",
                                                            Toast.LENGTH_SHORT
                                                        ).show()
                                                    }
                                                }
                                            }
                                        } else {
                                            refreshTopNodesPing(triggerOptionChecks = false)
                                            Toast.makeText(this@MainActivity, "حالت انتخاب خودکار سرور فعال شد", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                } else {
                                    isEconomyModeState = false
                                    prefs.isEconomyMode = false
                                    HourlySpeedTestWorker.cancel(applicationContext)
                                    quickAutoEvalJob?.cancel()
                                    quickAutoEvalJob = null
                                    speedBenchmarkJob?.cancel()
                                    speedBenchmarkJob = null
                                    optimizationJob?.cancel()
                                    optimizationJob = null
                                    Toast.makeText(this@MainActivity, "حالت انتخاب دستی سرور فعال شد (ثبات اتصال روی سرور انتخابی)", Toast.LENGTH_SHORT).show()
                                }
                            },
                            onToggleEconomyMode = { enabled ->
                                if (enabled) {
                                    // Eco IS Auto Mode with `serverless` prioritized first; Auto Mode MUST stay ON.
                                    isAutoServerModeState = true
                                    prefs.isAutoServerMode = true
                                    isEconomyModeState = true
                                    prefs.isEconomyMode = true
                                    HourlySpeedTestWorker.schedule(applicationContext)
                                    quickAutoEvalJob?.cancel()
                                    quickAutoEvalJob = null
                                    speedBenchmarkJob?.cancel()
                                    speedBenchmarkJob = null
                                    optimizationJob?.cancel()
                                    optimizationJob = null
                                    startForegroundLatencyLoop()
                                    val serverlessNode = com.asanvpn.app.service.aether.AetherManager.createFreeAetherNode()
                                    prefs.selectedServerRemark = serverlessNode.remark
                                    currentServerRemark = serverlessNode.remark
                                    val cachedPing = com.asanvpn.app.data.NodeMetricsCache.getLatency(serverlessNode) ?: 0L
                                    prefs.selectedServerPing = cachedPing
                                    currentServerPing = cachedPing
                                    currentServerSpeedState = com.asanvpn.app.data.NodeMetricsCache.getSpeed(serverlessNode)
                                    val configJson = buildV2RayConfig(serverlessNode)
                                    prefs.activeV2RayConfig = configJson
                                    if (connectionState == ConnectionState.CONNECTED || connectionState == ConnectionState.RECOVERING) {
                                        cancelBackgroundProbesForTunnelStability()
                                        Toast.makeText(this@MainActivity, "حالت اقتصادی (eco) فعال شد؛ اولویت با serverless...", Toast.LENGTH_SHORT).show()
                                        switchVpnConfigInternal(configJson)
                                    } else {
                                        Toast.makeText(this@MainActivity, "حالت اقتصادی (eco) همراه با انتخاب خودکار فعال شد", Toast.LENGTH_SHORT).show()
                                        if (com.asanvpn.app.service.aether.AetherManager.isBinaryAvailable(this@MainActivity)) {
                                            lifecycleScope.launch(Dispatchers.IO) {
                                                val liveDelay = PingTester.measureRealDelay(serverlessNode, timeoutMs = 15_000L, context = applicationContext)
                                                withContext(Dispatchers.Main) {
                                                    if (com.asanvpn.app.service.aether.AetherManager.isAetherRemark(currentServerRemark) &&
                                                        connectionState != ConnectionState.CONNECTED
                                                    ) {
                                                        currentServerPing = liveDelay
                                                        prefs.selectedServerPing = liveDelay
                                                    }
                                                    aetherPingVersionState++
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    isEconomyModeState = false
                                    prefs.isEconomyMode = false
                                    // Turning Eco off keeps Auto Mode ON
                                    isAutoServerModeState = true
                                    prefs.isAutoServerMode = true
                                    val fallbackPool = com.asanvpn.app.util.PriorityManager.filterNodesForActiveTier(
                                        availableNodesState,
                                        prefs.subscriptionTier
                                    ).ifEmpty {
                                        com.asanvpn.app.util.PriorityManager.filterUiVisibleNodes(availableNodesState, prefs.subscriptionTier)
                                    }
                                    val fallbackNode = fallbackPool.firstOrNull { !com.asanvpn.app.service.aether.AetherManager.isAetherNode(it) }
                                    if (fallbackNode != null && com.asanvpn.app.service.aether.AetherManager.isAetherRemark(currentServerRemark)) {
                                        prefs.selectedServerRemark = fallbackNode.remark
                                        currentServerRemark = fallbackNode.remark
                                        val cachedPing = com.asanvpn.app.data.NodeMetricsCache.getLatency(fallbackNode) ?: fallbackNode.latencyMs
                                        prefs.selectedServerPing = cachedPing
                                        currentServerPing = cachedPing
                                        currentServerSpeedState = fallbackNode.downloadSpeedMBs ?: com.asanvpn.app.data.NodeMetricsCache.getSpeed(fallbackNode)
                                        val configJson = buildV2RayConfig(fallbackNode)
                                        prefs.activeV2RayConfig = configJson
                                        if (connectionState == ConnectionState.CONNECTED || connectionState == ConnectionState.RECOVERING) {
                                            cancelBackgroundProbesForTunnelStability()
                                            Toast.makeText(this@MainActivity, "حالت اقتصادی خاموش شد؛ تغییر خودکار به ${fallbackNode.remark}...", Toast.LENGTH_SHORT).show()
                                            switchVpnConfigInternal(configJson)
                                        } else {
                                            Toast.makeText(this@MainActivity, "حالت اقتصادی خاموش شد (حالت خودکار فعال ماند)", Toast.LENGTH_SHORT).show()
                                        }
                                    } else {
                                        Toast.makeText(this@MainActivity, "حالت اقتصادی خاموش شد (حالت خودکار فعال ماند)", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            onSelectServerNode = { selectedNode ->
                                isAutoServerModeState = false
                                prefs.isAutoServerMode = false
                                isEconomyModeState = false
                                prefs.isEconomyMode = false
                                speedBenchmarkJob?.cancel()
                                speedBenchmarkJob = null
                                optimizationJob?.cancel()
                                optimizationJob = null
                                prefs.selectedServerRemark = selectedNode.remark
                                currentServerRemark = selectedNode.remark
                                val cachedPing = com.asanvpn.app.data.NodeMetricsCache.getLatency(selectedNode)
                                val ping = when {
                                    selectedNode.latencyMs != 0L -> selectedNode.latencyMs
                                    cachedPing != null -> cachedPing
                                    else -> 0L
                                }
                                prefs.selectedServerPing = ping
                                currentServerPing = ping
                                currentServerSpeedState = selectedNode.downloadSpeedMBs ?: com.asanvpn.app.data.NodeMetricsCache.getSpeed(selectedNode)
                                val configJson = buildV2RayConfig(selectedNode)
                                prefs.activeV2RayConfig = configJson
                                if (connectionState == ConnectionState.CONNECTED) {
                                    cancelBackgroundProbesForTunnelStability()
                                    Toast.makeText(this@MainActivity, "تغییر سرور به ${selectedNode.remark}...", Toast.LENGTH_SHORT).show()
                                    switchVpnConfigInternal(configJson)
                                } else {
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        val isAether = com.asanvpn.app.service.aether.AetherManager.isAetherNode(selectedNode)
                                        val recentAether = if (isAether) {
                                            com.asanvpn.app.data.NodeMetricsCache.getLatencyWithTimestamp(selectedNode)
                                        } else null
                                        val probeTimeout = if (isAether) 20_000L else 5000L
                                        val liveDelay = if (isAether && recentAether != null && recentAether.latencyMs > 0L &&
                                            (System.currentTimeMillis() - recentAether.testedAtMs) < 120_000L &&
                                            com.asanvpn.app.service.aether.AetherManager.isRunningHealthy()
                                        ) {
                                            recentAether.latencyMs
                                        } else {
                                            PingTester.measureRealDelay(selectedNode, timeoutMs = probeTimeout, context = applicationContext)
                                        }
                                        withContext(Dispatchers.Main) {
                                            if (currentServerRemark == selectedNode.remark && connectionState != ConnectionState.CONNECTED) {
                                                currentServerPing = liveDelay
                                                prefs.selectedServerPing = liveDelay
                                                com.asanvpn.app.data.NodeMetricsCache.saveLatency(selectedNode, liveDelay)
                                                if (isAether) aetherPingVersionState++
                                                availableNodesState = availableNodesState.map { n ->
                                                    if (n.remark == selectedNode.remark || (n.server == selectedNode.server && n.port == selectedNode.port)) {
                                                        n.copy(latencyMs = liveDelay)
                                                    } else n
                                                }
                                            }
                                        }
                                    }
                                }
                            },
                            onToggleTheme = {
                                isDarkMode = !isDarkMode
                                prefs.isDarkMode = isDarkMode
                                if (!BuildConfig.IS_TV_EDITION) {
                                    runCatching { com.asanvpn.app.widget.AsanVpnWidgetUpdater.updateAll(this@MainActivity) }
                                }
                            },
                            onToggleConnect = {
                                handleToggleConnect()
                            },
                            onContactSupport = {
                                makeSupportCall(prefs.supportPhone)
                            },
                            onCheckUpdate = {
                                triggerCheckForUpdate(manual = true)
                            },
                            onShareClick = {
                                showShareDialog = true
                            },
                            onUpdatePsiphonServices = { newServices ->
                                val prevServices = prefs.psiphonServices
                                prefs.psiphonServices = newServices
                                val isTunnelActive = connectionState != ConnectionState.DISCONNECTED
                                val currentNode = repository.getCachedNodes().firstOrNull {
                                    it.remark.trim().equals((prefs.selectedServerRemark ?: "").trim(), ignoreCase = true)
                                }
                                val unlimitedTier = prefs.isUnlimitedTier
                                val guardNodes = if (isTvMode() || unlimitedTier) emptyList() else repository.getCachedGeminiGuardNodes()
                                val allowGuard = !isTvMode() && !unlimitedTier && prefs.isGeminiOptimizationEnabled
                                val needPsiphonDaemon = if (isTvMode()) false else if (currentNode != null) {
                                    com.asanvpn.app.service.v2ray.V2RayConfigBuilder.effectivePsiphonServices(
                                        node = currentNode,
                                        psiphonEnabled = prefs.isPsiphonEnabled,
                                        psiphonServices = newServices,
                                        guardGeminiNodes = guardNodes,
                                        geminiGuardEnabled = allowGuard,
                                        isTvMode = false,
                                        isUnlimitedTier = unlimitedTier
                                    ).isNotEmpty()
                                } else {
                                    val baseServices = if (unlimitedTier) {
                                        newServices - com.asanvpn.app.service.v2ray.PsiphonService.GEMINI
                                    } else {
                                        newServices
                                    }
                                    val effectiveFallback = if (allowGuard && guardNodes.isNotEmpty()) {
                                        baseServices - com.asanvpn.app.service.v2ray.PsiphonService.GEMINI
                                    } else {
                                        baseServices
                                    }
                                    prefs.isPsiphonEnabled && effectiveFallback.isNotEmpty()
                                }
                                if (prevServices != newServices) {
                                    val rebuilt = rebuildActiveConfigForCurrentNode()
                                    if (isTunnelActive && !rebuilt.isNullOrBlank()) {
                                        lifecycleScope.launch {
                                            if (needPsiphonDaemon) {
                                                // AsanVpnService.switchVpnConfig will force-restart Psiphon after Xray binds 10811
                                                switchVpnConfigInternal(rebuilt)
                                            } else {
                                                com.asanvpn.app.service.psiphon.PsiphonManager.stop()
                                                switchVpnConfigInternal(rebuilt)
                                            }
                                            Toast.makeText(
                                                this@MainActivity,
                                                if (newServices.isEmpty()) "هیچ سرویسی برای سایفون انتخاب نشده است"
                                                else "سرویس‌های سایفون اعمال شد: ${newServices.joinToString("، ") { it.titleFa }}",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                    }
                                }
                            },
                            onSaveAppFilter = { enabled, whitelist, speedOpt, geminiOpt, psiphonOpt, voiceCallOpt, familySafeOpt, newFamilySafePinHash, psiphonServices ->
                                val tvMode = isTvMode()
                                val unlimitedTier = prefs.isUnlimitedTier
                                val wasEnabled = prefs.isAppFilterEnabled
                                val previousWhitelist = prefs.appFilterWhitelist
                                val prevGeminiOpt = prefs.isGeminiOptimizationEnabled
                                val prevPsiphon = prefs.isPsiphonEnabled
                                val prevPsiphonServices = prefs.psiphonServices
                                val prevVoiceCall = prefs.isVoiceCallOptimizationEnabled
                                val prevFamilySafe = prefs.isFamilySafeEnabled
                                val effectiveGeminiOpt = if (tvMode || unlimitedTier) false else geminiOpt
                                val effectivePsiphonOpt = if (tvMode || effectiveGeminiOpt) false else psiphonOpt
                                prefs.isAppFilterEnabled = enabled
                                prefs.appFilterWhitelist = whitelist
                                prefs.isSpeedOptimizationEnabled = speedOpt
                                prefs.isGeminiOptimizationEnabled = effectiveGeminiOpt
                                prefs.isPsiphonEnabled = effectivePsiphonOpt
                                prefs.psiphonServices = psiphonServices
                                prefs.isVoiceCallOptimizationEnabled = voiceCallOpt
                                prefs.isFamilySafeEnabled = familySafeOpt
                                if (!newFamilySafePinHash.isNullOrBlank()) {
                                    prefs.familySafePinHash = newFamilySafePinHash
                                }

                                val changed = (wasEnabled != enabled) || (previousWhitelist != whitelist)
                                val safeRoutingChanged = (prevFamilySafe != familySafeOpt)
                                val geminiGuardChanged = !tvMode && (prevGeminiOpt != effectiveGeminiOpt)
                                val effectivePrevPsiphon = !tvMode && prevPsiphon && prevPsiphonServices.isNotEmpty()
                                val effectiveNewPsiphon = !tvMode && effectivePsiphonOpt && psiphonServices.isNotEmpty()
                                val psiphonRoutingChanged = !tvMode && ((prevPsiphon != effectivePsiphonOpt) || (prevPsiphonServices != psiphonServices))
                                val tunnelResetRequired = changed || safeRoutingChanged
                                val psiphonActivated = (!effectivePrevPsiphon && effectiveNewPsiphon)
                                val voiceCallActivated = (!prevVoiceCall && voiceCallOpt)

                                if (safeRoutingChanged || psiphonRoutingChanged || geminiGuardChanged) {
                                    rebuildActiveConfigForCurrentNode()
                                }

                                val isTunnelActive = connectionState != ConnectionState.DISCONNECTED
                                if ((voiceCallActivated || psiphonActivated) && isTunnelActive) {
                                    val filterLabel = when {
                                        voiceCallOpt && effectiveNewPsiphon -> "تماس صوتی (کلاب‌هاوس) و Psiphon"
                                        voiceCallOpt -> "تماس صوتی و کلاب‌هاوس"
                                        else -> "سایفون اختصاصی (${psiphonServices.joinToString("، ") { it.titleFa }})"
                                    }
                                    Toast.makeText(
                                        this@MainActivity,
                                        "فیلتر $filterLabel فعال شد. در حال اعمال و تست زنده...",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    lifecycleScope.launch {
                                        if (tunnelResetRequired) {
                                            val rebuilt = rebuildActiveConfigForCurrentNode()
                                            disconnectVpnService()
                                            kotlinx.coroutines.delay(500L)
                                            startVpnServiceInternal(rebuilt)
                                        } else {
                                            if (psiphonActivated) {
                                                val rebuilt = rebuildActiveConfigForCurrentNode()
                                                if (!rebuilt.isNullOrBlank()) {
                                                    // AsanVpnService.switchVpnConfig will force-restart Psiphon after Xray binds 10811
                                                    switchVpnConfigInternal(rebuilt)
                                                } else {
                                                    val curNode = repository.getCachedNodes().firstOrNull {
                                                        it.remark.trim().equals((prefs.selectedServerRemark ?: "").trim(), ignoreCase = true)
                                                    }
                                                    val guardNodes = if (tvMode || unlimitedTier) emptyList() else repository.getCachedGeminiGuardNodes()
                                                    val needPsi = if (tvMode) false else if (curNode != null) {
                                                        com.asanvpn.app.service.v2ray.V2RayConfigBuilder.effectivePsiphonServices(
                                                            node = curNode,
                                                            psiphonEnabled = effectivePsiphonOpt,
                                                            psiphonServices = prefs.psiphonServices,
                                                            guardGeminiNodes = guardNodes,
                                                            geminiGuardEnabled = effectiveGeminiOpt,
                                                            isTvMode = false,
                                                            isUnlimitedTier = unlimitedTier
                                                        ).isNotEmpty()
                                                    } else {
                                                        val baseServices = if (unlimitedTier) {
                                                            prefs.psiphonServices - com.asanvpn.app.service.v2ray.PsiphonService.GEMINI
                                                        } else {
                                                            prefs.psiphonServices
                                                        }
                                                        val fallbackServices = if (effectiveGeminiOpt && guardNodes.isNotEmpty()) {
                                                            baseServices - com.asanvpn.app.service.v2ray.PsiphonService.GEMINI
                                                        } else {
                                                            baseServices
                                                        }
                                                        effectivePsiphonOpt && fallbackServices.isNotEmpty()
                                                    }
                                                    if (needPsi) {
                                                        com.asanvpn.app.service.psiphon.PsiphonManager.start(applicationContext)
                                                    }
                                                }
                                            }
                                            if (voiceCallActivated) {
                                                reconnectForSpecialModes(
                                                    checkVoice = voiceCallOpt,
                                                    checkGemini = false
                                                )
                                            }
                                        }
                                    }
                                } else if (psiphonRoutingChanged && !effectiveNewPsiphon && isTunnelActive) {
                                    lifecycleScope.launch {
                                        com.asanvpn.app.service.psiphon.PsiphonManager.stop()
                                        val rebuilt = rebuildActiveConfigForCurrentNode()
                                        if (!rebuilt.isNullOrBlank()) {
                                            switchVpnConfigInternal(rebuilt)
                                            Toast.makeText(this@MainActivity, "Psiphon غیرفعال شد و تمام ترافیک مستقیماً از سرور اصلی عبور می‌کند", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                } else if (psiphonRoutingChanged && effectiveNewPsiphon && isTunnelActive && !tunnelResetRequired) {
                                    lifecycleScope.launch {
                                        val rebuilt = rebuildActiveConfigForCurrentNode()
                                        if (!rebuilt.isNullOrBlank()) {
                                            switchVpnConfigInternal(rebuilt)
                                            Toast.makeText(this@MainActivity, "سرویس‌های سایفون به‌روزرسانی شد", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                } else if (geminiGuardChanged && isTunnelActive && !tunnelResetRequired) {
                                    lifecycleScope.launch {
                                        val rebuilt = rebuildActiveConfigForCurrentNode()
                                        if (!rebuilt.isNullOrBlank()) {
                                            switchVpnConfigInternal(rebuilt)
                                            Toast.makeText(
                                                this@MainActivity,
                                                if (effectiveGeminiOpt) "تونل هوشمند Gemini (VIP) فعال شد" else "تونل اختصاصی Gemini غیرفعال شد",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                    }
                                } else if (tunnelResetRequired && isTunnelActive) {
                                    val resetMsg = when {
                                        safeRoutingChanged && familySafeOpt -> "فیلتر محتوای غیراخلاقی (حالت خانواده) با DNS ایمن فعال شد. درحال اعمال..."
                                        safeRoutingChanged && !familySafeOpt -> "حالت خانواده غیرفعال شد. درحال بازنشانی اتصال..."
                                        else -> "تغییرات فیلتر برنامه‌ها ذخیره شد. درحال اعمال و اتصال مجدد..."
                                    }
                                    Toast.makeText(this@MainActivity, resetMsg, Toast.LENGTH_SHORT).show()
                                    lifecycleScope.launch {
                                        val rebuilt = rebuildActiveConfigForCurrentNode()
                                        disconnectVpnService()
                                        kotlinx.coroutines.delay(500L)
                                        startVpnServiceInternal(rebuilt)
                                    }
                                } else {
                                    val msg = when {
                                        safeRoutingChanged && familySafeOpt -> "حالت خانواده (مسدودسازی سایت‌های غیراخلاقی) با رمز ۵ رقمی فعال شد"
                                        voiceCallOpt && geminiOpt -> "حالت مکالمه صوتی و Gemini با موفقیت فعال شدند"
                                        voiceCallOpt -> "حالت اختصاصی تماس صوتی و کلاب‌هاوس فعال شد"
                                        geminiOpt && speedOpt -> "تنظیمات ذخیره شد (Gemini و بهینه‌ساز ۴MB فعال شدند)"
                                        geminiOpt -> "حالت اختصاصی هوش مصنوعی Gemini فعال شد"
                                        speedOpt -> "بهینه‌سازی هوشمند دانلود (۴MB) فعال شد"
                                        else -> "تنظیمات با موفقیت ذخیره شد"
                                    }
                                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                                }
                            },
                            onChangePin = {
                                disconnectVpnService()
                                prefs.clearAll()
                                currentPinState = null
                                currentTrafficRemaining = 25L * 1024 * 1024 * 1024
                                currentTrafficTotal = 30L * 1024 * 1024 * 1024
                                currentSubscriptionTier = "normal"
                                isExpired = false
                                isPinSuccess = false
                                isPinLoading = false
                                pinError = null
                                connectionState = ConnectionState.DISCONNECTED
                            }
                        )
                    }
                }

                // In-App Auto Update Dialog (Persian Yes/No)
                val pendingUpdate = availableUpdate
                if (showUpdateDialog && pendingUpdate != null) {
                    UpdateDialog(
                        versionInfo = pendingUpdate,
                        isDownloading = isUpdateDownloading,
                        downloadProgress = updateDownloadProgress,
                        downloadedMb = updateDownloadedMb,
                        totalMb = updateTotalMb,
                        downloadError = updateDownloadError,
                        isDownloadComplete = isUpdateDownloadComplete,
                        onConfirmUpdate = {
                            startDownloadUpdate(pendingUpdate)
                        },
                        onInstallApk = {
                            downloadedApkFile?.let { apk ->
                                AppUpdateManager.installApk(this@MainActivity, apk)
                            }
                        },
                        onDismiss = {
                            showUpdateDialog = false
                        }
                    )
                }

                // QR Code & NFC Share Modal
                if (showShareDialog) {
                    val publicShareUrl = com.asanvpn.app.util.AppShareHelper.resolvePublicShareUrl(
                        availableUpdate?.shareUrl,
                        prefs.cachedShareUrl
                    )

                    ShareAppDialog(
                        downloadUrl = publicShareUrl,
                        versionName = availableUpdate?.versionName ?: currentName,
                        onDismiss = {
                            showShareDialog = false
                        }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        isAppInForeground = true
        currentServerRemark = prefs.selectedServerRemark
        currentServerPing = prefs.selectedServerPing

        if (AsanVpnService.isRunning) {
            connectionState = AsanVpnService.tunnelStatusState.value.takeIf { it != ConnectionState.DISCONNECTED }
                ?: ConnectionState.CONNECTED
            startTrafficMonitoring()
            AsanVpnService.serviceInstance?.triggerImmediateHealthCheck("activity_resume")
        } else if (AsanVpnService.hasLiveTunInterface()) {
            disconnectVpnService()
        } else if (connectionState == ConnectionState.CONNECTED || connectionState == ConnectionState.RECOVERING) {
            connectionState = ConnectionState.DISCONNECTED
            stopTrafficMonitoring()
        }

        // Handle background service revocation if it occurred while MainActivity was paused
        val pendingRevocation = prefs.consumePendingRevocation()
        if (pendingRevocation != null) {
            handleRevokedSessionEvent(pendingRevocation.first, pendingRevocation.second)
        } else {
            // Validate user session immediately on resume if logged in
            val pin = currentPinState ?: prefs.savedPin
            if (!pin.isNullOrBlank()) {
                validateUserSession(pin)
                if (availableNodesState.isNotEmpty() && !isPingingNodesState &&
                    connectionState != ConnectionState.CONNECTING &&
                    (prefs.isAutoServerMode || connectionState != ConnectionState.CONNECTED)
                ) {
                    refreshTopNodesPing(triggerOptionChecks = false)
                }
            }
        }

        // Trigger foreground checks only outside cooldown / active startup benchmark
        triggerForegroundOptionChecks(force = false)
        startForegroundLatencyLoop()

        // If an update was downloaded and user returned from Settings, resume installation automatically
        if (downloadedApkFile != null && downloadedApkFile?.exists() == true && isUpdateDownloadComplete) {
            val canInstall = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                packageManager.canRequestPackageInstalls()
            } else true
            if (canInstall) {
                AppUpdateManager.installApk(this, downloadedApkFile!!)
            }
        }

        // Check for updates on resume immediately
        if (!isUpdateDownloading && !showUpdateDialog && !isUpdateDownloadComplete) {
            triggerCheckForUpdate(manual = false)
        }

        // Mobile-only broadcast notification check on resume (throttled to 5 min)
        if (!isTvMode() && BroadcastNotificationManager.isMobileEligible(applicationContext)) {
            lifecycleScope.launch(Dispatchers.IO) {
                BroadcastNotificationManager.checkAndShowNotifications(
                    context = applicationContext,
                    minIntervalMs = 5L * 60_000L
                )
            }
        }
    }

    override fun onPause() {
        super.onPause()
        isAppInForeground = false
        foregroundLatencyJob?.cancel()
        foregroundLatencyJob = null
    }

    private fun handleRevokedSessionEvent(status: String, message: String) {
        AsanVpnService.clearSessionRevokedEvent()
        prefs.consumePendingRevocation()
        val resolvedMessage = message.takeIf { it.isNotBlank() }
            ?: PreferencesManager.defaultRevocationMessage(status)
        if (status == "traffic_exhausted" || status == "expired") {
            disconnectVpnService()
            expiredReasonState = status
            isExpired = true
            Toast.makeText(this@MainActivity, resolvedMessage, Toast.LENGTH_LONG).show()
        } else {
            kickoutRevokedUser(resolvedMessage)
        }
    }

    private fun applyUserInfo(info: com.asanvpn.app.data.models.UserInfo?) {
        info ?: return
        info.name?.let { prefs.userName = it; currentUserName = it }
        info.daysLeft?.let { prefs.daysLeft = it; currentDaysLeft = it }
        info.trafficTotalBytes?.let {
            prefs.trafficTotalBytes = it
            currentTrafficTotal = it
        }
        info.trafficRemainingBytes?.let {
            val rem = if (prefs.trafficTotalBytes <= 0L) -1L else it
            prefs.trafficRemainingBytes = rem
            currentTrafficRemaining = rem
        }
        val rawTier = info.subscriptionTier?.trim()?.lowercase()
        val resolvedTier = when {
            rawTier in listOf("normal", "vip", "unlimited") -> rawTier!!
            (info.trafficTotalBytes ?: prefs.trafficTotalBytes) <= 0L -> "unlimited"
            else -> "normal"
        }
        prefs.subscriptionTier = resolvedTier
        currentSubscriptionTier = resolvedTier
    }

    private fun validateSessionValidityOnly(pin: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            val result = repository.checkSessionValidity(pin)
            result.onSuccess { info ->
                withContext(Dispatchers.Main) {
                    applyUserInfo(info)
                }
            }
            result.onFailure { error ->
                if (error is com.asanvpn.app.data.AuthRevokedException) {
                    withContext(Dispatchers.Main) {
                        handleRevokedSessionEvent(error.status, error.message)
                    }
                }
            }
        }
    }

    private fun kickoutRevokedUser(message: String) {
        val wasConnected = connectionState == ConnectionState.CONNECTED ||
            connectionState == ConnectionState.RECOVERING ||
            AsanVpnService.isRunning
        disconnectVpnService()
        prefs.clearAll()
        currentPinState = null
        connectionState = ConnectionState.DISCONNECTED
        isExpired = false
        isPinSuccess = false
        isPinLoading = false
        pinError = message
        if (wasConnected) {
            Toast.makeText(this@MainActivity, "اتصال قطع شد: $message", Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun validateUserSession(pin: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            val result = repository.syncWithWorker(pin)
            result.onSuccess { response ->
                withContext(Dispatchers.Main) {
                    applyUserInfo(response.userInfo)
                    val nodes = response.nodes
                    if (!nodes.isNullOrEmpty()) {
                        availableNodesState = nodes.map { node ->
                            val speed = com.asanvpn.app.data.NodeMetricsCache.getSpeed(node)
                            val lat = com.asanvpn.app.data.NodeMetricsCache.getLatency(node)
                            var updated = node
                            if (speed != null && speed > 0.0) updated = updated.copy(downloadSpeedMBs = speed)
                            if (lat != null && lat > 0L && updated.latencyMs <= 0L) updated = updated.copy(latencyMs = lat)
                            updated
                        }
                        val activeNode = availableNodesState.firstOrNull {
                            it.remark.trim().equals(currentServerRemark.trim(), ignoreCase = true) ||
                            (currentServerRemark.isNotBlank() && (it.remark.contains(currentServerRemark) || currentServerRemark.contains(it.remark)))
                        }
                        currentServerSpeedState = activeNode?.downloadSpeedMBs ?: activeNode?.let { com.asanvpn.app.data.NodeMetricsCache.getSpeed(it) }
                        if (connectionState == ConnectionState.CONNECTED && AsanVpnService.isRunning) {
                            checkAndApplyPanelPriorityChange(nodes)
                        }
                        if (!isPingingNodesState &&
                            connectionState != ConnectionState.CONNECTING &&
                            (prefs.isAutoServerMode || connectionState != ConnectionState.CONNECTED)
                        ) {
                            refreshTopNodesPing(nodes)
                        }
                        if (isAppInForeground) {
                            startForegroundLatencyLoop()
                        }
                    }
                }
            }
            result.onFailure { error ->
                if (error is com.asanvpn.app.data.AuthRevokedException) {
                    withContext(Dispatchers.Main) {
                        handleRevokedSessionEvent(error.status, error.message)
                    }
                }
            }
        }
    }

    private fun startForegroundLatencyLoop() {
        if (!isAppInForeground || foregroundLatencyJob?.isActive == true) return
        foregroundLatencyJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive && isAppInForeground) {
                val cycleStartMs = System.currentTimeMillis()
                try {
                    val nodes = availableNodesState
                    val ecoConnected = (connectionState == ConnectionState.CONNECTED) &&
                        (prefs.isEconomyMode || com.asanvpn.app.service.aether.AetherManager.isAetherRemark(currentServerRemark))
                    if (nodes.isNotEmpty() && connectionState != ConnectionState.CONNECTING && !ecoConnected) {
                        if (prefs.isAutoServerMode) {
                            // Auto-Select mode: test candidate latencies every 5s while app is open & foregrounded
                            if (!isPingingNodesState && !PingTester.isManualSpeedTestActive) {
                                val pool = buildLatencyCandidatePool(nodes)
                                PingTester.testAllNodesLatency(
                                    nodes = pool,
                                    timeoutMs = if (com.asanvpn.app.service.v2ray.V2RayCoreManager.isRunning) 2500L else 3000L,
                                    concurrency = if (isTvMode()) 1 else 4,
                                    context = applicationContext,
                                    onNodePinged = { pingedNode, delay ->
                                        lifecycleScope.launch(Dispatchers.Main) {
                                            if (!PingTester.isManualSpeedTestActive) {
                                                applyNodeLatencyUpdate(pingedNode, delay)
                                            }
                                        }
                                    }
                                )
                            }
                        } else if (connectionState == ConnectionState.DISCONNECTED && !PingTester.isManualSpeedTestActive) {
                            // Manual mode while disconnected: keep selected manual node latency fresh
                            val activeRemark = currentServerRemark
                            val isAetherActive = com.asanvpn.app.service.aether.AetherManager.isAetherRemark(activeRemark)
                            val activeNode = if (isAetherActive) {
                                val now = System.currentTimeMillis()
                                val shouldProbeNow = com.asanvpn.app.service.aether.AetherManager.isBinaryAvailable(this@MainActivity) &&
                                    (com.asanvpn.app.service.aether.AetherManager.isRunningHealthy() || (now - lastBackgroundAetherProbeAtMs) >= 45_000L)
                                if (shouldProbeNow) {
                                    lastBackgroundAetherProbeAtMs = now
                                    com.asanvpn.app.service.aether.AetherManager.createFreeAetherNode()
                                } else {
                                    null
                                }
                            } else {
                                nodes.firstOrNull {
                                    it.remark.trim().equals(activeRemark.trim(), ignoreCase = true) ||
                                    (activeRemark.isNotBlank() && (it.remark.contains(activeRemark) || activeRemark.contains(it.remark)))
                                } ?: nodes.firstOrNull()
                            }
                            if (activeNode != null) {
                                val ping = PingTester.measureRealDelay(activeNode, timeoutMs = 2500L, context = applicationContext)
                                com.asanvpn.app.data.NodeMetricsCache.saveLatency(activeNode, ping)
                                withContext(Dispatchers.Main) {
                                    if (connectionState == ConnectionState.DISCONNECTED && !PingTester.isManualSpeedTestActive) {
                                        applyNodeLatencyUpdate(activeNode, ping)
                                    }
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
                val elapsed = System.currentTimeMillis() - cycleStartMs
                val sleepMs = (15000L - elapsed).coerceAtLeast(3000L)
                kotlinx.coroutines.delay(sleepMs)
            }
        }
    }

    private fun applyNodeLatencyUpdate(pingedNode: com.asanvpn.app.data.models.VpnNode, delay: Long) {
        if (com.asanvpn.app.service.aether.AetherManager.isAetherNode(pingedNode)) {
            com.asanvpn.app.data.NodeMetricsCache.saveLatency(pingedNode, delay)
            aetherPingVersionState++
            val ecoOrAetherSelected = com.asanvpn.app.service.aether.AetherManager.isAetherRemark(currentServerRemark) ||
                (prefs.isAutoServerMode && prefs.isEconomyMode)
            if (ecoOrAetherSelected && connectionState != ConnectionState.CONNECTED) {
                currentServerPing = delay
                prefs.selectedServerPing = delay
            }
            return
        }
        availableNodesState = availableNodesState.map { n ->
            if (n.remark == pingedNode.remark || (n.server == pingedNode.server && n.port == pingedNode.port)) {
                n.copy(latencyMs = delay)
            } else n
        }
        val isCurrentActive = pingedNode.remark.trim().equals(currentServerRemark.trim(), ignoreCase = true) ||
            (currentServerRemark.isNotBlank() && (pingedNode.remark.contains(currentServerRemark) || currentServerRemark.contains(pingedNode.remark))) ||
            (pingedNode.server == currentServerRemark)
        if (isCurrentActive && connectionState != ConnectionState.CONNECTED) {
            currentServerPing = delay
            prefs.selectedServerPing = delay
        } else if (delay > 0 && prefs.isAutoServerMode && !prefs.isEconomyMode &&
            !com.asanvpn.app.service.aether.AetherManager.isAetherRemark(currentServerRemark) &&
            connectionState != ConnectionState.CONNECTED && (currentServerPing <= 0 || delay < currentServerPing)
        ) {
            currentServerPing = delay
            prefs.selectedServerPing = delay
        }
    }

    private fun buildLatencyCandidatePool(
        allNodes: List<com.asanvpn.app.data.models.VpnNode>,
        explicitSubset: Boolean = false
    ): List<com.asanvpn.app.data.models.VpnNode> {
        val visibleForPing = com.asanvpn.app.util.PriorityManager.filterUiVisibleNodes(allNodes, prefs.subscriptionTier)
            .ifEmpty { allNodes }
        val activeTier = com.asanvpn.app.util.PriorityManager.resolveActivePriorityTier(visibleForPing)
        val rawTierPool = if (explicitSubset) {
            val passedActiveTier = visibleForPing.filter { (it.panelPriority ?: 1) == activeTier }
            if (passedActiveTier.isNotEmpty()) passedActiveTier else visibleForPing
        } else {
            val minTier = visibleForPing.mapNotNull { it.panelPriority }.minOrNull() ?: 1
            val activeTierNodes = visibleForPing.filter { (it.panelPriority ?: 1) == activeTier }
            if (activeTier > minTier) {
                val higherTierNodes = visibleForPing.filter { (it.panelPriority ?: 1) < activeTier }
                higherTierNodes.take(3) + activeTierNodes
            } else {
                activeTierNodes
            }
        }
        val distinctPanelKeys = rawTierPool.map { it.panelId ?: it.panelName ?: "default" }.distinct()
        val panelCandidates = if (distinctPanelKeys.size > 1) {
            val byPanel = rawTierPool.groupBy { it.panelId ?: it.panelName ?: "default" }
            val interleaved = mutableListOf<com.asanvpn.app.data.models.VpnNode>()
            val maxLen = byPanel.values.maxOfOrNull { it.size } ?: 0
            for (i in 0 until maxLen) {
                for (pk in distinctPanelKeys) {
                    val lst = byPanel[pk] ?: continue
                    if (i < lst.size) interleaved.add(lst[i])
                }
            }
            interleaved.take(24)
        } else {
            rawTierPool.take(24)
        }

        val hasExplicitAether = allNodes.any { com.asanvpn.app.service.aether.AetherManager.isAetherNode(it) }
        val now = System.currentTimeMillis()
        val serverlessNode = com.asanvpn.app.service.aether.AetherManager.createFreeAetherNode()
        val cachedServerless = com.asanvpn.app.data.NodeMetricsCache.getLatencyWithTimestamp(serverlessNode)
        val missingOrStaleExplicit = explicitSubset && hasExplicitAether && (
            cachedServerless == null || cachedServerless.latencyMs <= 0L || (now - cachedServerless.testedAtMs) >= 15_000L
        )
        val aetherReadyToProbe = com.asanvpn.app.service.aether.AetherManager.isBinaryAvailable(this) &&
            (com.asanvpn.app.service.aether.AetherManager.isRunningHealthy() ||
                missingOrStaleExplicit ||
                (now - lastBackgroundAetherProbeAtMs) >= 45_000L ||
                (hasExplicitAether && (now - lastBackgroundAetherProbeAtMs) >= 15_000L))
        return if (aetherReadyToProbe && panelCandidates.none { com.asanvpn.app.service.aether.AetherManager.isAetherNode(it) }) {
            if (!com.asanvpn.app.service.aether.AetherManager.isRunningHealthy()) {
                lastBackgroundAetherProbeAtMs = now
            }
            listOf(serverlessNode) + panelCandidates
        } else {
            if (panelCandidates.any { com.asanvpn.app.service.aether.AetherManager.isAetherNode(it) } &&
                !com.asanvpn.app.service.aether.AetherManager.isRunningHealthy()
            ) {
                lastBackgroundAetherProbeAtMs = now
            }
            panelCandidates
        }
    }

    private fun refreshTopNodesPing(
        nodesToPing: List<com.asanvpn.app.data.models.VpnNode>? = null,
        triggerOptionChecks: Boolean = false
    ) {
        if (PingTester.isManualSpeedTestActive) return
        if (isPingingNodesState) {
            val hasExplicitAether = nodesToPing?.any { com.asanvpn.app.service.aether.AetherManager.isAetherNode(it) } == true
            if (hasExplicitAether && serverlessProbeJob?.isActive != true &&
                com.asanvpn.app.service.aether.AetherManager.isBinaryAvailable(this)
            ) {
                val slNode = com.asanvpn.app.service.aether.AetherManager.createFreeAetherNode()
                val cachedSl = com.asanvpn.app.data.NodeMetricsCache.getLatencyWithTimestamp(slNode)
                val staleOrMissing = cachedSl == null || cachedSl.latencyMs <= 0L || (System.currentTimeMillis() - cachedSl.testedAtMs) >= 15_000L
                if (staleOrMissing) {
                    serverlessProbeJob = lifecycleScope.launch(Dispatchers.IO) {
                        val slPing = PingTester.measureRealDelay(slNode, timeoutMs = 15_000L, context = applicationContext)
                        withContext(Dispatchers.Main) {
                            applyNodeLatencyUpdate(slNode, slPing)
                        }
                    }
                }
            }
            return
        }

        val allNodes = nodesToPing ?: availableNodesState
        if (allNodes.isEmpty()) return

        val candidatePool = buildLatencyCandidatePool(allNodes, explicitSubset = (nodesToPing != null))

        pingJob = lifecycleScope.launch {
            isPingingNodesState = true
            try {
                val pingLimit = candidatePool.size.coerceAtMost(25)
                PingTester.pingTopCandidateNodes(
                    nodes = candidatePool,
                    limit = pingLimit,
                    context = applicationContext,
                    isGeminiOptimizationEnabled = shouldFilterPrimaryNodesForGemini(),
                    isVoiceCallOptimizationEnabled = prefs.isVoiceCallOptimizationEnabled,
                    onNodePinged = { pingedNode, delay ->
                        lifecycleScope.launch(Dispatchers.Main) {
                            if (!PingTester.isManualSpeedTestActive) {
                                com.asanvpn.app.data.NodeMetricsCache.saveLatency(pingedNode, delay)
                                applyNodeLatencyUpdate(pingedNode, delay)
                            }
                        }
                    }
                )
            } finally {
                withContext(Dispatchers.Main) {
                    isPingingNodesState = false
                    if (triggerOptionChecks) {
                        triggerForegroundOptionChecks()
                    }
                }
            }
        }
    }

    private var foregroundOptionChecksJob: Job? = null
    @Volatile
    private var lastForegroundOptionCheckAtMs: Long = 0L

    private fun cancelBackgroundProbesForTunnelStability() {
        foregroundOptionChecksJob?.cancel()
        foregroundOptionChecksJob = null
        pingJob?.cancel()
        pingJob = null
        isPingingNodesState = false
    }

    private fun triggerForegroundOptionChecks(force: Boolean = false) {
        val nodes = availableNodesState
        if (nodes.isEmpty()) return
        if ((prefs.isAutoServerMode && prefs.isEconomyMode) ||
            com.asanvpn.app.service.aether.AetherManager.isAetherRemark(currentServerRemark)
        ) {
            return
        }
        if (connectionState == ConnectionState.CONNECTING ||
            (!prefs.isAutoServerMode && connectionState != ConnectionState.DISCONNECTED)
        ) {
            android.util.Log.d("MainActivity", "Skipping foreground option check while connecting or in active manual mode")
            return
        }
        if (speedBenchmarkJob?.isActive == true) {
            android.util.Log.d("MainActivity", "Skipping foreground option check while startup speed benchmark is active")
            return
        }
        val nowMs = System.currentTimeMillis()
        if (!force && connectionState == ConnectionState.CONNECTED && (nowMs - lastForegroundOptionCheckAtMs) < 60_000L) {
            android.util.Log.d("MainActivity", "Skipping redundant connected foreground option check (cooldown active)")
            return
        }
        lastForegroundOptionCheckAtMs = nowMs

        foregroundOptionChecksJob?.cancel()
        foregroundOptionChecksJob = lifecycleScope.launch(Dispatchers.IO) {
            val gemOn = shouldFilterPrimaryNodesForGemini()
            val voiceOn = prefs.isVoiceCallOptimizationEnabled
            val hasSpecialFilter = gemOn || voiceOn

            val activeRemark = currentServerRemark
            val activeNode = nodes.firstOrNull {
                it.remark.trim().equals(activeRemark.trim(), ignoreCase = true) ||
                (activeRemark.isNotBlank() && (it.remark.contains(activeRemark) || activeRemark.contains(it.remark)))
            } ?: nodes.firstOrNull()
            val activeIsGoGuard = activeNode != null && com.asanvpn.app.util.PriorityManager.isGoGuardNode(activeNode)
            val isNormalAccount = com.asanvpn.app.util.PriorityManager.isNormalTier(prefs.subscriptionTier)
            val guardNodes = if (isTvMode() || prefs.isUnlimitedTier) emptyList() else repository.getCachedGeminiGuardNodes()
            val enforceGemGoGuard = shouldEnforceGeminiOnGoGuard()

            val sortedTiers = nodes.mapNotNull { it.panelPriority }.distinct().sorted()
            val topTier = com.asanvpn.app.util.PriorityManager.resolveActivePriorityTier(
                nodes = nodes,
                subscriptionTier = prefs.subscriptionTier,
                allowNormalGoGuardFallback = activeIsGoGuard
            )
            val candidateTier = nodes.filter { (it.panelPriority ?: 1) == topTier }
                .let { if (isNormalAccount && !activeIsGoGuard) it.filterNot { n -> com.asanvpn.app.util.PriorityManager.isGoGuardNode(n) } else it }
                .ifEmpty { com.asanvpn.app.util.PriorityManager.filterUiVisibleNodes(nodes, prefs.subscriptionTier).ifEmpty { nodes } }
            val orderedTier = candidateTier.sortedWith(
                compareByDescending<com.asanvpn.app.data.models.VpnNode> {
                    if (hasSpecialFilter) PingTester.getSpecialModeCompatibilityRank(it, gemOn, voiceOn) else 0
                }.thenBy { if (it.latencyMs > 0) it.latencyMs else 9999L }
            )
            val candidateCap = if (hasSpecialFilter) 10 else 5
            val candidatesToTest = orderedTier.take(candidateCap)

            // 1. If Gemini Optimization is ON: pre-filter candidate nodes
            if (gemOn) {
                for (node in candidatesToTest) {
                    if (!isActive) return@launch
                    val gDelay = PingTester.measureGeminiDelay(node, 3500L)
                    if (gDelay <= 0) {
                        if (PingTester.isGeminiRestrictedNode(node)) {
                            com.asanvpn.app.data.NodeMetricsCache.saveGeminiCompatibility(node, false, -1L)
                            AppLogger.logUser("⚠️ سرور [${node.remark}] در لیست محدودیت منطقه‌ای Gemini است")
                        } else {
                            AppLogger.logUser("⚠️ بررسی اولیه دسترسی [${node.remark}] برای Gemini پاسخ نداد")
                        }
                    }
                }
            }

            // 2. Measure throughput for candidate nodes so speed badges are captured
            val evalActiveNode = activeNode ?: candidatesToTest.firstOrNull() ?: nodes.firstOrNull()

            if (evalActiveNode != null) {
                val fasterNode = PingTester.benchmarkCandidateThroughput(
                    candidates = candidatesToTest,
                    activeNode = evalActiveNode,
                    isGeminiOptimizationEnabled = gemOn,
                    isVoiceCallOptimizationEnabled = voiceOn,
                    forceRefresh = false,
                    targetPayloadMB = prefs.speedTestPayloadMB,
                    limit = candidateCap,
                    onNodeSpeedTested = { testedNode, speed ->
                        lifecycleScope.launch(Dispatchers.Main) {
                            val isActiveNode = (testedNode.remark.trim().equals(currentServerRemark.trim(), ignoreCase = true)) ||
                                    (currentServerRemark.isNotBlank() && (testedNode.remark.contains(currentServerRemark) || currentServerRemark.contains(testedNode.remark))) ||
                                    (testedNode.server == evalActiveNode.server && testedNode.port == evalActiveNode.port)
                            if (isActiveNode) {
                                currentServerSpeedState = speed
                            }
                            availableNodesState = availableNodesState.map { n ->
                                val match = n.remark.trim().equals(testedNode.remark.trim(), ignoreCase = true) ||
                                        (n.server == testedNode.server && n.port == testedNode.port)
                                if (match) n.copy(downloadSpeedMBs = speed) else n
                            }
                        }
                    }
                )

                if (isNormalAccount && prefs.isAutoServerMode) {
                    val evalTarget = fasterNode ?: evalActiveNode
                    val evalSpeed = evalTarget.downloadSpeedMBs ?: com.asanvpn.app.data.NodeMetricsCache.getSpeed(evalTarget)
                    val shouldCheckNormalFallback = activeIsGoGuard ||
                        (com.asanvpn.app.util.PriorityManager.is3xuiNode(evalTarget) &&
                            (evalSpeed == null || !com.asanvpn.app.util.PriorityManager.is3xuiNodeHealthyForNormal(evalTarget, evalSpeed)))
                    if (shouldCheckNormalFallback) {
                        val fallbackEval = PingTester.evaluateNormal3xuiHealthAndFallback(
                            context = applicationContext,
                            allNodes = nodes,
                            activeNode = evalActiveNode,
                            isGeminiOptimizationEnabled = gemOn,
                            enforceGeminiOnGoGuard = enforceGemGoGuard,
                            isVoiceCallOptimizationEnabled = voiceOn,
                            preferredGuardNodes = guardNodes,
                            forceFreshProbe = false
                        )
                        val switchTarget = fallbackEval.targetNode
                        if (fallbackEval.decision != PingTester.NormalFallbackDecision.STAY_ON_CURRENT &&
                            switchTarget != null && isActive && connectionState == ConnectionState.CONNECTED && prefs.isAutoServerMode
                        ) {
                            withContext(Dispatchers.Main) {
                                prefs.selectedServerRemark = switchTarget.remark
                                currentServerRemark = switchTarget.remark
                                if (switchTarget.latencyMs > 0) {
                                    prefs.selectedServerPing = switchTarget.latencyMs
                                    currentServerPing = switchTarget.latencyMs
                                }
                                currentServerSpeedState = switchTarget.downloadSpeedMBs ?: com.asanvpn.app.data.NodeMetricsCache.getSpeed(switchTarget)
                                val newConfig = buildV2RayConfig(switchTarget)
                                prefs.activeV2RayConfig = newConfig
                                switchVpnConfigInternal(newConfig)
                                Toast.makeText(this@MainActivity, "سوییچ خودکار به سرور بهتر: [${switchTarget.remark}]", Toast.LENGTH_SHORT).show()
                            }
                            return@launch
                        }
                    }
                }

                // Health check on top tier nodes for non-normal tiers
                val allTopUnhealthy = !isNormalAccount && candidatesToTest.isNotEmpty() && candidatesToTest.all { n ->
                    val speed = n.downloadSpeedMBs ?: com.asanvpn.app.data.NodeMetricsCache.getSpeed(n) ?: 0.0
                    val lat = if (n.latencyMs > 0) n.latencyMs else 9999L
                    lat >= 2000L || speed < 0.5
                }

                val nextTier = sortedTiers.firstOrNull { it > topTier }
                val activeCompatRank = if (hasSpecialFilter) {
                    PingTester.getSpecialModeCompatibilityRank(evalActiveNode, gemOn, voiceOn)
                } else 0

                if (allTopUnhealthy && nextTier != null) {
                    AppLogger.logUser("⚠️ سرورهای اولویت $topTier دارای تأخیر بالا (>2000ms) یا سرعت پایین (<0.5 MB/s) هستند؛ در حال بررسی اولویت $nextTier...")
                    val nextTierNodes = nodes.filter { (it.panelPriority ?: 1) == nextTier }
                    if (nextTierNodes.isNotEmpty()) {
                        val prioritizedNext = nextTierNodes.sortedWith(
                            compareByDescending<com.asanvpn.app.data.models.VpnNode> {
                                if (hasSpecialFilter) PingTester.getSpecialModeCompatibilityRank(it, gemOn, voiceOn) else 0
                            }.thenBy { if (it.latencyMs > 0) it.latencyMs else 9999L }
                        )
                        for (n2 in prioritizedNext.take(candidateCap)) {
                            if (n2.latencyMs <= 0) {
                                val d = PingTester.measureRealDelay(n2, 3500L)
                                n2.latencyMs = d
                            }
                        }
                        val topNextTier = prioritizedNext.take(candidateCap)
                        val fasterNext = PingTester.benchmarkCandidateThroughput(
                            candidates = topNextTier,
                            activeNode = evalActiveNode,
                            isGeminiOptimizationEnabled = gemOn,
                            isVoiceCallOptimizationEnabled = voiceOn,
                            forceRefresh = false,
                            targetPayloadMB = prefs.speedTestPayloadMB,
                            limit = candidateCap,
                            onNodeSpeedTested = { testedNode, speed ->
                                lifecycleScope.launch(Dispatchers.Main) {
                                    val isActiveNode = (testedNode.remark.trim().equals(currentServerRemark.trim(), ignoreCase = true)) ||
                                            (currentServerRemark.isNotBlank() && (testedNode.remark.contains(currentServerRemark) || currentServerRemark.contains(testedNode.remark))) ||
                                            (testedNode.server == evalActiveNode.server && testedNode.port == evalActiveNode.port)
                                    if (isActiveNode) {
                                        currentServerSpeedState = speed
                                    }
                                    availableNodesState = availableNodesState.map { n ->
                                        val match = n.remark.trim().equals(testedNode.remark.trim(), ignoreCase = true) ||
                                                (n.server == testedNode.server && n.port == testedNode.port)
                                        if (match) n.copy(downloadSpeedMBs = speed) else n
                                    }
                                }
                            }
                        )
                        val nextCompatRank = if (fasterNext != null && hasSpecialFilter) {
                            PingTester.getSpecialModeCompatibilityRank(fasterNext, gemOn, voiceOn)
                        } else 0
                        if (prefs.isSpeedOptimizationEnabled && prefs.isAutoServerMode && fasterNext != null && nextCompatRank >= activeCompatRank && isActive && connectionState == ConnectionState.CONNECTED) {
                            withContext(Dispatchers.Main) {
                                AppLogger.logUser("🚀 سوییچ خودکار به سرور اولویت $nextTier با عملکرد بهتر: [${fasterNext.remark}]")
                                prefs.selectedServerRemark = fasterNext.remark
                                currentServerRemark = fasterNext.remark
                                if (fasterNext.latencyMs > 0) {
                                    prefs.selectedServerPing = fasterNext.latencyMs
                                    currentServerPing = fasterNext.latencyMs
                                }
                                currentServerSpeedState = fasterNext.downloadSpeedMBs ?: com.asanvpn.app.data.NodeMetricsCache.getSpeed(fasterNext)
                                val newConfig = buildV2RayConfig(fasterNext)
                                prefs.activeV2RayConfig = newConfig
                                switchVpnConfigInternal(newConfig)
                                Toast.makeText(this@MainActivity, "سوییچ خودکار به سرور اولویت $nextTier: [${fasterNext.remark}]", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                } else if (prefs.isSpeedOptimizationEnabled && prefs.isAutoServerMode && fasterNode != null &&
                    !(isNormalAccount && com.asanvpn.app.util.PriorityManager.isGoGuardNode(fasterNode)) &&
                    isActive && connectionState == ConnectionState.CONNECTED
                ) {
                    withContext(Dispatchers.Main) {
                        prefs.selectedServerRemark = fasterNode.remark
                        currentServerRemark = fasterNode.remark
                        if (fasterNode.latencyMs > 0) {
                            prefs.selectedServerPing = fasterNode.latencyMs
                            currentServerPing = fasterNode.latencyMs
                        }
                        currentServerSpeedState = fasterNode.downloadSpeedMBs ?: com.asanvpn.app.data.NodeMetricsCache.getSpeed(fasterNode)
                        val newConfig = buildV2RayConfig(fasterNode)
                        prefs.activeV2RayConfig = newConfig
                        switchVpnConfigInternal(newConfig)
                        Toast.makeText(this@MainActivity, "تعویض خودکار به سرور پرسرعت‌تر: [${fasterNode.remark}]", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    @Volatile private var isPrioritySwitching = false

    private fun checkAndApplyPanelPriorityChange(nodes: List<com.asanvpn.app.data.models.VpnNode>) {
        if (!prefs.isAutoServerMode || isPrioritySwitching) return
        if (prefs.isEconomyMode || com.asanvpn.app.service.aether.AetherManager.isAetherRemark(currentServerRemark)) return

        val currentRemark = (prefs.selectedServerRemark ?: "").trim()
        val currentNode = nodes.firstOrNull { it.remark.trim().equals(currentRemark, ignoreCase = true) }
        val currentTier = currentNode?.panelPriority ?: 99
        val isNormalAccount = com.asanvpn.app.util.PriorityManager.isNormalTier(prefs.subscriptionTier)
        val currentIsGoGuard = currentNode != null && com.asanvpn.app.util.PriorityManager.isGoGuardNode(currentNode)

        val topPriority = nodes.mapNotNull { it.panelPriority }.minOrNull() ?: 1
        if (topPriority < currentTier) {
            isPrioritySwitching = true
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val guardNodes = if (isTvMode() || prefs.isUnlimitedTier) emptyList() else repository.getCachedGeminiGuardNodes()
                    if (isNormalAccount && currentIsGoGuard) {
                        val activeGuardNode = currentNode!!
                        val eval = PingTester.evaluateNormal3xuiHealthAndFallback(
                            context = applicationContext,
                            allNodes = nodes,
                            activeNode = activeGuardNode,
                            isGeminiOptimizationEnabled = shouldFilterPrimaryNodesForGemini(),
                            enforceGeminiOnGoGuard = shouldEnforceGeminiOnGoGuard(),
                            isVoiceCallOptimizationEnabled = prefs.isVoiceCallOptimizationEnabled,
                            preferredGuardNodes = guardNodes,
                            forceFreshProbe = true
                        )
                        val restored = eval.targetNode
                        if ((eval.decision == PingTester.NormalFallbackDecision.SWITCH_TO_HIGHER_NON_XUI ||
                                eval.decision == PingTester.NormalFallbackDecision.SWITCH_TO_HEALTHY_XUI) &&
                            restored != null && connectionState == ConnectionState.CONNECTED && AsanVpnService.isRunning
                        ) {
                            withContext(Dispatchers.Main) {
                                prefs.selectedServerRemark = restored.remark
                                currentServerRemark = restored.remark
                                prefs.selectedServerPing = restored.latencyMs
                                currentServerPing = restored.latencyMs
                                currentServerSpeedState = restored.downloadSpeedMBs ?: com.asanvpn.app.data.NodeMetricsCache.getSpeed(restored)
                                val newConfig = buildV2RayConfig(restored)
                                prefs.activeV2RayConfig = newConfig
                                switchVpnConfigInternal(newConfig)
                                Toast.makeText(this@MainActivity, "بازگشت خودکار به پنل با اولویت بالاتر: [${restored.remark}]", Toast.LENGTH_SHORT).show()
                            }
                        }
                        return@launch
                    }

                    val candidateNodes = nodes.filter { (it.panelPriority ?: 1) == topPriority }
                    val targetPanelName = candidateNodes.firstOrNull()?.panelName ?: "پنل با اولویت $topPriority"

                    AppLogger.logUser("📡 اولویت پنل‌ها در داشبورد تغییر یافت؛ بررسی سرورهای $targetPanelName...")
                    AppLogger.logAdmin("Live priority shift detected: Top priority is now $topPriority ($targetPanelName), current active priority is $currentTier")

                    val replacementNode = PingTester.findNextWorkingNodeCascade(
                        allNodes = candidateNodes,
                        currentNodeRemark = currentRemark,
                        isGeminiOptimizationEnabled = shouldFilterPrimaryNodesForGemini(),
                        isVoiceCallOptimizationEnabled = prefs.isVoiceCallOptimizationEnabled,
                        onStatusLog = { msg -> AppLogger.logUser(msg) },
                        subscriptionTier = prefs.subscriptionTier,
                        isManualMode = false,
                        enforceGeminiOnGoGuard = shouldEnforceGeminiOnGoGuard(),
                        preferredGuardNodes = guardNodes
                    )

                    if (replacementNode != null && connectionState == ConnectionState.CONNECTED && AsanVpnService.isRunning) {
                        withContext(Dispatchers.Main) {
                            AppLogger.logUser("🔄 اتصال با موفقیت به $targetPanelName - سرور [${replacementNode.remark}] منتقل شد (تاخیر: ${replacementNode.latencyMs}ms)")
                            AppLogger.logAdmin("Live priority migration SUCCESS: Switched to [${replacementNode.remark}] in panel [$targetPanelName]")

                            prefs.selectedServerRemark = replacementNode.remark
                            currentServerRemark = replacementNode.remark
                            prefs.selectedServerPing = replacementNode.latencyMs
                            currentServerPing = replacementNode.latencyMs

                            val newConfig = buildV2RayConfig(replacementNode)
                            prefs.activeV2RayConfig = newConfig
                            switchVpnConfigInternal(newConfig)
                            Toast.makeText(this@MainActivity, "اتصال به پنل با اولویت بالاتر سوییچ شد: [${replacementNode.remark}]", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        AppLogger.logUser("⚠️ سرورهای $targetPanelName در حال حاضر پاسخ ندادند؛ حفظ اتصال پایدار روی سرور فعلی [${currentRemark}]")
                        AppLogger.logAdmin("Live priority migration: Candidate nodes in top priority panel $targetPanelName did not respond; maintaining active connection")
                    }
                } finally {
                    isPrioritySwitching = false
                }
            }
        }
    }

    private fun verifyPinAndSetup(pin: String) {
        isPinLoading = true
        pinError = null

        lifecycleScope.launch {
            val result = repository.syncWithWorker(pin)
            isPinLoading = false

            result.onSuccess { response ->
                response.userInfo?.let { info ->
                    val name = info.name ?: "کاربر گرامی"
                    val days = info.daysLeft ?: -1
                    prefs.userName = name
                    prefs.daysLeft = days
                    currentUserName = name
                    currentDaysLeft = days
                    if (info.trafficTotalBytes != null) {
                        prefs.trafficTotalBytes = info.trafficTotalBytes
                        currentTrafficTotal = info.trafficTotalBytes
                    }
                    if (info.trafficRemainingBytes != null) {
                        val rem = if (info.trafficTotalBytes != null && info.trafficTotalBytes <= 0L) -1L else info.trafficRemainingBytes
                        prefs.trafficRemainingBytes = rem
                        currentTrafficRemaining = rem
                    }
                    val rawTier = info.subscriptionTier?.trim()?.lowercase()
                    val resolvedTier = when (rawTier) {
                        "vip" -> "vip"
                        "unlimited" -> "unlimited"
                        else -> "normal"
                    }
                    prefs.subscriptionTier = resolvedTier
                    currentSubscriptionTier = resolvedTier
                }
                val nodes = response.nodes
                if (!nodes.isNullOrEmpty()) {
                    availableNodesState = nodes.map { node ->
                        val speed = com.asanvpn.app.data.NodeMetricsCache.getSpeed(node)
                        val lat = com.asanvpn.app.data.NodeMetricsCache.getLatency(node)
                        var updated = node
                        if (speed != null && speed > 0.0) updated = updated.copy(downloadSpeedMBs = speed)
                        if (lat != null && lat > 0L && updated.latencyMs <= 0L) updated = updated.copy(latencyMs = lat)
                        updated
                    }
                    val tierPool = com.asanvpn.app.util.PriorityManager.filterManualSelectableNodes(availableNodesState, currentSubscriptionTier)
                        .ifEmpty { com.asanvpn.app.util.PriorityManager.filterUiVisibleNodes(availableNodesState, currentSubscriptionTier) }
                        .ifEmpty { availableNodesState }
                    val initialNode = tierPool.firstOrNull { it.remark.contains("DE") || it.remark.contains("FR") } ?: tierPool[0]
                    currentServerSpeedState = initialNode.downloadSpeedMBs ?: com.asanvpn.app.data.NodeMetricsCache.getSpeed(initialNode)
                    prefs.selectedServerRemark = initialNode.remark
                    currentServerRemark = initialNode.remark
                    val initialPing = when {
                        initialNode.latencyMs != 0L -> initialNode.latencyMs
                        else -> com.asanvpn.app.data.NodeMetricsCache.getLatency(initialNode) ?: 0L
                    }
                    prefs.selectedServerPing = initialPing
                    currentServerPing = initialPing

                    val configJson = buildV2RayConfig(initialNode)
                    prefs.activeV2RayConfig = configJson
                    refreshTopNodesPing(nodes)
                }
                isPinSuccess = true
                prefs.failedPinAttempts = 0
                prefs.lockoutUntil = 0L
                isExpired = false
                kotlinx.coroutines.delay(1000)
                prefs.savedPin = pin
                currentPinState = pin
                isPinSuccess = false
            }.onFailure { error ->
                isPinSuccess = false
                val msg = error.message ?: "کد وارد شده صحیح نمی‌باشد"
                if (error is com.asanvpn.app.data.AuthRevokedException &&
                    (error.status == "traffic_exhausted" || error.status == "expired")
                ) {
                    expiredReasonState = error.status
                    isExpired = true
                    return@launch
                }
                if (msg.contains("اشتراک شما به پایان رسیده") || msg.contains("expired")) {
                    expiredReasonState = if (msg.contains("حجم")) "traffic_exhausted" else "expired"
                    isExpired = true
                    return@launch
                }
                // Only count as failed PIN attempt if backend explicitly returned status "invalid_pin"
                if (error is com.asanvpn.app.data.AuthRevokedException && error.status == "invalid_pin") {
                    prefs.failedPinAttempts += 1
                    if (prefs.failedPinAttempts >= 3 && prefs.lockoutUntil <= System.currentTimeMillis()) {
                        prefs.lockoutUntil = System.currentTimeMillis() + (30 * 60 * 1000L)
                    }
                }
                pinError = msg
            }
        }
    }

    private fun handleToggleConnect() {
        if (connectionState == ConnectionState.CONNECTED ||
            connectionState == ConnectionState.CONNECTING ||
            connectionState == ConnectionState.RECOVERING
        ) {
            val wasConnecting = connectionState != ConnectionState.CONNECTED
            AppLogger.logUser(if (wasConnecting) "⏹️ برقراری ارتباط توسط کاربر لغو شد" else "🛑 وی‌پی‌ان خاموش شد")
            AppLogger.logAdmin("User toggled off VPN (state=$connectionState)")
            disconnectVpnService()
        } else {
            val pin = prefs.savedPin ?: run {
                connectionState = ConnectionState.DISCONNECTED
                return
            }
            connectionState = ConnectionState.CONNECTING

            AppLogger.logUser("🔄 درخواست برقراری ارتباط...")
            val maskedPin = if (pin.length > 2) "***${pin.takeLast(2)}" else "***"
            AppLogger.logAdmin("Toggle connect initiated for PIN: $maskedPin")

            // Cancel any ongoing multi-node latency or 1MB benchmark downloads so the active tunnel and Psiphon
            // never contend with background ephemeral Xray probes during handshake.
            cancelBackgroundProbesForTunnelStability()
            quickAutoEvalJob?.cancel()
            quickAutoEvalJob = null
            speedBenchmarkJob?.cancel()
            speedBenchmarkJob = null
            connectJob?.cancel()
            connectJob = lifecycleScope.launch {
                val result = repository.syncWithWorker(pin)
                if (!isActive || connectionState != ConnectionState.CONNECTING) return@launch

                result.onSuccess { response ->
                    if (!isActive || connectionState != ConnectionState.CONNECTING) return@launch
                    response.userInfo?.let { info ->
                        info.name?.let { prefs.userName = it; currentUserName = it }
                        info.daysLeft?.let { prefs.daysLeft = it; currentDaysLeft = it }
                        info.trafficTotalBytes?.let {
                            prefs.trafficTotalBytes = it
                            currentTrafficTotal = it
                        }
                        info.trafficRemainingBytes?.let {
                            val rem = if (prefs.trafficTotalBytes <= 0L) -1L else it
                            prefs.trafficRemainingBytes = rem
                            currentTrafficRemaining = rem
                        }
                        val rawTier = info.subscriptionTier?.trim()?.lowercase()
                        val resolvedTier = when (rawTier) {
                            "vip" -> "vip"
                            "unlimited" -> "unlimited"
                            else -> "normal"
                        }
                        prefs.subscriptionTier = resolvedTier
                        currentSubscriptionTier = resolvedTier
                        info.isAdmin?.let { prefs.isAdmin = it }
                    }

                    val nodes = response.nodes
                    if (nodes.isNullOrEmpty()) {
                        connectionState = ConnectionState.DISCONNECTED
                        startForegroundLatencyLoop()
                        Toast.makeText(this@MainActivity, "سرور فعالی یافت نشد", Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    availableNodesState = nodes.map { node ->
                        val speed = com.asanvpn.app.data.NodeMetricsCache.getSpeed(node)
                        val lat = com.asanvpn.app.data.NodeMetricsCache.getLatency(node)
                        var updated = node
                        if (speed != null && speed > 0.0) updated = updated.copy(downloadSpeedMBs = speed)
                        if (lat != null && lat > 0L && updated.latencyMs <= 0L) updated = updated.copy(latencyMs = lat)
                        updated
                    }

                    // If manual mode is selected, connect directly to user's chosen server (including manual serverless)
                    if (!prefs.isAutoServerMode) {
                        val isAetherSelected = com.asanvpn.app.service.aether.AetherManager.isAetherRemark(prefs.selectedServerRemark) &&
                            com.asanvpn.app.service.aether.AetherManager.isBinaryAvailable(this@MainActivity)
                        val manualSelectable = com.asanvpn.app.util.PriorityManager.filterManualSelectableNodes(nodes, prefs.subscriptionTier)
                        val candidatePool = if (com.asanvpn.app.util.PriorityManager.isNormalTier(prefs.subscriptionTier)) {
                            manualSelectable.ifEmpty { com.asanvpn.app.util.PriorityManager.filterUiVisibleNodes(nodes, prefs.subscriptionTier) }
                        } else {
                            manualSelectable.ifEmpty { nodes }
                        }
                        if (candidatePool.isEmpty() && !isAetherSelected) {
                            connectionState = ConnectionState.DISCONNECTED
                            startForegroundLatencyLoop()
                            Toast.makeText(this@MainActivity, "برای اتصال، حالت انتخاب خودکار سرور را روشن نمایید.", Toast.LENGTH_LONG).show()
                            return@launch
                        }
                        var manualNode = if (isAetherSelected) {
                            com.asanvpn.app.service.aether.AetherManager.createFreeAetherNode()
                        } else {
                            candidatePool.firstOrNull { it.remark.trim().equals(prefs.selectedServerRemark?.trim(), ignoreCase = true) }
                                ?: candidatePool.firstOrNull()
                                ?: candidatePool[0]
                        }

                        prefs.selectedServerRemark = manualNode.remark
                        currentServerRemark = manualNode.remark

                        AppLogger.logUser("🚀 در حال اتصال به سرور انتخابی [${manualNode.remark}] (حالت دستی)...")
                        val warns = mutableListOf<String>()
                        if (prefs.isVoiceCallOptimizationEnabled && PingTester.isVoiceCallRestrictedNode(manualNode)) {
                            warns.add("تماس صوتی/UDP")
                        }
                        if (shouldFilterPrimaryNodesForGemini() && PingTester.isGeminiRestrictedNode(manualNode)) {
                            warns.add("Gemini AI")
                        }
                        if (warns.isNotEmpty()) {
                            Toast.makeText(
                                this@MainActivity,
                                "⚠️ هشدار: سرور انتخابی با ${warns.joinToString(" و ")} سازگار نیست.",
                                Toast.LENGTH_LONG
                            ).show()
                        }

                        val cachedPing = com.asanvpn.app.data.NodeMetricsCache.getLatency(manualNode)
                        val ping = when {
                            manualNode.latencyMs != 0L -> manualNode.latencyMs
                            cachedPing != null -> cachedPing
                            else -> 0L
                        }
                        prefs.selectedServerPing = ping
                        currentServerPing = ping

                        val configJson = buildV2RayConfig(manualNode)
                        prefs.activeV2RayConfig = configJson

                        val intent = VpnService.prepare(this@MainActivity)
                        if (intent != null) {
                            vpnPermissionLauncher.launch(intent)
                        } else {
                            launchVpnTunnel(configJson)
                            AppLogger.logUser("✅ اتصال به سرور انتخابی [${manualNode.remark}] برقرار شد")
                        }
                        return@launch
                    }

                    // Auto + Eco Mode: prioritize `serverless` first; AsanVpnService falls back seamlessly to panel node if unreachable
                    if (prefs.isAutoServerMode && prefs.isEconomyMode &&
                        com.asanvpn.app.service.aether.AetherManager.isBinaryAvailable(this@MainActivity)
                    ) {
                        val serverlessNode = com.asanvpn.app.service.aether.AetherManager.createFreeAetherNode()
                        prefs.selectedServerRemark = serverlessNode.remark
                        currentServerRemark = serverlessNode.remark
                        currentServerPing = com.asanvpn.app.data.NodeMetricsCache.getLatency(serverlessNode) ?: 0L
                        prefs.selectedServerPing = currentServerPing
                        val ecoConfig = buildV2RayConfig(serverlessNode)
                        prefs.activeV2RayConfig = ecoConfig
                        AppLogger.logUser("⚡ حالت اقتصادی (eco): اولویت اتصال با سرور رایگان serverless...")
                        val intent = VpnService.prepare(this@MainActivity)
                        if (intent != null) {
                            vpnPermissionLauncher.launch(intent)
                        } else {
                            launchVpnTunnel(ecoConfig)
                        }
                        return@launch
                    }

                    // Fast Connect & Background Optimization
                    optimizationJob?.cancel()
                    optimizationJob = launch {
                        var initialConnectedNode: com.asanvpn.app.data.models.VpnNode? = null

                        val guardNodes = if (isTvMode() || prefs.isUnlimitedTier) emptyList() else repository.getCachedGeminiGuardNodes()
                        PingTester.connectFastAndOptimize(
                            context = this@MainActivity,
                            nodes = nodes,
                            isGeminiOptimizationEnabled = if (prefs.isAutoServerMode) shouldFilterPrimaryNodesForGemini() else false,
                            isVoiceCallOptimizationEnabled = if (prefs.isAutoServerMode) prefs.isVoiceCallOptimizationEnabled else false,
                            subscriptionTier = prefs.subscriptionTier,
                            enforceGeminiOnGoGuard = shouldEnforceGeminiOnGoGuard(),
                            preferredGuardNodes = guardNodes,
                            onFirstOkNode = { firstNode ->
                                if (!this@launch.isActive) return@connectFastAndOptimize
                                withContext(Dispatchers.Main) {
                                    if (connectionState != ConnectionState.CONNECTING) return@withContext
                                    initialConnectedNode = firstNode
                                    prefs.selectedServerRemark = firstNode.remark
                                    currentServerRemark = firstNode.remark
                                    val ping = if (firstNode.latencyMs > 0) firstNode.latencyMs else 140L
                                    prefs.selectedServerPing = ping
                                    currentServerPing = ping

                                    // Build V2Ray/Xray config for the first OK node
                                    val configJson = buildV2RayConfig(firstNode)
                                    prefs.activeV2RayConfig = configJson

                                    val intent = VpnService.prepare(this@MainActivity)
                                    if (intent != null) {
                                        vpnPermissionLauncher.launch(intent)
                                    } else {
                                        launchVpnTunnel(configJson)
                                    }
                                }
                            },
                            onFastestNodeFound = { fastestNode ->
                                if (!this@launch.isActive) return@connectFastAndOptimize
                                if (!prefs.isAutoServerMode) return@connectFastAndOptimize
                                withContext(Dispatchers.Main) {
                                    if (connectionState == ConnectionState.DISCONNECTED) return@withContext
                                    val first = initialConnectedNode
                                    val newConfigJson = buildV2RayConfig(fastestNode)
                                    val serverChanged = first == null || !first.remark.equals(fastestNode.remark, ignoreCase = true)
                                    prefs.selectedServerRemark = fastestNode.remark
                                    currentServerRemark = fastestNode.remark
                                    if (fastestNode.latencyMs > 0) {
                                        prefs.selectedServerPing = fastestNode.latencyMs
                                        currentServerPing = fastestNode.latencyMs
                                    }
                                    prefs.activeV2RayConfig = newConfigJson

                                    if (connectionState == ConnectionState.CONNECTED && serverChanged && fastestNode.latencyMs > 0) {
                                        android.util.Log.i("MainActivity", ">> Optimizing: switching from [${first?.remark}] (${first?.latencyMs}ms) to fastest [${fastestNode.remark}] (${fastestNode.latencyMs}ms)")
                                        switchVpnConfigInternal(newConfigJson)
                                    } else if (connectionState == ConnectionState.CONNECTING && serverChanged) {
                                        // Wait for permission dialog / service startup to reach CONNECTED, then ensure active service runs fastestNode
                                        lifecycleScope.launch {
                                            val reached = withTimeoutOrNull(12_000L) {
                                                AsanVpnService.tunnelStatusState.first { it == ConnectionState.CONNECTED }
                                            }
                                            if (reached != null &&
                                                this@MainActivity.connectionState == ConnectionState.CONNECTED &&
                                                prefs.isAutoServerMode &&
                                                prefs.selectedServerRemark.equals(fastestNode.remark, ignoreCase = true)
                                            ) {
                                                switchVpnConfigInternal(newConfigJson)
                                            }
                                        }
                                    }
                                }
                            },
                            onNodePinged = { pingedNode, delay ->
                                com.asanvpn.app.data.NodeMetricsCache.saveLatency(pingedNode, delay)
                                withContext(Dispatchers.Main) {
                                    applyNodeLatencyUpdate(pingedNode, delay)
                                }
                            }
                        )

                        val reachedConnected = if (initialConnectedNode != null) {
                            withTimeoutOrNull(8000L) {
                                AsanVpnService.tunnelStatusState.first {
                                    it == ConnectionState.CONNECTED || it == ConnectionState.RECOVERING
                                }
                            }
                        } else {
                            null
                        }
                        repository.uploadTelemetryFireAndForget(
                            if (initialConnectedNode == null) "connect_all_failed" else "connect_sample"
                        )
                        if (reachedConnected != null) {
                            withContext(Dispatchers.Main) {
                                if (connectionState == ConnectionState.CONNECTING) {
                                    connectionState = reachedConnected
                                }
                            }
                        }

                        // Background Download Speed Benchmark on active node & candidates
                        if (connectionState == ConnectionState.CONNECTED) {
                            foregroundOptionChecksJob?.cancel()
                            foregroundOptionChecksJob = null
                            lastForegroundOptionCheckAtMs = System.currentTimeMillis()
                            speedBenchmarkJob?.cancel()
                            speedBenchmarkJob = launch {
                                // Start Phase-2 background real-delay expansion 3s post-connect
                                kotlinx.coroutines.delay(3000L)
                                var waitedMs = 0L
                                while (isActive && com.asanvpn.app.service.AsanVpnService.isVerifyingSpecialModes && waitedMs < 12_000L) {
                                    kotlinx.coroutines.delay(500L)
                                    waitedMs += 500L
                                }
                                if (!isActive || connectionState != ConnectionState.CONNECTED) return@launch
                                val liveRemark = (currentServerRemark.ifBlank { prefs.selectedServerRemark }).trim()
                                val mergedNodes = if (availableNodesState.isNotEmpty()) availableNodesState else nodes
                                val activeNode = mergedNodes.firstOrNull {
                                    liveRemark.isNotBlank() && it.remark.trim().equals(liveRemark, ignoreCase = true)
                                } ?: initialConnectedNode ?: return@launch
                                val activeTier = activeNode.panelPriority ?: 1
                                val gemOn = shouldFilterPrimaryNodesForGemini()
                                val voiceOn = prefs.isVoiceCallOptimizationEnabled
                                val isNormalAcc = com.asanvpn.app.util.PriorityManager.isNormalTier(prefs.subscriptionTier)
                                val tierNodes = mergedNodes.filter { n ->
                                    (n.panelPriority ?: 1) == activeTier &&
                                        !(isNormalAcc && com.asanvpn.app.util.PriorityManager.isGoGuardNode(n))
                                }.ifEmpty { listOf(activeNode) }
                                val alreadyTestedNodes = mergedNodes.filter { it.latencyMs != 0L }

                                val fasterNode = PingTester.runPostConnectOptimizationCycle(
                                    context = applicationContext,
                                    tierNodes = tierNodes,
                                    activeNode = activeNode,
                                    alreadyTestedNodes = alreadyTestedNodes,
                                    isGeminiOptimizationEnabled = gemOn,
                                    isVoiceCallOptimizationEnabled = voiceOn,
                                    lastSwitchAtMs = lastAutoSwitchAtMs,
                                    allowSwitch = prefs.isSpeedOptimizationEnabled && prefs.isAutoServerMode,
                                    onNodePinged = { pingedNode, delay ->
                                        withContext(Dispatchers.Main) {
                                            applyNodeLatencyUpdate(pingedNode, delay)
                                        }
                                    },
                                    onNodeSpeedTested = { testedNode, speed ->
                                        lifecycleScope.launch(Dispatchers.Main) {
                                            val isActiveNode = (testedNode.remark.trim().equals(currentServerRemark.trim(), ignoreCase = true)) ||
                                                    (currentServerRemark.isNotBlank() && (testedNode.remark.contains(currentServerRemark) || currentServerRemark.contains(testedNode.remark))) ||
                                                    (testedNode.server == activeNode.server && testedNode.port == activeNode.port)
                                            if (isActiveNode) {
                                                currentServerSpeedState = speed
                                            }
                                            availableNodesState = availableNodesState.map { n ->
                                                val match = n.remark.trim().equals(testedNode.remark.trim(), ignoreCase = true) ||
                                                        (n.server == testedNode.server && n.port == testedNode.port)
                                                if (match) n.copy(downloadSpeedMBs = speed) else n
                                            }
                                        }
                                    }
                                )
                                if (prefs.isSpeedOptimizationEnabled && prefs.isAutoServerMode && fasterNode != null && isActive && connectionState == ConnectionState.CONNECTED) {
                                    val skipNormalGoGuard = isNormalAcc && com.asanvpn.app.util.PriorityManager.isGoGuardNode(fasterNode)
                                    if (!skipNormalGoGuard) {
                                        lastAutoSwitchAtMs = System.currentTimeMillis()
                                        withContext(Dispatchers.Main) {
                                            prefs.selectedServerRemark = fasterNode.remark
                                            currentServerRemark = fasterNode.remark
                                            if (fasterNode.latencyMs > 0) {
                                                prefs.selectedServerPing = fasterNode.latencyMs
                                                currentServerPing = fasterNode.latencyMs
                                            }
                                            currentServerSpeedState = fasterNode.downloadSpeedMBs ?: com.asanvpn.app.data.NodeMetricsCache.getSpeed(fasterNode)
                                            val newConfig = buildV2RayConfig(fasterNode)
                                            prefs.activeV2RayConfig = newConfig
                                            switchVpnConfigInternal(newConfig)
                                            Toast.makeText(this@MainActivity, "سوییچ خودکار به سرور بهتر: [${fasterNode.remark}]", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }
                                if (com.asanvpn.app.util.PriorityManager.isNormalTier(prefs.subscriptionTier) &&
                                    prefs.isAutoServerMode && isActive && connectionState == ConnectionState.CONNECTED
                                ) {
                                    val latestActive = availableNodesState.firstOrNull {
                                        it.remark.trim().equals(currentServerRemark.trim(), ignoreCase = true)
                                    } ?: activeNode
                                    val latestSpd = latestActive.downloadSpeedMBs ?: com.asanvpn.app.data.NodeMetricsCache.getSpeed(latestActive)
                                    if (com.asanvpn.app.util.PriorityManager.is3xuiNode(latestActive) &&
                                        (latestSpd == null || !com.asanvpn.app.util.PriorityManager.is3xuiNodeHealthyForNormal(latestActive, latestSpd))
                                    ) {
                                        val normalEval = PingTester.evaluateNormal3xuiHealthAndFallback(
                                            context = applicationContext,
                                            allNodes = nodes,
                                            activeNode = latestActive,
                                            isGeminiOptimizationEnabled = gemOn,
                                            enforceGeminiOnGoGuard = shouldEnforceGeminiOnGoGuard(),
                                            isVoiceCallOptimizationEnabled = voiceOn,
                                            preferredGuardNodes = guardNodes,
                                            forceFreshProbe = false
                                        )
                                        val fallbackWinner = normalEval.targetNode
                                        if (normalEval.decision != PingTester.NormalFallbackDecision.STAY_ON_CURRENT &&
                                            fallbackWinner != null && isActive && connectionState == ConnectionState.CONNECTED && prefs.isAutoServerMode
                                        ) {
                                            withContext(Dispatchers.Main) {
                                                prefs.selectedServerRemark = fallbackWinner.remark
                                                currentServerRemark = fallbackWinner.remark
                                                if (fallbackWinner.latencyMs > 0) {
                                                    prefs.selectedServerPing = fallbackWinner.latencyMs
                                                    currentServerPing = fallbackWinner.latencyMs
                                                }
                                                currentServerSpeedState = fallbackWinner.downloadSpeedMBs ?: com.asanvpn.app.data.NodeMetricsCache.getSpeed(fallbackWinner)
                                                val newConfig = buildV2RayConfig(fallbackWinner)
                                                prefs.activeV2RayConfig = newConfig
                                                switchVpnConfigInternal(newConfig)
                                                Toast.makeText(this@MainActivity, "سوییچ خودکار به سرور بهتر: [${fallbackWinner.remark}]", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // If waterfall evaluation finished and no node passed delay test, disconnect gracefully (NEVER leave green or orphan service!)
                        if (connectionState == ConnectionState.CONNECTING &&
                            !AsanVpnService.isRunning &&
                            AsanVpnService.tunnelStatusState.value != ConnectionState.CONNECTED
                        ) {
                            withContext(Dispatchers.Main) {
                                disconnectVpnService()
                                Toast.makeText(this@MainActivity, "هیچ سرور فعالی پاسخ نداد. لطفاً وضعیت اینترنت را بررسی فرمایید.", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }.onFailure { error ->
                    if (!isActive || connectionState != ConnectionState.CONNECTING) return@onFailure
                    if (error is com.asanvpn.app.data.AuthRevokedException) {
                        val status = error.status
                        if (status == "invalid_pin" || status == "deleted" || status == "disabled" || status == "device_locked") {
                            // Log out immediately on device_locked too, matching background AsanVpnService for better battery & system stability
                            kickoutRevokedUser(error.message)
                            return@launch
                        } else if (status == "expired" || status == "traffic_exhausted") {
                            expiredReasonState = status
                            isExpired = true
                            connectionState = ConnectionState.DISCONNECTED
                            return@launch
                        }
                    }

                    val cachedConfig = prefs.activeV2RayConfig
                    if (!cachedConfig.isNullOrBlank()) {
                        // Upstream panel temporarily unreachable due to network blocking, connect using cached working configuration!
                        val intent = VpnService.prepare(this@MainActivity)
                        if (intent != null) {
                            vpnPermissionLauncher.launch(intent)
                        } else {
                            startVpnServiceInternal(cachedConfig)
                        }
                        startTrafficMonitoring()
                        return@launch
                    }
                    connectionState = ConnectionState.DISCONNECTED
                    startForegroundLatencyLoop()
                    val msg = error.message ?: "عدم اتصال به خدمات دهنده"
                    if (msg.contains("اشتراک شما به پایان رسیده") || msg.contains("expired")) {
                        expiredReasonState = if (msg.contains("حجم")) "traffic_exhausted" else "expired"
                        isExpired = true
                    } else {
                        Toast.makeText(this@MainActivity, "عدم اتصال به خدمات دهنده", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    /**
     * Live-verifies the active connected node against enabled Voice Call (STUN UDP) and/or Gemini (HTTP+GeoIP) filters.
     * In Auto mode, switches immediately to the best compatible node if the current server fails verification.
     * In Manual mode, preserves user choice while explicitly alerting if the manual server lacks compatibility.
     */
    private suspend fun reconnectForSpecialModes(checkVoice: Boolean, checkGemini: Boolean) = withContext(Dispatchers.IO) {
        val nodes = repository.getCachedNodes()
        if (nodes.isEmpty()) return@withContext
        val currentRemark = prefs.selectedServerRemark
        val currentNode = nodes.firstOrNull { it.remark.trim().equals(currentRemark?.trim(), ignoreCase = true) }

        com.asanvpn.app.data.NodeMetricsCache.init(applicationContext)
        val failedReasons = mutableListOf<String>()

        if (currentNode != null && AsanVpnService.isRunning) {
            if (checkVoice) {
                val udpRes = PingTester.testLiveUdpConnectivity(timeoutMs = 3500L)
                com.asanvpn.app.data.NodeMetricsCache.saveVoiceCallCompatibility(currentNode, udpRes.isSuccess)
                if (!udpRes.isSuccess) {
                    failedReasons.add("تماس صوتی (UDP)")
                    AppLogger.logUser("⚠️ سرور [${currentNode.remark}] تست واقعی کلاب‌هاوس/UDP را رد نشد: ${udpRes.message}")
                } else {
                    AppLogger.logUser("✅ سرور [${currentNode.remark}] عبور واقعی UDP/STUN را تایید کرد (${udpRes.latencyMs}ms)")
                }
            }
            if (checkGemini) {
                val gemRes = PingTester.testLiveGeminiConnectivity(timeoutMs = 5500L, activeNode = currentNode)
                com.asanvpn.app.data.NodeMetricsCache.saveGeminiCompatibility(
                    currentNode,
                    gemRes.isSuccess,
                    if (gemRes.isSuccess) gemRes.latencyMs else -1L
                )
                if (!gemRes.isSuccess) {
                    failedReasons.add("Gemini AI")
                    AppLogger.logUser("⚠️ سرور [${currentNode.remark}] تست Gemini را رد نشد: ${gemRes.message}")
                } else {
                    AppLogger.logUser("✅ سرور [${currentNode.remark}] دسترسی کامل Gemini را تایید کرد (${gemRes.latencyMs}ms)")
                }
            }
        }

        if (failedReasons.isEmpty()) {
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@MainActivity,
                    "سرور فعلی [${currentRemark ?: ""}] کاملاً تایید شد ✅",
                    Toast.LENGTH_SHORT
                ).show()
            }
            return@withContext
        }

        val reasonText = failedReasons.joinToString(" و ")
        if (!prefs.isAutoServerMode) {
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@MainActivity,
                    "⚠️ سرور انتخابی فعلی با $reasonText سازگار نیست. لطفاً از لیست سرورها گزینه سازگار را انتخاب کنید یا حالت خودکار را روشن نمایید.",
                    Toast.LENGTH_LONG
                ).show()
            }
            return@withContext
        }

        val guardNodes = if (isTvMode() || prefs.isUnlimitedTier) emptyList() else repository.getCachedGeminiGuardNodes()
        val replacementNode = PingTester.findNextBestNode(
            nodes = nodes,
            currentNodeRemark = currentRemark,
            isGeminiOptimizationEnabled = checkGemini,
            isVoiceCallOptimizationEnabled = checkVoice,
            subscriptionTier = prefs.subscriptionTier,
            isManualMode = !prefs.isAutoServerMode,
            enforceGeminiOnGoGuard = shouldEnforceGeminiOnGoGuard(),
            preferredGuardNodes = guardNodes
        )
        if (replacementNode != null) {
            withContext(Dispatchers.Main) {
                prefs.selectedServerRemark = replacementNode.remark
                currentServerRemark = replacementNode.remark
                if (replacementNode.latencyMs > 0) {
                    prefs.selectedServerPing = replacementNode.latencyMs
                    currentServerPing = replacementNode.latencyMs
                }
                val newConfig = buildV2RayConfig(replacementNode)
                prefs.activeV2RayConfig = newConfig
                switchVpnConfigInternal(newConfig)
                Toast.makeText(
                    this@MainActivity,
                    "سوییچ خودکار به سرور سازگار با $reasonText: [${replacementNode.remark}]",
                    Toast.LENGTH_LONG
                ).show()
            }
        } else {
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@MainActivity,
                    "⚠️ سرور جایگزین سازگار با $reasonText در حال حاضر پاسخ نداد.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun isTvMode(): Boolean = com.asanvpn.app.ui.theme.isTvDevice(this)

    private fun shouldFilterPrimaryNodesForGemini(): Boolean {
        if (isTvMode() || prefs.isUnlimitedTier || !prefs.isGeminiOptimizationEnabled) return false
        if (repository.getCachedGeminiGuardNodes().isNotEmpty()) return false
        val psiOffloadsGemini = prefs.isPsiphonEnabled && (
            com.asanvpn.app.service.v2ray.PsiphonService.GEMINI in prefs.psiphonServices ||
            com.asanvpn.app.service.v2ray.PsiphonService.GOOGLE_ALL in prefs.psiphonServices
        )
        return !psiOffloadsGemini
    }

    private fun shouldEnforceGeminiOnGoGuard(): Boolean =
        !isTvMode() && !prefs.isUnlimitedTier && prefs.isGeminiOptimizationEnabled

    private fun buildV2RayConfig(node: com.asanvpn.app.data.models.VpnNode): String {
        val tvMode = isTvMode()
        val unlimited = prefs.isUnlimitedTier
        val psiphonActive = !tvMode && prefs.isPsiphonEnabled && !(!unlimited && prefs.isGeminiOptimizationEnabled) && prefs.psiphonServices.isNotEmpty()
        val constrainedMem = com.asanvpn.app.util.DeviceMemoryHelper.resolveProfile(this).isConstrained
        val aetherSelected = com.asanvpn.app.service.aether.AetherManager.isAetherNode(node) &&
            com.asanvpn.app.service.aether.AetherManager.isBinaryAvailable(this)
        val built = com.asanvpn.app.service.v2ray.V2RayConfigBuilder.buildConfig(
            node = node,
            safeRoutingEnabled = prefs.isFamilySafeEnabled,
            psiphonEnabled = psiphonActive,
            psiphonSocksPort = com.asanvpn.app.service.psiphon.PsiphonManager.activeSocksPort,
            psiphonServices = prefs.psiphonServices,
            guardGeminiNodes = if (tvMode || unlimited) emptyList() else repository.getCachedGeminiGuardNodes(),
            geminiGuardEnabled = !tvMode && !unlimited && prefs.isGeminiOptimizationEnabled,
            isTvMode = tvMode,
            isUnlimitedTier = unlimited,
            isConstrainedDevice = constrainedMem,
            useTlsFragment = prefs.isTlsFragmentFallbackEnabled,
            warpConfig = prefs.warpConfig,
            useWarpForGeminiFallback = !tvMode && !unlimited && prefs.isGeminiOptimizationEnabled,
            useAetherAsPrimary = aetherSelected,
            aetherSocksPort = com.asanvpn.app.service.aether.AetherManager.activeSocksPort,
            aetherPsiphonSocksPort = com.asanvpn.app.service.psiphon.PsiphonManager.activeSocksPort
        )
        return com.asanvpn.app.service.v2ray.V2RayConfigBuilder.validateConfigOrFallback(built, prefs.activeV2RayConfig)
    }

    private fun rebuildActiveConfigForCurrentNode(): String? {
        val rem = prefs.selectedServerRemark.trim()
        val activeNode = if ((com.asanvpn.app.service.aether.AetherManager.isAetherRemark(rem) || prefs.isEconomyMode) &&
            com.asanvpn.app.service.aether.AetherManager.isBinaryAvailable(this)
        ) {
            com.asanvpn.app.service.aether.AetherManager.createFreeAetherNode()
        } else {
            availableNodesState.firstOrNull {
                it.remark.trim().equals(rem, ignoreCase = true)
            } ?: availableNodesState.firstOrNull()
        }
        return activeNode?.let {
            buildV2RayConfig(it).also { cfg -> prefs.activeV2RayConfig = cfg }
        }
    }

    private fun switchVpnConfigInternal(configJson: String) {
        val intent = Intent(this, AsanVpnService::class.java).apply {
            action = AsanVpnService.ACTION_SWITCH_CONFIG
            putExtra(AsanVpnService.EXTRA_CONFIG, configJson)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (e: Exception) {
            android.util.Log.w("MainActivity", "switchVpnConfigInternal startService failed: ${e.message}")
        }
    }

    private fun startVpnServiceInternal(configJson: String? = null) {
        val config = configJson ?: prefs.activeV2RayConfig
        val intent = Intent(this, AsanVpnService::class.java).apply {
            action = AsanVpnService.ACTION_CONNECT
            if (!config.isNullOrBlank()) {
                putExtra(AsanVpnService.EXTRA_CONFIG, config)
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (e: Exception) {
            android.util.Log.e("MainActivity", "startVpnServiceInternal failed: ${e.message}")
        }
    }

    private fun disconnectVpnService() {
        connectJob?.cancel()
        connectJob = null
        optimizationJob?.cancel()
        optimizationJob = null
        speedBenchmarkJob?.cancel()
        speedBenchmarkJob = null
        quickAutoEvalJob?.cancel()
        quickAutoEvalJob = null
        foregroundOptionChecksJob?.cancel()
        foregroundOptionChecksJob = null
        cancelBackgroundProbesForTunnelStability()
        stopTrafficMonitoring()
        prefs.isConnected = false
        val intent = Intent(this, AsanVpnService::class.java).apply {
            action = AsanVpnService.ACTION_DISCONNECT
        }
        try {
            startService(intent)
        } catch (e: Exception) {
            android.util.Log.w("MainActivity", "disconnectVpnService fallback: ${e.message}")
        }
        connectionState = ConnectionState.DISCONNECTED
        if (prefs.isAutoServerMode && isAppInForeground) {
            lifecycleScope.launch {
                kotlinx.coroutines.delay(900L)
                if (connectionState == ConnectionState.DISCONNECTED && !AsanVpnService.isRunning && isAppInForeground) {
                    refreshTopNodesPing(triggerOptionChecks = false)
                }
            }
        }
        startForegroundLatencyLoop()
    }

    private fun startTrafficMonitoring() {
        if (trafficMonitorJob?.isActive == true) return
        trafficMonitorJob = lifecycleScope.launch(Dispatchers.IO) {
            val uid = android.os.Process.myUid()
            val baseUidRx = android.net.TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L)
            val baseUidTx = android.net.TrafficStats.getUidTxBytes(uid).coerceAtLeast(0L)
            var currentInitialRemaining = prefs.trafficRemainingBytes
            val totalBytes = prefs.trafficTotalBytes
            val isUnlimited = currentInitialRemaining < 0L || totalBytes <= 0L
            var baseSessionTraffic = 0L

            var lastRx = 0L
            var lastTx = 0L
            var lastTime = System.currentTimeMillis()

            while (isActive && connectionState == ConnectionState.CONNECTED) {
                kotlinx.coroutines.delay(1000L)
                val nowTime = System.currentTimeMillis()
                val timeDiffSec = ((nowTime - lastTime) / 1000.0).coerceAtLeast(0.1)

                // Query V2Ray Core internal traffic statistics (exact proxy bytes)
                val coreStats = com.asanvpn.app.service.v2ray.V2RayCoreManager.queryTrafficStats()
                val (currentRx, currentTx) = if (coreStats != null && (coreStats.downlinkBytes > 0 || coreStats.uplinkBytes > 0)) {
                    Pair(coreStats.downlinkBytes, coreStats.uplinkBytes)
                } else {
                    val uidRx = android.net.TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L)
                    val uidTx = android.net.TrafficStats.getUidTxBytes(uid).coerceAtLeast(0L)
                    Pair(
                        (uidRx - baseUidRx).coerceAtLeast(0L),
                        (uidTx - baseUidTx).coerceAtLeast(0L)
                    )
                }

                val speedRx = if (lastRx > 0) ((currentRx - lastRx) / timeDiffSec).toLong().coerceAtLeast(0L) else 0L
                val speedTx = if (lastTx > 0) ((currentTx - lastTx) / timeDiffSec).toLong().coerceAtLeast(0L) else 0L

                // Detect external quota update (e.g. user recharged on Telegram or admin panel)
                val prefRem = prefs.trafficRemainingBytes
                if (prefRem > currentInitialRemaining) {
                    currentInitialRemaining = prefRem
                    baseSessionTraffic = currentRx + currentTx
                }

                val sessionTraffic = (currentRx + currentTx) - baseSessionTraffic
                val liveRemaining = if (isUnlimited) {
                    -1L
                } else {
                    (currentInitialRemaining - sessionTraffic).coerceAtLeast(0L)
                }

                withContext(Dispatchers.Main) {
                    currentTrafficRemaining = liveRemaining
                    downloadTrafficState = formatBytes(currentRx)
                    uploadTrafficState = formatBytes(currentTx)
                    downloadSpeedState = if (speedRx > 256) "↓ ${formatSpeed(speedRx)}" else ""
                    uploadSpeedState = if (speedTx > 256) "↑ ${formatSpeed(speedTx)}" else ""
                }
                if (!BuildConfig.IS_TV_EDITION) {
                    runCatching {
                        com.asanvpn.app.widget.AsanVpnWidgetUpdater.updateTraffic(
                            this@MainActivity,
                            currentRx,
                            currentTx
                        )
                    }
                }

                lastRx = currentRx
                lastTx = currentTx
                lastTime = nowTime
            }
        }
    }

    private fun stopTrafficMonitoring() {
        trafficMonitorJob?.cancel()
        trafficMonitorJob = null
        if (currentTrafficRemaining >= 0L && prefs.trafficTotalBytes > 0L) {
            prefs.trafficRemainingBytes = currentTrafficRemaining
        }
        downloadSpeedState = ""
        uploadSpeedState = ""
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0) return "۰ B"
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(java.util.Locale.US, "%.2f GB", gb)
            mb >= 1.0 -> String.format(java.util.Locale.US, "%.1f MB", mb)
            kb >= 1.0 -> String.format(java.util.Locale.US, "%.0f KB", kb)
            else -> "$bytes B"
        }
    }

    private fun formatSpeed(bytesPerSec: Long): String {
        if (bytesPerSec <= 0) return ""
        val kb = bytesPerSec / 1024.0
        val mb = kb / 1024.0
        return when {
            mb >= 1.0 -> String.format(java.util.Locale.US, "%.1f MB/s", mb)
            kb >= 1.0 -> String.format(java.util.Locale.US, "%.0f KB/s", kb)
            else -> "$bytesPerSec B/s"
        }
    }

    private fun makeSupportCall(phone: String) {
        try {
            val intent = Intent(Intent.ACTION_DIAL).apply {
                data = Uri.parse("tel:$phone")
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "شماره پشتیبانی: $phone", Toast.LENGTH_LONG).show()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(incomingIntent: Intent?) {
        var deepLinkPin: String? = null

        // 1. Check URI from deep link or App Link (asanvpn://open?pin=88605949 or https://.../open?pin=88605949)
        val dataUri = incomingIntent?.data
        if (dataUri != null) {
            val qPin = dataUri.getQueryParameter("pin")
            if (!qPin.isNullOrBlank()) {
                val cleaned = cleanDigits(qPin)
                if (cleaned.length == 8) deepLinkPin = cleaned
            } else {
                val pathSegment = dataUri.pathSegments.lastOrNull()
                if (pathSegment != null) {
                    val cleaned = cleanDigits(pathSegment)
                    if (cleaned.length == 8) deepLinkPin = cleaned
                }
            }
        }

        // 2. Check Intent extras (clipboard_text or pin)
        if (deepLinkPin.isNullOrBlank()) {
            val extraPin = incomingIntent?.getStringExtra("pin") ?: incomingIntent?.getStringExtra("clipboard_text")
            if (!extraPin.isNullOrBlank()) {
                val cleaned = cleanDigits(extraPin)
                if (cleaned.length == 8) deepLinkPin = cleaned
            }
        }

        // 3. If valid 8-digit PIN received from link:
        if (!deepLinkPin.isNullOrBlank() && deepLinkPin.length == 8) {
            prefs.lockoutUntil = 0L
            prefs.failedPinAttempts = 0
            pinError = null
            try {
                // Copy to system clipboard
                val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("pin", deepLinkPin))
            } catch (e: Exception) {}

            Toast.makeText(this, "کد اشتراک $deepLinkPin دریافت و فعال شد", Toast.LENGTH_LONG).show()

            // Automatically set up and verify with backend
            verifyPinAndSetup(deepLinkPin)
        }

        if (BuildConfig.DEBUG && incomingIntent?.getBooleanExtra("mock_connect", false) == true) {
            currentPinState = "88605949"
            currentUserName = "کاربر گرامی (آرمان)"
            currentDaysLeft = 29
            currentTrafficRemaining = 25L * 1024 * 1024 * 1024
            currentTrafficTotal = 30L * 1024 * 1024 * 1024
            currentServerRemark = "🇩🇪 DE2 (سرور پیشنهادی)"
            currentServerPing = 48L
            downloadTrafficState = "۲.۴ GB"
            uploadTrafficState = "۴۵۰ MB"
            downloadSpeedState = "۴.۲ MB/s"
            uploadSpeedState = "۸۲۰ KB/s"
        }

        if (BuildConfig.DEBUG && incomingIntent?.getBooleanExtra("mock_update", false) == true) {
            val isTv = BuildConfig.IS_TV_EDITION
            availableUpdate = AppVersionInfo(
                versionCode = 6,
                versionName = "1.2.1",
                downloadUrl = if (isTv) "https://asanvpn-worker.hi-deploy.workers.dev/download/tv?edition=tv" else "https://asanvpn-worker.hi-deploy.workers.dev/download?edition=mobile",
                releaseNotes = "ارتقای سرعت و پایداری اتصال، بهینه‌سازی مصرف باتری و پشتیبانی از قابلیت به‌روزرسانی خودکار داخلی",
                totalSize = 69791489L
            )
        }
    }

    private fun triggerCheckForUpdate(manual: Boolean = false) {
        lifecycleScope.launch {
            if (manual) {
                Toast.makeText(this@MainActivity, "در حال بررسی آخرین نسخه...", Toast.LENGTH_SHORT).show()
                availableUpdate = null
            }
            val result = AppUpdateManager.checkForUpdate(this@MainActivity)
            result.onSuccess { info ->
                if (info != null) {
                    availableUpdate = info
                    showUpdateDialog = true
                } else if (manual) {
                    val (_, currentName) = AppUpdateManager.getCurrentVersion(this@MainActivity)
                    Toast.makeText(
                        this@MainActivity,
                        "شما در حال استفاده از آخرین نسخه آسان وی‌پی‌ان هستید (نسخه $currentName)",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }.onFailure { err ->
                if (manual) {
                    Toast.makeText(
                        this@MainActivity,
                        "خطا در بررسی نسخه جدید: ${err.message}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun startDownloadUpdate(info: AppVersionInfo) {
        isUpdateDownloading = true
        updateDownloadError = null
        isUpdateDownloadComplete = false
        updateDownloadProgress = 0f
        updateDownloadedMb = 0f
        updateTotalMb = if (info.totalSize > 0) info.totalSize / (1024f * 1024f) else 0f

        lifecycleScope.launch {
            val res = AppUpdateManager.downloadApk(
                context = this@MainActivity,
                downloadUrl = info.downloadUrl,
                fallbackUrl = info.fallbackUrl,
                expectedTotalBytes = info.totalSize,
                versionName = info.versionName,
                onProgress = { progress, downloaded, total ->
                    updateDownloadProgress = progress
                    updateDownloadedMb = downloaded
                    if (total > 0) updateTotalMb = total
                }
            )

            res.onSuccess { file ->
                isUpdateDownloading = false
                isUpdateDownloadComplete = true
                downloadedApkFile = file
                // Prompt the OS installer
                AppUpdateManager.installApk(this@MainActivity, file)
            }.onFailure { err ->
                isUpdateDownloading = false
                updateDownloadError = err.message ?: "خطا در دانلود فایل نصبی"
            }
        }
    }

    private fun cleanDigits(raw: String): String {
        val persianDigits = "۰۱۲۳۴۵۶۷۸۹"
        val arabicDigits = "٠١٢٣٤٥٦٧٨٩"
        val sb = StringBuilder()
        for (ch in raw) {
            val pIdx = persianDigits.indexOf(ch)
            if (pIdx >= 0) {
                sb.append(pIdx)
                continue
            }
            val aIdx = arabicDigits.indexOf(ch)
            if (aIdx >= 0) {
                sb.append(aIdx)
                continue
            }
            if (ch in '0'..'9') {
                sb.append(ch)
            }
        }
        return sb.toString()
    }
}
