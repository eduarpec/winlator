/*
 * SaggaOS beta 2.0 — Open WebUI Style Markdown, Code Blocks, <think> Accordion & /sh Raw Block
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.saggaos.app.ui.theme.SaggaColors
import com.saggaos.core.runs.ShellExecutionRecord

sealed interface MarkdownSegment {
    data class Prose(val text: String) : MarkdownSegment
    data class CodeBlock(val language: String, val code: String) : MarkdownSegment
}

/**
 * Deterministic Markdown segmenter separating fenced code blocks (```lang ... ```)
 * from prose without breaking on streaming/unclosed backticks.
 */
object MarkdownSegmentParser {

    fun parse(markdown: String): List<MarkdownSegment> {
        if (markdown.isEmpty()) return emptyList()
        val lines = markdown.replace("\r\n", "\n").lines()
        val segments = mutableListOf<MarkdownSegment>()
        val proseBuf = mutableListOf<String>()
        val codeBuf = mutableListOf<String>()
        var inCode = false
        var currentLang = "text"

        fun flushProse() {
            val text = proseBuf.joinToString("\n").trim()
            if (text.isNotEmpty()) segments.add(MarkdownSegment.Prose(text))
            proseBuf.clear()
        }

        fun flushCode() {
            val code = codeBuf.joinToString("\n").trimEnd()
            segments.add(MarkdownSegment.CodeBlock(language = currentLang.ifBlank { "text" }, code = code))
            codeBuf.clear()
        }

        for (line in lines) {
            val trimmed = line.trimStart()
            if (trimmed.startsWith("```")) {
                if (!inCode) {
                    flushProse()
                    currentLang = trimmed.removePrefix("```").trim().take(24).ifBlank { "text" }
                    inCode = true
                } else {
                    flushCode()
                    inCode = false
                    currentLang = "text"
                }
            } else if (inCode) {
                codeBuf.add(line)
            } else {
                proseBuf.add(line)
            }
        }

        if (inCode) flushCode() else flushProse()
        return segments
    }
}

/**
 * Renders an Axis message body with:
 * 1. Collapsible raw `/sh` execution block (always rendered before `@axis` summary when present)
 * 2. Collapsible `<think> / Razonamiento` accordion (closed by default)
 * 3. Parsed Markdown prose & fenced code blocks with language header and real Copy button
 */
