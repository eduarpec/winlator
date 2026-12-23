/*
 * SaggaOS beta 2.0 — Personalization & Model Configuration Contracts (Open WebUI -> Kotlin)
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.settings

import kotlinx.serialization.Serializable

@Serializable
enum class ModelPreset(val label: String) {
    EXPRESS("Express"),
    BALANCED("Balanced"),
    CODE_SHELL("Code/Shell")
}

@Serializable
enum class ShellApprovalMode(val label: String) {
    AUTO("Auto"),
    CONFIRM_DESTRUCTIVE("Confirmar destructivos"),
    ALWAYS_CONFIRM("Siempre confirmar")
}

@Serializable
data class ModelParams(
    val systemPrompt: String = "",
    val temperature: Float = 0.35f,
    val topP: Float = 0.90f,
    val maxTokens: Int = 768,
    val contextLength: Int = 4096,
    val enableThinking: Boolean = false
) {
    companion object {
        fun forPreset(preset: ModelPreset): ModelParams = when (preset) {
            ModelPreset.EXPRESS -> ModelParams(
                temperature = 0.25f,
                topP = 0.85f,
                maxTokens = 384,
                contextLength = 2048,
                enableThinking = false
            )
            ModelPreset.BALANCED -> ModelParams(
                temperature = 0.45f,
                topP = 0.90f,
                maxTokens = 768,
                contextLength = 4096,
                enableThinking = false
            )
            ModelPreset.CODE_SHELL -> ModelParams(
                temperature = 0.15f,
                topP = 0.85f,
                maxTokens = 1024,
                contextLength = 4096,
                enableThinking = true
            )
        }
    }
}

@Serializable
data class UiVisibilityConfig(
    val showTimestamps: Boolean = true,
    val showTelemetryBadges: Boolean = true,
    val showReasoningAccordion: Boolean = true,
    val showMessageActions: Boolean = true,
    val showQuickSuggestions: Boolean = true,
    val showGuardWatermark: Boolean = true,
    val textScale: Float = 1.0f,
    val commandShortcuts: List<String> = listOf("/sh ", "/docs ", "/clear")
)

@Serializable
data class FallbackModelConfig(
    val variantId: String = DEFAULT_VARIANT_ID,
    val displayName: String = "Llama 3.2 1B Fallback",
    val badgeTag: String = "FALLBACK: LLAMA3.2",
    val fileName: String = DEFAULT_FILE_NAME,
    val downloadUrl: String = DEFAULT_DOWNLOAD_URL,
    val expectedSha256: String = "",
    val autoFailoverEnabled: Boolean = true
) {
    companion object {
        const val DEFAULT_VARIANT_ID = "llama_3_2_1b"
        const val DEFAULT_FILE_NAME = "Llama-3.2-1B-Instruct-Q4_K_M.gguf"
        const val DEFAULT_DOWNLOAD_URL =
            "https://huggingface.co/bartowski/Llama-3.2-1B-Instruct-GGUF/resolve/main/Llama-3.2-1B-Instruct-Q4_K_M.gguf"

        val GEMMA_ALTERNATIVE = FallbackModelConfig(
            variantId = "gemma_3_1b",
            displayName = "Gemma 3 1B Fallback",
            badgeTag = "FALLBACK: GEMMA1B",
            fileName = "gemma-3-1b-it-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/bartowski/google_gemma-3-1b-it-GGUF/resolve/main/google_gemma-3-1b-it-Q4_K_M.gguf",
            expectedSha256 = "",
            autoFailoverEnabled = true
        )
    }
}

@Serializable
data class SaggaUserSettings(
    val globalModelParams: ModelParams = ModelParams(),
    val modelOverrides: Map<String, ModelParams> = emptyMap(),
    val maxContextTurns: Int = 8,
    val autoCompactHistory: Boolean = true,
    val shellApprovalMode: ShellApprovalMode = ShellApprovalMode.CONFIRM_DESTRUCTIVE,
    val uiVisibility: UiVisibilityConfig = UiVisibilityConfig(),
    val fallbackModel: FallbackModelConfig = FallbackModelConfig(),
    val adrenoVulkanFallback: Boolean = false
) {
    fun effectiveParamsFor(modelId: String?): ModelParams {
        if (modelId.isNullOrBlank()) return globalModelParams
        return modelOverrides[modelId] ?: globalModelParams
    }
}
