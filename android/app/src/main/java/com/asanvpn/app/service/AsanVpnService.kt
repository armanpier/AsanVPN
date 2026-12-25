package com.asanvpn.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.asanvpn.app.MainActivity
import com.asanvpn.app.data.PreferencesManager
import com.asanvpn.app.data.VpnRepository
import com.asanvpn.app.data.models.ConnectionState
import com.asanvpn.app.service.aether.AetherConnectionStatus
import com.asanvpn.app.service.aether.AetherDegradeReason
import com.asanvpn.app.service.aether.AetherFailoverPolicy
import com.asanvpn.app.service.aether.AetherManager
import com.asanvpn.app.service.v2ray.V2RayConfigBuilder
import com.asanvpn.app.service.v2ray.V2RayCoreManager
import com.asanvpn.app.util.AppLogger
import com.asanvpn.app.util.DeviceMemoryHelper
import com.asanvpn.app.util.IranAppBypassHelper
import com.asanvpn.app.util.PriorityManager
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class WarpConnectionStatus {
    INACTIVE,
    CHECKING,
    CONNECTED,
    ERROR
}

class AsanVpnService : VpnService() {

    private var vpnInterface: ParcelFileDescriptor? = null
    private val trackedDupTunFds = mutableSetOf<Int>()
    private val tunFdLock = Any()
    private val serviceExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("AsanVpnService", "Uncaught coroutine exception in VPN service", throwable)
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + serviceExceptionHandler)
    private lateinit var prefs: PreferencesManager
    private var connectJob: Job? = null
    private var unexpectedRecoveryJob: Job? = null
    private var sessionValidatorJob: Job? = null
    private var hourlySpeedTestJob: Job? = null
    private var healthMonitorJob: Job? = null
    private var specialModeVerifyJob: Job? = null
    private var networkDebounceJob: Job? = null
    private var screenCheckJob: Job? = null
    private var prioritySwitchJob: Job? = null
    private val specialModeVerifyAttempts = AtomicInteger(0)

    private val isStoppingIntentionally = AtomicBoolean(false)
    private val isRecovering = AtomicBoolean(false)
    private val tunnelEpoch = AtomicLong(0L)
    private val lastHealthyPingAtMs = AtomicLong(0L)
    private val lastPhysicalNetworkHandle = AtomicLong(-1L)
    private val lastRecoveryCompletedAtMs = AtomicLong(0L)

    private var physicalNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var screenOnReceiver: BroadcastReceiver? = null
    private val physicalNetSignalLock = Any()
    private val lastPhysicalTransportMask = AtomicInteger(-1)
    private val aetherFallbackActive = AtomicBoolean(false)
    private val aetherFailureStreak = AtomicInteger(0)
    private val aetherCooldownUntilMs = AtomicLong(0L)
    private val aetherShadowProbeInFlight = AtomicBoolean(false)
    private val aetherHealthySinceMs = AtomicLong(0L)

    companion object {
        const val ACTION_CONNECT = "com.asanvpn.app.CONNECT"
        const val ACTION_DISCONNECT = "com.asanvpn.app.DISCONNECT"
        const val ACTION_SWITCH_CONFIG = "com.asanvpn.app.SWITCH_CONFIG"
        const val ACTION_VERIFY_TUNNEL = "com.asanvpn.app.VERIFY_TUNNEL"
        const val ACTION_SET_AETHER = "com.asanvpn.app.SET_AETHER"
        const val EXTRA_CONFIG = "com.asanvpn.app.EXTRA_CONFIG"
        const val EXTRA_AETHER_ENABLED = "com.asanvpn.app.EXTRA_AETHER_ENABLED"
        const val NOTIFICATION_CHANNEL_ID = "asan_vpn_channel"
        const val NOTIFICATION_ID = 1001
        const val NOTIFICATION_REVOKED_ID = 1002
        const val SESSION_CHECK_INTERVAL_MS = 300_000L // 5 minutes
        val LOGOUT_REVOCATION_STATUSES = setOf("invalid_pin", "deleted", "disabled", "device_locked")

        data class RevokedSessionEvent(val status: String, val message: String)

        private val _sessionRevokedFlow = MutableSharedFlow<RevokedSessionEvent>(replay = 1)
        val sessionRevokedFlow: SharedFlow<RevokedSessionEvent> = _sessionRevokedFlow.asSharedFlow()

        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        fun clearSessionRevokedEvent() {
            _sessionRevokedFlow.resetReplayCache()
        }

        fun shouldTriggerRevocationLogout(error: Throwable?): com.asanvpn.app.data.AuthRevokedException? {
            return error as? com.asanvpn.app.data.AuthRevokedException
        }

        private val _vpnRunningState = MutableStateFlow(false)
        val vpnRunningState: StateFlow<Boolean> = _vpnRunningState.asStateFlow()

        private val _tunnelStatusState = MutableStateFlow(ConnectionState.DISCONNECTED)
        val tunnelStatusState: StateFlow<ConnectionState> = _tunnelStatusState.asStateFlow()

        private val _warpStatusState = MutableStateFlow(WarpConnectionStatus.INACTIVE)
        val warpStatusState: StateFlow<WarpConnectionStatus> = _warpStatusState.asStateFlow()

        private val _warpStatusMessageFlow = MutableStateFlow<String?>(null)
        val warpStatusMessageFlow: StateFlow<String?> = _warpStatusMessageFlow.asStateFlow()

        val currentServerRemarkFlow = MutableStateFlow("")
        val currentServerPingFlow = MutableStateFlow(0L)

        var isRunning: Boolean
            get() = _vpnRunningState.value
            private set(value) {
                _vpnRunningState.value = value
            }

        @Volatile
        var serviceInstance: AsanVpnService? = null
            private set

        const val HEALTH_PING_INTERVAL_MS = 8000L
        const val HEALTH_PING_TIMEOUT_MS = 4500L
        const val HEALTH_RETRY_TIMEOUT_MS = 3500L
        const val HEALTH_FAILURE_THRESHOLD = 3
        const val TUNNEL_MUTATION_GRACE_MS = 8000L
        const val SCREEN_ON_STALE_MS = 20_000L
        const val SILENCE_DEADLOCK_BYPASS_MS = 24_000L
        const val RECOVERY_WAKELOCK_MS = 10_000L

        @Volatile
        var isVerifyingSpecialModes: Boolean = false
            private set

        private val lastTunnelMutationAtMs = AtomicLong(0L)

        fun markTunnelMutation(nowMs: Long = System.currentTimeMillis()) {
            lastTunnelMutationAtMs.set(nowMs)
        }

        fun shouldDeferHealthEvaluation(
            nowMs: Long = System.currentTimeMillis(),
            lastMutationAtMs: Long = lastTunnelMutationAtMs.get(),
            isBackgroundProbeActive: Boolean = PingTester.isBackgroundProbeActive(nowMs),
            isVerifyingModes: Boolean = isVerifyingSpecialModes
        ): Boolean {
            if (isBackgroundProbeActive || isVerifyingModes) return true
            return lastMutationAtMs > 0L && (nowMs - lastMutationAtMs) in 0L until TUNNEL_MUTATION_GRACE_MS
        }

        fun shouldTriggerFailover(
            consecutiveFails: Int,
            isTrafficFlowing: Boolean,
            isDeferred: Boolean
        ): Boolean {
            return !isDeferred && !isTrafficFlowing && consecutiveFails >= HEALTH_FAILURE_THRESHOLD
        }

        fun shouldProcessPhysicalNetworkChange(
            newHandle: Long,
            prevHandle: Long,
            isVpnActive: Boolean
        ): Boolean {
            return isVpnActive && newHandle > 0L && prevHandle > 0L && newHandle != prevHandle
        }

        fun shouldRunScreenOnCheck(
            nowMs: Long,
            lastHealthyAtMs: Long,
            minStaleAgeMs: Long = SCREEN_ON_STALE_MS
        ): Boolean {
            if (lastHealthyAtMs <= 0L) return true
            return (nowMs - lastHealthyAtMs) >= minStaleAgeMs
        }

        fun shouldBypassStaleTrafficSuppression(
            consecutivePingFails: Int,
            disconnectedSinceMs: Long,
            nowMs: Long
        ): Boolean {
            return consecutivePingFails >= HEALTH_FAILURE_THRESHOLD &&
                disconnectedSinceMs > 0L &&
                (nowMs - disconnectedSinceMs) >= SILENCE_DEADLOCK_BYPASS_MS
        }

        fun shouldCommitTunnelStart(
            expectedEpoch: Long,
            currentEpoch: Long,
            stoppingIntentionally: Boolean,
            coreStarted: Boolean
        ): Boolean {
            return coreStarted && !stoppingIntentionally && expectedEpoch == currentEpoch
        }

        fun isTunDescriptorPath(targetPath: String?): Boolean {
            if (targetPath.isNullOrBlank()) return false
            val t = targetPath.trim()
            return t == "/dev/tun" || t.startsWith("/dev/tun ")
        }

        fun hasLiveTunInterface(): Boolean = serviceInstance?.hasActiveTunInterface() == true

        fun protectSocket(socket: Socket): Boolean {
            return try {
                serviceInstance?.protect(socket) ?: false
            } catch (_: Exception) {
                false
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        serviceInstance = this
        prefs = PreferencesManager(this)
        createNotificationChannel()
        V2RayCoreManager.initCore(this)
        if (!com.asanvpn.app.BuildConfig.IS_TV_EDITION) {
            serviceScope.launch {
                tunnelStatusState.collect { st ->
                    if (st == ConnectionState.DISCONNECTED) {
                        com.asanvpn.app.widget.AsanVpnWidgetUpdater.resetTrafficCounters()
                    }
                    runCatching {
                        com.asanvpn.app.widget.AsanVpnWidgetUpdater.updateAll(
                            this@AsanVpnService,
                            st,
                            currentServerRemarkFlow.value
                        )
                    }
                }
            }
        }
        V2RayCoreManager.onUnexpectedShutdownListener = {
            if (isRunning && !isStoppingIntentionally.get()) {
                Log.w("AsanVpnService", "Go core reported unexpected shutdown! Scheduling self-heal...")
                unexpectedRecoveryJob?.cancel()
                unexpectedRecoveryJob = serviceScope.launch {
                    recoverOrFailover("core_unexpected_shutdown")
                }
            }
        }
        registerPhysicalNetworkCallback()
        registerScreenOnReceiver()
    }

    private val configSwitchMutex = Mutex()

    private suspend fun tryAcquireConfigSwitchMutex(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!configSwitchMutex.tryLock()) {
            if (System.currentTimeMillis() >= deadline) {
                return false
            }
            delay(25L)
        }
        return true
    }

    private fun hasActiveTunInterface(): Boolean = synchronized(tunFdLock) { vpnInterface != null }

    private fun closeVpnInterfaceNow() {
        val oldInterface = synchronized(tunFdLock) {
            val old = vpnInterface
            vpnInterface = null
            old
        }
        try {
            oldInterface?.close()
        } catch (e: Exception) {
            Log.w("AsanVpnService", "closeVpnInterfaceNow warning: ${e.message}")
        }
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            // Service recreated by Android after background/OEM kill
            val canRestore = prefs.isConnected &&
                prepare(this) == null &&
                !prefs.activeV2RayConfig.isNullOrBlank()
            if (canRestore && !isRunning) {
                Log.i("AsanVpnService", "Restoring sticky VPN tunnel after system process restart")
                val epoch = tunnelEpoch.incrementAndGet()
                isStoppingIntentionally.set(false)
                ensureForegroundStarted(prefs.selectedServerRemark)
                val cfg = prefs.activeV2RayConfig
                connectJob?.cancel()
                connectJob = serviceScope.launch(Dispatchers.IO) { startVpnTunnel(cfg, epoch) }
                return START_STICKY
            } else if (!isRunning) {
                isStoppingIntentionally.set(true)
                closeVpnInterfaceNow()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            return START_STICKY
        }

        when (intent.action) {
            ACTION_CONNECT -> {
                val epoch = tunnelEpoch.incrementAndGet()
                isStoppingIntentionally.set(false)
                isRecovering.set(false)
                if (isAetherNodeSelected()) {
                    aetherFallbackActive.set(false)
                    aetherCooldownUntilMs.set(0L)
                    aetherFailureStreak.set(0)
                }
                ensureForegroundStarted(prefs.selectedServerRemark)
                val config = intent.getStringExtra(EXTRA_CONFIG) ?: prefs.activeV2RayConfig
                connectJob?.cancel()
                if (isRunning && hasActiveTunInterface()) {
                    connectJob = serviceScope.launch(Dispatchers.IO) { switchVpnConfig(config, epoch) }
                } else {
                    _tunnelStatusState.value = ConnectionState.CONNECTING
                    connectJob = serviceScope.launch(Dispatchers.IO) { startVpnTunnel(config, epoch) }
                }
            }
            ACTION_SWITCH_CONFIG -> {
                val epoch = tunnelEpoch.incrementAndGet()
                isStoppingIntentionally.set(false)
                if (isAetherNodeSelected()) {
                    aetherFallbackActive.set(false)
                    aetherCooldownUntilMs.set(0L)
                    aetherFailureStreak.set(0)
                }
                ensureForegroundStarted(prefs.selectedServerRemark)
                val config = intent.getStringExtra(EXTRA_CONFIG) ?: prefs.activeV2RayConfig
                connectJob?.cancel()
                connectJob = serviceScope.launch(Dispatchers.IO) { switchVpnConfig(config, epoch) }
            }
            ACTION_VERIFY_TUNNEL -> {
                if (isRunning) {
                    triggerImmediateHealthCheck("activity_resume")
                }
            }
            ACTION_SET_AETHER -> {
                val enabled = intent.getBooleanExtra(EXTRA_AETHER_ENABLED, prefs.isAetherEnabled)
                prefs.isAetherEnabled = enabled
                aetherFailureStreak.set(0)
                aetherCooldownUntilMs.set(0L)
                aetherFallbackActive.set(false)
                if (isRunning) {
                    serviceScope.launch(Dispatchers.IO) {
                        handleAetherModeToggleWhileRunning(enabled)
                    }
                }
            }
            ACTION_DISCONNECT -> {
                Log.w("AsanVpnService", "onStartCommand: ACTION_DISCONNECT startId=$startId (isRunning=$isRunning, hasTun=${hasActiveTunInterface()})")
                isStoppingIntentionally.set(true)
                stopVpnTunnel(callStopSelf = true)
                return START_NOT_STICKY
            }
        }
        return if (isStoppingIntentionally.get()) START_NOT_STICKY else START_STICKY
    }

    private inline fun <T> withRecoveryWakeLock(tag: String, timeoutMs: Long = RECOVERY_WAKELOCK_MS, block: () -> T): T {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = try {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AsanVPN:$tag")?.apply {
                setReferenceCounted(false)
                acquire(timeoutMs)
            }
        } catch (_: Exception) {
            null
        }
        return try {
            block()
        } finally {
            try {
                if (wakeLock?.isHeld == true) {
                    wakeLock.release()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun registerPhysicalNetworkCallback() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        try {
            val activePhysical = findActivePhysicalNetwork(cm)
            if (activePhysical != null) {
                lastPhysicalNetworkHandle.set(activePhysical.networkHandle)
            }
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()

            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    handlePhysicalNetworkSignal(cm, network, isLost = false)
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                        networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    ) {
                        handlePhysicalNetworkSignal(cm, network, isLost = false)
                    }
                }

                override fun onLost(network: Network) {
                    handlePhysicalNetworkSignal(cm, network, isLost = true)
                }
            }
            cm.registerNetworkCallback(request, cb)
            physicalNetworkCallback = cb
        } catch (e: Exception) {
            Log.w("AsanVpnService", "registerPhysicalNetworkCallback warning: ${e.message}")
        }
    }

    private fun unregisterPhysicalNetworkCallback() {
        val cb = physicalNetworkCallback ?: return
        physicalNetworkCallback = null
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun findActivePhysicalNetwork(cm: ConnectivityManager): Network? {
        return try {
            @Suppress("DEPRECATION")
            val active = cm.activeNetwork
            if (active != null) {
                val caps = cm.getNetworkCapabilities(active)
                if (caps != null &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                ) {
                    return active
                }
            }
            @Suppress("DEPRECATION")
            cm.allNetworks.firstOrNull { net ->
                val caps = cm.getNetworkCapabilities(net)
                caps != null &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun computeTransportMask(cm: ConnectivityManager, network: Network): Int {
        val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull() ?: return 0
        var mask = 0
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) mask = mask or 1
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) mask = mask or 2
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) mask = mask or 4
        return mask
    }

    private fun handlePhysicalNetworkSignal(cm: ConnectivityManager, network: Network, isLost: Boolean) {
        if (!isRunning || isStoppingIntentionally.get()) return
        synchronized(physicalNetSignalLock) {
            val newHandle = network.networkHandle

            if (isLost) {
                if (newHandle == lastPhysicalNetworkHandle.get()) {
                    val fallbackPhysical = findActivePhysicalNetwork(cm)
                    if (fallbackPhysical != null && fallbackPhysical.networkHandle != newHandle) {
                        handlePhysicalNetworkSignal(cm, fallbackPhysical, isLost = false)
                    } else {
                        Log.w("AsanVpnService", "Active physical network lost (handle=$newHandle); entering RECOVERING until network returns")
                        lastPhysicalNetworkHandle.set(-1L)
                        if (_tunnelStatusState.value == ConnectionState.CONNECTED) {
                            _tunnelStatusState.value = ConnectionState.RECOVERING
                            updateNotification(prefs.selectedServerRemark, isRecovering = true)
                        }
                    }
                }
                return
            }

            val prevHandle = lastPhysicalNetworkHandle.get()
            val newTransportMask = computeTransportMask(cm, network)
            val prevTransportMask = lastPhysicalTransportMask.getAndSet(newTransportMask)
            if (prevTransportMask > 0 && newTransportMask > 0 && newTransportMask != prevTransportMask) {
                // Network type switched (e.g. Wi-Fi <-> Cellular): reset Aether cooldown so Aether gets an immediate fresh retry
                aetherCooldownUntilMs.set(0L)
                aetherFailureStreak.set(0)
            }

            if (prevHandle <= 0L) {
                lastPhysicalNetworkHandle.set(newHandle)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                    runCatching { setUnderlyingNetworks(arrayOf(network)) }
                }
                if (_tunnelStatusState.value == ConnectionState.RECOVERING) {
                    // Carrier/Wi-Fi/Ethernet came back after offline loss -> heal immediately
                    scheduleDebouncedNetworkRecovery(network, forceSoftRestart = true)
                }
                return
            }

            if (shouldProcessPhysicalNetworkChange(newHandle, prevHandle, isRunning)) {
                lastPhysicalNetworkHandle.set(newHandle)
                Log.i("AsanVpnService", "Physical network handoff detected ($prevHandle -> $newHandle); rebinding underlying network")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                    runCatching { setUnderlyingNetworks(arrayOf(network)) }
                }
                scheduleDebouncedNetworkRecovery(network, forceSoftRestart = false)
            }
        }
    }

    private fun scheduleDebouncedNetworkRecovery(network: Network, forceSoftRestart: Boolean) {
        networkDebounceJob?.cancel()
        networkDebounceJob = serviceScope.launch {
            delay(650L)
            if (!isRunning || isStoppingIntentionally.get()) return@launch
            PingTester.onCoreRestarted()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                runCatching { setUnderlyingNetworks(arrayOf(network)) }
            }
            val probe = if (forceSoftRestart) {
                -1L
            } else {
                PingTester.testConnectedRealLatency(timeoutMs = 2200L, context = this@AsanVpnService)
            }
            if (probe > 0) {
                lastHealthyPingAtMs.set(System.currentTimeMillis())
                prefs.selectedServerPing = probe
                currentServerPingFlow.value = probe
                if (_tunnelStatusState.value != ConnectionState.CONNECTED) {
                    _tunnelStatusState.value = ConnectionState.CONNECTED
                    updateNotification(prefs.selectedServerRemark, isRecovering = false)
                }
                Log.i("AsanVpnService", "Tunnel survived network handoff cleanly (livePing=${probe}ms)")
            } else {
                Log.w("AsanVpnService", "Tunnel stalled after network transition (forceSoftRestart=$forceSoftRestart); recovering...")
                recoverOrFailover("network_handoff")
            }
        }
    }

    private fun registerScreenOnReceiver() {
        if (screenOnReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val act = intent?.action ?: return
                if (!isRunning || isStoppingIntentionally.get()) return
                when (act) {
                    Intent.ACTION_SCREEN_ON -> triggerImmediateHealthCheck("screen_on")
                    PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                        val pm = context?.getSystemService(Context.POWER_SERVICE) as? PowerManager
                        if (pm != null && !pm.isDeviceIdleMode) {
                            triggerImmediateHealthCheck("doze_exit")
                        }
                    }
                }
            }
        }
        try {
            val filter = IntentFilter(Intent.ACTION_SCREEN_ON).apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                }
            }
            registerReceiver(receiver, filter)
            screenOnReceiver = receiver
        } catch (e: Exception) {
            Log.w("AsanVpnService", "registerScreenOnReceiver warning: ${e.message}")
        }
    }

    private fun unregisterScreenOnReceiver() {
        val receiver = screenOnReceiver ?: return
        screenOnReceiver = null
        try {
            unregisterReceiver(receiver)
        } catch (_: Exception) {
        }
    }

    fun triggerImmediateHealthCheck(reason: String) {
        if (!isRunning || isStoppingIntentionally.get()) return
        val now = System.currentTimeMillis()
        if (reason == "screen_on" && !shouldRunScreenOnCheck(now, lastHealthyPingAtMs.get())) {
            return
        }
        if (shouldDeferHealthEvaluation(nowMs = now)) return
        if (screenCheckJob?.isActive == true || isRecovering.get()) return

        screenCheckJob = serviceScope.launch {
            if (!PingTester.isNetworkAvailable(this@AsanVpnService)) return@launch
            if (!V2RayCoreManager.isRunning || !hasActiveTunInterface()) {
                recoverOrFailover("${reason}_core_dead")
                return@launch
            }
            val livePing = PingTester.testConnectedRealLatency(timeoutMs = 2400L, context = this@AsanVpnService)
            if (livePing > 0) {
                lastHealthyPingAtMs.set(System.currentTimeMillis())
                prefs.selectedServerPing = livePing
                currentServerPingFlow.value = livePing
                if (_tunnelStatusState.value != ConnectionState.CONNECTED) {
                    _tunnelStatusState.value = ConnectionState.CONNECTED
                    updateNotification(prefs.selectedServerRemark, isRecovering = false)
                }
            } else if (!shouldDeferHealthEvaluation()) {
                val confirmPing = PingTester.testConnectedRealLatency(timeoutMs = 2200L, context = this@AsanVpnService)
                if (confirmPing <= 0 && !shouldDeferHealthEvaluation()) {
                    Log.w("AsanVpnService", "Immediate $reason check failed; healing stalled tunnel")
                    recoverOrFailover(reason)
                } else if (confirmPing > 0) {
                    lastHealthyPingAtMs.set(System.currentTimeMillis())
                    prefs.selectedServerPing = confirmPing
                    currentServerPingFlow.value = confirmPing
                }
            }
        }
    }

    private fun ensureForegroundStarted(serverRemark: String? = null, isRecoveringState: Boolean = false) {
        try {
            val notification = buildNotification(serverRemark, isRecoveringState)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (fgsEx: Exception) {
            Log.w("AsanVpnService", "ensureForegroundStarted warning: ${fgsEx.message}")
        }
    }

    private fun duplicateTunFd(pfd: ParcelFileDescriptor): Int {
        val fd = ParcelFileDescriptor.dup(pfd.fileDescriptor).detachFd()
        synchronized(tunFdLock) {
            trackedDupTunFds.add(fd)
        }
        return fd
    }

    private fun isTunDescriptorStillOpen(fd: Int): Boolean {
        if (fd < 0) return false
        return try {
            val target = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                android.system.Os.readlink("/proc/self/fd/$fd")
            } else {
                java.io.File("/proc/self/fd/$fd").canonicalPath
            }
            isTunDescriptorPath(target)
        } catch (_: Exception) {
            false
        }
    }

    private fun closeTrackedDupTunFds(excludeFd: Int = -1) {
        val fdsToCheck = synchronized(tunFdLock) {
            val list = trackedDupTunFds.filter { it != excludeFd }
            if (excludeFd >= 0) {
                trackedDupTunFds.retainAll(setOf(excludeFd))
            } else {
                trackedDupTunFds.clear()
            }
            list
        }
        for (fd in fdsToCheck) {
            if (isTunDescriptorStillOpen(fd)) {
                try {
                    ParcelFileDescriptor.adoptFd(fd).close()
                    Log.w("AsanVpnService", "Closed leftover Go dupTunFd=$fd (/dev/tun)")
                } catch (e: Exception) {
                    Log.w("AsanVpnService", "closeTrackedDupTunFds($fd) warning: ${e.message}")
                }
            }
        }
    }

    private fun buildAndEstablishVpnInterface(): ParcelFileDescriptor? {
        val useFamilySafe = prefs.isFamilySafeEnabled
        val builder = Builder()
            .setSession("ASAN VPN")
            .setMtu(1280)
            .addAddress("172.19.0.1", 30)
            .addDnsServer(if (useFamilySafe) "1.1.1.3" else "1.1.1.1")
            .addDnsServer(if (useFamilySafe) "1.0.0.3" else "8.8.8.8")
            .addRoute("0.0.0.0", 0)

        // Trap and absorb all IPv6 traffic to prevent IPv6 leaks to Iranian cellular carriers (MCI / Irancell)
        try {
            builder.addAddress("fdfe:dcba:9876::1", 126)
            builder.addRoute("::", 0)
        } catch (e: Exception) {
            Log.w("AsanVpnService", "Could not bind IPv6 route: ${e.message}")
        }

        // Phase 1.3 (Android 13+): Native kernel-level LAN / multicast bypass while preserving TUN address 172.19.0.1/30
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val lanPrefixes = listOf(
                "10.0.0.0" to 8,
                "169.254.0.0" to 16,
                "172.16.0.0" to 16,
                "172.17.0.0" to 16,
                "172.18.0.0" to 16,
                "172.20.0.0" to 14,
                "192.168.0.0" to 16,
                "224.0.0.0" to 4
            )
            for ((cidrIp, prefixLen) in lanPrefixes) {
                runCatching {
                    builder.excludeRoute(IpPrefix(InetAddress.getByName(cidrIp), prefixLen))
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { builder.setMetered(false) }
        }

        val isFilterEnabled = prefs.isAppFilterEnabled
        val whitelist = prefs.appFilterWhitelist

        if (isFilterEnabled && whitelist.isNotEmpty()) {
            var allowedCount = 0
            for (pkg in whitelist) {
                if (pkg == packageName) continue // Never allow self into tunnel to prevent routing loop
                try {
                    builder.addAllowedApplication(pkg)
                    allowedCount++
                } catch (e: PackageManager.NameNotFoundException) {
                    Log.w("AsanVpnService", "Allowed app not found on device: $pkg")
                } catch (e: Exception) {
                    Log.w("AsanVpnService", "Could not add allowed app $pkg: ${e.message}")
                }
            }
            Log.i("AsanVpnService", "App Filter (Whitelist) ACTIVE: $allowedCount apps routed through VPN")
            AppLogger.logUser("🛡️ فیلتر برنامه‌ها فعال است: ترافیک $allowedCount برنامه انتخابی از فیلترشکن عبور می‌کند")
        } else {
            try {
                // Allow this application process to bypass the tunnel so Xray outbound connections don't loop
                builder.addDisallowedApplication(packageName)
            } catch (e: Exception) {
                Log.w("AsanVpnService", "Could not set addDisallowedApplication: ${e.message}")
            }

            // Exclude Iranian domestic applications from tunnel routing
            IranAppBypassHelper.applyDisallowedApplications(builder, this)
        }

        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val activePhys = cm?.let { findActivePhysicalNetwork(it) }
        if (activePhys != null) {
            lastPhysicalNetworkHandle.set(activePhys.networkHandle)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                runCatching { builder.setUnderlyingNetworks(arrayOf(activePhys)) }
            }
        }

        val keepTransitionKillSwitch = prefs.isTransitionKillSwitchEnabled && hasActiveTunInterface()
        if (!keepTransitionKillSwitch) {
            closeVpnInterfaceNow()
        }

        val pfd = builder.establish()
        if (pfd != null) {
            val previousInterface = synchronized(tunFdLock) {
                val prev = vpnInterface
                vpnInterface = pfd
                prev
            }
            if (previousInterface != null && previousInterface != pfd) {
                runCatching { previousInterface.close() }
            }
        } else if (keepTransitionKillSwitch) {
            // Only drop old TUN if establish failed completely
            closeVpnInterfaceNow()
        }
        return pfd
    }

    @Volatile
    private var lastBuiltGuardPort: Int = -1

    @Volatile
    private var lastBuiltPsiphonActive: Boolean = false

    private fun getCurrentNodeOrNull(repo: VpnRepository = VpnRepository(this)): com.asanvpn.app.data.models.VpnNode? {
        val rem = (prefs.selectedServerRemark ?: "").trim()
        if (rem.isEmpty()) return null
        if (AetherManager.isAetherRemark(rem)) {
            return AetherManager.createFreeAetherNode(
                latencyMs = AetherManager.lastLatencyMs
            )
        }
        return repo.getCachedNodes().firstOrNull {
            it.remark.trim().equals(rem, ignoreCase = true)
        }
    }

    private fun isAetherNodeSelected(repo: VpnRepository = VpnRepository(this)): Boolean {
        val rem = (prefs.selectedServerRemark ?: "").trim()
        if (AetherManager.isAetherRemark(rem)) return true
        return getCurrentNodeOrNull(repo)?.let { AetherManager.isAetherNode(it) } == true
    }

    private fun isTvMode(): Boolean = com.asanvpn.app.ui.theme.isTvDevice(this)

    private fun shouldFilterPrimaryNodesForGemini(repo: VpnRepository = VpnRepository(this)): Boolean {
        if (isTvMode() || prefs.isUnlimitedTier || !prefs.isGeminiOptimizationEnabled) return false
        if (repo.getCachedGeminiGuardNodes().isNotEmpty()) return false
        val psiOffloadsGemini = prefs.isPsiphonEnabled && (
            com.asanvpn.app.service.v2ray.PsiphonService.GEMINI in prefs.psiphonServices ||
            com.asanvpn.app.service.v2ray.PsiphonService.GOOGLE_ALL in prefs.psiphonServices
        )
        return !psiOffloadsGemini
    }

    private fun shouldEnforceGeminiOnGoGuard(): Boolean =
        !isTvMode() && !prefs.isUnlimitedTier && prefs.isGeminiOptimizationEnabled

    private fun shouldRunPsiphonNow(repo: VpnRepository = VpnRepository(this)): Boolean {
        if (isAetherNodeSelected(repo)) return false
        if (isTvMode() || !prefs.isPsiphonEnabled || prefs.psiphonServices.isEmpty()) return false
        if (!prefs.isUnlimitedTier && prefs.isGeminiOptimizationEnabled) return false
        val unlimited = prefs.isUnlimitedTier
        val node = getCurrentNodeOrNull(repo)
        val guardNodes = if (unlimited) emptyList() else repo.getCachedGeminiGuardNodes()
        val allowGuard = !unlimited && prefs.isGeminiOptimizationEnabled
        if (node == null) {
            val baseServices = if (unlimited) {
                prefs.psiphonServices - com.asanvpn.app.service.v2ray.PsiphonService.GEMINI
            } else {
                prefs.psiphonServices
            }
            val guardHandlesGemini = allowGuard && guardNodes.isNotEmpty()
            val effective = if (guardHandlesGemini) {
                baseServices - com.asanvpn.app.service.v2ray.PsiphonService.GEMINI
            } else {
                baseServices
            }
            return effective.isNotEmpty()
        }
        return V2RayConfigBuilder.effectivePsiphonServices(
            node = node,
            psiphonEnabled = prefs.isPsiphonEnabled,
            psiphonServices = prefs.psiphonServices,
            guardGeminiNodes = guardNodes,
            geminiGuardEnabled = allowGuard,
            isTvMode = false,
            isUnlimitedTier = unlimited
        ).isNotEmpty()
    }

    private fun syncPsiphonDaemonState() {
        if (shouldUseAetherAsPrimaryNow()) {
            val psi = com.asanvpn.app.service.psiphon.PsiphonManager
            if (!psi.shouldRunNow || psi.lastUpstreamPort != AetherManager.activeHttpPort) {
                psi.start(
                    context = applicationContext,
                    upstreamHttpPort = AetherManager.activeHttpPort,
                    socksPort = com.asanvpn.app.service.psiphon.PsiphonManager.DEFAULT_SOCKS_PORT,
                    forceRestart = true,
                    preferFastestAnyRegion = false
                )
            }
            return
        }
        if (shouldRunPsiphonNow()) {
            com.asanvpn.app.service.psiphon.PsiphonManager.start(
                context = applicationContext,
                upstreamHttpPort = com.asanvpn.app.service.psiphon.PsiphonManager.UPSTREAM_XRAY_HTTP_PORT,
                socksPort = com.asanvpn.app.service.psiphon.PsiphonManager.DEFAULT_SOCKS_PORT,
                forceRestart = true,
                preferFastestAnyRegion = false
            )
        } else {
            com.asanvpn.app.service.psiphon.PsiphonManager.stop()
        }
    }

    private fun shouldUseAetherAsPrimaryNow(): Boolean =
        isAetherNodeSelected() && !aetherFallbackActive.get() && AetherManager.isBinaryAvailable(this)

    private fun buildNodeConfig(
        node: com.asanvpn.app.data.models.VpnNode,
        forceUseAether: Boolean? = null
    ): String {
        val tvMode = isTvMode()
        val unlimited = prefs.isUnlimitedTier
        val guardNodes = if (tvMode || unlimited) emptyList() else VpnRepository(this).getCachedGeminiGuardNodes()
        val geminiGuardOn = !tvMode && !unlimited && prefs.isGeminiOptimizationEnabled
        val psiphonRequested = !tvMode && prefs.isPsiphonEnabled && !geminiGuardOn && prefs.psiphonServices.isNotEmpty()
        val effectivePsi = V2RayConfigBuilder.effectivePsiphonServices(
            node = node,
            psiphonEnabled = psiphonRequested,
            psiphonServices = prefs.psiphonServices,
            guardGeminiNodes = guardNodes,
            geminiGuardEnabled = geminiGuardOn,
            isTvMode = tvMode,
            isUnlimitedTier = unlimited
        )
        val activeGuard = V2RayConfigBuilder.resolveGuardGeminiNode(
            primaryNode = node,
            guardNodes = guardNodes,
            geminiRequested = geminiGuardOn
        )
        val useAetherNow = forceUseAether ?: shouldUseAetherAsPrimaryNow()
        val constrainedMem = DeviceMemoryHelper.resolveProfile(this).isConstrained
        lastBuiltGuardPort = activeGuard?.port ?: 0
        lastBuiltPsiphonActive = effectivePsi.isNotEmpty()
        Log.i(
            "AsanVpnService",
            "buildNodeConfig: remark=${node.remark} srv=${node.server}:${node.port} tv=$tvMode unlimited=$unlimited aether=$useAetherNow guardPort=${lastBuiltGuardPort} psiphon=${lastBuiltPsiphonActive}"
        )
        val built = V2RayConfigBuilder.buildConfig(
            node = node,
            safeRoutingEnabled = prefs.isFamilySafeEnabled,
            psiphonEnabled = psiphonRequested,
            psiphonSocksPort = com.asanvpn.app.service.psiphon.PsiphonManager.activeSocksPort,
            psiphonServices = prefs.psiphonServices,
            guardGeminiNodes = guardNodes,
            geminiGuardEnabled = geminiGuardOn,
            isTvMode = tvMode,
            isUnlimitedTier = unlimited,
            isConstrainedDevice = constrainedMem,
            useTlsFragment = prefs.isTlsFragmentFallbackEnabled,
            warpConfig = prefs.warpConfig,
            useWarpForGeminiFallback = !tvMode && !unlimited && prefs.isGeminiOptimizationEnabled,
            useAetherAsPrimary = useAetherNow,
            aetherSocksPort = AetherManager.activeSocksPort,
            aetherPsiphonSocksPort = com.asanvpn.app.service.psiphon.PsiphonManager.activeSocksPort
        )
        return V2RayConfigBuilder.validateConfigOrFallback(built, prefs.activeV2RayConfig)
    }

    private suspend fun pickBestFallbackPanelNode(repo: VpnRepository): com.asanvpn.app.data.models.VpnNode? {
        val nodes = repo.getCachedNodes()
        if (nodes.isEmpty()) return null
        val cur = getCurrentNodeOrNull(repo)
        val guardNodes = if (isTvMode() || prefs.isUnlimitedTier) emptyList() else repo.getCachedGeminiGuardNodes()
        return PingTester.findNextWorkingNodeCascade(
            allNodes = nodes,
            currentNodeRemark = "",
            isGeminiOptimizationEnabled = shouldFilterPrimaryNodesForGemini(repo),
            isVoiceCallOptimizationEnabled = prefs.isVoiceCallOptimizationEnabled,
            onStatusLog = { msg -> AppLogger.logUser(msg) },
            subscriptionTier = prefs.subscriptionTier,
            isManualMode = false,
            enforceGeminiOnGoGuard = shouldEnforceGeminiOnGoGuard(),
            preferredGuardNodes = guardNodes
        ) ?: cur ?: PriorityManager.filterUiVisibleNodes(nodes, prefs.subscriptionTier).firstOrNull() ?: nodes.firstOrNull()
    }

    private suspend fun ensureAetherReadyForPrimary(forceFreshScan: Boolean = false): Boolean {
        if (!AetherManager.isBinaryAvailable(this)) return false
        val psi = com.asanvpn.app.service.psiphon.PsiphonManager
        if (!forceFreshScan &&
            AetherManager.isRunningHealthy() &&
            psi.isConnected &&
            psi.lastUpstreamPort == AetherManager.activeHttpPort
        ) {
            return true
        }
        AetherManager.isSessionOwnerActive = true
        val ping = AetherManager.ensureReadyWithEscalation(
            context = applicationContext,
            isProbeOnly = false,
            forceFreshScan = forceFreshScan
        )
        if (ping <= 0L) {
            AetherManager.isSessionOwnerActive = false
            AetherManager.stop()
            psi.stop()
            return false
        }
        com.asanvpn.app.data.NodeMetricsCache.saveLatency(AetherManager.createFreeAetherNode(), ping)
        AppLogger.logUser("🌐 serverless متصل شد (${ping}ms)؛ انتخاب سریع‌ترین سرور غیر ایرانی Psiphon...")
        psi.start(
            context = applicationContext,
            upstreamHttpPort = AetherManager.activeHttpPort,
            socksPort = com.asanvpn.app.service.psiphon.PsiphonManager.DEFAULT_SOCKS_PORT,
            forceRestart = true,
            preferFastestAnyRegion = false
        )
        val psiReady = psi.awaitConnected(timeoutMs = 22_000L)
        if (!psiReady) {
            AppLogger.logUser("⚠️ Psiphon نتوانست از مسیر serverless خارج شود؛ توقف زنجیره serverless")
            AetherManager.isSessionOwnerActive = false
            psi.stop()
            AetherManager.stop()
            return false
        }
        AppLogger.logUser("✅ زنجیره serverless → Psiphon (${psi.currentRegion ?: "Fastest"}) برقرار شد")
        return true
    }

    private fun scheduleAetherFallbackCooldown(): Long {
        val streak = aetherFailureStreak.incrementAndGet()
        val backoffMs = AetherFailoverPolicy.computeCooldownMs(streak)
        aetherCooldownUntilMs.set(System.currentTimeMillis() + backoffMs)
        aetherFallbackActive.set(true)
        return backoffMs
    }

    private suspend fun fallbackFromAetherToPanel(reason: AetherDegradeReason) {
        if (!isRunning || isStoppingIntentionally.get()) return
        val backoffMs = scheduleAetherFallbackCooldown()
        val repo = VpnRepository(this@AsanVpnService)
        val fallbackNode = pickBestFallbackPanelNode(repo)
        val fallbackRemark = fallbackNode?.remark ?: prefs.selectedServerRemark
        AetherManager.markDegraded(reason, fallbackRemark)
        AppLogger.logUser("⚠️ Aether (${reason.labelFa})؛ سوییچ خودکار به سرور پشتیبانی [$fallbackRemark] (${backoffMs / 60_000} دقیقه بعد دوباره بررسی می‌شود)")
        AppLogger.logAdmin("Aether degraded (${reason.name}) -> fallback to [$fallbackRemark], cooldown=${backoffMs}ms")
        AetherManager.stop()
        if (fallbackNode != null && isRunning && !isStoppingIntentionally.get()) {
            prefs.selectedServerRemark = fallbackNode.remark
            if (fallbackNode.latencyMs > 0L) prefs.selectedServerPing = fallbackNode.latencyMs
            currentServerRemarkFlow.value = fallbackNode.remark
            currentServerPingFlow.value = fallbackNode.latencyMs
            updateNotification(fallbackNode.remark, isRecovering = false)
            val panelCfg = buildNodeConfig(fallbackNode, forceUseAether = false)
            prefs.activeV2RayConfig = panelCfg
            softRestartCoreOnCurrentTunnel(panelCfg)
        }
    }

    private suspend fun handleAetherModeToggleWhileRunning(enabled: Boolean) {
        if (!isRunning || isStoppingIntentionally.get()) return
        val repo = VpnRepository(this@AsanVpnService)
        if (!enabled) {
            AetherManager.stop()
            aetherFallbackActive.set(false)
            val targetNode = getCurrentNodeOrNull(repo) ?: pickBestFallbackPanelNode(repo) ?: return
            prefs.selectedServerRemark = targetNode.remark
            currentServerRemarkFlow.value = targetNode.remark
            updateNotification(targetNode.remark, isRecovering = false)
            val panelCfg = buildNodeConfig(targetNode, forceUseAether = false)
            prefs.activeV2RayConfig = panelCfg
            switchVpnConfig(panelCfg)
            AppLogger.logUser("🔄 Aether خاموش شد؛ بازگشت به سرور [${targetNode.remark}]")
            return
        }

        if (!AetherManager.isBinaryAvailable(this)) {
            AppLogger.logUser("⚠️ باینری Aether در این نسخه نصب نیست")
            prefs.isAetherEnabled = false
            return
        }

        val ready = ensureAetherReadyForPrimary(forceFreshScan = false)
        if (ready && isRunning && !isStoppingIntentionally.get()) {
            val dummyNode = getCurrentNodeOrNull(repo) ?: repo.getCachedNodes().firstOrNull() ?: return
            aetherFallbackActive.set(false)
            aetherHealthySinceMs.set(System.currentTimeMillis())
            currentServerRemarkFlow.value = AetherManager.AETHER_VIRTUAL_REMARK
            currentServerPingFlow.value = AetherManager.lastLatencyMs
            updateNotification(AetherManager.AETHER_VIRTUAL_REMARK, isRecovering = false)
            val aetherCfg = buildNodeConfig(dummyNode, forceUseAether = true)
            prefs.activeV2RayConfig = aetherCfg
            switchVpnConfig(aetherCfg)
            AppLogger.logUser("⚡ Aether به عنوان لینک اولویت #۱ فعال شد (${AetherManager.lastLatencyMs}ms)")
        } else if (isRunning) {
            fallbackFromAetherToPanel(AetherDegradeReason.STARTUP_TIMEOUT)
        }
    }

    private suspend fun switchVpnConfig(configJson: String?, expectedEpoch: Long? = null) {
        if (isStoppingIntentionally.get() || (expectedEpoch != null && tunnelEpoch.get() != expectedEpoch)) {
            return
        }
        val locked = tryAcquireConfigSwitchMutex(3500L)
        if (!locked) {
            Log.w("AsanVpnService", "switchVpnConfig timed out waiting for lock; skipping stale switch")
            return
        }
        try {
            if (isStoppingIntentionally.get() || (expectedEpoch != null && tunnelEpoch.get() != expectedEpoch)) {
                return
            }
            val currentInterface = synchronized(tunFdLock) { vpnInterface }
            if (!isRunning || currentInterface == null || configJson.isNullOrBlank()) {
                startVpnTunnelLocked(configJson, expectedEpoch ?: tunnelEpoch.get())
                return
            }
            var effectiveConfig: String = configJson
            if (shouldUseAetherAsPrimaryNow()) {
                updateNotification("در حال اتصال Aether → Psiphon...", isRecovering = false)
                val ready = ensureAetherReadyForPrimary(forceFreshScan = false)
                if (ready) {
                    aetherFallbackActive.set(false)
                    aetherFailureStreak.set(0)
                    aetherHealthySinceMs.set(System.currentTimeMillis())
                    val aPing = AetherManager.lastLatencyMs
                    val aNode = AetherManager.createFreeAetherNode(latencyMs = aPing)
                    if (aPing > 0L) {
                        com.asanvpn.app.data.NodeMetricsCache.saveLatency(aNode, aPing)
                        prefs.selectedServerPing = aPing
                    }
                    prefs.selectedServerRemark = AetherManager.AETHER_VIRTUAL_REMARK
                    effectiveConfig = buildNodeConfig(aNode, forceUseAether = true)
                } else {
                    val repo = VpnRepository(this@AsanVpnService)
                    val fallbackNode = pickBestFallbackPanelNode(repo)
                    if (fallbackNode != null && !isStoppingIntentionally.get()) {
                        scheduleAetherFallbackCooldown()
                        AetherManager.markDegraded(AetherDegradeReason.STARTUP_TIMEOUT, fallbackNode.remark)
                        AetherManager.stop()
                        com.asanvpn.app.service.psiphon.PsiphonManager.stop()
                        prefs.selectedServerRemark = fallbackNode.remark
                        if (fallbackNode.latencyMs != 0L) {
                            prefs.selectedServerPing = fallbackNode.latencyMs
                        }
                        effectiveConfig = buildNodeConfig(fallbackNode, forceUseAether = false)
                        AppLogger.logUser("⚠️ لینک رایگان Aether پاسخ نداد؛ سوییچ به [${fallbackNode.remark}]")
                    } else {
                        return
                    }
                }
            } else {
                AetherManager.stop()
                aetherFallbackActive.set(false)
            }
            withRecoveryWakeLock("SwitchConfig") {
                try {
                    markTunnelMutation()
                    // Stop old core cleanly and reap its unclosed /dev/tun dup FD before starting new loop
                    V2RayCoreManager.stopLoopBounded(1800L)
                    closeTrackedDupTunFds()
                    if (isStoppingIntentionally.get() || (expectedEpoch != null && tunnelEpoch.get() != expectedEpoch)) {
                        return@withRecoveryWakeLock
                    }
                    // Duplicate FD so Go's TUN finalizer/stopLoop() never closes vpnInterface's master descriptor (EBADF).
                    val dupTunFd = duplicateTunFd(currentInterface)
                    Log.i("AsanVpnService", "Seamlessly switching V2Ray core to config on dupTunFd=$dupTunFd")
                    val switched = V2RayCoreManager.startLoop(effectiveConfig, dupTunFd)
                    markTunnelMutation()
                    Log.i("AsanVpnService", "V2Ray Core loop switched: $switched")
                    if (isStoppingIntentionally.get() || (expectedEpoch != null && tunnelEpoch.get() != expectedEpoch)) {
                        Log.i("AsanVpnService", "Aborting switch commit due to newer stop/connect epoch")
                        if (isStoppingIntentionally.get()) {
                            stopVpnTunnel(callStopSelf = true)
                        }
                        return@withRecoveryWakeLock
                    }
                    if (switched) {
                        prefs.activeV2RayConfig = effectiveConfig
                        currentServerRemarkFlow.value = prefs.selectedServerRemark
                        currentServerPingFlow.value = prefs.selectedServerPing
                        _tunnelStatusState.value = ConnectionState.CONNECTED
                        updateNotification(prefs.selectedServerRemark, isRecovering = false)
                        syncPsiphonDaemonState()
                        verifyActiveSpecialModes()
                    } else {
                        Log.w("AsanVpnService", "Failed to switch V2Ray loop: core returned false")
                    }
                } catch (e: Exception) {
                    Log.e("AsanVpnService", "Failed to switch V2Ray config", e)
                }
            }
        } finally {
            configSwitchMutex.unlock()
        }
    }

    private suspend fun softRestartCoreOnCurrentTunnel(configJson: String?, forceRecreateTun: Boolean = false): Boolean {
        if (isStoppingIntentionally.get() || configJson.isNullOrBlank()) return false
        val locked = tryAcquireConfigSwitchMutex(3500L)
        if (!locked) {
            Log.w("AsanVpnService", "softRestartCoreOnCurrentTunnel timed out waiting for lock")
            return false
        }
        return try {
            if (isStoppingIntentionally.get() || configJson.isNullOrBlank()) return false
            withRecoveryWakeLock("SoftRestart") {
                try {
                    markTunnelMutation()
                    var started = false
                    if (!forceRecreateTun) {
                        val existingPfd = synchronized(tunFdLock) { vpnInterface }
                        if (existingPfd != null) {
                            V2RayCoreManager.stopLoopBounded(1800L)
                            closeTrackedDupTunFds()
                            if (!isStoppingIntentionally.get()) {
                                val dupFd = runCatching { duplicateTunFd(existingPfd) }.getOrNull()
                                if (dupFd != null) {
                                    started = V2RayCoreManager.startLoop(configJson, dupFd)
                                }
                            }
                        }
                    }
                    if (!started && !isStoppingIntentionally.get()) {
                        if (forceRecreateTun) {
                            Log.i("AsanVpnService", "Performing full TUN + Core rebuild recovery")
                        } else {
                            Log.w("AsanVpnService", "Soft restart failed on existing TUN; rebuilding TUN + Core...")
                        }
                        // Close existing TUN interface BEFORE stopping Go core so Go's TUN reader unblocks promptly
                        closeVpnInterfaceNow()
                        V2RayCoreManager.stopLoopBounded(1800L)
                        closeTrackedDupTunFds()
                        if (isStoppingIntentionally.get()) {
                            return@withRecoveryWakeLock false
                        }
                        val freshPfd = buildAndEstablishVpnInterface() ?: return@withRecoveryWakeLock false
                        val freshDupFd = duplicateTunFd(freshPfd)
                        started = V2RayCoreManager.startLoop(configJson, freshDupFd)
                    }
                    markTunnelMutation()
                    if (isStoppingIntentionally.get()) {
                        closeVpnInterfaceNow()
                        V2RayCoreManager.stopLoopAsync(1500L)
                        return@withRecoveryWakeLock false
                    }
                    if (started) {
                        prefs.activeV2RayConfig = configJson
                        syncPsiphonDaemonState()
                    }
                    started
                } catch (e: Exception) {
                    Log.e("AsanVpnService", "softRestartCoreOnCurrentTunnel error: ${e.message}", e)
                    false
                }
            }
        } finally {
            configSwitchMutex.unlock()
        }
    }

    private suspend fun startVpnTunnel(configJson: String?, expectedEpoch: Long = tunnelEpoch.get()) {
        if (isRunning && hasActiveTunInterface()) return
        if (isStoppingIntentionally.get() || tunnelEpoch.get() != expectedEpoch) return
        if (configJson.isNullOrBlank()) {
            Log.e("AsanVpnService", "Cannot start VPN: Xray config is null or blank")
            _tunnelStatusState.value = ConnectionState.DISCONNECTED
            return
        }

        val locked = tryAcquireConfigSwitchMutex(4500L)
        if (!locked) {
            Log.e("AsanVpnService", "startVpnTunnel could not acquire configSwitchMutex in time; aborting stale lock")
            _tunnelStatusState.value = ConnectionState.DISCONNECTED
            prefs.isConnected = false
            stopVpnTunnel(callStopSelf = true)
            return
        }

        try {
            startVpnTunnelLocked(configJson, expectedEpoch)
        } finally {
            configSwitchMutex.unlock()
        }
    }

    private suspend fun startVpnTunnelLocked(configJson: String?, expectedEpoch: Long = tunnelEpoch.get()) {
        if (configJson.isNullOrBlank()) {
            _tunnelStatusState.value = ConnectionState.DISCONNECTED
            return
        }
            if (isStoppingIntentionally.get() || tunnelEpoch.get() != expectedEpoch) return
            if (isRunning && hasActiveTunInterface()) return

            isStoppingIntentionally.set(false)
            _tunnelStatusState.value = ConnectionState.CONNECTING
            try {
                markTunnelMutation()
                var effectiveConfigJson: String = configJson
                var effectiveDisplayRemark = prefs.selectedServerRemark
                var activeAetherStartup = false
                if (isAetherNodeSelected() && AetherManager.isBinaryAvailable(this@AsanVpnService)) {
                    val ready = ensureAetherReadyForPrimary(forceFreshScan = false)
                    val repo = VpnRepository(this@AsanVpnService)
                    val aetherNode = AetherManager.createFreeAetherNode(latencyMs = AetherManager.lastLatencyMs)
                    if (ready) {
                        aetherFallbackActive.set(false)
                        aetherFailureStreak.set(0)
                        aetherHealthySinceMs.set(System.currentTimeMillis())
                        effectiveConfigJson = buildNodeConfig(aetherNode, forceUseAether = true)
                        effectiveDisplayRemark = AetherManager.AETHER_VIRTUAL_REMARK
                        activeAetherStartup = true
                    } else if (!isStoppingIntentionally.get()) {
                        val fallbackNode = pickBestFallbackPanelNode(repo)
                        if (fallbackNode != null) {
                            val backoffMs = scheduleAetherFallbackCooldown()
                            AetherManager.markDegraded(AetherDegradeReason.STARTUP_TIMEOUT, fallbackNode.remark)
                            AetherManager.stop()
                            com.asanvpn.app.service.psiphon.PsiphonManager.stop()
                            prefs.selectedServerRemark = fallbackNode.remark
                            effectiveDisplayRemark = fallbackNode.remark
                            effectiveConfigJson = buildNodeConfig(fallbackNode, forceUseAether = false)
                            AppLogger.logUser("⚠️ لینک رایگان serverless پاسخ نداد؛ اتصال سریع به سرور پشتیبانی [${fallbackNode.remark}]")
                        } else {
                            AppLogger.logUser("❌ لینک رایگان serverless پاسخ نداد و سرور جایگزینی یافت نشد")
                            _tunnelStatusState.value = ConnectionState.DISCONNECTED
                            prefs.isConnected = false
                            stopVpnTunnel(callStopSelf = true)
                            return
                        }
                    }
                } else {
                    AetherManager.stop()
                    aetherFallbackActive.set(false)
                }

                val pfd = buildAndEstablishVpnInterface()
                if (pfd == null) {
                    Log.e("AsanVpnService", "Builder.establish() returned null")
                    isRunning = false
                    _tunnelStatusState.value = ConnectionState.DISCONNECTED
                    prefs.isConnected = false
                    stopVpnTunnel(callStopSelf = true)
                    return
                }

                if (isStoppingIntentionally.get() || tunnelEpoch.get() != expectedEpoch) {
                    closeVpnInterfaceNow()
                    stopForegroundCompat()
                    return
                }

                V2RayCoreManager.stopLoopBounded(1800L)
                closeTrackedDupTunFds()
                val dupTunFd = duplicateTunFd(pfd)
                val coreStarted = V2RayCoreManager.startLoop(effectiveConfigJson, dupTunFd)
                markTunnelMutation()
                Log.i("AsanVpnService", "V2Ray Core started: $coreStarted on dupTunFd=$dupTunFd (aether=$activeAetherStartup)")

                if (!shouldCommitTunnelStart(expectedEpoch, tunnelEpoch.get(), isStoppingIntentionally.get(), coreStarted)) {
                    if (!coreStarted) {
                        Log.e("AsanVpnService", "CRITICAL: V2Ray Core failed to start! Tearing down tunnel...")
                        stopVpnTunnel(callStopSelf = true)
                    } else {
                        Log.i("AsanVpnService", "Tunnel start superseded by newer disconnect/connect epoch; rolling back")
                        if (isStoppingIntentionally.get()) {
                            stopVpnTunnel(callStopSelf = true)
                        } else {
                            closeVpnInterfaceNow()
                        }
                    }
                    return
                }

                lastHealthyPingAtMs.set(System.currentTimeMillis())
                isRunning = true
                _tunnelStatusState.value = ConnectionState.CONNECTED
                prefs.isConnected = true
                prefs.activeV2RayConfig = effectiveConfigJson
                specialModeVerifyAttempts.set(0)
                currentServerRemarkFlow.value = effectiveDisplayRemark
                currentServerPingFlow.value = if (activeAetherStartup) AetherManager.lastLatencyMs else prefs.selectedServerPing
                updateNotification(effectiveDisplayRemark, isRecovering = false)
                syncPsiphonDaemonState()
                startHealthMonitor()
                verifyActiveSpecialModes()

                // Periodic 5-minute PIN validity check (runs independently so speed tests never delay revocation detection)
                sessionValidatorJob?.cancel()
                sessionValidatorJob = serviceScope.launch {
                    val repo = VpnRepository(this@AsanVpnService)
                    while (isRunning && isActive) {
                        delay(SESSION_CHECK_INTERVAL_MS)
                        if (!isRunning || !isActive) break
                        if (verifyAndHandleSessionRevocation(repo, source = "periodic_5m")) {
                            break
                        }
                    }
                }

                // Separate periodic live panel priority sync & 1-hour background 1MB speed test in Auto mode
                hourlySpeedTestJob?.cancel()
                hourlySpeedTestJob = serviceScope.launch {
                    val repo = VpnRepository(this@AsanVpnService)
                    while (isRunning && isActive) {
                        delay(120_000L) // 2 minutes
                        if (!isRunning || !isActive) break
                        val pin = prefs.savedPin
                        if (pin.isNullOrBlank()) continue

                        val prevPanelsVer = prefs.lastSeenPanelsVersion
                        val res = repo.syncWithWorker(pin)
                        res.onSuccess { response ->
                            val versionChanged = com.asanvpn.app.util.PanelVersionPolicy.shouldRefreshForPanelsVersion(
                                response.panelsVersion,
                                prevPanelsVer
                            )
                            val nodes = response.nodes
                            if (!nodes.isNullOrEmpty() && prefs.isAutoServerMode) {
                                checkAndApplyPrioritySwitch(nodes, forceVersionRefresh = versionChanged)
                            }
                            if (isRunning && !isTvMode() && !shouldUseAetherAsPrimaryNow() &&
                                (prefs.isGeminiOptimizationEnabled || prefs.isPsiphonEnabled)
                            ) {
                                val curNode = getCurrentNodeOrNull(repo)
                                if (curNode != null) {
                                    val unlimited = prefs.isUnlimitedTier
                                    val freshGuard = if (unlimited) emptyList() else repo.getCachedGeminiGuardNodes()
                                    val allowGuard = !unlimited && prefs.isGeminiOptimizationEnabled
                                    val desiredGuardPort = V2RayConfigBuilder.resolveGuardGeminiNode(curNode, freshGuard, allowGuard)?.port ?: 0
                                    val desiredPsi = V2RayConfigBuilder.effectivePsiphonServices(
                                        node = curNode,
                                        psiphonEnabled = prefs.isPsiphonEnabled,
                                        psiphonServices = prefs.psiphonServices,
                                        guardGeminiNodes = freshGuard,
                                        geminiGuardEnabled = allowGuard,
                                        isTvMode = false,
                                        isUnlimitedTier = unlimited
                                    ).isNotEmpty()
                                    if (lastBuiltGuardPort >= 0 && (desiredGuardPort != lastBuiltGuardPort || desiredPsi != lastBuiltPsiphonActive)) {
                                        AppLogger.logUser("🔄 به‌روزرسانی مسیر هوشمند Gemini از سرور (${if (desiredGuardPort > 0) "VIP:$desiredGuardPort" else "Fallback"})")
                                        val updatedCfg = buildNodeConfig(curNode)
                                        prefs.activeV2RayConfig = updatedCfg
                                        switchVpnConfig(updatedCfg)
                                    }
                                }
                            }
                        }
                        res.onFailure { error ->
                            val revoked = shouldTriggerRevocationLogout(error)
                            if (revoked != null) {
                                handleRevokedSession(revoked.status, revoked.message)
                                return@launch
                            }
                        }

                        // Mobile-only broadcast notification polling while tunnel is active (10m throttle)
                        if (isRunning && isActive && !isTvMode() &&
                            com.asanvpn.app.util.BroadcastNotificationManager.isMobileEligible(applicationContext)
                        ) {
                            runCatching {
                                com.asanvpn.app.util.BroadcastNotificationManager.checkAndShowNotifications(
                                    context = applicationContext,
                                    minIntervalMs = 10L * 60_000L
                                )
                            }
                        }

                        // Hourly 1 MB speed test across top 10 lowest-latency links while Auto mode (non-Eco) is active
                        if (isRunning && isActive && prefs.isAutoServerMode &&
                            !prefs.isEconomyMode && !shouldUseAetherAsPrimaryNow() &&
                            (System.currentTimeMillis() - prefs.lastHourlySpeedTestAtMs >= PingTester.HOURLY_SPEED_TEST_INTERVAL_MS)
                        ) {
                            PingTester.runHourlyAutoSpeedTestCycle(
                                context = this@AsanVpnService,
                                onFasterWinner = { winner ->
                                    if (isRunning && prefs.isSpeedOptimizationEnabled && prefs.isAutoServerMode && !prefs.isEconomyMode && !shouldUseAetherAsPrimaryNow()) {
                                        AppLogger.logUser("🚀 پس از تست ساعتی: سوییچ خودکار به سرور پرسرعت‌تر [${winner.remark}]")
                                        prefs.selectedServerRemark = winner.remark
                                        if (winner.latencyMs > 0) prefs.selectedServerPing = winner.latencyMs
                                        currentServerRemarkFlow.value = winner.remark
                                        if (winner.latencyMs > 0) currentServerPingFlow.value = winner.latencyMs
                                        updateNotification(winner.remark, isRecovering = false)

                                        val newConfig = buildNodeConfig(winner)
                                        prefs.activeV2RayConfig = newConfig
                                        switchVpnConfig(newConfig)
                                    }
                                }
                            )
                        }
                    }
                }

                // Re-ensure foreground notification with updated server remark
                ensureForegroundStarted(prefs.selectedServerRemark, isRecoveringState = false)

            } catch (e: Exception) {
                if (e !is CancellationException) {
                    Log.e("AsanVpnService", "Exception starting VPN tunnel", e)
                }
                stopVpnTunnel(callStopSelf = true)
            }
    }

    private suspend fun recoverOrFailover(reason: String) {
        if (!isRunning || isStoppingIntentionally.get()) return
        if (!isRecovering.compareAndSet(false, true)) return

        try {
            val nowStart = System.currentTimeMillis()
            if (reason != "core_unexpected_shutdown" && (nowStart - lastRecoveryCompletedAtMs.get()) in 0L until 3000L) {
                return
            }

            if (!PingTester.isNetworkAvailable(this@AsanVpnService)) {
                _tunnelStatusState.value = ConnectionState.RECOVERING
                updateNotification(prefs.selectedServerRemark, isRecovering = true)
                return
            }

            _tunnelStatusState.value = ConnectionState.RECOVERING
            val currentRemark = prefs.selectedServerRemark
            updateNotification(currentRemark, isRecovering = true)

            val repo = VpnRepository(this@AsanVpnService)
            if (verifyAndHandleSessionRevocation(repo, source = "failover:$reason")) {
                return
            }
            val cachedNodes = repo.getCachedNodes()
            if (shouldUseAetherAsPrimaryNow()) {
                val anchorNode = getCurrentNodeOrNull(repo) ?: cachedNodes.firstOrNull()
                if (anchorNode != null && reason != "network_handoff") {
                    AppLogger.logUser("🔄 بازیابی مسیر Aether (MASQUE) بدون کش قبلی...")
                    val healed = ensureAetherReadyForPrimary(forceFreshScan = true)
                    if (healed && isRunning && !isStoppingIntentionally.get()) {
                        val aetherCfg = buildNodeConfig(anchorNode, forceUseAether = true)
                        if (softRestartCoreOnCurrentTunnel(aetherCfg, forceRecreateTun = false)) {
                            prefs.activeV2RayConfig = aetherCfg
                            currentServerRemarkFlow.value = AetherManager.AETHER_VIRTUAL_REMARK
                            currentServerPingFlow.value = AetherManager.lastLatencyMs
                            lastHealthyPingAtMs.set(System.currentTimeMillis())
                            _tunnelStatusState.value = ConnectionState.CONNECTED
                            updateNotification(AetherManager.AETHER_VIRTUAL_REMARK, isRecovering = false)
                            AppLogger.logUser("✅ اتصال Aether روی مسیر جدید برقرار شد (${AetherManager.lastLatencyMs}ms)")
                            return
                        }
                    }
                }
                fallbackFromAetherToPanel(AetherDegradeReason.INSTABILITY)
                return
            }

            val currentNode = cachedNodes.firstOrNull {
                it.remark.trim().equals(currentRemark.trim(), ignoreCase = true)
            }
            val currentConfig = currentNode?.let {
                buildNodeConfig(it)
            } ?: prefs.activeV2RayConfig

            // STAGE 1: Fast Same-Node Soft Restart (flushes half-open carrier CGNAT / QUIC / XHTTP sockets)
            if (!currentConfig.isNullOrBlank()) {
                AppLogger.logUser("🔄 بازیابی خودکار مسیر روی سرور [$currentRemark]...")
                AppLogger.logAdmin("Tunnel self-heal Stage 1 ($reason): soft-restarting [$currentRemark]")

                val preferTunRebuildFirst = (reason == "network_handoff")
                val stageAttempts = if (preferTunRebuildFirst) listOf(true) else listOf(false, true)
                for (forceTunRebuild in stageAttempts) {
                    if (!isRunning || isStoppingIntentionally.get()) break
                    val restarted = softRestartCoreOnCurrentTunnel(currentConfig, forceRecreateTun = forceTunRebuild)
                    if (restarted) {
                        delay(500L)
                        val verifiedPing = PingTester.testConnectedRealLatency(
                            timeoutMs = 2600L,
                            context = this@AsanVpnService,
                            node = currentNode
                        )
                        if (verifiedPing > 0) {
                            lastHealthyPingAtMs.set(System.currentTimeMillis())
                            prefs.selectedServerPing = verifiedPing
                            currentServerPingFlow.value = verifiedPing
                            _tunnelStatusState.value = ConnectionState.CONNECTED
                            updateNotification(currentRemark, isRecovering = false)
                            AppLogger.logUser("✅ اتصال روی سرور [$currentRemark] بازیابی شد (${verifiedPing}ms)")
                            AppLogger.logAdmin("Tunnel self-heal Stage 1 SUCCESS (tunRebuild=$forceTunRebuild) on [$currentRemark] (${verifiedPing}ms)")
                            return
                        }
                    }
                }
            }

            if (!isRunning || isStoppingIntentionally.get()) return

            // STAGE 2: Switch to lowest-latency working server
            // Manual Mode -> same panel only (no special filters); Auto Mode -> priority cascade with filters
            val isManualMode = !prefs.isAutoServerMode
            if (cachedNodes.isNotEmpty()) {
                AppLogger.logUser(
                    if (isManualMode) "⚠️ سرور دستی [$currentRemark] پاسخ نداد؛ یافتن کم‌تاخیرترین سرور همان پنل..."
                    else "⚠️ سرور [$currentRemark] پاسخ نداد؛ در حال انتخاب سریع‌ترین سرور جایگزین..."
                )
                val excluded = mutableSetOf<String>()
                var recoveredByFailover = false

                for (attempt in 1..2) {
                    if (!isRunning || isStoppingIntentionally.get()) break
                    val guardNodes = if (isTvMode() || prefs.isUnlimitedTier) emptyList() else repo.getCachedGeminiGuardNodes()
                    val replacementNode = PingTester.findNextWorkingNodeCascade(
                        allNodes = cachedNodes,
                        currentNodeRemark = currentRemark,
                        isGeminiOptimizationEnabled = if (isManualMode) false else shouldFilterPrimaryNodesForGemini(repo),
                        isVoiceCallOptimizationEnabled = if (isManualMode) false else prefs.isVoiceCallOptimizationEnabled,
                        restrictToSamePanelOnly = isManualMode,
                        excludeRemarks = excluded,
                        onStatusLog = { msg -> AppLogger.logUser(msg) },
                        subscriptionTier = prefs.subscriptionTier,
                        isManualMode = isManualMode,
                        enforceGeminiOnGoGuard = if (isManualMode) false else shouldEnforceGeminiOnGoGuard(),
                        preferredGuardNodes = guardNodes
                    ) ?: break

                    val newConfig = buildNodeConfig(replacementNode)
                    val switched = softRestartCoreOnCurrentTunnel(newConfig)
                    if (switched) {
                        delay(450L)
                        val verifyPing = PingTester.testConnectedRealLatency(
                            timeoutMs = 2600L,
                            context = this@AsanVpnService,
                            node = replacementNode
                        )
                        if (verifyPing > 0) {
                            val finalPing = verifyPing
                            prefs.selectedServerRemark = replacementNode.remark
                            prefs.selectedServerPing = finalPing
                            currentServerRemarkFlow.value = replacementNode.remark
                            currentServerPingFlow.value = finalPing
                            lastHealthyPingAtMs.set(System.currentTimeMillis())
                            _tunnelStatusState.value = ConnectionState.CONNECTED
                            updateNotification(replacementNode.remark, isRecovering = false)
                            verifyActiveSpecialModes()
                            AppLogger.logUser("🔄 اتصال به سرور [${replacementNode.remark}] منتقل و بازیابی شد (${finalPing}ms)")
                            AppLogger.logAdmin("Self-heal Stage 2 SUCCESS ($reason, attempt=$attempt): [${replacementNode.remark}] (${finalPing}ms)")
                            recoveredByFailover = true
                            break
                        }
                    }
                    excluded.add(replacementNode.remark.trim())
                }

                if (recoveredByFailover) {
                    repo.uploadTelemetryFireAndForget("failover_recovered")
                    return
                }
            }

            repo.uploadTelemetryFireAndForget("failover_exhausted")
            // If still unreachable (e.g., temporary upstream outage), stay honestly in RECOVERING rather than faking CONNECTED
            if (isRunning && !isStoppingIntentionally.get()) {
                _tunnelStatusState.value = ConnectionState.RECOVERING
                prefs.selectedServerPing = -1L
                currentServerPingFlow.value = -1L
                updateNotification(currentRemark, isRecovering = true)
                AppLogger.logUser("⚠️ در حال تلاش مجدد برای بازگردانی اینترنت...")
                AppLogger.logAdmin("Self-heal ($reason): waiting for next retry / network restore")
            }
        } catch (e: Exception) {
            if (e !is CancellationException) {
                Log.e("AsanVpnService", "recoverOrFailover error: ${e.message}", e)
            }
        } finally {
            lastRecoveryCompletedAtMs.set(System.currentTimeMillis())
            isRecovering.set(false)
        }
    }

    private fun startHealthMonitor() {
        healthMonitorJob?.cancel()
        healthMonitorJob = serviceScope.launch(Dispatchers.IO) {
            var lastPingTestTime = System.currentTimeMillis() + 4000L // 4s startup grace period
            var disconnectedSince = 0L
            var consecutiveFails = 0
            var xuiHighLatencyStreak = 0
            var lastDownlinkBytes = 0L
            val serviceUid = android.os.Process.myUid()
            val baseUidRx = android.net.TrafficStats.getUidRxBytes(serviceUid).coerceAtLeast(0L)
            val baseUidTx = android.net.TrafficStats.getUidTxBytes(serviceUid).coerceAtLeast(0L)
            var lastCheckTime = System.currentTimeMillis()
            var lastPsiphonCheckTime = System.currentTimeMillis()
            var psiphonHealthFailures = 0
            var aetherConsecutiveFails = 0
            var aetherHighLatencyStreak = 0
            var aetherSlowSpeedStreak = 0

            Log.i("AsanVpnService", "Self-Healing Health Monitor STARTED")

            while (isRunning && isActive) {
                try {
                    if (isRecovering.get() || configSwitchMutex.isLocked || shouldDeferHealthEvaluation()) {
                        consecutiveFails = 0
                        disconnectedSince = 0L
                        delay(1500L)
                        continue
                    }

                    // Detect dead native Go core or closed TUN descriptor immediately
                    if (!V2RayCoreManager.isRunning || !hasActiveTunInterface()) {
                        Log.w("AsanVpnService", "Health monitor detected dead core or missing TUN; initiating recovery")
                        recoverOrFailover("health_core_dead")
                        consecutiveFails = 0
                        disconnectedSince = 0L
                        lastPingTestTime = System.currentTimeMillis()
                        delay(1500L)
                        continue
                    }

                    val isNetworkUp = PingTester.isNetworkAvailable(this@AsanVpnService)
                    val currentRemark = prefs.selectedServerRemark
                    val repo = VpnRepository(this@AsanVpnService)
                    val currentNode = getCurrentNodeOrNull(repo)
                    if (!isNetworkUp) {
                        consecutiveFails = 0
                        disconnectedSince = 0L
                        prefs.selectedServerPing = -1L
                        currentServerPingFlow.value = -1L
                        if (_tunnelStatusState.value == ConnectionState.CONNECTED) {
                            _tunnelStatusState.value = ConnectionState.RECOVERING
                            updateNotification(currentRemark, isRecovering = true)
                        }
                        delay(2000L)
                        continue
                    }

                    val stats = V2RayCoreManager.queryTrafficStats()
                    val now = System.currentTimeMillis()
                    val timeDelta = (now - lastCheckTime).coerceAtLeast(1L)
                    lastCheckTime = now

                    val downlinkDelta = if (stats != null && lastDownlinkBytes > 0) {
                        (stats.downlinkBytes - lastDownlinkBytes).coerceAtLeast(0L)
                    } else {
                        0L
                    }
                    if (stats != null) {
                        lastDownlinkBytes = stats.downlinkBytes
                    }
                    val (widgetDownBytes, widgetUpBytes) = if (stats != null && (stats.downlinkBytes > 0L || stats.uplinkBytes > 0L)) {
                        stats.downlinkBytes to stats.uplinkBytes
                    } else {
                        val uidRx = android.net.TrafficStats.getUidRxBytes(serviceUid).coerceAtLeast(0L)
                        val uidTx = android.net.TrafficStats.getUidTxBytes(serviceUid).coerceAtLeast(0L)
                        (uidRx - baseUidRx).coerceAtLeast(0L) to (uidTx - baseUidTx).coerceAtLeast(0L)
                    }
                    if (!com.asanvpn.app.BuildConfig.IS_TV_EDITION &&
                        com.asanvpn.app.widget.AsanVpnWidgetUpdater.hasActiveWidgets(this@AsanVpnService)
                    ) {
                        runCatching {
                            com.asanvpn.app.widget.AsanVpnWidgetUpdater.updateTraffic(
                                this@AsanVpnService,
                                widgetDownBytes,
                                widgetUpBytes
                            )
                        }
                    }

                    val isTrafficFlowing = (downlinkDelta > 512L && timeDelta < 6000L)
                    val isDeferred = shouldDeferHealthEvaluation(nowMs = now)
                    if (isDeferred) {
                        // Pause failure accumulation while benchmark/switch grace is active without clearing already-recorded disconnected duration
                        lastPingTestTime = now
                        delay(2000L)
                        continue
                    }

                    val checkInterval = if (_tunnelStatusState.value == ConnectionState.RECOVERING) 5000L else HEALTH_PING_INTERVAL_MS
                    if (now - lastPingTestTime >= checkInterval) {
                        lastPingTestTime = now
                        val livePing = PingTester.testConnectedRealLatency(
                            timeoutMs = HEALTH_PING_TIMEOUT_MS,
                            context = this@AsanVpnService,
                            node = currentNode
                        )

                        // Aether -> Psiphon health, instability & slow-speed monitor
                        if (shouldUseAetherAsPrimaryNow()) {
                            val procHealthy = AetherManager.isRunningHealthy() &&
                                com.asanvpn.app.service.psiphon.PsiphonManager.isConnected
                            if (!procHealthy || livePing <= 0L) {
                                aetherConsecutiveFails++
                                if (aetherConsecutiveFails >= AetherFailoverPolicy.CONSECUTIVE_PING_FAIL_THRESHOLD) {
                                    aetherConsecutiveFails = 0
                                    aetherHighLatencyStreak = 0
                                    aetherSlowSpeedStreak = 0
                                    com.asanvpn.app.service.psiphon.PsiphonManager.stop()
                                    fallbackFromAetherToPanel(AetherDegradeReason.INSTABILITY)
                                    lastPingTestTime = System.currentTimeMillis()
                                    delay(2000L)
                                    continue
                                }
                            } else {
                                if (aetherHealthySinceMs.get() > 0L && now - aetherHealthySinceMs.get() >= 900_000L) {
                                    aetherFailureStreak.set(0)
                                }
                                val shouldCheckSpeed = livePing > AetherFailoverPolicy.MAX_ACCEPTABLE_LATENCY_MS &&
                                    downlinkDelta < 51_200L
                                val measuredSpeed = if (shouldCheckSpeed) {
                                    AetherManager.measureSocksDownloadSpeedMBs(
                                        socksPort = com.asanvpn.app.service.psiphon.PsiphonManager.activeSocksPort
                                    )
                                } else null
                                val eval = AetherFailoverPolicy.evaluateActiveHealth(
                                    snapshot = AetherFailoverPolicy.HealthSnapshot(livePing, measuredSpeed),
                                    prevConsecutiveFails = aetherConsecutiveFails,
                                    prevHighLatencyStreak = aetherHighLatencyStreak,
                                    prevSlowSpeedStreak = aetherSlowSpeedStreak
                                )
                                aetherConsecutiveFails = eval.nextConsecutiveFails
                                aetherHighLatencyStreak = eval.nextHighLatencyStreak
                                aetherSlowSpeedStreak = eval.nextSlowSpeedStreak
                                if (eval.shouldFallbackToPanel) {
                                    aetherConsecutiveFails = 0
                                    aetherHighLatencyStreak = 0
                                    aetherSlowSpeedStreak = 0
                                    com.asanvpn.app.service.psiphon.PsiphonManager.stop()
                                    fallbackFromAetherToPanel(eval.reason)
                                    lastPingTestTime = System.currentTimeMillis()
                                    delay(2000L)
                                    continue
                                }
                            }
                        } else if (AetherFailoverPolicy.shouldAttemptRecoveryProbe(
                                aetherEnabled = prefs.isAutoServerMode && prefs.isEconomyMode && AetherManager.isBinaryAvailable(this@AsanVpnService),
                                isCurrentlyOnFallback = aetherFallbackActive.get(),
                                nowMs = now,
                                cooldownUntilMs = aetherCooldownUntilMs.get()
                            )
                        ) {
                            aetherCooldownUntilMs.set(now + AetherFailoverPolicy.BASE_COOLDOWN_MS)
                            val probeNode = AetherManager.createFreeAetherNode()
                            val recoveredPing = PingTester.measureRealDelay(
                                node = probeNode,
                                timeoutMs = 15_000L,
                                context = this@AsanVpnService
                            )
                            if (recoveredPing in 1L..AetherFailoverPolicy.MIN_RECOVERY_PROMOTE_LATENCY_MS &&
                                isRunning && !isStoppingIntentionally.get()
                            ) {
                                AppLogger.logUser("⚡ مسیر رایگان serverless بازیابی شد (${recoveredPing}ms)؛ سوییچ خودکار به serverless...")
                                aetherFallbackActive.set(false)
                                aetherFailureStreak.set(0)
                                prefs.selectedServerRemark = AetherManager.AETHER_VIRTUAL_REMARK
                                prefs.selectedServerPing = recoveredPing
                                val aetherCfg = buildNodeConfig(
                                    AetherManager.createFreeAetherNode(latencyMs = recoveredPing),
                                    forceUseAether = true
                                )
                                prefs.activeV2RayConfig = aetherCfg
                                switchVpnConfig(aetherCfg)
                                lastPingTestTime = System.currentTimeMillis()
                                delay(2000L)
                                continue
                            }
                        }

                        if (livePing > 0) {
                            lastHealthyPingAtMs.set(System.currentTimeMillis())
                            prefs.selectedServerPing = livePing
                            currentServerPingFlow.value = livePing
                            consecutiveFails = 0
                            disconnectedSince = 0L
                            if (_tunnelStatusState.value != ConnectionState.CONNECTED) {
                                _tunnelStatusState.value = ConnectionState.CONNECTED
                                updateNotification(currentRemark, isRecovering = false)
                            }
                            Log.i("AsanVpnService", "Live Ping: $livePing ms (Remark: $currentRemark)")

                            val isNormal3xui = prefs.isAutoServerMode &&
                                com.asanvpn.app.util.PriorityManager.isNormalTier(prefs.subscriptionTier) &&
                                currentNode != null &&
                                com.asanvpn.app.util.PriorityManager.is3xuiNode(currentNode)
                            if (isNormal3xui) {
                                val xuiNode = currentNode!!
                                if (livePing > com.asanvpn.app.util.PriorityManager.NORMAL_3XUI_MAX_LATENCY_MS) {
                                    xuiHighLatencyStreak++
                                    if (xuiHighLatencyStreak >= 3) {
                                        xuiHighLatencyStreak = 0
                                        val allCached = repo.getCachedNodes()
                                        if (allCached.isNotEmpty()) {
                                            val guardNodes = if (isTvMode() || prefs.isUnlimitedTier) emptyList() else repo.getCachedGeminiGuardNodes()
                                            val eval = PingTester.evaluateNormal3xuiHealthAndFallback(
                                                context = this@AsanVpnService,
                                                allNodes = allCached,
                                                activeNode = xuiNode,
                                                isGeminiOptimizationEnabled = shouldFilterPrimaryNodesForGemini(repo),
                                                enforceGeminiOnGoGuard = shouldEnforceGeminiOnGoGuard(),
                                                isVoiceCallOptimizationEnabled = prefs.isVoiceCallOptimizationEnabled,
                                                preferredGuardNodes = guardNodes,
                                                forceFreshProbe = true
                                            )
                                            val switchTarget = eval.targetNode
                                            if (eval.decision != PingTester.NormalFallbackDecision.STAY_ON_CURRENT &&
                                                switchTarget != null && isRunning && prefs.isAutoServerMode
                                            ) {
                                                prefs.selectedServerRemark = switchTarget.remark
                                                if (switchTarget.latencyMs > 0) prefs.selectedServerPing = switchTarget.latencyMs
                                                currentServerRemarkFlow.value = switchTarget.remark
                                                if (switchTarget.latencyMs > 0) currentServerPingFlow.value = switchTarget.latencyMs
                                                updateNotification(switchTarget.remark, isRecovering = false)
                                                val newConfig = buildNodeConfig(switchTarget)
                                                prefs.activeV2RayConfig = newConfig
                                                switchVpnConfig(newConfig)
                                                lastPingTestTime = System.currentTimeMillis()
                                                delay(2000L)
                                                continue
                                            }
                                        }
                                    }
                                } else {
                                    xuiHighLatencyStreak = 0
                                }
                            } else {
                                xuiHighLatencyStreak = 0
                            }
                        } else if (!shouldDeferHealthEvaluation()) {
                            consecutiveFails++
                            if (disconnectedSince == 0L) {
                                disconnectedSince = now
                            }
                            if (consecutiveFails >= 2) {
                                prefs.selectedServerPing = -1L
                                currentServerPingFlow.value = -1L
                                if (_tunnelStatusState.value == ConnectionState.CONNECTED) {
                                    _tunnelStatusState.value = ConnectionState.RECOVERING
                                    updateNotification(currentRemark, isRecovering = true)
                                }
                            }
                            Log.w("AsanVpnService", "Live Ping failed ($consecutiveFails/$HEALTH_FAILURE_THRESHOLD consecutive): (Remark: $currentRemark)")
                        }
                    }

                    val triggerByNormalRule = shouldTriggerFailover(consecutiveFails, isTrafficFlowing, shouldDeferHealthEvaluation())
                    val triggerBySilenceDeadlock = !shouldDeferHealthEvaluation() &&
                        shouldBypassStaleTrafficSuppression(consecutiveFails, disconnectedSince, now)

                    if (triggerByNormalRule || triggerBySilenceDeadlock) {
                        val retryPing = PingTester.testConnectedRealLatency(
                            timeoutMs = HEALTH_RETRY_TIMEOUT_MS,
                            context = this@AsanVpnService,
                            node = currentNode
                        )
                        if (retryPing > 0) {
                            lastHealthyPingAtMs.set(System.currentTimeMillis())
                            prefs.selectedServerPing = retryPing
                            currentServerPingFlow.value = retryPing
                            consecutiveFails = 0
                            disconnectedSince = 0L
                            if (_tunnelStatusState.value != ConnectionState.CONNECTED) {
                                _tunnelStatusState.value = ConnectionState.CONNECTED
                                updateNotification(currentRemark, isRecovering = false)
                            }
                            Log.i("AsanVpnService", "Live Ping recovered on confirmation retry: $retryPing ms")
                        } else if (!shouldDeferHealthEvaluation()) {
                            recoverOrFailover(if (triggerBySilenceDeadlock) "silence_deadlock" else "health_threshold")
                            consecutiveFails = 0
                            disconnectedSince = 0L
                            lastDownlinkBytes = 0L
                            lastPingTestTime = System.currentTimeMillis()
                            delay(2000L)
                            continue
                        }
                    }

                    if (shouldRunPsiphonNow() && isRunning &&
                        com.asanvpn.app.service.psiphon.PsiphonManager.shouldRunNow &&
                        (System.currentTimeMillis() - lastPsiphonCheckTime >= 22_000L) &&
                        (System.currentTimeMillis() - com.asanvpn.app.service.psiphon.PsiphonManager.lastLaunchAtMs >= 20_000L)
                    ) {
                        lastPsiphonCheckTime = System.currentTimeMillis()
                        if (com.asanvpn.app.service.psiphon.PsiphonManager.isConnected) {
                            val checkStartedAtMs = System.currentTimeMillis()
                            var psiRes = PingTester.testLivePsiphonConnectivity(timeoutMs = 5000L)
                            if (!psiRes.isConnected || psiRes.latencyMs > 12_000L) {
                                // Allow time for Psiphon's 2-tunnel pool to auto-rebuild on transient stall before full region switch
                                delay(2500L)
                                if (!isRunning || isStoppingIntentionally.get() ||
                                    !shouldRunPsiphonNow() ||
                                    !com.asanvpn.app.service.psiphon.PsiphonManager.shouldRunNow
                                ) continue
                                val confirmStartedAtMs = System.currentTimeMillis()
                                val confirmRes = PingTester.testLivePsiphonConnectivity(timeoutMs = 5000L)
                                if (confirmRes.isConnected && confirmRes.latencyMs <= 12_000L) {
                                    psiRes = confirmRes
                                } else if (com.asanvpn.app.service.psiphon.PsiphonManager.lastTunnelEstablishedAtMs >= checkStartedAtMs &&
                                    com.asanvpn.app.service.psiphon.PsiphonManager.activeTunnelCount > 0 &&
                                    confirmStartedAtMs - checkStartedAtMs < 20_000L
                                ) {
                                    Log.i("AsanVpnService", "Psiphon rebuilt tunnel during health check; deferring region switch")
                                    continue
                                } else {
                                    val reason = if (!confirmRes.isConnected) confirmRes.message else "کندی سرور Psiphon (${confirmRes.latencyMs}ms)"
                                    Log.w("AsanVpnService", "Psiphon health check failed on confirm retry: $reason; switching immediately")
                                    psiphonHealthFailures = 0
                                    com.asanvpn.app.service.psiphon.PsiphonManager.switchToFastestServer(reason)
                                    continue
                                }
                            }
                            psiphonHealthFailures = 0
                            com.asanvpn.app.service.psiphon.PsiphonManager.updateVerifiedStatus(
                                psiRes.exitIp,
                                psiRes.countryCode,
                                psiRes.latencyMs
                            )
                        } else {
                            psiphonHealthFailures = 0
                        }
                    }

                    delay(1000L)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.e("AsanVpnService", "Error in health monitor loop: ${e.message}", e)
                    delay(2000L)
                }
            }
        }
    }

    /**
     * Immediately verifies active special filters (Voice Call STUN UDP and/or Gemini HTTP+GeoIP)
     * through the live Xray SOCKS5/HTTP proxy after connection or server switch.
     */
    private fun verifyActiveSpecialModes() {
        val aetherPrimary = shouldUseAetherAsPrimaryNow()
        val tvMode = isTvMode()
        val unlimited = prefs.isUnlimitedTier
        val checkVoice = !aetherPrimary && prefs.isVoiceCallOptimizationEnabled
        val checkGeminiRequested = !tvMode && !unlimited && (prefs.isGeminiOptimizationEnabled || aetherPrimary)
        val checkPsiphon = shouldRunPsiphonNow()
        val hasGuardNodes = !tvMode && !unlimited && VpnRepository(this).getCachedGeminiGuardNodes().isNotEmpty()
        val checkGuardGemini = checkGeminiRequested && hasGuardNodes
        if (!isRunning || (!checkVoice && !checkPsiphon && !checkGuardGemini)) {
            if (!checkPsiphon && !aetherPrimary) {
                com.asanvpn.app.service.psiphon.PsiphonManager.stop()
            }
            isVerifyingSpecialModes = false
            return
        }

        specialModeVerifyJob?.cancel()
        specialModeVerifyJob = serviceScope.launch(Dispatchers.IO) {
            isVerifyingSpecialModes = true
            try {
                delay(2500L)
                if (!isRunning || !isActive) return@launch

                val currentRemark = prefs.selectedServerRemark
                val repo = VpnRepository(this@AsanVpnService)
                val cachedNodes = repo.getCachedNodes()
                val currentNode = getCurrentNodeOrNull(repo) ?: return@launch

                com.asanvpn.app.data.NodeMetricsCache.init(this@AsanVpnService)
                val failedReasons = mutableListOf<String>()

                if (checkVoice) {
                    val cachedVoice = com.asanvpn.app.data.NodeMetricsCache.getVoiceCallCompatibility(currentNode)
                    val skipProbe = (cachedVoice == true && PingTester.isNativeUdpTransport(currentNode))
                    if (cachedVoice == false) {
                        failedReasons.add("تماس صوتی / UDP")
                    } else if (!skipProbe) {
                        var udpRes = PingTester.testLiveUdpConnectivity(timeoutMs = 4500L)
                        if (!udpRes.isSuccess && isRunning && isActive &&
                            (udpRes.message.contains("SOCKS5") || udpRes.message.contains("پروکسی"))
                        ) {
                            delay(800L)
                            udpRes = PingTester.testLiveUdpConnectivity(timeoutMs = 4500L)
                        }
                        com.asanvpn.app.data.NodeMetricsCache.saveVoiceCallCompatibility(currentNode, udpRes.isSuccess)
                        if (udpRes.isSuccess) {
                            AppLogger.logUser("🎙️ [${currentNode.remark}] عبور واقعی UDP/STUN تایید شد (${udpRes.latencyMs}ms)")
                        } else {
                            AppLogger.logUser("⚠️ [${currentNode.remark}] تست UDP/کلاب‌هاوس ناموفق: ${udpRes.message}")
                            failedReasons.add("تماس صوتی / UDP")
                        }
                    }
                }

                val guardNodes = if (isTvMode() || prefs.isUnlimitedTier) emptyList() else repo.getCachedGeminiGuardNodes()
                val activeGuard = V2RayConfigBuilder.resolveGuardGeminiNode(currentNode, guardNodes, checkGeminiRequested)
                if (activeGuard != null && isRunning && isActive) {
                    val gemRes = PingTester.testLiveGeminiConnectivity(timeoutMs = 9500L, activeNode = activeGuard)
                    if (gemRes.isSuccess) {
                        prefs.lastWorkingGuardPort = activeGuard.port
                        AppLogger.logUser("🛡️ [${currentNode.remark}] مسیر VIP برای Gemini تایید شد (${activeGuard.remark} • ${gemRes.latencyMs}ms)")
                    } else {
                        val curIdx = guardNodes.indexOfFirst { it.port == activeGuard.port }
                        val fallbackGuard = if (guardNodes.size > 1 && curIdx >= 0) {
                            guardNodes[(curIdx + 1) % guardNodes.size].takeIf { it.port != activeGuard.port }
                        } else {
                            guardNodes.firstOrNull { it.port != activeGuard.port }
                        }
                        if (fallbackGuard != null && specialModeVerifyAttempts.incrementAndGet() <= 4) {
                            AppLogger.logUser("⚠️ [${activeGuard.remark}] تست Gemini ناموفق؛ سوییچ خودکار VIP به [${fallbackGuard.remark}]...")
                            prefs.lastWorkingGuardPort = fallbackGuard.port
                            val newConfig = buildNodeConfig(currentNode)
                            prefs.activeV2RayConfig = newConfig
                            switchVpnConfig(newConfig)
                            return@launch
                        }
                    }
                } else if (checkGeminiRequested && isRunning && isActive &&
                    (V2RayConfigBuilder.isPrimaryNodeHealthyGuard(currentNode, guardNodes) ||
                        com.asanvpn.app.util.PriorityManager.isGoGuardNode(currentNode))
                ) {
                    val gemRes = PingTester.testLiveGeminiConnectivity(timeoutMs = 9500L, activeNode = currentNode)
                    if (gemRes.isSuccess) {
                        com.asanvpn.app.data.NodeMetricsCache.saveGeminiCompatibility(currentNode, true, gemRes.latencyMs)
                        prefs.lastWorkingGuardPort = currentNode.port
                        AppLogger.logUser("🛡️ [${currentNode.remark}] مسیر مستقیم VIP برای Gemini تایید شد (${gemRes.latencyMs}ms)")
                    } else {
                        com.asanvpn.app.data.NodeMetricsCache.saveGeminiCompatibility(currentNode, false, -1L)
                        val fallbackGuard = guardNodes.firstOrNull { it.port != currentNode.port }
                        if (prefs.isAutoServerMode && fallbackGuard != null && specialModeVerifyAttempts.incrementAndGet() <= 4) {
                            AppLogger.logUser("⚠️ [${currentNode.remark}] تست مستقیم Gemini ناموفق؛ سوییچ خودکار به [${fallbackGuard.remark}]...")
                            prefs.lastWorkingGuardPort = fallbackGuard.port
                            prefs.selectedServerRemark = fallbackGuard.remark
                            currentServerRemarkFlow.value = fallbackGuard.remark
                            updateNotification(fallbackGuard.remark, isRecovering = false)
                            val newConfig = buildNodeConfig(fallbackGuard)
                            prefs.activeV2RayConfig = newConfig
                            switchVpnConfig(newConfig)
                            return@launch
                        } else if (fallbackGuard != null) {
                            prefs.lastWorkingGuardPort = fallbackGuard.port
                            val newConfig = buildNodeConfig(currentNode)
                            prefs.activeV2RayConfig = newConfig
                            switchVpnConfig(newConfig)
                            return@launch
                        }
                    }
                }

                if (!checkPsiphon && !aetherPrimary) {
                    com.asanvpn.app.service.psiphon.PsiphonManager.stop()
                } else if (checkPsiphon && isRunning && isActive) {
                    var waitedMs = 0L
                    while (isRunning && isActive &&
                        com.asanvpn.app.service.psiphon.PsiphonManager.statusState.value != com.asanvpn.app.service.psiphon.PsiphonConnectionStatus.CONNECTED &&
                        waitedMs < 35_000L
                    ) {
                        delay(500L)
                        waitedMs += 500L
                    }
                    val psiStatus = com.asanvpn.app.service.psiphon.PsiphonManager.statusState.value
                    if (isRunning && isActive && psiStatus == com.asanvpn.app.service.psiphon.PsiphonConnectionStatus.CONNECTED) {
                        val psiRegion = com.asanvpn.app.service.psiphon.PsiphonManager.currentRegion ?: "?"
                        AppLogger.logUser("🌀 [${currentNode.remark}] مسیر Psiphon تایید شد ($psiRegion)")
                    } else if (isRunning && isActive && com.asanvpn.app.service.psiphon.PsiphonManager.isConnected) {
                        val psiRes = PingTester.testLivePsiphonConnectivity(timeoutMs = 9000L)
                        if (psiRes.isConnected && psiRes.latencyMs <= 8000L) {
                            com.asanvpn.app.service.psiphon.PsiphonManager.updateVerifiedStatus(
                                psiRes.exitIp,
                                psiRes.countryCode,
                                psiRes.latencyMs
                            )
                            AppLogger.logUser("🌀 [${currentNode.remark}] ${psiRes.message} تایید شد (${psiRes.latencyMs}ms)")
                        } else if (psiStatus != com.asanvpn.app.service.psiphon.PsiphonConnectionStatus.CONNECTING &&
                            psiStatus != com.asanvpn.app.service.psiphon.PsiphonConnectionStatus.SWITCHING
                        ) {
                            val reason = if (!psiRes.isConnected) psiRes.message else "سرور Psiphon کند است (${psiRes.latencyMs}ms)"
                            AppLogger.logUser("⚠️ [${currentNode.remark}] $reason؛ سوییچ خودکار به سرور سریع‌تر Psiphon...")
                            com.asanvpn.app.service.psiphon.PsiphonManager.switchToFastestServer(reason)
                        }
                    }
                }

                if (failedReasons.isNotEmpty() && isRunning && isActive) {
                    val reasonText = failedReasons.joinToString(" و ")
                    if (!prefs.isAutoServerMode) {
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            android.widget.Toast.makeText(
                                applicationContext,
                                "هشدار: سرور دستی [${currentNode.remark}] فاقد پشتیبانی از $reasonText است.",
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                        }
                        return@launch
                    }

                    if (specialModeVerifyAttempts.incrementAndGet() <= 4 && cachedNodes.isNotEmpty()) {
                        AppLogger.logUser("🔄 سرور [${currentNode.remark}] تست واقعی $reasonText را پاس نکرد؛ سوییچ خودکار به سرور سازگار...")
                        val replacementNode = PingTester.findNextWorkingNodeCascade(
                            allNodes = cachedNodes,
                            currentNodeRemark = currentRemark,
                            isGeminiOptimizationEnabled = false,
                            isVoiceCallOptimizationEnabled = checkVoice,
                            onStatusLog = { msg -> AppLogger.logUser(msg) }
                        )
                        if (replacementNode != null && isRunning && isActive) {
                            prefs.selectedServerRemark = replacementNode.remark
                            prefs.selectedServerPing = replacementNode.latencyMs
                            currentServerRemarkFlow.value = replacementNode.remark
                            currentServerPingFlow.value = replacementNode.latencyMs
                            updateNotification(replacementNode.remark, isRecovering = false)

                            val newConfig = buildNodeConfig(replacementNode)
                            prefs.activeV2RayConfig = newConfig
                            switchVpnConfig(newConfig)
                        } else {
                            AppLogger.logUser("⚠️ سرور جایگزین سازگار با $reasonText یافت نشد؛ اتصال فعلی حفظ شد.")
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w("AsanVpnService", "verifyActiveSpecialModes error: ${e.message}")
            } finally {
                isVerifyingSpecialModes = false
            }
        }
    }

    private var isPrioritySwitching = false

    private fun checkAndApplyPrioritySwitch(
        nodes: List<com.asanvpn.app.data.models.VpnNode>,
        forceVersionRefresh: Boolean = false
    ) {
        if (!isRunning || !prefs.isAutoServerMode || isPrioritySwitching || shouldUseAetherAsPrimaryNow() ||
            (prefs.isEconomyMode && !aetherFallbackActive.get())
        ) return

        val currentRemark = (prefs.selectedServerRemark ?: "").trim()
        val currentNode = nodes.firstOrNull {
            it.remark.trim().equals(currentRemark, ignoreCase = true)
        }
        val currentTier = currentNode?.panelPriority ?: 99
        val isNormalAccount = com.asanvpn.app.util.PriorityManager.isNormalTier(prefs.subscriptionTier)
        val currentIsGoGuard = currentNode != null && com.asanvpn.app.util.PriorityManager.isGoGuardNode(currentNode)

        val topPriority = nodes.mapNotNull { it.panelPriority }.minOrNull() ?: 1
        val shouldSwitch = topPriority < currentTier || (forceVersionRefresh && currentNode == null)
        if (shouldSwitch) {
            isPrioritySwitching = true
            prioritySwitchJob?.cancel()
            prioritySwitchJob = serviceScope.launch(Dispatchers.IO) {
                try {
                    val guardNodes = if (isTvMode() || prefs.isUnlimitedTier) emptyList() else VpnRepository(this@AsanVpnService).getCachedGeminiGuardNodes()
                    if (isNormalAccount && currentIsGoGuard) {
                        val activeGuardNode = currentNode!!
                        val eval = PingTester.evaluateNormal3xuiHealthAndFallback(
                            context = this@AsanVpnService,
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
                            restored != null && isRunning
                        ) {
                            AppLogger.logUser("🔄 بازگشت خودکار به پنل با اولویت بالاتر - سرور [${restored.remark}] (${restored.latencyMs}ms)")
                            prefs.selectedServerRemark = restored.remark
                            prefs.selectedServerPing = restored.latencyMs
                            currentServerRemarkFlow.value = restored.remark
                            currentServerPingFlow.value = restored.latencyMs
                            updateNotification(restored.remark, isRecovering = false)

                            val newConfig = buildNodeConfig(restored)
                            prefs.activeV2RayConfig = newConfig
                            switchVpnConfig(newConfig)
                        }
                        return@launch
                    }

                    val candidateNodes = nodes.filter { (it.panelPriority ?: 1) == topPriority }
                    val targetPanelName = candidateNodes.firstOrNull()?.panelName ?: "پنل اولویت $topPriority"

                    AppLogger.logUser("📡 اولویت پنل‌ها در داشبورد تغییر یافت؛ بررسی سرورهای $targetPanelName...")
                    AppLogger.logAdmin("Service: Live priority shift detected ($topPriority < $currentTier), testing $targetPanelName...")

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

                    if (replacementNode != null && isRunning) {
                        AppLogger.logUser("🔄 اتصال با موفقیت به $targetPanelName - سرور [${replacementNode.remark}] منتقل شد (تاخیر: ${replacementNode.latencyMs}ms)")
                        AppLogger.logAdmin("Service: Priority switch SUCCESS to [${replacementNode.remark}] in panel [$targetPanelName]")

                        prefs.selectedServerRemark = replacementNode.remark
                        prefs.selectedServerPing = replacementNode.latencyMs
                        currentServerRemarkFlow.value = replacementNode.remark
                        currentServerPingFlow.value = replacementNode.latencyMs
                        updateNotification(replacementNode.remark, isRecovering = false)

                        val newConfig = buildNodeConfig(replacementNode)
                        prefs.activeV2RayConfig = newConfig
                        switchVpnConfig(newConfig)
                    } else {
                        AppLogger.logUser("⚠️ سرورهای $targetPanelName در حال حاضر پاسخ ندادند؛ حفظ اتصال روی سرور فعلی [${currentRemark}]")
                    }
                } finally {
                    isPrioritySwitching = false
                }
            }
        }
    }

    private fun updateNotification(serverRemark: String? = null, isRecovering: Boolean = false) {
        if (!isRunning) return
        try {
            val notification = buildNotification(serverRemark, isRecovering)
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.w("AsanVpnService", "Could not update notification: ${e.message}")
        }
    }

    private fun stopVpnTunnel(callStopSelf: Boolean = true) {
        val stopEpoch = tunnelEpoch.incrementAndGet()
        Log.w("AsanVpnService", "stopVpnTunnel(callStopSelf=$callStopSelf) epoch=$stopEpoch start")
        isStoppingIntentionally.set(true)
        isRecovering.set(false)
        connectJob?.cancel()
        connectJob = null
        unexpectedRecoveryJob?.cancel()
        unexpectedRecoveryJob = null
        networkDebounceJob?.cancel()
        networkDebounceJob = null
        screenCheckJob?.cancel()
        screenCheckJob = null
        healthMonitorJob?.cancel()
        healthMonitorJob = null
        specialModeVerifyJob?.cancel()
        specialModeVerifyJob = null
        isVerifyingSpecialModes = false
        specialModeVerifyAttempts.set(0)
        sessionValidatorJob?.cancel()
        sessionValidatorJob = null
        hourlySpeedTestJob?.cancel()
        hourlySpeedTestJob = null
        prioritySwitchJob?.cancel()
        prioritySwitchJob = null
        isPrioritySwitching = false

        isRunning = false
        _tunnelStatusState.value = ConnectionState.DISCONNECTED
        _warpStatusState.value = WarpConnectionStatus.INACTIVE
        _warpStatusMessageFlow.value = null
        com.asanvpn.app.service.psiphon.PsiphonManager.stop()
        AetherManager.stop()
        aetherFallbackActive.set(false)
        prefs.isConnected = false
        currentServerPingFlow.value = 0L

        // 1. Close TUN interface FIRST so OS tears down tun0 immediately and Go TUN reader unblocks
        closeVpnInterfaceNow()

        // 2. Remove foreground notification immediately so UI and OS stay synchronized
        stopForegroundCompat()
        Log.w("AsanVpnService", "stopVpnTunnel: TUN closed & foreground removed (epoch=$stopEpoch)")

        // 3. Stop Go core asynchronously with a strict timeout off Main Thread, reap leaked dup /dev/tun FDs, then stopSelf()
        V2RayCoreManager.stopLoopAsync(timeoutMs = 1800L) {
            closeTrackedDupTunFds()
            Log.w("AsanVpnService", "stopVpnTunnel: core stop & tun fd reap done (epoch=$stopEpoch, currentEpoch=${tunnelEpoch.get()}, callStopSelf=$callStopSelf)")
            if (callStopSelf && tunnelEpoch.get() == stopEpoch) {
                try {
                    stopSelf()
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun onRevoke() {
        Log.w("AsanVpnService", "VPN permission revoked by system or another VPN app; stopping tunnel cleanly")
        super.onRevoke()
        stopVpnTunnel(callStopSelf = true)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (!isRunning || isStoppingIntentionally.get() || !prefs.isConnected) {
            Log.i("AsanVpnService", "App task removed while disconnected/idle; ensuring service stops cleanly")
            stopVpnTunnel(callStopSelf = true)
        }
    }

    override fun onDestroy() {
        unregisterPhysicalNetworkCallback()
        unregisterScreenOnReceiver()
        V2RayCoreManager.onUnexpectedShutdownListener = null
        serviceInstance = null
        stopVpnTunnel(callStopSelf = false)
        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun verifyAndHandleSessionRevocation(repo: VpnRepository, source: String): Boolean {
        val pin = prefs.savedPin
        if (pin.isNullOrBlank()) {
            Log.i("AsanVpnService", "No saved PIN found during $source check, stopping VPN tunnel")
            stopVpnTunnel(callStopSelf = true)
            return true
        }
        val checkResult = repo.checkSessionValidityWithMeta(pin)
        val failure = checkResult.exceptionOrNull()
        val revoked = shouldTriggerRevocationLogout(failure)
        if (revoked != null) {
            handleRevokedSession(revoked.status, revoked.message)
            return true
        }
        val incomingVer = checkResult.getOrNull()?.panelsVersion
        val prevVer = prefs.lastSeenPanelsVersion
        if (com.asanvpn.app.util.PanelVersionPolicy.shouldRefreshForPanelsVersion(incomingVer, prevVer)) {
            val shouldSwitch = com.asanvpn.app.util.PanelVersionPolicy.shouldForceSwitchOnPanelsVersion(
                isConnected = isRunning,
                isAutoServerMode = prefs.isAutoServerMode,
                isEconomyMode = prefs.isEconomyMode,
                isAetherPrimary = shouldUseAetherAsPrimaryNow(),
                versionChanged = true
            )
            if (shouldSwitch) {
                AppLogger.logUser("📡 تغییر اولویت پنل‌ها از سرور شناسایی شد؛ در حال به‌روزرسانی...")
                val syncRes = repo.syncWithWorker(pin)
                syncRes.onSuccess { resp ->
                    val freshNodes = resp.nodes
                    if (!freshNodes.isNullOrEmpty()) {
                        checkAndApplyPrioritySwitch(freshNodes, forceVersionRefresh = true)
                    }
                }
            } else if (incomingVer != null) {
                prefs.lastSeenPanelsVersion = incomingVer
            }
        }
        return false
    }

    private fun handleRevokedSession(status: String, message: String) {
        val resolvedMessage = message.takeIf { it.isNotBlank() }
            ?: PreferencesManager.defaultRevocationMessage(status)
        Log.w("AsanVpnService", "Session revoked ($status)! Killing VPN tunnel and notifying UI.")
        AppLogger.logUser("🔒 اشتراک شما لغو یا غیرفعال شد: $resolvedMessage")
        AppLogger.logAdmin("Session revoked in service (status=$status); disconnecting & logging out.")
        if (status in LOGOUT_REVOCATION_STATUSES) {
            prefs.clearAllForRevocation(status, resolvedMessage)
        } else {
            prefs.setPendingRevocation(status, resolvedMessage)
        }
        postRevocationNotification(resolvedMessage)
        _sessionRevokedFlow.tryEmit(RevokedSessionEvent(status, resolvedMessage))
        stopVpnTunnel(callStopSelf = true)
    }

    private fun postRevocationNotification(message: String) {
        try {
            createNotificationChannel()
            val openAppIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getActivity(this, 1, openAppIntent, piFlags)
            val notification = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
                .setContentTitle("ASAN VPN قطع شد")
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_REVOKED_ID, notification)
        } catch (se: SecurityException) {
            Log.w("AsanVpnService", "Skipping revocation notification (permission missing): ${se.message}")
        } catch (e: Exception) {
            Log.w("AsanVpnService", "Failed to post revocation notification: ${e.message}")
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "وضعیت اتصال ASAN VPN",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "نمایش وضعیت روشن بودن اینترنت امن"
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(serverRemark: String? = null, isRecoveringState: Boolean = false): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val openAppPendingIntent = PendingIntent.getActivity(
            this, 0, openAppIntent, piFlags
        )

        val disconnectIntent = Intent(this, AsanVpnService::class.java).apply {
            action = ACTION_DISCONNECT
        }
        val disconnectPendingIntent = PendingIntent.getService(
            this, 1, disconnectIntent, piFlags
        )

        val remark = serverRemark ?: prefs.selectedServerRemark
        val title = if (isRecoveringState) "ASAN VPN (در حال بازیابی اتصال...)" else "ASAN VPN روشن است"
        val content = when {
            isRecoveringState && remark.isNotBlank() -> "تلاش خودکار برای اتصال مجدد به: $remark"
            isRecoveringState -> "بررسی و بازیابی خودکار مسیر امن..."
            remark.isNotBlank() -> "متصل به: $remark"
            else -> "اینترنت شما امن و متصل است"
        }

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle(title)
            .setContentText(content)
            .setContentIntent(openAppPendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "قطع اتصال", disconnectPendingIntent)
            .setOngoing(true)
            .build()
    }
}
