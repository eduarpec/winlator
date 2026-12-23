/*
 * SaggaOS beta 2.0 — Exponential Backoff Reconnector (Open WebUI socket.ts / machines pattern)
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.system

import kotlin.math.min
import kotlin.random.Random

/**
 * Deterministic exponential backoff scheduler (1s -> 2s -> 4s -> 8s -> 16s -> 30s)
 * with optional bounded jitter for terminal streams and local event/telemetry channels.
 */
class BackoffReconnector(
    private val initialDelayMs: Long = 1_000L,
    private val maxDelayMs: Long = 30_000L,
    private val factor: Double = 2.0,
    private val jitterFraction: Double = 0.10
) {
    private var attemptCount: Int = 0

    fun currentAttempt(): Int = attemptCount

    fun nextDelayMs(applyJitter: Boolean = true): Long {
        val raw = computeDelayForAttempt(attemptCount)
        attemptCount++
        if (!applyJitter || jitterFraction <= 0.0) return raw
        val maxJitter = (raw * jitterFraction).toLong().coerceAtLeast(1L)
        val delta = Random.nextLong(-maxJitter, maxJitter + 1L)
        return (raw + delta).coerceIn(initialDelayMs, maxDelayMs)
    }

    fun computeDelayForAttempt(attempt: Int): Long {
        var delay = initialDelayMs.toDouble()
        repeat(attempt.coerceAtLeast(0)) {
            delay = min(delay * factor, maxDelayMs.toDouble())
        }
        return delay.toLong().coerceIn(initialDelayMs, maxDelayMs)
    }

    fun reset() {
        attemptCount = 0
    }
}
