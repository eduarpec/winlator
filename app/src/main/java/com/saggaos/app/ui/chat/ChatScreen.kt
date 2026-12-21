/*
 * SaggaOS — Layer 1: Axis Chat Interface (ui/chat)
 * Communicates strictly with SaggaOrchestrator; raw model output is never rendered directly.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.ui.chat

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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.saggaos.app.core.orchestrator.AxisChatMessage
import com.saggaos.app.core.orchestrator.ChatAuthor
import com.saggaos.app.core.orchestrator.SaggaOrchestrator
import com.saggaos.app.service.AiEngineRepository
import com.saggaos.app.service.EngineStatus
import com.saggaos.app.ui.theme.SaggaColors

@Composable
fun ChatScreen(orchestrator: SaggaOrchestrator) {
    val messages by orchestrator.messages.collectAsState()
    val orchestratorState by orchestrator.state.collectAsState()
    val engineState by AiEngineRepository.state.collectAsState()
    val models by orchestrator.modelsManager.models.collectAsState()
    val activeModelId by orchestrator.modelsManager.activeModelId.collectAsState()

    val activeModel = remember(models, activeModelId) {
        models.firstOrNull { it.id == activeModelId } ?: models.firstOrNull()
    }

    val listState = rememberLazyListState()
    var inputText by remember { mutableStateOf("") }

    LaunchedEffect(messages.size, messages.lastOrNull()?.content?.length) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    val engineDotColor = when (engineState.status) {
        EngineStatus.ONLINE -> SaggaColors.AccentTeal
        EngineStatus.BOOTING -> SaggaColors.AccentAmber
        EngineStatus.ERROR -> SaggaColors.CrimsonError
        EngineStatus.STOPPED -> SaggaColors.TextMuted
    }

    val activeRouteLabel = remember(activeModel, engineState.status) {
        val modelTag = activeModel?.family?.displayName ?: "No model"
        if (engineState.status == EngineStatus.ONLINE) "$modelTag -> Axis" else "$modelTag (idle)"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SaggaColors.Background)
    ) {
        // Minimal Studio Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(engineDotColor)
                )
                Text(
                    text = "Axis",
                    color = SaggaColors.TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                    letterSpacing = 0.2.sp
                )
                Text(
                    text = activeRouteLabel,
                    color = SaggaColors.TextMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp
                )
            }

            Text(
                text = "New chat",
                color = SaggaColors.TextSecondary,
                fontSize = 11.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .border(0.75.dp, SaggaColors.Border, RoundedCornerShape(6.dp))
                    .clickable { orchestrator.clearConversation() }
                    .padding(horizontal = 10.dp, vertical = 5.dp)
            )
        }

        HorizontalDivider(thickness = 0.75.dp, color = SaggaColors.BorderSubtle)

        // Chat Stream
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            items(messages, key = { it.id }) { msg ->
                ChatBubbleItem(message = msg)
            }
        }

        // Subtle Processing Indicator (e.g., "Qwen 3.5 -> Axis")
        orchestratorState.subtleStatus?.let { status ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 4.dp),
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

        // Minimal Studio Composer
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(SaggaColors.Surface)
                .border(0.75.dp, SaggaColors.Border, RoundedCornerShape(14.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            BasicTextField(
                value = inputText,
                onValueChange = { inputText = it },
                modifier = Modifier.weight(1f),
                maxLines = 4,
                textStyle = TextStyle(
                    color = SaggaColors.TextPrimary,
                    fontSize = 13.sp,
                    lineHeight = 19.sp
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
                            text = "Message Axis or run /sh <command>...",
                            color = SaggaColors.TextMuted,
                            fontSize = 13.sp
                        )
                    }
                    innerTextField()
                }
            )

            val canSend = inputText.isNotBlank() && !orchestratorState.isBusy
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
                    fontSize = 11.sp
                )
            }
        }
    }
}

@Composable
private fun ChatBubbleItem(message: AxisChatMessage) {
    val isUser = message.author == ChatAuthor.USER

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        if (isUser) {
            Box(
                modifier = Modifier
                    .widthIn(max = 310.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(SaggaColors.UserBubble)
                    .border(0.75.dp, SaggaColors.Border, RoundedCornerShape(12.dp))
                    .padding(horizontal = 13.dp, vertical = 9.dp)
            ) {
                Text(
                    text = message.content,
                    color = SaggaColors.TextPrimary,
                    fontSize = 13.sp,
                    lineHeight = 19.sp
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth(0.95f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(SaggaColors.Surface)
                    .border(0.75.dp, SaggaColors.BorderSubtle, RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 11.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Axis",
                        color = SaggaColors.Accent,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 11.sp
                    )
                    message.pipelineBadge?.let { badge ->
                        Text(
                            text = badge,
                            color = SaggaColors.TextMuted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 9.sp
                        )
                    }
                }
                Spacer(modifier = Modifier.height(5.dp))
                Text(
                    text = if (message.content.isEmpty() && message.isStreaming) "…" else message.content,
                    color = SaggaColors.TextPrimary,
                    fontSize = 13.sp,
                    lineHeight = 19.sp
                )
            }
        }
    }
}
