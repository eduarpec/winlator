/*
 * SaggaOS beta 2.0 — Core Models Manager: LocalCircuitBreaker
 * Pattern based on resilience4j-kotlin (Mutex-guarded state machine)
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.models_manager

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class CircuitBreakerState {
    CLOSED,
    OPEN,
    HALF_OPEN
}

data class CircuitBreakerSnapshot(
    val name: String,
    val state: CircuitBreakerState = CircuitBreakerState.CLOSED,
    val consecutiveFailures: Int = 0,
    val lastFailureMessage: String? = null,
    val openedAtMs: Long = 0L,
    val openWaitDurationMs: Long = 15_000L
) {
    fun remainingOpenMs(nowMs: Long = System.currentTimeMillis()): Long {
        if (state != CircuitBreakerState.OPEN) return 0L
        return (openWaitDurationMs - (nowMs - openedAtMs)).coerceAtLeast(0L)
    }
}

class CircuitBreakerOpenException(message: String) : IllegalStateException(message)

/**
 * Coroutine-safe deterministic circuit breaker (CLOSED -> OPEN -> HALF_OPEN)
 * protecting Slot 2 hot-swaps against repeated OOM / load failures.
 * Never counts [CancellationException] as a failure.
 */
class LocalCircuitBreaker(
    val name: String = "slot2-hotswap",
    private val failureThreshold: Int = DEFAULT_FAILURE_THRESHOLD,
    private val openWaitDurationMs: Long = DEFAULT_OPEN_WAIT_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val mutex = Mutex()
    private var state: CircuitBreakerState = CircuitBreakerState.CLOSED
    private var consecutiveFailures: Int = 0
    private var openedAtMs: Long = 0L
    private var lastFailureMessage: String? = null

    private val _snapshot = MutableStateFlow(
        CircuitBreakerSnapshot(
            name = name,
            state = state,
            openWaitDurationMs = openWaitDurationMs
        )
    )
    val snapshot: StateFlow<CircuitBreakerSnapshot> = _snapshot.asStateFlow()

    suspend fun currentState(): CircuitBreakerState = mutex.withLock {
        refreshOpenTransitionLocked()
        state
    }

    suspend fun <T> execute(block: suspend () -> T): Result<T> {
        mutex.withLock {
            refreshOpenTransitionLocked()
            if (state == CircuitBreakerState.OPEN) {
                val remaining = (openWaitDurationMs - (clockMs() - openedAtMs)).coerceAtLeast(0L)
                return Result.failure(
                    CircuitBreakerOpenException("CircuitBreaker[$name] is OPEN (${remaining}ms remaining)")
                )
            }
        }

        return try {
            val value = block()
            recordSuccess()
            Result.success(value)
        } catch (ce: CancellationException) {
            // Never penalize cooperative coroutine cancellation
            throw ce
        } catch (t: Throwable) {
            recordFailure(t)
            Result.failure(t)
        }
    }

    suspend fun recordSuccess() = mutex.withLock {
        consecutiveFailures = 0
        state = CircuitBreakerState.CLOSED
        lastFailureMessage = null
        openedAtMs = 0L
        publishSnapshotLocked()
    }

    suspend fun recordFailure(error: Throwable) = mutex.withLock {
        consecutiveFailures += 1
        lastFailureMessage = error.message ?: error.javaClass.simpleName
        if (state == CircuitBreakerState.HALF_OPEN || consecutiveFailures >= failureThreshold) {
            state = CircuitBreakerState.OPEN
            openedAtMs = clockMs()
        }
        publishSnapshotLocked()
    }

    suspend fun reset() = mutex.withLock {
        consecutiveFailures = 0
        state = CircuitBreakerState.CLOSED
        openedAtMs = 0L
        lastFailureMessage = null
        publishSnapshotLocked()
    }

    private fun refreshOpenTransitionLocked() {
        if (state == CircuitBreakerState.OPEN) {
            val elapsed = clockMs() - openedAtMs
            if (elapsed >= openWaitDurationMs) {
                state = CircuitBreakerState.HALF_OPEN
                publishSnapshotLocked()
            }
        }
    }

    private fun publishSnapshotLocked() {
        _snapshot.value = CircuitBreakerSnapshot(
            name = name,
            state = state,
            consecutiveFailures = consecutiveFailures,
            lastFailureMessage = lastFailureMessage,
            openedAtMs = openedAtMs,
            openWaitDurationMs = openWaitDurationMs
        )
    }

    companion object {
        const val DEFAULT_FAILURE_THRESHOLD = 2
        const val DEFAULT_OPEN_WAIT_MS = 15_000L
    }
}
