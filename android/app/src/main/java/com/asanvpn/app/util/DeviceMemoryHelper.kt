package com.asanvpn.app.util

import android.app.ActivityManager
import android.content.Context
import android.system.Os
import com.asanvpn.app.ui.theme.isTvDevice

/**
 * Computes conservative Xray/Go memory tuning parameters for constrained devices
 * (Android TV boxes and phones with <= 2560 MiB RAM), inspired by Hiddify's
 * low-memory core profile.
 */
object DeviceMemoryHelper {

    const val LOW_RAM_THRESHOLD_MIB = 2560L

    data class MemoryTuningProfile(
        val isConstrained: Boolean,
        val totalRamMiB: Long,
        val bufferSizeKb: Int,
        val connIdleSec: Int,
        val goMemLimit: String?,
        val goGc: String?
    )

    fun resolveProfileForValues(totalRamMiB: Long, isTv: Boolean): MemoryTuningProfile {
        val lowRam = totalRamMiB in 1L..LOW_RAM_THRESHOLD_MIB
        val constrained = isTv || lowRam
        return if (constrained) {
            MemoryTuningProfile(
                isConstrained = true,
                totalRamMiB = totalRamMiB,
                bufferSizeKb = 512,
                connIdleSec = 180,
                goMemLimit = if (lowRam) "128MiB" else null,
                goGc = if (lowRam) "80" else null
            )
        } else {
            MemoryTuningProfile(
                isConstrained = false,
                totalRamMiB = totalRamMiB,
                bufferSizeKb = 1024,
                connIdleSec = 300,
                goMemLimit = null,
                goGc = null
            )
        }
    }

    fun getTotalRamMiB(context: Context?): Long {
        if (context == null) return 0L
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 0L
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            mi.totalMem / (1024L * 1024L)
        } catch (_: Exception) {
            0L
        }
    }

    fun resolveProfile(context: Context?): MemoryTuningProfile {
        val totalMiB = getTotalRamMiB(context)
        val tv = context != null && runCatching { isTvDevice(context) }.getOrDefault(false)
        return resolveProfileForValues(totalMiB, tv)
    }

    fun is32BitArmDevice(): Boolean {
        val abis = android.os.Build.SUPPORTED_ABIS ?: emptyArray()
        return abis.firstOrNull()?.contains("armeabi", ignoreCase = true) == true
    }

    /**
     * Applies conservative Go GC / soft memory ceiling before libv2ray loads/starts
     * on low-RAM Android TV and budget phones so background OOM kills are avoided.
     * Also disables Go async signal preemption on 32-bit ARM to prevent traceback unwind SIGABRTs.
     */
    fun applyGoRuntimeTuning(context: Context?): MemoryTuningProfile {
        if (is32BitArmDevice()) {
            runCatching { Os.setenv("GODEBUG", "asyncpreemptoff=1", false) }
        }
        val profile = resolveProfile(context)
        if (profile.isConstrained) {
            profile.goMemLimit?.let { runCatching { Os.setenv("GOMEMLIMIT", it, false) } }
            profile.goGc?.let { runCatching { Os.setenv("GOGC", it, false) } }
        }
        return profile
    }
}
