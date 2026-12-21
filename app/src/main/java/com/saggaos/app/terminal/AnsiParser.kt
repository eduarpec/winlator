/*
 * SaggaOS — Retro-Terminal ANSI SGR Color Parser for Jetpack Compose
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.terminal

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight

/**
 * Parses ANSI SGR color escape sequences (\u001B[...m) into Compose [AnnotatedString]
 * while stripping non-SGR CSI cursor/erase sequences cleanly.
 */
object AnsiParser {

    private val CSI_REGEX = Regex("""\u001B\[([0-9;?]*)([A-Za-z])""")
    private val OSC_REGEX = Regex("""\u001B\][^\u0007\u001B]*(?:\u0007|\u001B\\)""")

    private val DEFAULT_FG = Color(0xFFD8F3E6)

    private val ANSI_COLORS = mapOf(
        30 to Color(0xFF3A444C),
        31 to Color(0xFFFF4D6D),
        32 to Color(0xFF00FF9C),
        33 to Color(0xFFFFB000),
        34 to Color(0xFF4CC9F0),
        35 to Color(0xFFC77DFF),
        36 to Color(0xFF48CAE4),
        37 to Color(0xFFE6F1F5),
        90 to Color(0xFF6C7A86),
        91 to Color(0xFFFF758F),
        92 to Color(0xFF56FFBD),
        93 to Color(0xFFFFD166),
        94 to Color(0xFF72EFDD),
        95 to Color(0xFFE0AAFF),
        96 to Color(0xFF90E0EF),
        97 to Color(0xFFFFFFFF)
    )

    fun parse(rawLine: String): AnnotatedString {
        val cleaned = OSC_REGEX.replace(rawLine, "")
        return buildAnnotatedString {
            var currentColor = DEFAULT_FG
            var currentWeight = FontWeight.Normal
            var lastIndex = 0

            for (match in CSI_REGEX.findAll(cleaned)) {
                if (match.range.first > lastIndex) {
                    val segment = cleaned.substring(lastIndex, match.range.first)
                    pushStyle(SpanStyle(color = currentColor, fontWeight = currentWeight))
                    append(segment)
                    pop()
                }

                val params = match.groupValues[1]
                val command = match.groupValues[2]
                if (command == "m") {
                    val codes = if (params.isEmpty()) listOf(0)
                    else params.split(';').mapNotNull { it.toIntOrNull() }

                    for (code in codes) {
                        when (code) {
                            0 -> {
                                currentColor = DEFAULT_FG
                                currentWeight = FontWeight.Normal
                            }
                            1 -> currentWeight = FontWeight.Bold
                            22 -> currentWeight = FontWeight.Normal
                            39 -> currentColor = DEFAULT_FG
                            in ANSI_COLORS -> currentColor = ANSI_COLORS[code] ?: DEFAULT_FG
                        }
                    }
                }
                lastIndex = match.range.last + 1
            }

            if (lastIndex < cleaned.length) {
                pushStyle(SpanStyle(color = currentColor, fontWeight = currentWeight))
                append(cleaned.substring(lastIndex))
                pop()
            }
        }
    }
}
