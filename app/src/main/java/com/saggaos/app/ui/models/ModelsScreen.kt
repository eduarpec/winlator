/*
 * SaggaOS — Private Local Models Manager & Hugging Face Downloader UI
 * Antigravity / AI Studio Minimalist Style
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.ui.models

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.saggaos.app.ai.LlamaServerBridge
import com.saggaos.app.ai.LlamaServerConfig
import com.saggaos.app.core.SystemTelemetry
import com.saggaos.app.core.models_manager.DownloadStatus
import com.saggaos.app.core.models_manager.HfCatalogEntry
import com.saggaos.app.core.models_manager.LocalModel
import com.saggaos.app.core.models_manager.ModelDownloadState
import com.saggaos.app.core.models_manager.ModelsManager
import com.saggaos.app.service.AiEngineRepository
import com.saggaos.app.service.AiEngineService
import com.saggaos.app.service.EngineStatus
import com.saggaos.app.ui.theme.SaggaColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun ModelsScreen(modelsManager: ModelsManager) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val models by modelsManager.models.collectAsState()
    val activeModelId by modelsManager.activeModelId.collectAsState()
    val importProgress by modelsManager.importProgress.collectAsState()
    val downloads by modelsManager.downloads.collectAsState()
    val engineState by AiEngineRepository.state.collectAsState()

    val maxCores = remember { SystemTelemetry.cpuCoreCount().coerceAtLeast(2) }
    val binaryReady = remember { LlamaServerBridge.isBinaryAvailable(context) }

    var importError by remember { mutableStateOf<String?>(null) }
    var gpuLayers by remember { mutableFloatStateOf(engineState.config.gpuLayers.toFloat()) }
    var contextSize by remember { mutableFloatStateOf(engineState.config.contextSize.toFloat()) }
    var threads by remember { mutableFloatStateOf(engineState.config.threads.coerceAtMost(maxCores).toFloat()) }

    val editableUrls = remember {
        mutableStateMapOf<String, String>().apply {
            modelsManager.catalog.forEach { entry -> put(entry.key, entry.defaultUrl) }
        }
    }

    var liveMemory by remember { mutableStateOf(SystemTelemetry.readMemory(context)) }
    LaunchedEffect(Unit) {
        modelsManager.refreshIndex()
        while (true) {
            liveMemory = SystemTelemetry.readMemory(context)
            delay(2000L)
        }
    }

    val activeModel = remember(models, activeModelId) {
        models.firstOrNull { it.id == activeModelId } ?: models.firstOrNull()
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {}

    val modelPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            importError = null
            scope.launch {
                val res = modelsManager.importModelFromUri(uri)
                res.onSuccess { imported ->
                    AiEngineRepository.appendLog("[MODELS] Imported ${imported.family.displayName}: ${imported.fileName}")
                }.onFailure { err ->
                    importError = err.message ?: "Failed to import model."
                    AiEngineRepository.appendLog("[MODELS:ERR] ${err.message}")
                }
            }
        }
    }

    val statusColor = when (engineState.status) {
        EngineStatus.ONLINE -> SaggaColors.AccentTeal
        EngineStatus.BOOTING -> SaggaColors.AccentAmber
        EngineStatus.ERROR -> SaggaColors.CrimsonError
        EngineStatus.STOPPED -> SaggaColors.TextMuted
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SaggaColors.Background)
    ) {
        // Clean Studio Header (uncluttered; Import button moved below)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = "Local Models",
                color = SaggaColors.TextPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp
            )
            Text(
                text = "sagga_models/ • Private storage (zero APK bloat)",
                color = SaggaColors.TextMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp
            )
        }

        HorizontalDivider(thickness = 0.75.dp, color = SaggaColors.BorderSubtle)

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Engine Runtime Card
            StudioCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(statusColor)
                        )
                        Text(
                            text = "Compute Engine • ${engineState.status.name}",
                            color = SaggaColors.TextPrimary,
                            fontWeight = FontWeight.Medium,
                            fontSize = 12.sp
                        )
                    }

                    val isRunning = engineState.isActive
                    val canStart = activeModel != null && importProgress == null
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (isRunning) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(SaggaColors.AccentAmber.copy(alpha = 0.14f))
                                    .border(0.75.dp, SaggaColors.AccentAmber.copy(alpha = 0.7f), RoundedCornerShape(8.dp))
                                    .clickable { AiEngineService.unload(context) }
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            ) {
                                Text(
                                    text = "Unload",
                                    color = SaggaColors.AccentAmber,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }

                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(
                                    when {
                                        isRunning -> SaggaColors.CrimsonError.copy(alpha = 0.16f)
                                        canStart -> SaggaColors.AccentTeal.copy(alpha = 0.16f)
                                        else -> SaggaColors.SurfaceElevated
                                    }
                                )
                                .border(
                                    0.75.dp,
                                    when {
                                        isRunning -> SaggaColors.CrimsonError
                                        canStart -> SaggaColors.AccentTeal
                                        else -> SaggaColors.Border
                                    },
                                    RoundedCornerShape(8.dp)
                                )
                                .clickable(enabled = isRunning || canStart) {
                                    if (isRunning) {
                                        AiEngineService.stop(context)
                                    } else if (activeModel != null) {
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
                                                modelPath = activeModel.absolutePath,
                                                gpuLayers = gpuLayers.roundToInt(),
                                                contextSize = snappedCtx,
                                                threads = threads.roundToInt().coerceIn(1, maxCores)
                                            )
                                        )
                                    }
                                }
                                .padding(horizontal = 12.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = if (isRunning) "Stop" else "Start",
                                color = when {
                                    isRunning -> SaggaColors.CrimsonError
                                    canStart -> SaggaColors.AccentTeal
                                    else -> SaggaColors.TextMuted
                                },
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 11.sp,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }

                HorizontalDivider(thickness = 0.5.dp, color = SaggaColors.BorderSubtle)

                MetricRow(
                    "Active",
                    activeModel?.let { "${it.family.displayName} • ${it.fileName}" } ?: "None selected",
                    SaggaColors.TextPrimary
                )
                MetricRow(
                    "SYS RAM",
                    "${liveMemory.usedMb}/${liveMemory.totalMb} MB (Free ${liveMemory.availableMb} MB)",
                    SaggaColors.TextSecondary
                )
                MetricRow(
                    "Engine RSS",
                    if (engineState.processRssMb > 0) "${engineState.processRssMb} MB • ${String.format(Locale.US, "%.1f", engineState.tokensPerSecond)} tok/s"
                    else if (binaryReady) "Standby" else "Binary pending CI",
                    if (engineState.processRssMb > 0) SaggaColors.AccentTeal else SaggaColors.TextMuted
                )

                engineState.errorMessage?.let { errMsg ->
                    Text(
                        text = errMsg,
                        color = SaggaColors.CrimsonError,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp
                    )
                }
            }

            // Hugging Face Direct Download Catalog
            Text(
                text = "HUGGING FACE DIRECT DOWNLOAD",
                color = SaggaColors.TextMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                letterSpacing = 0.8.sp
            )

            modelsManager.catalog.forEach { entry ->
                val urlValue = editableUrls[entry.key] ?: entry.defaultUrl
                val dlState = downloads[entry.key]
                HfCatalogCard(
                    entry = entry,
                    urlValue = urlValue,
                    downloadState = dlState,
                    onUrlChange = { editableUrls[entry.key] = it },
                    onDownload = {
                        modelsManager.startDownload(
                            entryKey = entry.key,
                            rawUrl = urlValue,
                            family = entry.family,
                            fallbackFileName = entry.defaultFileName
                        )
                    },
                    onCancel = { modelsManager.cancelDownload(entry.key) }
                )
            }

            // Indexed Local Models
            Text(
                text = "AVAILABLE MODELS (${models.size})",
                color = SaggaColors.TextMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                letterSpacing = 0.8.sp
            )

            // Import Progress Banner (SAF)
            importProgress?.let { prog ->
                StudioCard {
                    Text(
                        text = "Importing ${prog.fileName}",
                        color = SaggaColors.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                    LinearProgressIndicator(
                        progress = { prog.fraction },
                        modifier = Modifier.fillMaxWidth(),
                        color = SaggaColors.Accent,
                        trackColor = SaggaColors.Border
                    )
                    Text(
                        text = "${prog.copiedBytes / (1024 * 1024)} MB copied",
                        color = SaggaColors.TextMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp
                    )
                }
            }

            importError?.let { err ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(SaggaColors.CrimsonError.copy(alpha = 0.10f))
                        .border(0.75.dp, SaggaColors.CrimsonError.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                        .padding(11.dp)
                ) {
                    Text(text = err, color = SaggaColors.CrimsonError, fontSize = 11.sp)
                }
            }

            if (models.isEmpty()) {
                StudioCard {
                    Text(
                        text = "No local models yet",
                        color = SaggaColors.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "Download directly from Hugging Face above, or import an existing .gguf / .bin file from device storage.",
                        color = SaggaColors.TextMuted,
                        fontSize = 11.sp,
                        lineHeight = 16.sp
                    )
                }
            } else {
                models.forEach { model ->
                    val isSelected = model.id == activeModel?.id
                    ModelListRow(
                        model = model,
                        isSelected = isSelected,
                        canModify = !engineState.isActive,
                        onSelect = { scope.launch { modelsManager.selectActiveModel(model.id) } },
                        onDelete = { scope.launch { modelsManager.deleteModel(model) } }
                    )
                }
            }

            // Full-width Secondary Import Button (never squished; uses */* so Android shows .gguf)
            OutlinedButton(
                onClick = { modelPickerLauncher.launch(arrayOf("*/*")) },
                enabled = importProgress == null,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(0.75.dp, SaggaColors.Border),
                contentPadding = PaddingValues(vertical = 10.dp)
            ) {
                Text(
                    text = "+ Import local .gguf / .bin (Storage)",
                    color = SaggaColors.TextSecondary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            // Runtime Tuning Card
            Text(
                text = "ENGINE PARAMETERS",
                color = SaggaColors.TextMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                letterSpacing = 0.8.sp
            )

            StudioCard {
                CompactSlider(
                    label = "GPU Layers (-ngl)",
                    valueText = if (gpuLayers.roundToInt() == 0) "0 (CPU)" else "${gpuLayers.roundToInt()}",
                    value = gpuLayers,
                    valueRange = 0f..99f,
                    enabled = !engineState.isActive,
                    onValueChange = { gpuLayers = it }
                )
                CompactSlider(
                    label = "Context (-c)",
                    valueText = "${(contextSize / 512f).roundToInt() * 512}",
                    value = contextSize,
                    valueRange = 512f..16384f,
                    enabled = !engineState.isActive,
                    onValueChange = { contextSize = it }
                )
                CompactSlider(
                    label = "CPU Threads (-t)",
                    valueText = "${threads.roundToInt()} / $maxCores",
                    value = threads,
                    valueRange = 1f..maxCores.toFloat(),
                    enabled = !engineState.isActive,
                    onValueChange = { threads = it }
                )
            }
        }
    }
}

