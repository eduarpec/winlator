/*
 * SaggaOS beta 2.0 — Open WebUI Style Personalization Sheet
 * Persists via SaggaSettingsRepository (DataStore) with Export/Import JSON & Reset defaults.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.saggaos.app.core.models_manager.FallbackCheckResult
import com.saggaos.app.core.orchestrator.SaggaOrchestrator
import com.saggaos.app.ui.theme.SaggaColors
import com.saggaos.core.settings.FallbackModelConfig
import com.saggaos.core.settings.ModelPreset
import com.saggaos.core.settings.ShellApprovalMode
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun PersonalizationSheet(
    orchestrator: SaggaOrchestrator,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    val settings by orchestrator.settingsRepository.settings.collectAsState()
    val activeModelId by orchestrator.modelsManager.activeModelId.collectAsState()

    var scopePerModel by remember { mutableStateOf(false) }
    val targetModelKey = if (scopePerModel) activeModelId else null
    val activeParams = settings.effectiveParamsFor(targetModelKey)

    var promptDraft by remember(targetModelKey, activeParams.systemPrompt) {
        mutableStateOf(activeParams.systemPrompt)
    }
    var importJsonDraft by remember { mutableStateOf("") }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var fallbackCheck by remember { mutableStateOf<FallbackCheckResult?>(null) }

    LaunchedEffect(settings.fallbackModel) {
        fallbackCheck = orchestrator.fallbackManager.verifyIntegrity(settings.fallbackModel, computeHash = false)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .heightIn(max = 680.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(SaggaColors.Surface)
                .border(0.75.dp, SaggaColors.Border, RoundedCornerShape(14.dp))
        ) {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "Personalization & Controls",
                        color = SaggaColors.TextPrimary,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp
                    )
                    Text(
                        text = "Open WebUI style • Persisted in DataStore",
                        color = SaggaColors.TextMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp
                    )
                }
                SheetChip("Close", SaggaColors.TextSecondary, onDismiss)
            }

            HorizontalDivider(thickness = 0.75.dp, color = SaggaColors.BorderSubtle)

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                statusMessage?.let { msg ->
                    Text(
                        text = msg,
                        color = SaggaColors.AccentTeal,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp
                    )
                }

                // 1. Model Presets & Scope
                SectionLabel("MODEL PRESETS & PARAMS")
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ModelPreset.entries.forEach { preset ->
                        SheetChip(
                            label = preset.label,
                            accent = SaggaColors.Accent,
                            onClick = {
                                scope.launch {
                                    orchestrator.settingsRepository.applyPreset(preset, targetModelKey)
                                    statusMessage = "Preset ${preset.label} applied."
                                }
                            }
                        )
                    }
                }

                if (!activeModelId.isNullOrBlank()) {
                    ToggleRow(
                        label = "Override active model only (${activeModelId?.substringAfterLast('/')})",
                        checked = scopePerModel,
                        onCheckedChange = { scopePerModel = it }
                    )
                }

                // System Prompt Override
                Text(
                    text = "System Prompt Override",
                    color = SaggaColors.TextSecondary,
                    fontSize = 11.sp
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(SaggaColors.Background)
                        .border(0.75.dp, SaggaColors.Border, RoundedCornerShape(8.dp))
                        .padding(10.dp)
                ) {
                    BasicTextField(
                        value = promptDraft,
                        onValueChange = { promptDraft = it },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                        maxLines = 4,
                        textStyle = TextStyle(
                            color = SaggaColors.TextPrimary,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        ),
                        cursorBrush = SolidColor(SaggaColors.Accent),
                        decorationBox = { inner ->
                            if (promptDraft.isEmpty()) {
                                Text(
                                    text = "Custom directive for Axis / active model...",
                                    color = SaggaColors.TextMuted,
                                    fontSize = 11.sp
                                )
                            }
                            inner()
                        }
                    )
                }
                SheetChip(
                    label = "Save Prompt",
                    accent = SaggaColors.AccentTeal,
                    onClick = {
                        scope.launch {
                            orchestrator.settingsRepository.updateModelParams(
                                targetModelKey,
                                activeParams.copy(systemPrompt = promptDraft)
                            )
                            statusMessage = "System prompt saved."
                        }
                    }
                )

                ParamSliderRow(
                    label = "Temperature",
                    valueText = String.format(Locale.US, "%.2f", activeParams.temperature),
                    value = activeParams.temperature,
                    range = 0.0f..1.2f,
                    onChange = { v ->
                        scope.launch {
                            orchestrator.settingsRepository.updateModelParams(
                                targetModelKey,
                                activeParams.copy(temperature = v)
                            )
                        }
                    }
                )
                ParamSliderRow(
                    label = "Top-P",
                    valueText = String.format(Locale.US, "%.2f", activeParams.topP),
                    value = activeParams.topP,
                    range = 0.1f..1.0f,
                    onChange = { v ->
                        scope.launch {
                            orchestrator.settingsRepository.updateModelParams(
                                targetModelKey,
                                activeParams.copy(topP = v)
                            )
                        }
                    }
                )
                ParamSliderRow(
                    label = "Max Tokens",
                    valueText = "${activeParams.maxTokens}",
                    value = activeParams.maxTokens.toFloat(),
                    range = 128f..2048f,
                    onChange = { v ->
                        val snapped = ((v / 64f).roundToInt() * 64).coerceIn(128, 2048)
                        scope.launch {
                            orchestrator.settingsRepository.updateModelParams(
                                targetModelKey,
                                activeParams.copy(maxTokens = snapped)
                            )
                        }
                    }
                )
                ParamSliderRow(
                    label = "Context Length (-c)",
                    valueText = "${activeParams.contextLength}",
                    value = activeParams.contextLength.toFloat(),
                    range = 1024f..8192f,
                    onChange = { v ->
                        val snapped = ((v / 512f).roundToInt() * 512).coerceIn(1024, 8192)
                        scope.launch {
                            orchestrator.settingsRepository.updateModelParams(
                                targetModelKey,
                                activeParams.copy(contextLength = snapped)
                            )
                        }
                    }
                )
                ToggleRow(
                    label = "Enable Thinking (<think> / chat_template_kwargs)",
                    checked = activeParams.enableThinking,
                    onCheckedChange = { enabled ->
                        scope.launch {
                            orchestrator.settingsRepository.updateModelParams(
                                targetModelKey,
                                activeParams.copy(enableThinking = enabled)
                            )
                        }
                    }
                )

                HorizontalDivider(thickness = 0.5.dp, color = SaggaColors.BorderSubtle)

                // 2. Chat, Context & /sh Approval Mode
                SectionLabel("CHAT CONTEXT & /SH APPROVAL")
                ParamSliderRow(
                    label = "Context Turn Window",
                    valueText = "${settings.maxContextTurns} turns",
                    value = settings.maxContextTurns.toFloat(),
                    range = 2f..16f,
                    onChange = { v ->
                        scope.launch {
                            orchestrator.settingsRepository.update { it.copy(maxContextTurns = v.roundToInt()) }
                        }
                    }
                )
                ToggleRow(
                    label = "Auto-compact long history",
                    checked = settings.autoCompactHistory,
                    onCheckedChange = { checked ->
                        scope.launch {
                            orchestrator.settingsRepository.update { it.copy(autoCompactHistory = checked) }
                        }
                    }
                )
                SheetChip(
                    label = "Compact History Now",
                    accent = SaggaColors.AccentAmber,
                    onClick = {
                        orchestrator.compactHistory()
                        statusMessage = "History compacted."
                    }
                )

                Text(text = "/sh Approval Mode", color = SaggaColors.TextSecondary, fontSize = 11.sp)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ShellApprovalMode.entries.forEach { mode ->
                        val selected = settings.shellApprovalMode == mode
                        SheetChip(
                            label = mode.label,
                            accent = if (selected) SaggaColors.AccentTeal else SaggaColors.TextMuted,
                            onClick = {
                                scope.launch {
                                    orchestrator.settingsRepository.update { it.copy(shellApprovalMode = mode) }
                                }
                            }
                        )
                    }
                }

                HorizontalDivider(thickness = 0.5.dp, color = SaggaColors.BorderSubtle)

                // 3. UI Visibility & Typography
                SectionLabel("UI VISIBILITY & DENSITY")
                val vis = settings.uiVisibility
                ToggleRow("Show Timestamps (HH:mm)", vis.showTimestamps) { v ->
                    scope.launch { orchestrator.settingsRepository.update { it.copy(uiVisibility = vis.copy(showTimestamps = v)) } }
                }
                ToggleRow("Show Telemetry Badges (tok/s, ms)", vis.showTelemetryBadges) { v ->
                    scope.launch { orchestrator.settingsRepository.update { it.copy(uiVisibility = vis.copy(showTelemetryBadges = v)) } }
                }
                ToggleRow("Show <think> Accordion", vis.showReasoningAccordion) { v ->
                    scope.launch { orchestrator.settingsRepository.update { it.copy(uiVisibility = vis.copy(showReasoningAccordion = v)) } }
                }
                ToggleRow("Show Per-Message Action Bar", vis.showMessageActions) { v ->
                    scope.launch { orchestrator.settingsRepository.update { it.copy(uiVisibility = vis.copy(showMessageActions = v)) } }
                }
                ToggleRow("Show Quick Suggestions", vis.showQuickSuggestions) { v ->
                    scope.launch { orchestrator.settingsRepository.update { it.copy(uiVisibility = vis.copy(showQuickSuggestions = v)) } }
                }
                ToggleRow("Show GUARD Watermark", vis.showGuardWatermark) { v ->
                    scope.launch { orchestrator.settingsRepository.update { it.copy(uiVisibility = vis.copy(showGuardWatermark = v)) } }
                }
                ParamSliderRow(
                    label = "Typography Scale",
                    valueText = String.format(Locale.US, "%.2fx", vis.textScale),
                    value = vis.textScale,
                    range = 0.85f..1.25f,
                    onChange = { v ->
                        scope.launch { orchestrator.settingsRepository.update { it.copy(uiVisibility = vis.copy(textScale = v)) } }
                    }
                )

                HorizontalDivider(thickness = 0.5.dp, color = SaggaColors.BorderSubtle)

                // 4. Resident Fallback Model (Zero APK Bloat)
                SectionLabel("RESIDENT FALLBACK (sagga_models/fallback/)")
                Text(
                    text = "${settings.fallbackModel.displayName} • Status: ${fallbackCheck?.status?.name ?: "CHECKING"}",
                    color = SaggaColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp
                )
                ToggleRow(
                    label = "Auto-failover on error / GUARD / timeout",
                    checked = settings.fallbackModel.autoFailoverEnabled,
                    onCheckedChange = { enabled ->
                        scope.launch {
                            orchestrator.settingsRepository.update {
                                it.copy(fallbackModel = it.fallbackModel.copy(autoFailoverEnabled = enabled))
                            }
                        }
                    }
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SheetChip(
                        label = "Llama 3.2 1B",
                        accent = if (settings.fallbackModel.variantId == FallbackModelConfig.DEFAULT_VARIANT_ID) SaggaColors.AccentTeal else SaggaColors.TextMuted,
                        onClick = {
                            scope.launch {
                                orchestrator.settingsRepository.update { it.copy(fallbackModel = FallbackModelConfig()) }
                            }
                        }
                    )
                    SheetChip(
                        label = "Gemma 3 1B",
                        accent = if (settings.fallbackModel.variantId == FallbackModelConfig.GEMMA_ALTERNATIVE.variantId) SaggaColors.AccentTeal else SaggaColors.TextMuted,
                        onClick = {
                            scope.launch {
                                orchestrator.settingsRepository.update { it.copy(fallbackModel = FallbackModelConfig.GEMMA_ALTERNATIVE) }
                            }
                        }
                    )
                    SheetChip(
                        label = "Provision",
                        accent = SaggaColors.Accent,
                        onClick = {
                            orchestrator.fallbackManager.triggerProvisionDownload(settings.fallbackModel)
                            statusMessage = "Downloading fallback into sagga_models/fallback/..."
                        }
                    )
                    SheetChip(
                        label = "SHA256",
                        accent = SaggaColors.AccentAmber,
                        onClick = {
                            scope.launch {
                                val res = orchestrator.fallbackManager.verifyIntegrity(settings.fallbackModel, computeHash = true)
                                fallbackCheck = res
                                statusMessage = "Fallback ${res.status.name}: ${res.computedSha256?.take(16) ?: "n/a"}"
                            }
                        }
                    )
                }

                HorizontalDivider(thickness = 0.5.dp, color = SaggaColors.BorderSubtle)

                // 5. Export / Import JSON & Reset Defaults
                SectionLabel("EXPORT / IMPORT JSON & RESET")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SheetChip(
                        label = "Export JSON",
                        accent = SaggaColors.Accent,
                        onClick = {
                            val exported = orchestrator.settingsRepository.exportJson()
                            clipboard.setText(AnnotatedString(exported))
                            importJsonDraft = exported
                            statusMessage = "JSON copied to clipboard."
                        }
                    )
                    SheetChip(
                        label = "Import JSON",
                        accent = SaggaColors.AccentTeal,
                        onClick = {
                            scope.launch {
                                val res = orchestrator.settingsRepository.importJson(importJsonDraft)
                                statusMessage = res.fold(
                                    onSuccess = { "Settings imported successfully." },
                                    onFailure = { "Invalid JSON: ${it.message}" }
                                )
                            }
                        }
                    )
                    SheetChip(
                        label = "Reset Defaults",
                        accent = SaggaColors.CrimsonError,
                        onClick = {
                            scope.launch {
                                orchestrator.settingsRepository.resetDefaults()
                                statusMessage = "Reset to defaults."
                            }
                        }
                    )
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(SaggaColors.Background)
                        .border(0.75.dp, SaggaColors.Border, RoundedCornerShape(8.dp))
                        .padding(8.dp)
                ) {
                    BasicTextField(
                        value = importJsonDraft,
                        onValueChange = { importJsonDraft = it },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                        maxLines = 4,
                        textStyle = TextStyle(
                            color = SaggaColors.TextSecondary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp
                        ),
                        cursorBrush = SolidColor(SaggaColors.Accent),
                        decorationBox = { inner ->
                            if (importJsonDraft.isEmpty()) {
                                Text(
                                    text = "Paste exported SaggaOS settings JSON here to import...",
                                    color = SaggaColors.TextMuted,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp
                                )
                            }
                            inner()
                        }
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        color = SaggaColors.TextMuted,
        fontFamily = FontFamily.Monospace,
        fontSize = 10.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.6.sp
    )
}

@Composable
private fun ToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = SaggaColors.TextPrimary,
            fontSize = 11.sp,
            modifier = Modifier.weight(1f)
        )
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun ParamSliderRow(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit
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
                fontSize = 11.sp
            )
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = SaggaColors.Accent,
                activeTrackColor = SaggaColors.Accent,
                inactiveTrackColor = SaggaColors.Border
            )
        )
    }
}

@Composable
private fun SheetChip(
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
            .padding(horizontal = 8.dp, vertical = 5.dp)
    ) {
        Text(
            text = label,
            color = accent,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            fontSize = 10.sp,
            maxLines = 1,
            softWrap = false
        )
    }
}
