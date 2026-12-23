/*
 * SaggaOS beta 2.0 — Native Linux ARM64 + Local AI Core Service
 * Hardened for POCO F8 Pro / Adreno:
 *  - Persistent adreno_vulkan_fallback in DataStore (boots straight into -ngl 0 --device none)
 *  - Strict 127.0.0.1 loopback + --no-webui + ephemeral Bearer --api-key (with flag fallback)
 *  - Explicit ACTION_UNLOAD (POST /models/unload + process teardown to reclaim RAM)
 *  - Automatic failover to resident fallback_model in sagga_models/fallback/ on error/GUARD/timeout
 *  - Exponential backoff on transient health check drops
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.saggaos.app.MainActivity
import com.saggaos.app.R
import com.saggaos.app.ai.LlamaServerBridge
import com.saggaos.app.ai.LlamaServerConfig
import com.saggaos.app.core.NativeProcessRunner
import com.saggaos.app.core.SystemTelemetry
import com.saggaos.app.core.models_manager.FallbackModelManager
import com.saggaos.app.core.models_manager.ModelsManager
import com.saggaos.core.models_manager.ThermalRamMonitor
import com.saggaos.core.settings.SaggaSettingsRepository
import com.saggaos.core.system.BackoffReconnector
import com.saggaos.core.system.SaggaForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

class AiEngineService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var processRunner: NativeProcessRunner
    private lateinit var settingsRepo: SaggaSettingsRepository
    private lateinit var thermalMonitor: ThermalRamMonitor
    private lateinit var fallbackManager: FallbackModelManager

    private var serverHandle: NativeProcessRunner.RunningHandle? = null
    private var telemetryJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var activeConfig: LlamaServerConfig = LlamaServerConfig()
    @Volatile
    private var vulkanPipelineFailed: Boolean = false
    @Volatile
    private var cliFlagUnsupported: Boolean = false
    @Volatile
    private var didCpuFallback: Boolean = false
    @Volatile
    private var didCompatFlagRetry: Boolean = false
    @Volatile
    private var didModelFailover: Boolean = false

    override fun onCreate() {
        super.onCreate()
        processRunner = NativeProcessRunner(serviceScope)
        settingsRepo = SaggaSettingsRepository.getInstance(applicationContext)
        thermalMonitor = ThermalRamMonitor(applicationContext)
        fallbackManager = FallbackModelManager(applicationContext, ModelsManager(applicationContext))
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP, ACTION_UNLOAD -> {
                val isUnload = intent.action == ACTION_UNLOAD
                AiEngineRepository.appendLog(
                    if (isUnload) "[CORE] Unloading active model to reclaim RAM..." else "[CORE] HALT requested by user."
                )
                serviceScope.launch {
                    if (isUnload && activeConfig.modelPath.isNotBlank()) {
                        LlamaServerBridge.requestUnload(activeConfig)
                    }
                    stopEngineAndSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val config = extractConfig(intent)
                didCpuFallback = false
                didCompatFlagRetry = false
                didModelFailover = config.isFallback
                startEngine(config, useApiKeyFlag = true, useNoWebUiFlag = true)
                return START_STICKY
            }
            else -> {
                if (serverHandle == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        stopEngineInternal(updateStateToStopped = true)
        releaseLocks()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startEngine(
        requestedConfig: LlamaServerConfig,
        useApiKeyFlag: Boolean,
        useNoWebUiFlag: Boolean
    ) {
        stopEngineInternal(updateStateToStopped = false)

        // 1. Apply persistent Adreno Vulkan fallback on cold start (zero cold Vulkan retry)
        val persistedVulkanFallback = settingsRepo.isAdrenoVulkanFallbackEnabledBlocking()
        val effectiveGpuLayers = if (persistedVulkanFallback && requestedConfig.gpuLayers > 0) {
            AiEngineRepository.appendLog(
                "[CORE] Persistent adreno_vulkan_fallback=true -> booting directly in CPU mode (-ngl 0 --device none)"
            )
            0
        } else {
            requestedConfig.gpuLayers
        }

        // 2. Check GUARD RAM/thermal threshold before loading a heavy primary model
        val guardSnap = thermalMonitor.snapshot(requestedConfig.contextSize)
        val modelFile = File(requestedConfig.modelPath)
        val settings = settingsRepo.settings.value
        val needsGuardFailover = !requestedConfig.isFallback &&
            !didModelFailover &&
            settings.fallbackModel.autoFailoverEnabled &&
            modelFile.isFile &&
            (modelFile.length() > guardSnap.maxModelBytesAt4kCtx || !guardSnap.isSafeForHeavySwap)

        if (needsGuardFailover) {
            val fallbackFile = fallbackManager.findReadyFallbackFile(settings.fallbackModel)
            if (fallbackFile != null && fallbackFile.absolutePath != modelFile.absolutePath) {
                didModelFailover = true
                val reason = "GUARD threshold (avail=${guardSnap.availableRamMb}MB, max4K=${guardSnap.maxModelMbAt4kCtx}MB, thermal=${guardSnap.thermalLabel})"
                AiEngineRepository.appendLog("[CORE] Primary model exceeds $reason -> failover to ${fallbackFile.name}")
                SaggaForegroundService.log("[GUARD] Auto-failover to resident fallback: ${fallbackFile.name}")
                val fallbackCfg = requestedConfig.copy(
                    modelPath = fallbackFile.absolutePath,
                    gpuLayers = if (persistedVulkanFallback) 0 else requestedConfig.gpuLayers,
                    contextSize = requestedConfig.contextSize.coerceAtMost(2048),
                    threads = guardSnap.recommendedThreads,
                    isFallback = true,
                    fallbackBadge = settings.fallbackModel.badgeTag
                )
                startEngine(fallbackCfg, useApiKeyFlag = useApiKeyFlag, useNoWebUiFlag = useNoWebUiFlag)
                return
            }
        }

        val ephemeralKey = if (useApiKeyFlag) {
            requestedConfig.apiKey.ifBlank { LlamaServerConfig.generateEphemeralToken() }
        } else {
            ""
        }

        val config = requestedConfig.copy(
            host = LlamaServerConfig.DEFAULT_HOST,
            gpuLayers = effectiveGpuLayers,
            apiKey = ephemeralKey
        )

        activeConfig = config
        vulkanPipelineFailed = false
        cliFlagUnsupported = false

        val mem = SystemTelemetry.readMemory(this)
        AiEngineRepository.updateState {
            it.copy(
                status = EngineStatus.BOOTING,
                config = config,
                pid = -1,
                processRssMb = 0L,
                systemUsedRamMb = mem.usedMb,
                systemTotalRamMb = mem.totalMb,
                tokensPerSecond = 0f,
                errorMessage = null,
                isFallbackActive = config.isFallback,
                fallbackBadge = config.fallbackBadge,
                adrenoCpuForced = persistedVulkanFallback || config.gpuLayers <= 0,
                authProtected = config.apiKey.isNotBlank()
            )
        }

        promoteForeground(buildNotification(AiEngineRepository.state.value))

        if (!LlamaServerBridge.isBinaryAvailable(this)) {
            failEngine("libllama_server.so not found in nativeLibraryDir. Build via scripts/build_llama_android.sh or CI.")
            return
        }

        if (config.modelPath.isBlank() || !File(config.modelPath).isFile) {
            if (!tryFailoverToResidentFallback(config, "Primary GGUF missing: ${config.modelPath}")) {
                failEngine("Invalid or inaccessible GGUF model path: ${config.modelPath}")
            }
            return
        }

        acquireLocks()

        val command = LlamaServerBridge.buildCommand(
            context = this,
            config = config,
            includeApiKeyFlag = useApiKeyFlag,
            includeNoWebUiFlag = useNoWebUiFlag
        )
        val env = LlamaServerBridge.buildEnv(this, config)
        val redactedCmd = command.mapIndexed { idx, arg ->
            if (idx > 0 && command[idx - 1] == "--api-key") "***" else arg
        }.joinToString(" ")
        AiEngineRepository.appendLog("[CORE] Booting: $redactedCmd")

        val launched = runCatching {
            processRunner.launch(
                command = command,
                envVars = env,
                workingDir = filesDir,
                tag = "LLAMA",
                onLine = { rawLine ->
                    AiEngineRepository.appendLog("[LLAMA] $rawLine")
                    if (isAdrenoVulkanCrashLine(rawLine)) {
                        vulkanPipelineFailed = true
                    }
                    if (isUnsupportedCliFlagLine(rawLine)) {
                        cliFlagUnsupported = true
                    }
                    parseTokensPerSecond(rawLine)?.let { tps ->
                        AiEngineRepository.updateState { it.copy(tokensPerSecond = tps) }
                    }
                },
                onExit = { exitCode ->
                    val wasExpected = serverHandle == null
                    if (!wasExpected) {
                        handleUnexpectedExit(config, exitCode, useApiKeyFlag, useNoWebUiFlag)
                    }
                }
            )
        }

        launched.onSuccess { handle ->
            serverHandle = handle
            AiEngineRepository.updateState { it.copy(pid = handle.pid) }
            startTelemetryLoop(config, handle.pid)
        }.onFailure { err ->
            if (!tryFailoverToResidentFallback(config, "Spawn failure: ${err.message}")) {
                failEngine("Failed to spawn libllama_server.so: ${err.message}")
            }
        }
    }

    private fun handleUnexpectedExit(
        config: LlamaServerConfig,
        exitCode: Int,
        usedApiKeyFlag: Boolean,
        usedNoWebUiFlag: Boolean
    ) {
        // Case A: Binary rejected --api-key or --no-webui -> retry cleanly without optional flags
        if (!didCompatFlagRetry && cliFlagUnsupported && (usedApiKeyFlag || usedNoWebUiFlag)) {
            didCompatFlagRetry = true
            AiEngineRepository.appendLog("[CORE] Binary rejected optional flag (--api-key/--no-webui), retrying in compat mode on 127.0.0.1")
            startEngine(config.copy(apiKey = ""), useApiKeyFlag = false, useNoWebUiFlag = false)
            return
        }

        // Case B: Adreno Vulkan crash (ggml_vulkan / ErrorUnknown / libc++abi / code=134)
        val shouldFallbackToCpu = !didCpuFallback &&
            config.gpuLayers > 0 &&
            (exitCode == 134 || exitCode == 139 || vulkanPipelineFailed)

        if (shouldFallbackToCpu) {
            didCpuFallback = true
            serviceScope.launch { settingsRepo.setAdrenoVulkanFallback(true) }
            AiEngineRepository.appendLog(
                "[CORE] Vulkan pipeline unsupported on Adreno (code=$exitCode). Persisted adreno_vulkan_fallback=true and falling back to CPU (-ngl 0 --device none)"
            )
            SaggaForegroundService.log("[CORE] Persisted adreno_vulkan_fallback=true -> CPU mode")
            startEngine(
                requestedConfig = config.copy(gpuLayers = 0),
                useApiKeyFlag = usedApiKeyFlag,
                useNoWebUiFlag = usedNoWebUiFlag
            )
            return
        }

        // Case C: Primary model still failed -> failover to resident fallback model in sagga_models/fallback/
        if (exitCode != 0 && tryFailoverToResidentFallback(config, "Primary exited with code=$exitCode")) {
            return
        }

        AiEngineRepository.appendLog("[CORE] libllama_server.so terminated (code=$exitCode)")
        AiEngineRepository.updateState {
            it.copy(
                status = if (exitCode == 0) EngineStatus.STOPPED else EngineStatus.ERROR,
                pid = -1,
                processRssMb = 0L,
                errorMessage = if (exitCode == 0) null else "llama-server exited with code $exitCode"
            )
        }
        releaseLocks()
        stopForegroundCompat()
        stopSelf()
    }

    private fun tryFailoverToResidentFallback(failedConfig: LlamaServerConfig, reason: String): Boolean {
        val settings = settingsRepo.settings.value
        if (didModelFailover || failedConfig.isFallback || !settings.fallbackModel.autoFailoverEnabled) {
            return false
        }
        val fallbackFile = fallbackManager.findReadyFallbackFile(settings.fallbackModel) ?: return false
        if (fallbackFile.absolutePath == failedConfig.modelPath) return false

        didModelFailover = true
        val forceCpu = settingsRepo.isAdrenoVulkanFallbackEnabledBlocking()
        AiEngineRepository.appendLog(
            "[CORE] Failover triggered ($reason) -> booting resident fallback ${fallbackFile.name} (badge=${settings.fallbackModel.badgeTag})"
        )
        SaggaForegroundService.log("[FALLBACK] Booting ${fallbackFile.name} after primary failure ($reason)")

        val fallbackCfg = failedConfig.copy(
            modelPath = fallbackFile.absolutePath,
            gpuLayers = if (forceCpu) 0 else failedConfig.gpuLayers,
            contextSize = failedConfig.contextSize.coerceAtMost(2048),
            isFallback = true,
            fallbackBadge = settings.fallbackModel.badgeTag
        )
        startEngine(fallbackCfg, useApiKeyFlag = !didCompatFlagRetry, useNoWebUiFlag = !didCompatFlagRetry)
        return true
    }

    private fun startTelemetryLoop(config: LlamaServerConfig, pid: Int) {
        telemetryJob?.cancel()
        telemetryJob = serviceScope.launch {
            val bootStartedMs = System.currentTimeMillis()
            val backoff = BackoffReconnector(initialDelayMs = 1_000L, maxDelayMs = 30_000L)
            var wasEverOnline = false

            while (isActive && serverHandle != null) {
                val healthy = LlamaServerBridge.checkHealth(config)
                val rssMb = NativeProcessRunner.getProcessRssBytes(pid) / (1024L * 1024L)
                val mem = SystemTelemetry.readMemory(this@AiEngineService)

                if (healthy) {
                    wasEverOnline = true
                    backoff.reset()
                }

                // Boot timeout failover for primary model
                val bootElapsed = System.currentTimeMillis() - bootStartedMs
                if (!wasEverOnline && !config.isFallback && bootElapsed > PRIMARY_BOOT_TIMEOUT_MS) {
                    if (tryFailoverToResidentFallback(config, "Boot timeout (${bootElapsed}ms)")) {
                        return@launch
                    }
                }

                AiEngineRepository.updateState { current ->
                    val nextStatus = when {
                        healthy -> EngineStatus.ONLINE
                        current.status == EngineStatus.ONLINE -> EngineStatus.ONLINE
                        else -> EngineStatus.BOOTING
                    }
                    current.copy(
                        status = nextStatus,
                        processRssMb = rssMb,
                        systemUsedRamMb = mem.usedMb,
                        systemTotalRamMb = mem.totalMb
                    )
                }

                updateNotification(AiEngineRepository.state.value)
                val sleepMs = if (healthy) TELEMETRY_INTERVAL_MS else backoff.nextDelayMs(applyJitter = false).coerceAtMost(5_000L)
                delay(sleepMs)
            }
        }
    }

    private fun failEngine(message: String) {
        AiEngineRepository.appendLog("[CORE:ERR] $message")
        AiEngineRepository.updateState {
            it.copy(
                status = EngineStatus.ERROR,
                pid = -1,
                processRssMb = 0L,
                errorMessage = message
            )
        }
        releaseLocks()
        stopForegroundCompat()
        stopSelf()
    }

    private fun stopEngineAndSelf() {
        stopEngineInternal(updateStateToStopped = true)
        releaseLocks()
        stopForegroundCompat()
        stopSelf()
    }

    private fun stopEngineInternal(updateStateToStopped: Boolean) {
        telemetryJob?.cancel()
        telemetryJob = null

        val handle = serverHandle
        serverHandle = null
        processRunner.terminate(handle)

        if (updateStateToStopped) {
            val mem = SystemTelemetry.readMemory(this)
            AiEngineRepository.updateState {
                it.copy(
                    status = EngineStatus.STOPPED,
                    pid = -1,
                    processRssMb = 0L,
                    systemUsedRamMb = mem.usedMb,
                    systemTotalRamMb = mem.totalMb,
                    tokensPerSecond = 0f,
                    errorMessage = null,
                    isFallbackActive = false,
                    fallbackBadge = null,
                    authProtected = false
                )
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (wakeLock == null && pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(6L * 60L * 60L * 1000L)
            }
        }

        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifiLock == null && wm != null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, WIFI_LOCK_TAG).apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
    }

    private fun promoteForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    private fun updateNotification(state: AiEngineState) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(state))
    }

    private fun buildNotification(state: AiEngineState): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val haltIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AiEngineService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val ramText = if (state.processRssMb > 0L) {
            "RSS ${state.processRssMb} MB (Sys ${state.systemUsedRamMb}/${state.systemTotalRamMb} MB)"
        } else {
            "RAM ${state.systemUsedRamMb}/${state.systemTotalRamMb} MB"
        }

        val speedText = if (state.tokensPerSecond > 0f) {
            String.format(Locale.US, " • %.1f tok/s", state.tokensPerSecond)
        } else ""

        val fbTag = if (state.isFallbackActive) " [${state.fallbackBadge ?: "FALLBACK"}]" else ""

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("SaggaOS Core [${state.status.name}]$fbTag — ${state.modelName}")
            .setContentText("${state.endpointDisplay} • $ramText$speedText")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openAppIntent)
            .addAction(0, "HALT / Unload", haltIntent)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "SaggaOS AI Engine",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Mantiene el motor nativo llama.cpp activo en segundo plano en HyperOS."
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun extractConfig(intent: Intent): LlamaServerConfig =
        LlamaServerConfig(
            modelPath = intent.getStringExtra(EXTRA_MODEL_PATH).orEmpty(),
            gpuLayers = intent.getIntExtra(EXTRA_GPU_LAYERS, 99),
            contextSize = intent.getIntExtra(EXTRA_CONTEXT_SIZE, 4096),
            threads = intent.getIntExtra(EXTRA_THREADS, 6),
            host = LlamaServerConfig.DEFAULT_HOST,
            port = intent.getIntExtra(EXTRA_PORT, LlamaServerConfig.DEFAULT_PORT),
            isFallback = intent.getBooleanExtra(EXTRA_IS_FALLBACK, false),
            fallbackBadge = intent.getStringExtra(EXTRA_FALLBACK_BADGE)
        )

    private fun parseTokensPerSecond(line: String): Float? {
        val match = TOKENS_PER_SEC_REGEX.find(line) ?: return null
        return match.groupValues[1].toFloatOrNull()
    }

    private fun isAdrenoVulkanCrashLine(line: String): Boolean =
        line.contains("createComputePipeline", ignoreCase = true) ||
            line.contains("compute pipeline creation failed", ignoreCase = true) ||
            line.contains("ggml_vulkan", ignoreCase = true) && line.contains("ErrorUnknown", ignoreCase = true) ||
            line.contains("libc++abi", ignoreCase = true) && line.contains("vk::", ignoreCase = true)

    private fun isUnsupportedCliFlagLine(line: String): Boolean =
        line.contains("invalid argument", ignoreCase = true) &&
            (line.contains("--api-key", ignoreCase = true) || line.contains("--no-webui", ignoreCase = true))

    companion object {
        private const val CHANNEL_ID = "saggaos_ai_engine"
        private const val NOTIFICATION_ID = 1080
        private const val WAKE_LOCK_TAG = "SaggaOS::AiEngineWakeLock"
        private const val WIFI_LOCK_TAG = "SaggaOS::AiEngineWifiLock"
        private const val TELEMETRY_INTERVAL_MS = 2_000L
        private const val PRIMARY_BOOT_TIMEOUT_MS = 45_000L

        private val TOKENS_PER_SEC_REGEX =
            Regex("""(\d+(?:\.\d+)?)\s*(?:tokens per second|tok/s|t/s)""", RegexOption.IGNORE_CASE)

        const val ACTION_START = "com.saggaos.app.action.START_ENGINE"
        const val ACTION_STOP = "com.saggaos.app.action.STOP_ENGINE"
        const val ACTION_UNLOAD = "com.saggaos.app.action.UNLOAD_ENGINE"

        const val EXTRA_MODEL_PATH = "extra_model_path"
        const val EXTRA_GPU_LAYERS = "extra_gpu_layers"
        const val EXTRA_CONTEXT_SIZE = "extra_context_size"
        const val EXTRA_THREADS = "extra_threads"
        const val EXTRA_HOST = "extra_host"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_IS_FALLBACK = "extra_is_fallback"
        const val EXTRA_FALLBACK_BADGE = "extra_fallback_badge"

        fun start(context: Context, config: LlamaServerConfig) {
            val intent = Intent(context, AiEngineService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_MODEL_PATH, config.modelPath)
                putExtra(EXTRA_GPU_LAYERS, config.gpuLayers)
                putExtra(EXTRA_CONTEXT_SIZE, config.contextSize)
                putExtra(EXTRA_THREADS, config.threads)
                putExtra(EXTRA_HOST, LlamaServerConfig.DEFAULT_HOST)
                putExtra(EXTRA_PORT, config.port)
                putExtra(EXTRA_IS_FALLBACK, config.isFallback)
                putExtra(EXTRA_FALLBACK_BADGE, config.fallbackBadge)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, AiEngineService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }

        fun unload(context: Context) {
            val intent = Intent(context, AiEngineService::class.java).apply { action = ACTION_UNLOAD }
            context.startService(intent)
        }
    }
}
