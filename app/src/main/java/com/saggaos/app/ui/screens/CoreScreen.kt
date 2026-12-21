/*
 * SaggaOS — CORE Tab (Local AI Inference Engine Control & Telemetry)
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.saggaos.app.ai.LlamaServerBridge
import com.saggaos.app.ai.LlamaServerConfig
import com.saggaos.app.ai.ModelFileResolver
import com.saggaos.app.core.SystemTelemetry
import com.saggaos.app.service.AiEngineRepository
import com.saggaos.app.service.AiEngineService
import com.saggaos.app.service.EngineStatus
import com.saggaos.app.ui.theme.SaggaColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun CoreScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val engineState by AiEngineRepository.state.collectAsState()

    val maxCores = remember { SystemTelemetry.cpuCoreCount().coerceAtLeast(2) }
    val binaryReady = remember { LlamaServerBridge.isBinaryAvailable(context) }

    var modelPath by remember { mutableStateOf(engineState.config.modelPath) }
    var importStatus by remember { mutableStateOf<String?>(null) }
    var isImporting by remember { mutableStateOf(false) }

    var gpuLayers by remember { mutableFloatStateOf(engineState.config.gpuLayers.toFloat()) }
    var contextSize by remember { mutableFloatStateOf(engineState.config.contextSize.toFloat()) }
    var threads by remember { mutableFloatStateOf(engineState.config.threads.coerceAtMost(maxCores).toFloat()) }

    var liveMemory by remember { mutableStateOf(SystemTelemetry.readMemory(context)) }
    LaunchedEffect(Unit) {
        while (true) {
            liveMemory = SystemTelemetry.readMemory(context)
            delay(2000L)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { /* Service starts regardless; permission enables status bar notification on API 33+ */ }

    val modelPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            isImporting = true
            importStatus = "Resolving .gguf file..."
            scope.launch {
                val res = ModelFileResolver.resolveToPosixPath(context, uri) { msg ->
                    importStatus = msg
                }
                res.onSuccess { path ->
                    modelPath = path
                    importStatus = null
                    AiEngineRepository.appendLog("[CORE] Selected model: $path")
                }.onFailure { err ->
                    importStatus = "Error: ${err.message}"
                    AiEngineRepository.appendLog("[CORE:ERR] Model import failed: ${err.message}")
                }
                isImporting = false
            }
        }
    }

    val statusColor = when (engineState.status) {
        EngineStatus.ONLINE -> SaggaColors.PhosphorGreen
        EngineStatus.BOOTING -> SaggaColors.PhosphorAmber
        EngineStatus.ERROR -> SaggaColors.CrimsonError
        EngineStatus.STOPPED -> SaggaColors.TextMuted
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SaggaColors.Background)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "SAGGA_OS // AI CORE",
                    color = SaggaColors.PhosphorGreen,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 17.sp
                )
                Text(
                    text = "ARM64 VULKAN ENGINE • SNAPDRAGON 8 ELITE",
                    color = SaggaColors.TextMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
            }
            Box(
                modifier = Modifier
                    .background(statusColor.copy(alpha = 0.14f), RoundedCornerShape(4.dp))
                    .border(1.dp, statusColor, RoundedCornerShape(4.dp))
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(
                    text = engineState.status.name,
                    color = statusColor,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp
                )
            }
        }

        // Live Telemetry Card
        CrtCard(title = "TELEMETRY // LIVE") {
            TelemetryRow("ENDPOINT", engineState.config.openAiEndpoint, SaggaColors.PhosphorGreen)
            TelemetryRow(
                "SYS RAM",
                "${liveMemory.usedMb} / ${liveMemory.totalMb} MB (Free ${liveMemory.availableMb} MB)",
                SaggaColors.TextPrimary
            )
            TelemetryRow(
                "CORE RSS",
                if (engineState.processRssMb > 0) "${engineState.processRssMb} MB (PID ${engineState.pid})" else "IDLE",
                if (engineState.processRssMb > 0) SaggaColors.PhosphorAmber else SaggaColors.TextMuted
            )
            TelemetryRow(
                "SPEED",
                String.format(Locale.US, "%.2f tok/s", engineState.tokensPerSecond),
                if (engineState.tokensPerSecond > 0f) SaggaColors.PhosphorGreen else SaggaColors.TextMuted
            )
            TelemetryRow(
                "BINARY",
                if (binaryReady) "libllama_server.so [READY]" else "libllama_server.so [BUILD IN CI]",
                if (binaryReady) SaggaColors.PhosphorGreen else SaggaColors.PhosphorAmber
            )
        }

        // Error Banner
        engineState.errorMessage?.let { errMsg ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(SaggaColors.CrimsonError.copy(alpha = 0.12f), RoundedCornerShape(6.dp))
                    .border(1.dp, SaggaColors.CrimsonError, RoundedCornerShape(6.dp))
                    .padding(12.dp)
            ) {
                Text(
                    text = "ERR // $errMsg",
                    color = SaggaColors.CrimsonError,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp
                )
            }
        }

        // Model Selector Card
        CrtCard(title = "MODEL // GGUF LOADER (SAF)") {
            Text(
                text = if (modelPath.isBlank()) "No .gguf model selected" else File(modelPath).name,
                color = if (modelPath.isBlank()) SaggaColors.TextMuted else SaggaColors.PhosphorGreen,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (modelPath.isNotBlank()) {
                Text(
                    text = modelPath,
                    color = SaggaColors.TextMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            importStatus?.let { msg ->
                Text(
                    text = msg,
                    color = SaggaColors.PhosphorAmber,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            OutlinedButton(
                onClick = { modelPickerLauncher.launch(arrayOf("*/*")) },
                enabled = !isImporting && !engineState.isActive,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(6.dp)
            ) {
                Text(
                    text = if (isImporting) "IMPORTING GGUF..." else "SELECT .GGUF MODEL",
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = SaggaColors.PhosphorAmber
                )
            }
        }

        // Runtime Parameters Card
        CrtCard(title = "RUNTIME // PARAMETERS") {
            ParamSlider(
                label = "GPU LAYERS (-ngl)",
                valueText = "${gpuLayers.roundToInt()}",
                value = gpuLayers,
                valueRange = 0f..99f,
                enabled = !engineState.isActive,
                onValueChange = { gpuLayers = it }
            )
            ParamSlider(
                label = "CONTEXT SIZE (-c)",
                valueText = "${(contextSize / 512f).roundToInt() * 512}",
                value = contextSize,
                valueRange = 512f..16384f,
                enabled = !engineState.isActive,
                onValueChange = { contextSize = it }
            )
            ParamSlider(
                label = "CPU THREADS (-t)",
                valueText = "${threads.roundToInt()} / $maxCores",
                value = threads,
                valueRange = 1f..maxCores.toFloat(),
                enabled = !engineState.isActive,
                onValueChange = { threads = it }
            )
        }

        // Master BOOT / HALT Button
        val isRunning = engineState.isActive
        Button(
            onClick = {
                if (isRunning) {
                    AiEngineService.stop(context)
                } else {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.POST_NOTIFICATIONS
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    val snappedCtx = ((contextSize / 512f).roundToInt() * 512).coerceAtLeast(512)
                    AiEngineService.start(
                        context,
                        LlamaServerConfig(
                            modelPath = modelPath,
                            gpuLayers = gpuLayers.roundToInt(),
                            contextSize = snappedCtx,
                            threads = threads.roundToInt().coerceIn(1, maxCores)
                        )
                    )
                }
            },
            enabled = isRunning || (modelPath.isNotBlank() && !isImporting),
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
            shape = RoundedCornerShape(6.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isRunning) SaggaColors.CrimsonError else SaggaColors.PhosphorGreen,
                contentColor = if (isRunning) Color.White else SaggaColors.Background,
                disabledContainerColor = SaggaColors.SurfaceElevated,
                disabledContentColor = SaggaColors.TextMuted
            )
        ) {
            Text(
                text = if (isRunning) "[ HALT ENGINE ]" else "[ BOOT AI ENGINE ]",
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.ExtraBold,
                fontSize = 15.sp
            )
        }
    }
}

@Composable
private fun CrtCard(
    title: String,
    content: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(SaggaColors.Surface, RoundedCornerShape(8.dp))
            .border(1.dp, SaggaColors.Border, RoundedCornerShape(8.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = title,
            color = SaggaColors.PhosphorAmber,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 11.sp
        )
        content()
    }
}

@Composable
private fun TelemetryRow(label: String, value: String, valueColor: Color) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = SaggaColors.TextMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp
        )
        Text(
            text = value,
            color = valueColor,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            fontSize = 11.sp,
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun ParamSlider(
    label: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    enabled: Boolean,
    onValueChange: (Float) -> Unit
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = label,
                color = SaggaColors.TextPrimary,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp
            )
            Text(
                text = valueText,
                color = SaggaColors.PhosphorGreen,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            enabled = enabled,
            colors = SliderDefaults.colors(
                thumbColor = SaggaColors.PhosphorGreen,
                activeTrackColor = SaggaColors.PhosphorGreen,
                inactiveTrackColor = SaggaColors.Border
            )
        )
    }
}