@Composable
private fun HfCatalogCard(
    entry: HfCatalogEntry,
    urlValue: String,
    downloadState: ModelDownloadState?,
    onUrlChange: (String) -> Unit,
    onDownload: () -> Unit,
    onCancel: () -> Unit
) {
    val isDownloading = downloadState?.status == DownloadStatus.DOWNLOADING
    val isFailedOrCancelled = downloadState?.status == DownloadStatus.FAILED ||
        downloadState?.status == DownloadStatus.CANCELLED

    StudioCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(SaggaColors.Accent.copy(alpha = 0.14f))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = entry.family.displayName,
                            color = SaggaColors.Accent,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Text(
                        text = entry.title,
                        color = SaggaColors.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = "${entry.family.dirName}/ • ${entry.recommendedQuant} • ${entry.estimatedSize}",
                    color = SaggaColors.TextMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp
                )
            }

            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(
                        if (isDownloading) SaggaColors.CrimsonError.copy(alpha = 0.14f)
                        else SaggaColors.Accent.copy(alpha = 0.14f)
                    )
                    .border(
                        0.75.dp,
                        if (isDownloading) SaggaColors.CrimsonError.copy(alpha = 0.7f)
                        else SaggaColors.Accent.copy(alpha = 0.65f),
                        RoundedCornerShape(8.dp)
                    )
                    .clickable {
                        if (isDownloading) onCancel() else onDownload()
                    }
                    .padding(horizontal = 10.dp, vertical = 5.dp)
            ) {
                Text(
                    text = when {
                        isDownloading -> "Cancel"
                        isFailedOrCancelled -> "Retry"
                        else -> "Download"
                    },
                    color = if (isDownloading) SaggaColors.CrimsonError else SaggaColors.Accent,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 11.sp
                )
            }
        }

        // Editable direct Hugging Face resolve/main/...gguf URL field
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(SaggaColors.Background)
                .border(0.75.dp, SaggaColors.Border, RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp)
        ) {
            BasicTextField(
                value = urlValue,
                onValueChange = { if (!isDownloading) onUrlChange(it) },
                enabled = !isDownloading,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                textStyle = TextStyle(
                    color = SaggaColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp
                ),
                cursorBrush = SolidColor(SaggaColors.Accent),
                decorationBox = { inner ->
                    if (urlValue.isEmpty()) {
                        Text(
                            text = "https://huggingface.co/.../resolve/main/model-q4_k_m.gguf",
                            color = SaggaColors.TextMuted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    inner()
                }
            )
        }

        // Live Progress Bar during download
        if (isDownloading && downloadState != null) {
            if (downloadState.totalBytes > 0L) {
                LinearProgressIndicator(
                    progress = { downloadState.progressFraction },
                    modifier = Modifier.fillMaxWidth(),
                    color = SaggaColors.AccentTeal,
                    trackColor = SaggaColors.Border
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "${downloadState.downloadedMb} / ${downloadState.totalMb} MB",
                        color = SaggaColors.TextSecondary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp
                    )
                    Text(
                        text = "${downloadState.progressPercent}%",
                        color = SaggaColors.AccentTeal,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 10.sp
                    )
                }
            } else {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = SaggaColors.AccentTeal,
                    trackColor = SaggaColors.Border
                )
                Text(
                    text = "${downloadState.downloadedMb} MB downloaded…",
                    color = SaggaColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp
                )
            }
        }

        // Error / Cancelled Feedback
        if (isFailedOrCancelled && downloadState?.errorMessage != null) {
            Text(
                text = downloadState.errorMessage,
                color = if (downloadState.status == DownloadStatus.FAILED) SaggaColors.CrimsonError else SaggaColors.AccentAmber,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp
            )
        }
    }
}

