package com.asanvpn.app.service.v2ray

import android.content.Context
import android.util.Log
import go.Seq
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

object V2RayCoreManager {

    private const val TAG = "V2RayCoreManager"
    private val initialized = AtomicBoolean(false)
    private val expectedShutdown = AtomicBoolean(false)

    @Volatile
    var onUnexpectedShutdownListener: (() -> Unit)? = null

    private val coreOpLock = ReentrantLock()
    private val workerLock = Any()

    private fun newCoreWorker(): ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "V2RayCoreLifecycle").apply { isDaemon = true }
    }

    @Volatile
    private var coreWorker: ExecutorService = newCoreWorker()

    private val stopDispatchExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "V2RayStopDispatcher").apply { isDaemon = true }
    }

    private val shutdownNotifyExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "V2RayShutdownNotifier").apply { isDaemon = true }
    }
    private val measureDelayExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "V2RayBoundedDelay").apply { isDaemon = true }
    }

    internal fun <T> runBoundedWithTimeout(
        executor: ExecutorService,
        timeoutMs: Long,
        onTimeout: () -> Unit,
        block: () -> T
    ): T? {
        val future = executor.submit<T> { block() }
        return try {
            future.get(timeoutMs.coerceAtLeast(100L), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(false)
            onTimeout()
            null
        } catch (_: Exception) {
            null
        }
    }

    internal fun dispatchCoreShutdownEvent(isExpected: Boolean, listener: (() -> Unit)?) {
        if (!isExpected) {
            listener?.let { cb ->
                shutdownNotifyExecutor.execute {
                    try {
                        cb()
                    } catch (e: Exception) {
                        Log.w(TAG, "Unexpected shutdown callback error: ${e.message}")
                    }
                }
            }
        }
    }

    private val callbackHandler = object : CoreCallbackHandler {
        override fun startup(): Long {
            expectedShutdown.set(false)
            Log.i(TAG, "V2Ray Core started successfully")
            return 0L
        }

        override fun shutdown(): Long {
            val wasExpected = expectedShutdown.getAndSet(false)
            Log.i(TAG, "V2Ray Core stopped (expected=$wasExpected)")
            dispatchCoreShutdownEvent(wasExpected, onUnexpectedShutdownListener)
            return 0L
        }

        override fun onEmitStatus(status: Long, msg: String?): Long {
            Log.d(TAG, "V2Ray Status [$status]: $msg")
            return 0L
        }
    }

    @Volatile
    private var _coreController: CoreController? = null

    private fun getOrCreateCoreController(): CoreController {
        _coreController?.let { return it }
        return synchronized(workerLock) {
            _coreController ?: Libv2ray.newCoreController(callbackHandler).also { _coreController = it }
        }
    }

    private fun rotateCoreControllerAndWorker(reason: String) {
        synchronized(workerLock) {
            try {
                coreWorker.shutdownNow()
            } catch (_: Exception) {
            }
            coreWorker = newCoreWorker()
            try {
                expectedShutdown.set(true)
                _coreController = Libv2ray.newCoreController(callbackHandler)
            } catch (e: Exception) {
                _coreController = null
                Log.e(TAG, "Failed rotating CoreController ($reason): ${e.message}")
            }
        }
        Log.w(TAG, "Rotated stuck V2Ray core worker/controller ($reason)")
    }

    fun initCore(context: Context) {
        if (initialized.compareAndSet(false, true)) {
            try {
                com.asanvpn.app.util.DeviceMemoryHelper.applyGoRuntimeTuning(context)
                Seq.setContext(context.applicationContext)
                val assetDir = context.getDir("assets", Context.MODE_PRIVATE)

                // Copy geoip.dat & geosite.dat from apk assets if missing
                copyAssetIfMissing(context, "geoip.dat", assetDir)
                copyAssetIfMissing(context, "geosite.dat", assetDir)

                Libv2ray.initCoreEnv(assetDir.absolutePath, "")
                Log.i(TAG, "V2Ray Core Env Initialized: ${Libv2ray.checkVersionX()}")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize V2Ray core environment", e)
                initialized.set(false)
            }
        }
    }

    private fun copyAssetIfMissing(context: Context, fileName: String, targetDir: File) {
        val targetFile = File(targetDir, fileName)
        if (!targetFile.exists() || targetFile.length() == 0L) {
            try {
                context.assets.open(fileName).use { input ->
                    FileOutputStream(targetFile).use { output ->
                        input.copyTo(output)
                    }
                }
                Log.i(TAG, "Copied asset $fileName to ${targetFile.absolutePath}")
            } catch (e: Exception) {
                Log.e(TAG, "Could not copy asset $fileName: ${e.message}")
            }
        }
    }

    fun startLoop(configJson: String, tunFd: Int): Boolean {
        val locked = coreOpLock.tryLock(3500L, TimeUnit.MILLISECONDS)
        if (!locked) {
            Log.w(TAG, "startLoop timed out waiting on coreOpLock; rotating core controller to prevent deadlock")
            rotateCoreControllerAndWorker("start_lock_timeout")
        }
        return try {
            val worker = synchronized(workerLock) { coreWorker }
            val controller = getOrCreateCoreController()
            val startTimeoutMs = if (com.asanvpn.app.BuildConfig.IS_TV_EDITION) 20_000L else 14_000L
            val started = runBoundedWithTimeout(
                executor = worker,
                timeoutMs = startTimeoutMs,
                onTimeout = { rotateCoreControllerAndWorker("startLoop_jni_timeout") }
            ) {
                try {
                    if (controller.isRunning) {
                        Log.w(TAG, "Core already running, stopping first")
                        expectedShutdown.set(true)
                        controller.stopLoop()
                    }
                    expectedShutdown.set(false)
                    com.asanvpn.app.service.PingTester.onCoreRestarted()
                    controller.startLoop(configJson, tunFd)
                    com.asanvpn.app.service.PingTester.onCoreRestarted()
                    controller.isRunning
                } catch (e: Exception) {
                    expectedShutdown.set(false)
                    Log.e(TAG, "Failed to start V2Ray loop", e)
                    false
                }
            }
            started == true
        } finally {
            if (locked) {
                coreOpLock.unlock()
            }
        }
    }

    fun stopLoopBounded(timeoutMs: Long = 1800L): Boolean {
        expectedShutdown.set(true)
        val controller = _coreController ?: return true
        val worker = synchronized(workerLock) { coreWorker }
        val stoppedCleanly = runBoundedWithTimeout(
            executor = worker,
            timeoutMs = timeoutMs,
            onTimeout = { rotateCoreControllerAndWorker("stopLoop_jni_timeout_${timeoutMs}ms") }
        ) {
            try {
                if (controller.isRunning) {
                    expectedShutdown.set(true)
                    controller.stopLoop()
                }
                true
            } catch (e: Exception) {
                Log.e(TAG, "Error stopping V2Ray loop", e)
                true
            } finally {
                com.asanvpn.app.service.PingTester.onCoreRestarted()
            }
        }
        return stoppedCleanly == true
    }

    fun stopLoop() {
        stopLoopBounded(1800L)
    }

    fun stopLoopAsync(timeoutMs: Long = 1800L, onComplete: (() -> Unit)? = null) {
        expectedShutdown.set(true)
        stopDispatchExecutor.execute {
            try {
                stopLoopBounded(timeoutMs)
            } finally {
                com.asanvpn.app.service.PingTester.onCoreRestarted()
                try {
                    onComplete?.invoke()
                } catch (e: Exception) {
                    Log.w(TAG, "stopLoopAsync onComplete warning: ${e.message}")
                }
            }
        }
    }

    val isRunning: Boolean
        get() = try {
            _coreController?.isRunning == true
        } catch (e: Exception) {
            false
        }

    fun measureOutboundDelay(configJson: String, url: String = "https://cp.cloudflare.com/generate_204"): Long {
        return try {
            Libv2ray.measureOutboundDelay(configJson, url)
        } catch (e: Exception) {
            -1L
        }
    }

    data class TrafficSnapshot(val downlinkBytes: Long, val uplinkBytes: Long)

    fun queryTrafficStats(): TrafficSnapshot? {
        return try {
            val controller = _coreController ?: return null
            if (!controller.isRunning) return null
            val raw = runBoundedWithTimeout(
                executor = measureDelayExecutor,
                timeoutMs = 1500L,
                onTimeout = {}
            ) {
                try {
                    if (controller.isRunning) controller.queryAllOutboundTrafficStats() else null
                } catch (_: Exception) {
                    null
                }
            } ?: return null
            var up = 0L
            var down = 0L
            raw.lines().forEach { line ->
                val parts = line.split(":")
                if (parts.size >= 2) {
                    val key = parts[0].trim().lowercase()
                    val value = parts[1].trim().toLongOrNull() ?: 0L
                    if (key.contains("downlink")) {
                        down += value
                    } else if (key.contains("uplink")) {
                        up += value
                    }
                }
            }
            TrafficSnapshot(down, up)
        } catch (e: Exception) {
            null
        }
    }

    @JvmOverloads
    fun measureDelay(
        url: String = "https://cp.cloudflare.com/generate_204",
        timeoutMs: Long = 2800L
    ): Long {
        return try {
            val controller = _coreController ?: return -1L
            if (!controller.isRunning) return -1L
            val future = measureDelayExecutor.submit<Long> {
                try {
                    if (controller.isRunning) controller.measureDelay(url) else -1L
                } catch (_: Exception) {
                    -1L
                }
            }
            try {
                future.get(timeoutMs.coerceIn(500L, 6000L), TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                future.cancel(true)
                -1L
            } catch (_: Exception) {
                -1L
            }
        } catch (e: Exception) {
            -1L
        }
    }
}
