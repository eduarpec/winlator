/*
 * SaggaOS beta 2.0 — Layer 1: Open WebUI Style Agent Chat Interface (ui/chat)
 * Features:
 *  - Compact Top Bar (Model selector, live ONLINE/STOPPED + RSS chip, Start/Stop, New chat, History, Personalization)
 *  - Markdown bubbles with code Copy, collapsible <think>, raw /sh block, tool-call approval cards, HH:mm timestamp
 *  - Telemetry footer (@orquesta -> @axis, tok/s, latency, EXPRESS/NORMAL, [FALLBACK: LLAMA3.2])
 *  - Per-message actions (Copiar, Regenerar, Ver stdout/logs)
 *  - Bottom composer with + menu (/sh, /docs, presets, index doc), real Stop button (cancelRun), and GUARD watermark
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.ui.chat

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.saggaos.app.core.models_manager.LocalModel
import com.saggaos.app.core.orchestrator.AxisChatMessage
import com.saggaos.app.core.orchestrator.ChatAuthor
import com.saggaos.app.core.orchestrator.SaggaOrchestrator
import com.saggaos.app.service.AiEngineRepository
import com.saggaos.app.service.EngineStatus
import com.saggaos.app.ui.theme.SaggaColors
import com.saggaos.core.runs.MessageToolCall
import com.saggaos.core.runs.ToolCallStatus
import com.saggaos.core.settings.ModelPreset
import com.saggaos.core.settings.UiVisibilityConfig
import com.saggaos.core.system.SaggaForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ChatScreen(orchestrator: SaggaOrchestrator) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    val messages by orchestrator.messages.collectAsState()
    val sessions by orchestrator.sessions.collectAsState()
    val activeChatId by orchestrator.activeChatId.collectAsState()
    val orchestratorState by orchestrator.state.collectAsState()
    val engineState by AiEngineRepository.state.collectAsState()
    val models by orchestrator.modelsManager.models.collectAsState()
    val activeModelId by orchestrator.modelsManager.activeModelId.collectAsState()
    val settings by orchestrator.settingsRepository.settings.collectAsState()
    val breakerSnap by orchestrator.agentRegistry.slot2Breaker.snapshot.collectAsState()

    val vis = settings.uiVisibility
    val listState = rememberLazyListState()

    var inputText by remember { mutableStateOf("") }
    var showModelMenu by remember { mutableStateOf(false) }
    var showPlusMenu by remember { mutableStateOf(false) }
    var showHistoryDrawer by remember { mutableStateOf(false) }
    var showPersonalization by remember { mutableStateOf(false) }
    val expandedShellMessages = remember { mutableStateMapOf<String, Boolean>() }

    // Reactive reconciliation & model index refresh whenever user returns from Models/Linux/System
    LaunchedEffect(Unit) {
        orchestrator.onAgentTabResumed()
    }

    LaunchedEffect(messages.size, messages.lastOrNull()?.content?.length) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    val docAttachLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch(Dispatchers.IO) {
                runCatching {
                    val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                    if (text.isNotBlank()) {
                        val name = uri.lastPathSegment?.substringAfterLast('/') ?: "doc_${System.currentTimeMillis()}.md"
                        val chunks = orchestrator.agentRegistry.investigadorEngine.indexMarkdownDocument(name, text)
                        SaggaForegroundService.log("[DOCS] Indexed attached document '$name' ($chunks chunks)")
                    }
                }
            }
        }
    }

    // Live active model resolution (prefers running engine model path if ONLINE/BOOTING)
    val runningModelName = remember(engineState.status, engineState.config.modelPath, models, activeModelId) {
        if (engineState.isActive && engineState.config.modelPath.isNotBlank()) {
            File(engineState.config.modelPath).name.substringBeforeLast('.')
        } else {
            val selected = models.firstOrNull { it.id == activeModelId } ?: models.firstOrNull()
            selected?.displayName ?: "Select model"
        }
    }

    val selectedLocalModel: LocalModel? = remember(models, activeModelId) {
        models.firstOrNull { it.id == activeModelId } ?: models.firstOrNull()
    }

    val engineDotColor = when (engineState.status) {
        EngineStatus.ONLINE -> SaggaColors.AccentTeal
        EngineStatus.BOOTING -> SaggaColors.AccentAmber
        EngineStatus.ERROR -> SaggaColors.CrimsonError
        EngineStatus.STOPPED -> SaggaColors.TextMuted
    }

    val statusChipText = when (engineState.status) {
        EngineStatus.ONLINE -> if (engineState.processRssMb > 0L) "ONLINE • ${engineState.processRssMb}M" else "ONLINE"
        EngineStatus.BOOTING -> "BOOTING"
        EngineStatus.ERROR -> "ERR"
        EngineStatus.STOPPED -> "STOPPED"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SaggaColors.Background)
    ) {
        // 1. Compact Open WebUI Top Bar
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(SaggaColors.Surface)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    // History Drawer Trigger
                    TopBarChip(label = "☰", accent = SaggaColors.TextSecondary) {
                        showHistoryDrawer = true
                    }

                    // Quick Model Selector Dropdown
                    Box {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(SaggaColors.Background)
                                .border(0.75.dp, SaggaColors.Border, RoundedCornerShape(8.dp))
                                .clickable { showModelMenu = true }
                                .padding(horizontal = 9.dp, vertical = 5.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(engineDotColor)
                            )
                            Text(
                                text = runningModelName,
                                color = SaggaColors.TextPrimary,
                                fontWeight = FontWeight.Medium,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.widthIn(max = 128.dp)
                            )
                            Text(
                                text = "▾",
                                color = SaggaColors.TextMuted,
                                fontSize = 10.sp
                            )
                        }

                        DropdownMenu(
                            expanded = showModelMenu,
                            onDismissRequest = { showModelMenu = false },
                            modifier = Modifier.background(SaggaColors.SurfaceElevated)
                        ) {
                            if (models.isEmpty()) {
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = "No GGUF imported (open Models tab)",
                                            color = SaggaColors.TextMuted,
                                            fontSize = 11.sp
                                        )
                                    },
                                    onClick = { showModelMenu = false }
                                )
                            } else {
                                models.forEach { m ->
                                    DropdownMenuItem(
                                        text = {
                                            Column {
                                                Text(
                                                    text = "${m.family.displayName} • ${m.fileName}",
                                                    color = if (m.id == activeModelId) SaggaColors.Accent else SaggaColors.TextPrimary,
                                                    fontSize = 11.sp,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    text = m.formattedSize,
                                                    color = SaggaColors.TextMuted,
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 9.sp
                                                )
                                            }
                                        },
                                        onClick = {
                                            showModelMenu = false
                                            orchestrator.startModel(m)
                                        }
                                    )
                                }
                            }
                            if (engineState.isActive) {
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = "Unload active model (free RAM)",
                                            color = SaggaColors.AccentAmber,
                                            fontSize = 11.sp
                                        )
                                    },
                                    onClick = {
                                        showModelMenu = false
                                        orchestrator.unloadActiveModel()
                                    }
                                )
                            }
                        }
                    }
                }

                // Right Controls: Start/Stop + New + Prefs
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    TopBarChip(
                        label = if (engineState.isActive) "Stop" else "Start",
                        accent = if (engineState.isActive) SaggaColors.CrimsonError else SaggaColors.AccentTeal
                    ) {
                        if (engineState.isActive) {
                            orchestrator.unloadActiveModel()
                        } else if (selectedLocalModel != null) {
                            orchestrator.startModel(selectedLocalModel)
                        }
                    }
                    TopBarChip(label = "New", accent = SaggaColors.TextSecondary) {
                        orchestrator.createNewChat()
                    }
                    TopBarChip(label = "⚙", accent = SaggaColors.Accent) {
                        showPersonalization = true
                    }
                }
            }

            // Live Reactive Status Strip (never stale)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = statusChipText,
                        color = engineDotColor,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 9.sp
                    )
                    if (engineState.isFallbackActive) {
                        Text(
                            text = "[${engineState.fallbackBadge ?: "FALLBACK: LLAMA3.2"}]",
                            color = SaggaColors.AccentAmber,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 9.sp
                        )
                    }
                }

                if (vis.showGuardWatermark) {
                    val guardLabel = buildString {
                        append("GUARD: ")
                        append(if (settings.adrenoVulkanFallback) "CPU" else "AUTO")
                        append(" • CB=")
                        append(breakerSnap.state.name)
                    }
                    Text(
                        text = guardLabel,
                        color = SaggaColors.TextMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        HorizontalDivider(thickness = 0.75.dp, color = SaggaColors.BorderSubtle)

        // 2. Chat Stream
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            items(messages, key = { it.id }) { msg ->
                OpenWebUiBubble(
                    message = msg,
                    visibility = vis,
                    forceExpandShell = expandedShellMessages[msg.id] == true,
                    isBusy = orchestratorState.isBusy,
                    onCopyMessage = {
                        clipboard.setText(AnnotatedString(msg.content))
                    },
                    onRegenerate = {
                        orchestrator.regenerateMessage(msg.id)
                    },
                    onToggleShellView = {
                        expandedShellMessages[msg.id] = !(expandedShellMessages[msg.id] == true)
                    },
                    onResolveToolCall = { toolId, approved ->
                        orchestrator.resolveToolCall(msg.id, toolId, approved)
                    }
                )
            }
        }

        // Quick Suggestions (when enabled & fresh conversation)
        if (vis.showQuickSuggestions && messages.size <= 1 && !orchestratorState.isBusy) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf(
                    "/sh uname -a && free -m",
                    "/docs alpine",
                    "Escribe un script /bin/sh para monitorear RAM"
                ).forEach { suggestion ->
                    TopBarChip(label = suggestion, accent = SaggaColors.TextSecondary) {
                        inputText = suggestion
                    }
                }
            }
        }

        // Subtle Processing Status Strip
        orchestratorState.subtleStatus?.let { status ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(5.dp)
                        .clip(CircleShape)
                        .background(SaggaColors.Accent)
                )
                Text(
                    text = status,
                    color = SaggaColors.TextMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp
                )
            }
        }

        // 3. Bottom Open WebUI Composer (+ Menu, Input, Send / Stop)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(SaggaColors.Surface)
                .border(0.75.dp, SaggaColors.Border, RoundedCornerShape(14.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(SaggaColors.SurfaceElevated)
                        .border(0.75.dp, SaggaColors.Border, RoundedCornerShape(8.dp))
                        .clickable { showPlusMenu = true }
                ) {
                    Text(
                        text = "+",
                        color = SaggaColors.TextPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp
                    )
                }

                DropdownMenu(
                    expanded = showPlusMenu,
                    onDismissRequest = { showPlusMenu = false },
                    modifier = Modifier.background(SaggaColors.SurfaceElevated)
                ) {
                    vis.commandShortcuts.forEach { shortcut ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = "Shortcut: $shortcut",
                                    color = SaggaColors.TextPrimary,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp
                                )
                            },
                            onClick = {
                                showPlusMenu = false
                                if (shortcut.trim() == "/clear") {
                                    orchestrator.createNewChat()
                                } else {
                                    inputText = shortcut
                                }
                            }
                        )
                    }
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = "Index local .md / .txt doc (FTS5/LIKE)",
                                color = SaggaColors.AccentTeal,
                                fontSize = 11.sp
                            )
                        },
                        onClick = {
                            showPlusMenu = false
                            docAttachLauncher.launch(arrayOf("text/*", "*/*"))
                        }
                    )
                    ModelPreset.entries.forEach { preset ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = "Preset: ${preset.label}",
                                    color = SaggaColors.Accent,
                                    fontSize = 11.sp
                                )
                            },
                            onClick = {
                                showPlusMenu = false
                                scope.launch {
                                    orchestrator.settingsRepository.applyPreset(preset, activeModelId)
                                }
                            }
                        )
                    }
                }
            }

            BasicTextField(
                value = inputText,
                onValueChange = { inputText = it },
                modifier = Modifier.weight(1f),
                maxLines = 4,
                textStyle = TextStyle(
                    color = SaggaColors.TextPrimary,
                    fontSize = (13f * vis.textScale.coerceIn(0.85f, 1.25f)).sp,
                    lineHeight = (19f * vis.textScale.coerceIn(0.85f, 1.25f)).sp
                ),
                cursorBrush = SolidColor(SaggaColors.Accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(
                    onSend = {
                        if (inputText.isNotBlank() && !orchestratorState.isBusy) {
                            orchestrator.submitUserMessage(inputText)
                            inputText = ""
                        }
                    }
                ),
                decorationBox = { innerTextField ->
                    if (inputText.isEmpty()) {
                        Text(
                            text = "Message Axis, /sh <cmd>, or /docs <query>...",
                            color = SaggaColors.TextMuted,
                            fontSize = 12.sp
                        )
                    }
                    innerTextField()
                }
            )

            if (orchestratorState.isBusy) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(SaggaColors.CrimsonError.copy(alpha = 0.18f))
                        .border(0.75.dp, SaggaColors.CrimsonError, RoundedCornerShape(8.dp))
                        .clickable { orchestrator.cancelRun() }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = "Stop",
                        color = SaggaColors.CrimsonError,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 11.sp,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            } else {
                val canSend = inputText.isNotBlank()
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (canSend) SaggaColors.Accent else SaggaColors.SurfaceElevated)
                        .clickable(enabled = canSend) {
                            orchestrator.submitUserMessage(inputText)
                            inputText = ""
                        }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = "Send",
                        color = if (canSend) SaggaColors.Background else SaggaColors.TextMuted,
                        fontWeight = FontWeight.Medium,
                        fontSize = 11.sp,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
    }

    if (showHistoryDrawer) {
        ChatHistoryDrawer(
            sessions = sessions,
            activeChatId = activeChatId,
            onSelectChat = { orchestrator.switchChat(it) },
            onNewChat = { orchestrator.createNewChat() },
            onCompactActive = { orchestrator.compactHistory() },
            onDeleteChat = { orchestrator.deleteChat(it) },
            onDismiss = { showHistoryDrawer = false }
        )
    }

    if (showPersonalization) {
        PersonalizationSheet(
            orchestrator = orchestrator,
            onDismiss = { showPersonalization = false }
        )
    }
}