@Composable
private fun ModelListRow(
    model: LocalModel,
    isSelected: Boolean,
    canModify: Boolean,
    onSelect: () -> Unit,
    onDelete: () -> Unit
) {
    val borderColor = if (isSelected) SaggaColors.Accent.copy(alpha = 0.75f) else SaggaColors.BorderSubtle
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (isSelected) SaggaColors.SurfaceElevated else SaggaColors.Surface)
            .border(0.75.dp, borderColor, RoundedCornerShape(10.dp))
            .clickable(enabled = canModify) { onSelect() }
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(SaggaColors.Accent.copy(alpha = 0.14f))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = model.family.displayName,
                        color = SaggaColors.Accent,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Text(
                    text = model.fileName,
                    color = SaggaColors.TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (isSelected) {
                Text(
                    text = "ACTIVE",
                    color = SaggaColors.AccentTeal,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "${model.formattedSize} • ${model.status.name}",
                color = SaggaColors.TextMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp
            )
            if (canModify) {
                Text(
                    text = "Remove",
                    color = SaggaColors.TextMuted,
                    fontSize = 10.sp,
                    modifier = Modifier
                        .clickable(onClick = onDelete)
                        .padding(horizontal = 4.dp, vertical = 2.dp)
                )
            }
        }
    }
}

@Composable
private fun StudioCard(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(SaggaColors.Surface)
            .border(0.75.dp, SaggaColors.BorderSubtle, RoundedCornerShape(12.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        content()
    }
}

@Composable
private fun MetricRow(label: String, value: String, valueColor: Color) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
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
            fontSize = 11.sp,
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun CompactSlider(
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
            Text(text = label, color = SaggaColors.TextSecondary, fontSize = 11.sp)
            Text(
                text = valueText,
                color = SaggaColors.Accent,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium
            )
        }
        Spacer(modifier = Modifier.height(2.dp))
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            enabled = enabled,
            colors = SliderDefaults.colors(
                thumbColor = SaggaColors.Accent,
                activeTrackColor = SaggaColors.Accent,
                inactiveTrackColor = SaggaColors.Border
            )
        )
    }
}
