/*
 * SaggaOS beta 2.0 — DataStore Preferences Repository (Open WebUI Personalization + Adreno Vulkan Flag)
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.saggaSettingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "sagga_os_settings"
)

/**
 * Single source of truth for user personalization, model overrides, UI visibility,
 * fallback model config, and persistent `adreno_vulkan_fallback` flag on POCO F8 Pro.
 */
class SaggaSettingsRepository(context: Context) {

    private val dataStore = context.applicationContext.saggaSettingsDataStore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }

    private val _settings = MutableStateFlow(SaggaUserSettings())
    val settings: StateFlow<SaggaUserSettings> = _settings.asStateFlow()

    init {
        scope.launch {
            dataStore.data.collect { prefs ->
                _settings.value = decodeFromPrefs(prefs)
            }
        }
    }

    /**
     * Synchronous cold-boot read for Service startup so Adreno Vulkan fallback is applied
     * immediately on cold start without ever attempting Vulkan first.
     */
    fun isAdrenoVulkanFallbackEnabledBlocking(): Boolean = runCatching {
        runBlocking(Dispatchers.IO) {
            val prefs = dataStore.data.first()
            prefs[KEY_ADRENO_VULKAN_FALLBACK] ?: decodeFromPrefs(prefs).adrenoVulkanFallback
        }
    }.getOrDefault(_settings.value.adrenoVulkanFallback)

    suspend fun setAdrenoVulkanFallback(enabled: Boolean) {
        update { it.copy(adrenoVulkanFallback = enabled) }
    }

    suspend fun update(transform: (SaggaUserSettings) -> SaggaUserSettings) {
        dataStore.edit { prefs ->
            val current = decodeFromPrefs(prefs)
            val updated = transform(current)
            prefs[KEY_SETTINGS_JSON] = json.encodeToString(updated)
            prefs[KEY_ADRENO_VULKAN_FALLBACK] = updated.adrenoVulkanFallback
        }
    }

    suspend fun applyPreset(preset: ModelPreset, targetModelId: String? = null) {
        val params = ModelParams.forPreset(preset)
        update { current ->
            if (targetModelId.isNullOrBlank()) {
                current.copy(globalModelParams = params.copy(systemPrompt = current.globalModelParams.systemPrompt))
            } else {
                val existingPrompt = current.modelOverrides[targetModelId]?.systemPrompt.orEmpty()
                current.copy(
                    modelOverrides = current.modelOverrides + (targetModelId to params.copy(systemPrompt = existingPrompt))
                )
            }
        }
    }

    suspend fun updateModelParams(modelId: String?, params: ModelParams) {
        update { current ->
            if (modelId.isNullOrBlank()) {
                current.copy(globalModelParams = params)
            } else {
                current.copy(modelOverrides = current.modelOverrides + (modelId to params))
            }
        }
    }

    suspend fun resetDefaults() {
        val preserveVulkanFlag = _settings.value.adrenoVulkanFallback
        update { SaggaUserSettings(adrenoVulkanFallback = preserveVulkanFlag) }
    }

    fun exportJson(): String = json.encodeToString(_settings.value)

    suspend fun importJson(rawJson: String): Result<SaggaUserSettings> = runCatching {
        val decoded = json.decodeFromString<SaggaUserSettings>(rawJson.trim())
        update { decoded }
        decoded
    }

    private fun decodeFromPrefs(prefs: Preferences): SaggaUserSettings {
        val raw = prefs[KEY_SETTINGS_JSON]
        val base = if (!raw.isNullOrBlank()) {
            runCatching { json.decodeFromString<SaggaUserSettings>(raw) }.getOrDefault(SaggaUserSettings())
        } else {
            SaggaUserSettings()
        }
        val flag = prefs[KEY_ADRENO_VULKAN_FALLBACK] ?: base.adrenoVulkanFallback
        return base.copy(adrenoVulkanFallback = flag)
    }

    companion object {
        private val KEY_SETTINGS_JSON = stringPreferencesKey("sagga_settings_json")
        private val KEY_ADRENO_VULKAN_FALLBACK = booleanPreferencesKey("adreno_vulkan_fallback")

        @Volatile
        private var instance: SaggaSettingsRepository? = null

        fun getInstance(context: Context): SaggaSettingsRepository {
            return instance ?: synchronized(this) {
                instance ?: SaggaSettingsRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}
