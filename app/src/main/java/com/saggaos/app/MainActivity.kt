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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.saggaos.app.terminal.PtySession
import com.saggaos.app.ui.screens.CoreScreen
import com.saggaos.app.ui.screens.LogsScreen
import com.saggaos.app.ui.screens.ShellScreen
import com.saggaos.app.ui.theme.SaggaColors
import com.saggaos.app.ui.theme.SaggaTheme

private enum class SaggaTab(val label: String) {
    CORE("CORE"),
    SHELL("SHELL"),
    LOGS("LOGS")
}

class MainActivity : ComponentActivity() {

    private lateinit var ptySession: PtySession

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ptySession = PtySession(applicationContext, lifecycleScope)

        setContent {
            SaggaTheme {
                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(SaggaColors.Background),
                    color = SaggaColors.Background
                ) {
                    SaggaRootApp(ptySession = ptySession)
                }
            }
        }
    }

    override fun onDestroy() {
        ptySession.stop()
        super.onDestroy()
    }
}

@Composable
private fun SaggaRootApp(ptySession: PtySession) {
    var selectedTab by rememberSaveable { mutableStateOf(SaggaTab.CORE) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SaggaColors.Background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Box(modifier = Modifier.weight(1f)) {
            when (selectedTab) {
                SaggaTab.CORE -> CoreScreen()
                SaggaTab.SHELL -> ShellScreen(ptySession = ptySession)
                SaggaTab.LOGS -> LogsScreen()
            }
        }

        // CRT Bottom Navigation Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(SaggaColors.Surface)
                .border(1.dp, SaggaColors.Border)
                .padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            SaggaTab.entries.forEach { tab ->
                val isSelected = tab == selectedTab
                val textColor = if (isSelected) SaggaColors.PhosphorGreen else SaggaColors.TextMuted
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clickable { selectedTab = tab }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (isSelected) "[ ${tab.label} ]" else tab.label,
                        color = textColor,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = if (isSelected) FontWeight.ExtraBold else FontWeight.Medium,
                        fontSize = 13.sp
                    )
                }
            }
        }
    }
}