@Composable
fun MarkdownMessageView(
    content: String,
    reasoning: String,
    shellRecord: ShellExecutionRecord?,
    showReasoningAccordion: Boolean,
    forceExpandShell: Boolean,
    textScale: Float
) {
    val clipboard = LocalClipboardManager.current
    val safeScale = textScale.coerceIn(0.85f, 1.25f)
    val segments = remember(content) { MarkdownSegmentParser.parse(content) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 1. Structured raw /sh execution block (always shown before @axis summary)
        if (shellRecord != null) {
            CollapsibleShellRecordCard(
                record = shellRecord,
                forceExpand = forceExpandShell,
                scale = safeScale,
                onCopyOutput = {
                    clipboard.setText(AnnotatedString(shellRecord.combinedRawOutput()))
                }
            )
        }

        // 2. Collapsible <think> / Razonamiento accordion (closed by default)
        if (showReasoningAccordion && reasoning.isNotBlank()) {
            CollapsibleReasoningAccordion(
                reasoning = reasoning,
                scale = safeScale
            )
        }

        // 3. Final Axis prose + fenced code blocks
        if (segments.isEmpty() && content.isNotBlank()) {
            Text(
                text = content,
                color = SaggaColors.TextPrimary,
                fontSize = (13f * safeScale).sp,
                lineHeight = (19f * safeScale).sp
            )
        } else {
            segments.forEach { segment ->
                when (segment) {
                    is MarkdownSegment.Prose -> {
                        Text(
                            text = segment.text,
                            color = SaggaColors.TextPrimary,
                            fontSize = (13f * safeScale).sp,
                            lineHeight = (19f * safeScale).sp
                        )
                    }
                    is MarkdownSegment.CodeBlock -> {
                        CodeBlockCard(
                            language = segment.language,
                            code = segment.code,
                            scale = safeScale,
                            onCopy = { clipboard.setText(AnnotatedString(segment.code)) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CollapsibleReasoningAccordion(
    reasoning: String,
    scale: Float
) {
    var expanded by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(SaggaColors.Background)
            .border(0.75.dp, SaggaColors.Border, RoundedCornerShape(8.dp))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(horizontal = 10.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (expanded) "▼ Razonamiento (<think>)" else "▶ Razonamiento (<think>)",
                color = SaggaColors.TextSecondary,
                fontFamily = FontFamily.Monospace,
                fontSize = (10f * scale).sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "${reasoning.length} chars",
                color = SaggaColors.TextMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 9.sp
            )
        }

        if (expanded) {
            Text(
                text = reasoning,
                color = SaggaColors.TextMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = (11f * scale).sp,
                lineHeight = (15f * scale).sp,
                modifier = Modifier.padding(start = 10.dp, end = 10.dp, bottom = 9.dp)
            )
        }
    }
}

@Composable
private fun CollapsibleShellRecordCard(
    record: ShellExecutionRecord,
    forceExpand: Boolean,
    scale: Float,
    onCopyOutput: () -> Unit
) {
    var expanded by remember(forceExpand) { mutableStateOf(forceExpand || !record.isSuccess) }
    var copied by remember { mutableStateOf(false) }

    val statusColor = if (record.isSuccess) SaggaColors.AccentTeal else SaggaColors.CrimsonError

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(SaggaColors.Background)
            .border(0.75.dp, statusColor.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(SaggaColors.SurfaceElevated)
                .clickable { expanded = !expanded }
                .padding(horizontal = 10.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "${if (expanded) "▼" else "▶"} /sh ${record.command}",
                color = SaggaColors.TextPrimary,
                fontFamily = FontFamily.Monospace,
                fontSize = (10f * scale).sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "exit=${record.exitCode} • ${record.durationMs}ms",
                color = statusColor,
                fontFamily = FontFamily.Monospace,
                fontSize = 9.sp,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(start = 8.dp)
            )
        }

        if (expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val raw = record.combinedRawOutput().ifBlank { "(sin salida en stdout/stderr)" }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                ) {
                    Text(
                        text = raw,
                        color = if (record.stderr.isNotBlank() && record.stdout.isBlank()) {
                            SaggaColors.CrimsonError
                        } else {
                            SaggaColors.TextSecondary
                        },
                        fontFamily = FontFamily.Monospace,
                        fontSize = (10.5f * scale).sp,
                        lineHeight = (15f * scale).sp
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    Text(
                        text = if (copied) "Copied" else "Copy raw",
                        color = SaggaColors.Accent,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .clickable {
                                onCopyOutput()
                                copied = true
                            }
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun CodeBlockCard(
    language: String,
    code: String,
    scale: Float,
    onCopy: () -> Unit
) {
    var copied by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(SaggaColors.Background)
            .border(0.75.dp, SaggaColors.Border, RoundedCornerShape(8.dp))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(SaggaColors.SurfaceElevated)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = language.lowercase(),
                color = SaggaColors.TextMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp
            )
            Text(
                text = if (copied) "Copied" else "Copy",
                color = if (copied) SaggaColors.AccentTeal else SaggaColors.Accent,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                fontSize = 10.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .clickable {
                        onCopy()
                        copied = true
                    }
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(10.dp)
        ) {
            Text(
                text = code,
                color = SaggaColors.TextPrimary,
                fontFamily = FontFamily.Monospace,
                fontSize = (11f * scale).sp,
                lineHeight = (16f * scale).sp
            )
        }
    }
}
