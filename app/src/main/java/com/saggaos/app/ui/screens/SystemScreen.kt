/*
 * SaggaOS beta 2.0 — System Tab (Live ThermalRamMonitor, LocalCircuitBreaker & SaggaForegroundService Logs)
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.saggaos.app.service.AiEngineRepository
import com.saggaos.app.ui.theme.SaggaColors
import com.saggaos.core.agents.SaggaAgentRegistry
import com.saggaos.core.models_manager.CircuitBreakerState
import com.saggaos.core.system.SaggaForegroundService
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun SystemScreen(agentRegistry: SaggaAgentRegistry) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val listState = rememberLazyListState()

    val breakerSnap by agentRegistry.slot2Breaker.snapshot.collectAsState()
    val fgsRunning by SaggaForegroundService.isRunning.collectAsState()
    val fgsLogs by SaggaForegroundService.logsFlow.collectAsState()
    val engineLogs by AiEngineRepository.logs.collectAsState()

    var telemetry by remember { mutableStateOf(agentRegistry.thermalRamMonitor.snapshot()) }
    var linuxHealthy by remember { mutableStateOf(agentRegistry.alpineLauncher.isHealthy()) }
    var errorsOnly by remember { mutableStateOf(false) }
    var copiedFeedback by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        while (true) {
            telemetry = agentRegistry.thermalRamMonitor.snapshot()
            linuxHealthy = agentRegistry.alpineLauncher.isHealthy()
            delay(2000L)
        }
    }

    val combinedLogs = remember(fgsLogs, engineLogs, errorsOnly) {
        val merged = (fgsLogs + engineLogs).takeLast(SaggaForegroundService.MAX_LOGS)
        if (!errorsOnly) merged else merged.filter { isSystemErrorLine(it) }
    }

    LaunchedEffect(combinedLogs.size) {
        if (combinedLogs.isNotEmpty()) {
            listState.animateScrollToItem(combinedLogs.lastIndex)
        }
    }

    val breakerColor = when (breakerSnap.state) {
        CircuitBreakerState.CLOSED -> SaggaColors.AccentTeal
        CircuitBreakerState.HALF_OPEN -> SaggaColors.AccentAmber
        CircuitBreakerState.OPEN -> SaggaColors.CrimsonError
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SaggaColors.Background)
    ) {
        // Studio Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "System & Telemetry",
                    color = SaggaColors.TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp
                )
                Text(
                    text = "ThermalRamMonitor • LocalCircuitBreaker • FGS Ring Logs",
                    color = SaggaColors.TextMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp
                )
            }

            SystemChip(
                label = if (fgsRunning) "Stop FGS" else "Start FGS",
                accent = if (fgsRunning) SaggaColors.CrimsonError else SaggaColors.AccentTeal,
                onClick = {
                    if (fgsRunning) SaggaForegroundService.stop(context)
                    else SaggaForegroundService.start(context)
                }
            )
        }

        HorizontalDivider(thickness = 0.75.dp, color = SaggaColors.BorderSubtle)

        // Telemetry & Circuit Breaker Cards
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Thermal & RAM Monitor Card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(SaggaColors.Surface)
                    .border(0.75.dp, SaggaColors.BorderSubtle, RoundedCornerShape(12.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "THERMAL & RAM (/proc/meminfo)",
                    color = SaggaColors.TextMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp
                )
                SystemMetricRow(
                    "MemAvailable",
                    "${telemetry.availableRamMb} / ${telemetry.totalRamMb} MB (Max4K: ${telemetry.maxModelMbAt4kCtx} MB)",
                    if (telemetry.availableRamMb >= 2800L) SaggaColors.AccentTeal else SaggaColors.AccentAmber
                )
                SystemMetricRow(
                    "Thermal / Batt",
                    "${telemetry.thermalLabel} • ${String.format(Locale.US, "%.1f", telemetry.batteryTempC)} °C",
                    if (telemetry.isSafeForHeavySwap) SaggaColors.TextPrimary else SaggaColors.CrimsonError
                )
                SystemMetricRow(
                    "Thread / Swap",
                    "${telemetry.recommendedThreadMode.displayName} (${telemetry.recommendedThreads}t) • Swap=${if (telemetry.isSafeForHeavySwap) "SAFE" else "GUARDED"}",
                    SaggaColors.Accent
                )
                SystemMetricRow(
                    "Alpine Runtime",
                    if (linuxHealthy) "HEALTHY (/bin/sh ready)" else "NEEDS_INIT",
                    if (linuxHealthy) SaggaColors.AccentTeal else SaggaColors.AccentAmber
                )
            }

            // LocalCircuitBreaker Card
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(SaggaColors.Surface)
                    .border(0.75.dp, SaggaColors.BorderSubtle, RoundedCornerShape(12.dp))
                    .padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(breakerColor)
                    )
                    Column {
                        Text(
                            text = "Slot 2 CircuitBreaker: ${breakerSnap.state.name}",
                            color = breakerColor,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 11.sp
                        )
                        Text(
                            text = "Failures: ${breakerSnap.consecutiveFailures}/2" +
                                (breakerSnap.lastFailureMessage?.let { " • $it" } ?: ""),
                            color = SaggaColors.TextMuted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (breakerSnap.state != CircuitBreakerState.CLOSED) {
                    SystemChip(
                        label = "Reset",
                        accent = SaggaColors.Accent,
                        onClick = { scope.launch { agentRegistry.slot2Breaker.reset() } }
                    )
                }
            }
        }

        // Ring Log Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(SaggaColors.Surface)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "SYSTEM LOG BUFFER (${combinedLogs.size}/${SaggaForegroundService.MAX_LOGS})",
                color = SaggaColors.TextSecondary,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SystemChip(
                    label = if (errorsOnly) "ERRORS" else "ALL",
                    accent = if (errorsOnly) SaggaColors.CrimsonError else SaggaColors.AccentAmber,
                    onClick = { errorsOnly = !errorsOnly }
                )
                SystemChip(
                    label = if (copiedFeedback) "COPIED" else "COPY",
                    accent = SaggaColors.AccentTeal,
                    onClick = {
                        clipboard.setText(AnnotatedString(combinedLogs.joinToString("\n")))
                        copiedFeedback = true
                    }
                )
                SystemChip(
                    label = "CLEAR",
                    accent = SaggaColors.TextMuted,
                    onClick = {
                        SaggaForegroundService.clearLogs()
                        AiEngineRepository.clearLogs()
                        copiedFeedback = false
                    }
                )
            }
        }

        HorizontalDivider(thickness = 0.5.dp, color = SaggaColors.BorderSubtle)

        if (combinedLogs.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (errorsOnly) "No errors in buffer" else "Awaiting saggaOS beta 2.0 events...",
                    color = SaggaColors.TextMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                items(combinedLogs) { line ->
                    val color = when {
                        isSystemErrorLine(line) -> SaggaColors.CrimsonError
                        line.contains("[SWARM]") || line.contains("[ORQUESTA]") -> SaggaColors.Accent
                        line.contains("[RUNNER]") || line.contains("[INVESTIGADOR]") -> SaggaColors.AccentTeal
                        line.contains("[GUARD]") -> SaggaColors.AccentAmber
                        else -> SaggaColors.TextSecondary
                    }
                    Text(
                        text = line,
                        color = color,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        lineHeight = 14.sp
                    )
                }
            }
        }
    }
}

private fun isSystemErrorLine(line: String): Boolean =
    line.contains(":ERR]", ignoreCase = true) ||
        line.contains("ESTADO: ERROR", ignoreCase = true) ||
        line.contains("error", ignoreCase = true) ||
        line.contains("failed", ignoreCase = true)

@Composable
private fun SystemMetricRow(label: String, value: String, valueColor: Color) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = SaggaColors.TextMuted,
            fontSize = 11.sp
        )
        Text(
            text = value,
            color = valueColor,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun SystemChip(
    label: String,
    accent: Color,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(accent.copy(alpha = 0.14f))
            .border(0.75.dp, accent.copy(alpha = 0.65f), RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Text(
            text = label,
            color = accent,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            fontSize = 10.sp
        )
    }
}
