/*
 * SaggaOS — Native Linux ARM64 + Modular AI Core for Axis
 * Derived from Winlator (https://github.com/brunodev85/winlator) by brunodev85
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.saggaos.app.core.orchestrator.SaggaCoreRuntime
import com.saggaos.app.core.orchestrator.SaggaOrchestrator
import com.saggaos.app.terminal.PtySession
import com.saggaos.app.ui.chat.ChatScreen
import com.saggaos.app.ui.models.ModelsScreen
import com.saggaos.app.ui.screens.ShellScreen
import com.saggaos.app.ui.screens.SystemScreen
import com.saggaos.app.ui.theme.SaggaColors
import com.saggaos.app.ui.theme.SaggaTheme

private enum class SaggaTab(val label: String) {
    AXIS("Agent"),
    MODELS("Models"),
    LINUX("Linux"),
    SYSTEM("System")
}

class MainActivity : ComponentActivity() {

    private lateinit var ptySession: PtySession
    private lateinit var orchestrator: SaggaOrchestrator

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ptySession = PtySession(applicationContext, lifecycleScope)
        orchestrator = SaggaCoreRuntime.getOrchestrator(applicationContext)

        setContent {
            SaggaTheme {
                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(SaggaColors.Background),
                    color = SaggaColors.Background
                ) {
                    SaggaRootApp(
                        orchestrator = orchestrator,
                        ptySession = ptySession
                    )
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
private fun SaggaRootApp(
    orchestrator: SaggaOrchestrator,
    ptySession: PtySession
) {
    var selectedTab by rememberSaveable { mutableStateOf(SaggaTab.AXIS) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SaggaColors.Background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Box(modifier = Modifier.weight(1f)) {
            when (selectedTab) {
                SaggaTab.AXIS -> ChatScreen(orchestrator = orchestrator)
                SaggaTab.MODELS -> ModelsScreen(modelsManager = orchestrator.modelsManager)
                SaggaTab.LINUX -> ShellScreen(ptySession = ptySession)
                SaggaTab.SYSTEM -> SystemScreen(agentRegistry = orchestrator.agentRegistry)
            }
        }

        HorizontalDivider(thickness = 0.75.dp, color = SaggaColors.BorderSubtle)

        // Minimalist Studio Bottom Navigation
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(SaggaColors.Surface)
                .padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            SaggaTab.entries.forEach { tab ->
                val isSelected = tab == selectedTab
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clickable { selectedTab = tab }
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = tab.label,
                        color = if (isSelected) SaggaColors.TextPrimary else SaggaColors.TextMuted,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        fontSize = 12.sp
                    )
                    Box(
                        modifier = Modifier
                            .width(18.dp)
                            .height(2.dp)
                            .clip(RoundedCornerShape(1.dp))
                            .background(
                                if (isSelected) SaggaColors.Accent else SaggaColors.Surface
                            )
                    )
                }
            }
        }
    }
}
