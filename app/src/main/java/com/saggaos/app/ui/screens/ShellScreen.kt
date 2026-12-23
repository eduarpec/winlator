/*
 * SaggaOS — SHELL Tab (Interactive Alpine ARM64 PTY Terminal)
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.saggaos.app.terminal.AnsiParser
import com.saggaos.app.terminal.PtySession
import com.saggaos.app.terminal.ShellState
import com.saggaos.app.ui.theme.SaggaColors

@Composable
fun ShellScreen(ptySession: PtySession) {
    val shellState by ptySession.state.collectAsState()
    val lines by ptySession.lines.collectAsState()
    val listState = rememberLazyListState()

    var inputCommand by remember { mutableStateOf("") }
    var ctrlArmed by remember { mutableStateOf(false) }

    // Auto-start Alpine PTY on first visit if idle
    LaunchedEffect(Unit) {
        if (shellState == ShellState.IDLE) {
            ptySession.start()
        }
    }

    // Auto-scroll to latest terminal output
    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) {
            listState.animateScrollToItem(lines.lastIndex)
        }
    }

    val badgeColor = when (shellState) {
        ShellState.RUNNING_PTY -> SaggaColors.PhosphorGreen
        ShellState.RUNNING_PIPE, ShellState.EXTRACTING_ROOTFS, ShellState.RECONNECTING -> SaggaColors.PhosphorAmber
        ShellState.ERROR -> SaggaColors.CrimsonError
        ShellState.IDLE -> SaggaColors.TextMuted
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SaggaColors.Background)
    ) {
        // Top Action Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(SaggaColors.Surface)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "ALPINE",
                    color = SaggaColors.PhosphorGreen,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp
                )
                Box(
                    modifier = Modifier
                        .background(badgeColor.copy(alpha = 0.14f), RoundedCornerShape(4.dp))
                        .border(1.dp, badgeColor, RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = shellState.name,
                        color = badgeColor,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TerminalChip(
                    label = "HEALTH",
                    accent = SaggaColors.PhosphorGreen,
                    onClick = {
                        ptySession.sendLine("curl -s http://127.0.0.1:8080/health || echo 'AI_CORE_OFFLINE'")
                    }
                )
                TerminalChip(
                    label = "APK+",
                    accent = SaggaColors.PhosphorAmber,
                    onClick = {
                        ptySession.sendLine("apk update && apk add --no-cache python3 curl bash ca-certificates")
                    }
                )
                TerminalChip(
                    label = "RST",
                    accent = SaggaColors.TextMuted,
                    onClick = { ptySession.start() }
                )
            }
        }

        // ANSI CRT Terminal Output Viewport
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(SaggaColors.Background)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            items(lines) { rawLine ->
                val styled = remember(rawLine) { AnsiParser.parse(rawLine) }
                Text(
                    text = styled,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 16.sp
                )
            }
        }

        // Compact Extra-Keys Bar (Termux-inspired)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(SaggaColors.SurfaceElevated)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            ExtraKeyButton("ESC") { ptySession.sendRawBytes(byteArrayOf(0x1B)) }
            ExtraKeyButton(
                label = "CTRL",
                active = ctrlArmed
            ) { ctrlArmed = !ctrlArmed }
            ExtraKeyButton("^C", accent = SaggaColors.CrimsonError) {
                ctrlArmed = false
                ptySession.sendCtrlC()
            }
            ExtraKeyButton("TAB") { ptySession.sendRawBytes(byteArrayOf(0x09)) }
            ExtraKeyButton("↑") { ptySession.sendRawBytes("\u001B[A".toByteArray()) }
            ExtraKeyButton("↓") { ptySession.sendRawBytes("\u001B[B".toByteArray()) }
            ExtraKeyButton("←") { ptySession.sendRawBytes("\u001B[D".toByteArray()) }
            ExtraKeyButton("→") { ptySession.sendRawBytes("\u001B[C".toByteArray()) }
            ExtraKeyButton("CLR") { ptySession.clearOutput() }
        }

        // Command Input Row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(SaggaColors.Surface)
                .border(1.dp, SaggaColors.Border)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = if (ctrlArmed) "^>" else "$",
                color = if (ctrlArmed) SaggaColors.PhosphorAmber else SaggaColors.PhosphorGreen,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp
            )

            BasicTextField(
                value = inputCommand,
                onValueChange = { next ->
                    if (ctrlArmed && next.length == 1) {
                        val ch = next[0].uppercaseChar()
                        if (ch in 'A'..'Z') {
                            val ctrlByte = (ch.code - 'A'.code + 1).toByte()
                            ptySession.sendRawBytes(byteArrayOf(ctrlByte))
                        }
                        ctrlArmed = false
                        inputCommand = ""
                    } else {
                        inputCommand = next
                    }
                },
                modifier = Modifier.weight(1f),
                singleLine = true,
                textStyle = TextStyle(
                    color = SaggaColors.TextPrimary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp
                ),
                cursorBrush = SolidColor(SaggaColors.PhosphorGreen),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(
                    onSend = {
                        ptySession.sendLine(inputCommand)
                        inputCommand = ""
                    }
                ),
                decorationBox = { innerTextField ->
                    if (inputCommand.isEmpty()) {
                        Text(
                            text = "Enter Alpine command...",
                            color = SaggaColors.TextMuted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp
                        )
                    }
                    innerTextField()
                }
            )

            TerminalChip(
                label = "RUN",
                accent = SaggaColors.PhosphorGreen,
                onClick = {
                    ptySession.sendLine(inputCommand)
                    inputCommand = ""
                }
            )
        }
    }
}

@Composable
private fun TerminalChip(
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

@Composable
private fun ExtraKeyButton(
    label: String,
    active: Boolean = false,
    accent: Color = SaggaColors.TextPrimary,
    onClick: () -> Unit
) {
    val borderColor = if (active) SaggaColors.PhosphorAmber else SaggaColors.Border
    val bgColor = if (active) SaggaColors.PhosphorAmber.copy(alpha = 0.22f) else SaggaColors.Surface
    Box(
        modifier = Modifier
            .background(bgColor, RoundedCornerShape(4.dp))
            .border(1.dp, borderColor, RoundedCornerShape(4.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(
            text = label,
            color = if (active) SaggaColors.PhosphorAmber else accent,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 11.sp
        )
    }
}
