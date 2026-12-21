/*
 * SaggaOS — Axis Identity Memory Store (Layer 3: core/axis_persona)
 * Persists continuity across model swaps (Llama <-> Qwen 1.5 <-> Qwen 3.5).
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.core.axis_persona

import android.content.Context
import com.saggaos.app.core.PosixFileUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class AxisMemoryTurn(
    val userPrompt: String,
    val axisResponse: String,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Lightweight persistent memory for Axis stored in <app_files>/axis_memory.json.
 * Keeps Axis's identity and recent context consistent regardless of which blind model runs behind it.
 */
class AxisMemoryStore(context: Context) {

    private val memoryFile = File(context.filesDir, MEMORY_FILE_NAME)
    private val turns = ArrayDeque<AxisMemoryTurn>()

    suspend fun load(): List<AxisMemoryTurn> = withContext(Dispatchers.IO) {
        val raw = PosixFileUtils.readString(memoryFile) ?: return@withContext emptyList()
        runCatching {
            val arr = JSONArray(raw)
            turns.clear()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                turns.addLast(
                    AxisMemoryTurn(
                        userPrompt = obj.optString("user"),
                        axisResponse = obj.optString("axis"),
                        timestampMs = obj.optLong("ts", 0L)
                    )
                )
            }
            while (turns.size > MAX_STORED_TURNS) turns.removeFirst()
            turns.toList()
        }.getOrDefault(emptyList())
    }

    suspend fun recordTurn(userPrompt: String, axisResponse: String) = withContext(Dispatchers.IO) {
        turns.addLast(AxisMemoryTurn(userPrompt = userPrompt, axisResponse = axisResponse))
        while (turns.size > MAX_STORED_TURNS) turns.removeFirst()
        persist()
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        turns.clear()
        PosixFileUtils.deleteRecursively(memoryFile)
    }

    fun buildCompactContext(maxTurns: Int = 4): String {
        if (turns.isEmpty()) return ""
        return turns.takeLast(maxTurns).joinToString("\n") { turn ->
            "User: ${turn.userPrompt.take(220)}\nAxis: ${turn.axisResponse.take(320)}"
        }
    }

    private fun persist() {
        val arr = JSONArray()
        turns.forEach { t ->
            arr.put(
                JSONObject().apply {
                    put("user", t.userPrompt)
                    put("axis", t.axisResponse)
                    put("ts", t.timestampMs)
                }
            )
        }
        PosixFileUtils.writeString(memoryFile, arr.toString(2))
    }

    companion object {
        private const val MEMORY_FILE_NAME = "axis_memory.json"
        private const val MAX_STORED_TURNS = 24
    }
}
