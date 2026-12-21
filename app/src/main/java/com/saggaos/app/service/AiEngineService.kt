/*
 * SaggaOS — Native Linux ARM64 + Local AI Core
 * Derived from Winlator (https://github.com/brunodev85/winlator) by brunodev85
 * HyperOS foreground resilience pattern inspired by TermuxService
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

/**
 * Persistent ForegroundService (foregroundServiceType="dataSync") that keeps
 * libllama_server.so alive under HyperOS / Android 15-16 background restrictions.
 */
class AiEngineService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var processRunner: NativeProcessRunner

    private var serverHandle: NativeProcessRunner.RunningHandle? = null
    private var telemetryJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var activeConfig: LlamaServerConfig = LlamaServerConfig()
    @Volatile
    private var vulkanPipelineFailed: Boolean = false
    @Volatile
    private var didCpuFallback: Boolean = false

    override fun onCreate() {
        super.onCreate()
        processRunner = NativeProcessRunner(serviceScope)
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                AiEngineRepository.appendLog("[CORE] HALT requested by user.")
                stopEngineAndSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val config = extractConfig(intent)
                didCpuFallback = false
                startEngine(config)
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

    private fun startEngine(config: LlamaServerConfig) {
        stopEngineInternal(updateStateToStopped = false)
        activeConfig = config
        vulkanPipelineFailed = false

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
                errorMessage = null
            )
        }

        // Promote to foreground immediately to satisfy Android 15/16 ForegroundService rules
        promoteForeground(buildNotification(AiEngineRepository.state.value))

        // Validate binary & model before launching
        if (!LlamaServerBridge.isBinaryAvailable(this)) {
            val msg = "libllama_server.so not found in nativeLibraryDir. Build via scripts/build_llama_android.sh or CI."
            failEngine(msg)
            return
        }

        val modelFile = File(config.modelPath)
        if (config.modelPath.isBlank() || !modelFile.isFile) {
            failEngine("Invalid or inaccessible GGUF model path: ${config.modelPath}")
            return
        }

        acquireLocks()

        val command = LlamaServerBridge.buildCommand(this, config)
        val env = LlamaServerBridge.buildEnv(this, config)
        AiEngineRepository.appendLog("[CORE] Booting: ${command.joinToString(" ")}")

        val launched = runCatching {
            processRunner.launch(
                command = command,
                envVars = env,
                workingDir = filesDir,
                tag = "LLAMA",
                onLine = { rawLine ->
                    AiEngineRepository.appendLog("[LLAMA] $rawLine")
                    if (rawLine.contains("createComputePipeline", ignoreCase = true) ||
                        rawLine.contains("compute pipeline creation failed", ignoreCase = true)
                    ) {
                        vulkanPipelineFailed = true
                    }
                    parseTokensPerSecond(rawLine)?.let { tps ->
                        AiEngineRepository.updateState { it.copy(tokensPerSecond = tps) }
                    }
                },
                onExit = { exitCode ->
                    val wasExpected = serverHandle == null
                    if (!wasExpected) {
                        val shouldFallbackToCpu = !didCpuFallback &&
                            config.gpuLayers > 0 &&
                            (exitCode == 134 || vulkanPipelineFailed)

                        if (shouldFallbackToCpu) {
                            didCpuFallback = true
                            AiEngineRepository.appendLog(
                                "[CORE] Vulkan pipeline unsupported on Adreno, falling back to CPU (--device none)"
                            )
                            val cpuConfig = config.copy(gpuLayers = 0)
                            startEngine(cpuConfig)
                        } else {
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
                    }
                }
            )
        }

        launched.onSuccess { handle ->
            serverHandle = handle
            AiEngineRepository.updateState { it.copy(pid = handle.pid) }
            startTelemetryLoop(config, handle.pid)
        }.onFailure { err ->
            failEngine("Failed to spawn libllama_server.so: ${err.message}")
        }
    }

    private fun startTelemetryLoop(config: LlamaServerConfig, pid: Int) {
        telemetryJob?.cancel()
        telemetryJob = serviceScope.launch {
            while (isActive && serverHandle != null) {
                val healthy = LlamaServerBridge.checkHealth(config)
                val rssMb = NativeProcessRunner.getProcessRssBytes(pid) / (1024L * 1024L)
                val mem = SystemTelemetry.readMemory(this@AiEngineService)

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
                delay(TELEMETRY_INTERVAL_MS)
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
                    errorMessage = null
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
                wakeLock?.acquire()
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
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null

        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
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
            Intent(this, AiEngineService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val ramText = if (state.processRssMb > 0L) {
            "RSS ${state.processRssMb} MB (Sys ${state.systemUsedRamMb}/${state.systemTotalRamMb} MB)"
        } else {
            "RAM ${state.systemUsedRamMb}/${state.systemTotalRamMb} MB"
        }

        val speedText = if (state.tokensPerSecond > 0f) {
            String.format(Locale.US, " • %.1f tok/s", state.tokensPerSecond)
        } else {
            ""
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("SaggaOS Core [${state.status.name}] — ${state.modelName}")
            .setContentText("${state.endpointDisplay} • $ramText$speedText")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openAppIntent)
            .addAction(0, "HALT / Detener Motor", haltIntent)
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
            host = intent.getStringExtra(EXTRA_HOST) ?: LlamaServerConfig.DEFAULT_HOST,
            port = intent.getIntExtra(EXTRA_PORT, LlamaServerConfig.DEFAULT_PORT)
        )

    private fun parseTokensPerSecond(line: String): Float? {
        val match = TOKENS_PER_SEC_REGEX.find(line) ?: return null
        return match.groupValues[1].toFloatOrNull()
    }

    companion object {
        private const val CHANNEL_ID = "saggaos_ai_engine"
        private const val NOTIFICATION_ID = 1080
        private const val WAKE_LOCK_TAG = "SaggaOS::AiEngineWakeLock"
        private const val WIFI_LOCK_TAG = "SaggaOS::AiEngineWifiLock"
        private const val TELEMETRY_INTERVAL_MS = 2000L

        private val TOKENS_PER_SEC_REGEX =
            Regex("""(\d+(?:\.\d+)?)\s*(?:tokens per second|tok/s|t/s)""", RegexOption.IGNORE_CASE)

        const val ACTION_START = "com.saggaos.app.action.START_ENGINE"
        const val ACTION_STOP = "com.saggaos.app.action.STOP_ENGINE"

        const val EXTRA_MODEL_PATH = "extra_model_path"
        const val EXTRA_GPU_LAYERS = "extra_gpu_layers"
        const val EXTRA_CONTEXT_SIZE = "extra_context_size"
        const val EXTRA_THREADS = "extra_threads"
        const val EXTRA_HOST = "extra_host"
        const val EXTRA_PORT = "extra_port"

        fun start(context: Context, config: LlamaServerConfig) {
            val intent = Intent(context, AiEngineService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_MODEL_PATH, config.modelPath)
                putExtra(EXTRA_GPU_LAYERS, config.gpuLayers)
                putExtra(EXTRA_CONTEXT_SIZE, config.contextSize)
                putExtra(EXTRA_THREADS, config.threads)
                putExtra(EXTRA_HOST, config.host)
                putExtra(EXTRA_PORT, config.port)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, AiEngineService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
