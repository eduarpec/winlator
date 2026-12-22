/*
 * SaggaOS beta 2.0 — Core Models Manager: ThermalRamMonitor
 * Pattern based on llama.cpp-android + thermalx-monitor (rootless /proc/meminfo + PowerManager)
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.models_manager

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import java.io.File

enum class ThreadMode(val threadRatio: Float, val displayName: String) {
    PERFORMANCE(0.75f, "PERFORMANCE"),
    BALANCED(0.50f, "BALANCED"),
    POWER_SAVING(0.25f, "POWER_SAVING")
}

data class ThermalRamSnapshot(
    val totalRamBytes: Long,
    val availableRamBytes: Long,
    val thermalStatus: Int,
    val thermalLabel: String,
    val batteryTempC: Float,
    val recommendedThreadMode: ThreadMode,
    val recommendedThreads: Int,
    val maxModelBytesAt4kCtx: Long,
    val isSafeForHeavySwap: Boolean
) {
    val totalRamMb: Long get() = totalRamBytes / (1024L * 1024L)
    val availableRamMb: Long get() = availableRamBytes / (1024L * 1024L)
    val maxModelMbAt4kCtx: Long get() = maxModelBytesAt4kCtx / (1024L * 1024L)
}

/**
 * Deterministic rootless RAM & Thermal telemetry reader (< 1 ms).
 * Reads MemAvailable directly from /proc/meminfo, thermal status from PowerManager,
 * and battery temperature from ACTION_BATTERY_CHANGED to prevent Android LMK kills.
 */
class ThermalRamMonitor(private val context: Context) {

    fun snapshot(nCtx: Int = 4096): ThermalRamSnapshot {
        val memInfo = readProcMemInfo()
        val thermalStatus = readThermalStatus()
        val batteryTempC = readBatteryTemperatureC()
        val mode = recommendThreadMode(thermalStatus, batteryTempC, memInfo.availableBytes)
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        val threads = (cores * mode.threadRatio).toInt().coerceIn(2, cores)
        val maxModelBytes = calculateMaxModelBytes(memInfo.availableBytes, nCtx)
        val safeHeavy = isSafeForHeavySwap(
            thermalStatus = thermalStatus,
            batteryTempC = batteryTempC,
            availableRamBytes = memInfo.availableBytes
        )

        return ThermalRamSnapshot(
            totalRamBytes = memInfo.totalBytes,
            availableRamBytes = memInfo.availableBytes,
            thermalStatus = thermalStatus,
            thermalLabel = thermalStatusLabel(thermalStatus),
            batteryTempC = batteryTempC,
            recommendedThreadMode = mode,
            recommendedThreads = threads,
            maxModelBytesAt4kCtx = maxModelBytes,
            isSafeForHeavySwap = safeHeavy
        )
    }

    /**
     * Computes the safe maximum GGUF memory footprint by deducting KV cache overhead
     * plus a mandatory 512 MB Android OS cushion to prevent LMK eviction.
     */
    fun calculateMaxModelBytes(availableRamBytes: Long, nCtx: Int): Long {
        val kvCacheBytes = nCtx.toLong().coerceAtLeast(512L) * KV_CACHE_BYTES_PER_TOKEN
        val usable = availableRamBytes - kvCacheBytes - OS_CUSHION_BYTES
        return usable.coerceAtLeast(0L)
    }

    fun recommendThreadMode(
        thermalStatus: Int = readThermalStatus(),
        batteryTempC: Float = readBatteryTemperatureC(),
        availableRamBytes: Long = readProcMemInfo().availableBytes
    ): ThreadMode {
        val availableMb = availableRamBytes / (1024L * 1024L)
        return when {
            thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE ||
                batteryTempC >= 43.0f ||
                availableMb < 2_200L -> ThreadMode.POWER_SAVING

            thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE ||
                batteryTempC >= 39.5f ||
                availableMb < 3_500L -> ThreadMode.BALANCED

            else -> ThreadMode.PERFORMANCE
        }
    }

    /**
     * Heavy Slot 2 swap (e.g. Gemma 3 4B <-> Qwen 3 1.7B) is only safe when:
     * thermal < SEVERE, batteryTemp < 43.0 C, and availableRam >= 2800 MB.
     */
    fun isSafeForHeavySwap(
        thermalStatus: Int = readThermalStatus(),
        batteryTempC: Float = readBatteryTemperatureC(),
        availableRamBytes: Long = readProcMemInfo().availableBytes
    ): Boolean {
        val availableMb = availableRamBytes / (1024L * 1024L)
        return thermalStatus < PowerManager.THERMAL_STATUS_SEVERE &&
            batteryTempC < HEAVY_SWAP_MAX_BATTERY_TEMP_C &&
            availableMb >= HEAVY_SWAP_MIN_RAM_MB
    }

    private data class ProcMemInfo(val totalBytes: Long, val availableBytes: Long)

    private fun readProcMemInfo(): ProcMemInfo {
        var totalKb = 0L
        var availableKb = 0L
        var freeKb = 0L
        runCatching {
            File("/proc/meminfo").useLines { lines ->
                for (line in lines) {
                    when {
                        line.startsWith("MemTotal:") -> totalKb = parseMemInfoKb(line)
                        line.startsWith("MemAvailable:") -> availableKb = parseMemInfoKb(line)
                        line.startsWith("MemFree:") -> freeKb = parseMemInfoKb(line)
                    }
                    if (totalKb > 0L && availableKb > 0L) break
                }
            }
        }
        val effectiveAvailKb = if (availableKb > 0L) availableKb else freeKb
        return ProcMemInfo(
            totalBytes = totalKb * 1024L,
            availableBytes = effectiveAvailKb * 1024L
        )
    }

    private fun parseMemInfoKb(line: String): Long {
        val parts = line.trim().split(Regex("\\s+"))
        return parts.getOrNull(1)?.toLongOrNull() ?: 0L
    }

    private fun readThermalStatus(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return PowerManager.THERMAL_STATUS_NONE
        return runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
        }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)
    }

    private fun readBatteryTemperatureC(): Float {
        return runCatching {
            val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tenthsC = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 300) ?: 300
            tenthsC / 10f
        }.getOrDefault(30.0f)
    }

    private fun thermalStatusLabel(status: Int): String = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "NONE"
        PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
        PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
        PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
        PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
        else -> "UNKNOWN($status)"
    }

    companion object {
        const val OS_CUSHION_BYTES: Long = 512L * 1024L * 1024L
        const val HEAVY_SWAP_MIN_RAM_MB: Long = 2_800L
        const val HEAVY_SWAP_MAX_BATTERY_TEMP_C: Float = 43.0f
        // Conservative FP16 KV-cache budget per token for ~4B GQA models (~96 KB/token)
        private const val KV_CACHE_BYTES_PER_TOKEN: Long = 96L * 1024L
    }
}