@Composable
private fun OpenWebUiBubble(
    message: AxisChatMessage,
    visibility: UiVisibilityConfig,
    forceExpandShell: Boolean,
    isBusy: Boolean,
    onCopyMessage: () -> Unit,
    onRegenerate: () -> Unit,
    onToggleShellView: () -> Unit,
    onResolveToolCall: (toolCallId: String, approved: Boolean) -> Unit
) {
    val isUser = message.author == ChatAuthor.USER
    val timeText = remember(message.timestampMs) {
        SimpleDateFormat("HH:mm", Locale.US).format(Date(message.timestampMs))
    }
    var copied by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        if (isUser) {
            Column(
                modifier = Modifier
                    .widthIn(max = 310.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(SaggaColors.UserBubble)
                    .border(0.75.dp, SaggaColors.Border, RoundedCornerShape(12.dp))
                    .padding(horizontal = 13.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = message.content,
                    color = SaggaColors.TextPrimary,
                    fontSize = (13f * visibility.textScale.coerceIn(0.85f, 1.25f)).sp,
                    lineHeight = (19f * visibility.textScale.coerceIn(0.85f, 1.25f)).sp
                )
                if (visibility.showTimestamps) {
                    Text(
                        text = timeText,
                        color = SaggaColors.TextMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        modifier = Modifier.align(Alignment.End)
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth(0.96f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(SaggaColors.Surface)
                    .border(0.75.dp, SaggaColors.BorderSubtle, RoundedCornerShape(12.dp))
                    .padding(horizontal = 13.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                // Header: Axis + Timestamp + Fallback Badge
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Axis",
                            color = SaggaColors.Accent,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 11.sp
                        )
                        message.fallbackBadge?.let { fb ->
                            Text(
                                text = "[$fb]",
                                color = SaggaColors.AccentAmber,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 9.sp
                            )
                        }
                    }
                    if (visibility.showTimestamps) {
                        Text(
                            text = timeText,
                            color = SaggaColors.TextMuted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 9.sp
                        )
                    }
                }

                // Body (raw /sh block + <think> accordion + Markdown with code Copy)
                if (message.content.isEmpty() && message.isStreaming && message.shellRecord == null && message.reasoning.isEmpty()) {
                    Text(
                        text = "…",
                        color = SaggaColors.TextMuted,
                        fontSize = 13.sp
                    )
                } else {
                    MarkdownMessageView(
                        content = message.content,
                        reasoning = message.reasoning,
                        shellRecord = message.shellRecord,
                        showReasoningAccordion = visibility.showReasoningAccordion,
                        forceExpandShell = forceExpandShell,
                        textScale = visibility.textScale
                    )
                }

                // Explicit Tool Call Approval Cards (PENDING / APPROVED / REJECTED / DONE)
                message.toolCalls.forEach { tc ->
                    ToolCallApprovalCard(
                        toolCall = tc,
                        onApprove = { onResolveToolCall(tc.id, true) },
                        onReject = { onResolveToolCall(tc.id, false) }
                    )
                }

                // Telemetry Footer
                if (visibility.showTelemetryBadges && !message.isStreaming) {
                    val telemetryParts = buildList {
                        message.pipelineBadge?.let { add(it) }
                        if (message.tokensPerSecond > 0f) {
                            add(String.format(Locale.US, "%.1f tok/s", message.tokensPerSecond))
                        }
                        if (message.latencyMs > 0L) add("${message.latencyMs}ms")
                        message.guardModeLabel?.let { add(it) }
                    }
                    if (telemetryParts.isNotEmpty()) {
                        Text(
                            text = telemetryParts.joinToString(" • "),
                            color = SaggaColors.TextMuted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 9.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // Per-Message Action Bar (Copiar, Regenerar, Ver stdout/logs)
                if (visibility.showMessageActions && !message.isStreaming) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ActionTextButton(if (copied) "Copiado" else "Copiar") {
                            onCopyMessage()
                            copied = true
                        }
                        if (!isBusy) {
                            ActionTextButton("Regenerar", onRegenerate)
                        }
                        if (message.shellRecord != null) {
                            ActionTextButton("Ver stdout/logs", onToggleShellView)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolCallApprovalCard(
    toolCall: MessageToolCall,
    onApprove: () -> Unit,
    onReject: () -> Unit
) {
    val badgeColor = when (toolCall.status) {
        ToolCallStatus.PENDING -> SaggaColors.AccentAmber
        ToolCallStatus.APPROVED -> SaggaColors.Accent
        ToolCallStatus.REJECTED -> SaggaColors.CrimsonError
        ToolCallStatus.DONE -> SaggaColors.AccentTeal
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(SaggaColors.Background)
            .border(0.75.dp, badgeColor.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "${toolCall.toolName} (${toolCall.targetAgent})",
                color = SaggaColors.TextPrimary,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                fontSize = 10.sp
            )
            Text(
                text = toolCall.status.name,
                color = badgeColor,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 9.sp
            )
        }
        Text(
            text = "$ ${toolCall.commandOrPayload}",
            color = SaggaColors.TextSecondary,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp
        )
        toolCall.resultSummary?.let { summary ->
            Text(
                text = summary,
                color = SaggaColors.AccentTeal,
                fontFamily = FontFamily.Monospace,
                fontSize = 9.sp
            )
        }
        if (toolCall.status == ToolCallStatus.PENDING) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TopBarChip("Aprobar", SaggaColors.AccentTeal, onApprove)
                TopBarChip("Rechazar", SaggaColors.CrimsonError, onReject)
            }
        }
    }
}

@Composable
private fun TopBarChip(
    label: String,
    accent: Color,
    onClick: () -> Unit
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(accent.copy(alpha = 0.14f))
            .border(0.75.dp, accent.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp)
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

@Composable
private fun ActionTextButton(label: String, onClick: () -> Unit) {
    Text(
        text = label,
        color = SaggaColors.TextMuted,
        fontFamily = FontFamily.Monospace,
        fontSize = 10.sp,
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 2.dp)
    )
}
