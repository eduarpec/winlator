/*
 * SaggaOS — Derived from Winlator (https://github.com/brunodev85/winlator)
 * Original author: brunodev85
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.core

import android.app.ActivityManager
import android.content.Context

/**
 * Lightweight hardware telemetry helper for the SaggaOS CORE dashboard.
 */
object SystemTelemetry {

    data class MemorySnapshot(
        val totalMb: Long,
        val availableMb: Long,
        val usedMb: Long
    )

    fun readMemory(context: Context): MemorySnapshot {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        val totalMb = info.totalMem / (1024L * 1024L)
        val availMb = info.availMem / (1024L * 1024L)
        return MemorySnapshot(
            totalMb = totalMb,
            availableMb = availMb,
            usedMb = (totalMb - availMb).coerceAtLeast(0L)
        )
    }

    fun cpuCoreCount(): Int = Runtime.getRuntime().availableProcessors()
}
