/*
 * SaggaOS — LOGS Tab (Real-Time Kernel & Inference Engine Monitor)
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.saggaos.app.service.AiEngineRepository
import com.saggaos.app.ui.theme.SaggaColors

@Composable
fun LogsScreen() {
    val allLogs by AiEngineRepository.logs.collectAsState()
    val clipboard = LocalClipboardManager.current
    val listState = rememberLazyListState()

    var errorsOnly by remember { mutableStateOf(false) }
    var copiedFeedback by remember { mutableStateOf(false) }

    val filteredLogs = remember(allLogs, errorsOnly) {
        if (!errorsOnly) allLogs
        else allLogs.filter { isErrorLine(it) }
    }

    LaunchedEffect(filteredLogs.size) {
        if (filteredLogs.isNotEmpty()) {
            listState.animateScrollToItem(filteredLogs.lastIndex)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SaggaColors.Background)
    ) {
        // Header & Actions
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(SaggaColors.Surface)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "KERNEL LOGS (${filteredLogs.size})",
                color = SaggaColors.PhosphorGreen,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp
            )

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                LogActionChip(
                    label = if (errorsOnly) "ERRORS" else "ALL",
                    accent = if (errorsOnly) SaggaColors.CrimsonError else SaggaColors.PhosphorAmber,
                    onClick = { errorsOnly = !errorsOnly }
                )
                LogActionChip(
                    label = if (copiedFeedback) "COPIED" else "COPY",
                    accent = SaggaColors.PhosphorGreen,
                    onClick = {
                        clipboard.setText(AnnotatedString(filteredLogs.joinToString("\n")))
                        copiedFeedback = true
                    }
                )
                LogActionChip(
                    label = "CLEAR",
                    accent = SaggaColors.TextMuted,
                    onClick = {
                        AiEngineRepository.clearLogs()
                        copiedFeedback = false
                    }
                )
            }
        }

        if (filteredLogs.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (errorsOnly) "NO ERRORS CAPTURED" else "AWAITING KERNEL / LLAMA_SERVER OUTPUT...",
                    color = SaggaColors.TextMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                items(filteredLogs) { line ->
                    val lineColor = when {
                        isErrorLine(line) -> SaggaColors.CrimsonError
                        line.startsWith("[CORE]") -> SaggaColors.PhosphorGreen
                        line.startsWith("[PROOT]") -> SaggaColors.PhosphorAmber
                        else -> SaggaColors.TextPrimary
                    }
                    Text(
                        text = line,
                        color = lineColor,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 15.sp
                    )
                }
            }
        }
    }
}

private fun isErrorLine(line: String): Boolean =
    line.contains(":ERR]", ignoreCase = true) ||
        line.contains("error", ignoreCase = true) ||
        line.contains("fatal", ignoreCase = true) ||
        line.contains("failed", ignoreCase = true)

@Composable
private fun LogActionChip(
    label: String,
    accent: Color,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .background(accent.copy(alpha = 0.14f), RoundedCornerShape(4.dp))
            .border(1.dp, accent.copy(alpha = 0.7f), RoundedCornerShape(4.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Text(
            text = label,
            color = accent,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 11.sp
        )
    }
}
