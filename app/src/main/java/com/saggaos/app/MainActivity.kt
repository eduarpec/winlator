/*
 * SaggaOS — Native Linux ARM64 + Local AI Core
 * Derived from Winlator (https://github.com/brunodev85/winlator) by brunodev85
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.saggaos.app.container.LinuxRootFs
import com.saggaos.app.core.SystemTelemetry

private val CrtBlack = Color(0xFF0A0C0E)
private val CrtSurface = Color(0xFF111519)
private val PhosphorGreen = Color(0xFF00FF9C)
private val PhosphorAmber = Color(0xFFFFB000)
private val MutedText = Color(0xFF8FA3AD)

private val SaggaColorScheme = darkColorScheme(
    primary = PhosphorGreen,
    secondary = PhosphorAmber,
    background = CrtBlack,
    surface = CrtSurface,
    onPrimary = CrtBlack,
    onBackground = Color(0xFFE6F1F5),
    onSurface = Color(0xFFE6F1F5)
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = SaggaColorScheme) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = CrtBlack
                ) {
                    SaggaBootScreen()
                }
            }
        }
    }
}

@Composable
private fun SaggaBootScreen() {
    val context = LocalContext.current
    val memory = remember { SystemTelemetry.readMemory(context) }
    val cores = remember { SystemTelemetry.cpuCoreCount() }
    val rootFsInstalled = remember { LinuxRootFs.alpine(context).isInstalled() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CrtBlack)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "SAGGA_OS // NATIVE ARM64 AI CORE",
            color = PhosphorGreen,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 18.sp
        )
        Text(
            text = "PHASE 1 BOOTSTRAP :: ZERO-X86 / ZERO-WINE",
            color = PhosphorAmber,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(CrtSurface, RoundedCornerShape(8.dp))
                .border(1.dp, PhosphorGreen.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "CPU_CORES   : $cores (arm64-v8a)",
                color = Color(0xFFE6F1F5),
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp
            )
            Text(
                text = "RAM_USAGE   : ${memory.usedMb} MB / ${memory.totalMb} MB",
                color = Color(0xFFE6F1F5),
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp
            )
            Text(
                text = "ALPINE_ROOT : ${if (rootFsInstalled) "READY" else "PENDING_PHASE_2"}",
                color = if (rootFsInstalled) PhosphorGreen else PhosphorAmber,
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp
            )
            Text(
                text = "AI_ENDPOINT : http://127.0.0.1:8080/v1 [STANDBY]",
                color = MutedText,
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp
            )
        }
    }
}
