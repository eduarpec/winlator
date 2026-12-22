/*
 * SaggaOS beta 2.0 — Core Models Manager: ModeloGuardEngine
 * Deterministic < 2ms, 0 MB LLM guardian governing 2-slot RAM allocation & Slot 2 hot-swaps.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.models_manager

import com.saggaos.core.agents.AgentId
import com.saggaos.core.system.LoaderSlot
import com.saggaos.core.system.SaggaForegroundService
import kotlinx.coroutines.flow.StateFlow

enum class ModelTier(
    val preferredModelId: String,
    val slot: LoaderSlot,
    val allowHotSwap: Boolean
) {
    EXPRESS("qwen_2_5_0_5b", LoaderSlot.SLOT_1_FIXED, allowHotSwap = false),
    REASONING("gemma_3_4b", LoaderSlot.SLOT_2_DYNAMIC, allowHotSwap = true),
    RESEARCH("qwen_3_1_7b", LoaderSlot.SLOT_2_DYNAMIC, allowHotSwap = true)
}

data class GuardAllocationDecision(
    val agentId: AgentId,
    val tier: ModelTier,
    val slot: LoaderSlot,
    val modelKey: String,
    val allowHotSwap: Boolean,
    val threadMode: ThreadMode,
    val recommendedThreads: Int,
    val degraded: Boolean,
    val reason: String
)

/**
 * Deterministic resource guardian (< 2ms, 0 MB LLM):
 * - @orquesta & @runner -> always EXPRESS (qwen_2_5_0_5b, Slot 1 fixed, allowHotSwap = false)
 * - @axis & @code -> share REASONING (Gemma 3 4B, Slot 2, zero swap between direction & coding)
 * - @investigador -> RESEARCH (Qwen 3 1.7B, Slot 2 dynamic swap when FTS5 needs synthesis)
 * - Degrades cleanly to EXPRESS + POWER_SAVING if Linux is unhealthy, thermal/RAM unsafe,
 *   or Slot 2 LocalCircuitBreaker is OPEN.
 */
class ModeloGuardEngine(
    val thermalRamMonitor: ThermalRamMonitor,
    val slot2Breaker: LocalCircuitBreaker = LocalCircuitBreaker("slot2-hotswap")
) {
    val breakerSnapshot: StateFlow<CircuitBreakerSnapshot> = slot2Breaker.snapshot

    suspend fun evaluateAllocation(
        agentId: AgentId,
        linuxEngineHealthy: Boolean,
        nCtx: Int = 4096
    ): GuardAllocationDecision {
        val telemetry = thermalRamMonitor.snapshot(nCtx)
        val breakerState = slot2Breaker.currentState()

        // Slot 1 fixed resident agents: 0ms swap, never hot-swapped
        if (agentId == AgentId.ORQUESTA || agentId == AgentId.RUNNER) {
            return GuardAllocationDecision(
                agentId = agentId,
                tier = ModelTier.EXPRESS,
                slot = LoaderSlot.SLOT_1_FIXED,
                modelKey = ModelTier.EXPRESS.preferredModelId,
                allowHotSwap = false,
                threadMode = telemetry.recommendedThreadMode,
                recommendedThreads = telemetry.recommendedThreads,
                degraded = false,
                reason = "Slot 1 resident fixed model (${ModelTier.EXPRESS.preferredModelId})"
            )
        }

        // Guard degradation conditions for Slot 2 agents (@axis, @code, @investigador)
        if (!linuxEngineHealthy || breakerState == CircuitBreakerState.OPEN || !telemetry.isSafeForHeavySwap) {
            val cause = buildString {
                if (!linuxEngineHealthy) append("linuxEngineHealthy=false ")
                if (breakerState == CircuitBreakerState.OPEN) append("slot2Breaker=OPEN ")
                if (!telemetry.isSafeForHeavySwap) {
                    append(
                        "thermal=${telemetry.thermalLabel} batt=${telemetry.batteryTempC}C ram=${telemetry.availableRamMb}MB"
                    )
                }
            }.trim()

            SaggaForegroundService.log("[GUARD] Degrading $agentId -> EXPRESS/POWER_SAVING ($cause)")
            val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
            return GuardAllocationDecision(
                agentId = agentId,
                tier = ModelTier.EXPRESS,
                slot = LoaderSlot.SLOT_1_FIXED,
                modelKey = ModelTier.EXPRESS.preferredModelId,
                allowHotSwap = false,
                threadMode = ThreadMode.POWER_SAVING,
                recommendedThreads = (cores * ThreadMode.POWER_SAVING.threadRatio).toInt().coerceIn(2, cores),
                degraded = true,
                reason = "Degraded to EXPRESS: $cause"
            )
        }

        // @axis and @code share REASONING on Slot 2 (zero swap between direction & coding)
        val targetTier = when (agentId) {
            AgentId.AXIS, AgentId.CODE -> ModelTier.REASONING
            AgentId.INVESTIGADOR -> ModelTier.RESEARCH
            AgentId.ORQUESTA, AgentId.RUNNER -> ModelTier.EXPRESS
        }

        return GuardAllocationDecision(
            agentId = agentId,
            tier = targetTier,
            slot = targetTier.slot,
            modelKey = targetTier.preferredModelId,
            allowHotSwap = targetTier.allowHotSwap,
            threadMode = telemetry.recommendedThreadMode,
            recommendedThreads = telemetry.recommendedThreads,
            degraded = false,
            reason = "Approved ${targetTier.name} (${targetTier.preferredModelId}) on ${targetTier.slot.name}"
        )
    }

    /**
     * Wraps any Slot 2 dynamic swap operation inside the Mutex-guarded LocalCircuitBreaker.
     */
    suspend fun <T> executeProtectedSwap(swapAction: suspend () -> T): Result<T> {
        return slot2Breaker.execute(swapAction)
    }
}
