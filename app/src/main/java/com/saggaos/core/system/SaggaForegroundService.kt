/*
 * SaggaOS beta 2.0 — Core System: SaggaForegroundService
 * Pattern based on adil-adysh/llama-cpp-android-node (offline-first, Doze-resistant)
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.system

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.saggaos.app.MainActivity
import com.saggaos.app.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * Offline-first ForegroundService (specialUse) that protects the local AI swarm and
 * Alpine Linux runtime against Doze Mode with a 6-hour safety-capped PARTIAL_WAKE_LOCK.
 * Intentionally holds NO WifiLock and exposes NO network RPC server.
 */
class SaggaForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                log("SaggaForegroundService stopping by user request.")
                releaseWakeLock()
                _isRunning.value = false
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                val statusText = intent?.getStringExtra(EXTRA_STATUS)
                    ?: "Local AI swarm & Alpine Linux active (offline)"
                acquireWakeLock()
                promoteForeground(buildNotification(statusText))
                _isRunning.value = true
                log("SaggaForegroundService active: $statusText")
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        releaseWakeLock()
        _isRunning.value = false
        log("SaggaForegroundService destroyed.")
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(MAX_WAKE_LOCK_MS)
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
        wakeLock = null
    }

    private fun promoteForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SaggaForegroundService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("saggaOS beta 2.0 Runtime")
            .setContentText(statusText)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .addAction(0, "Stop Swarm", stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "saggaOS Offline Runtime",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the offline multi-agent AI swarm and Alpine runtime active."
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val CHANNEL_ID = "saggaos_beta2_runtime"
        private const val NOTIFICATION_ID = 2048
        private const val WAKE_LOCK_TAG = "SaggaOS::Beta2SwarmWakeLock"
        private const val MAX_WAKE_LOCK_MS = 6L * 60L * 60L * 1000L // 6 hours safety cap
        const val MAX_LOGS = 500

        const val ACTION_START = "com.saggaos.core.system.ACTION_START"
        const val ACTION_STOP = "com.saggaos.core.system.ACTION_STOP"
        const val EXTRA_STATUS = "extra_status"

        val logBuffer: ConcurrentLinkedDeque<String> = ConcurrentLinkedDeque()

        private val _logsFlow = MutableStateFlow<List<String>>(emptyList())
        val logsFlow: StateFlow<List<String>> = _logsFlow.asStateFlow()

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val timeFormat = ThreadLocal.withInitial {
            SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        }

        fun log(message: String) {
            val ts = timeFormat.get()?.format(Date()).orEmpty()
            val entry = "[$ts] $message"
            logBuffer.addLast(entry)
            while (logBuffer.size > MAX_LOGS) {
                logBuffer.pollFirst()
            }
            _logsFlow.value = logBuffer.toList()
        }

        fun clearLogs() {
            logBuffer.clear()
            _logsFlow.value = emptyList()
        }

        fun start(context: Context, status: String = "Local AI swarm & Alpine Linux active") {
            val intent = Intent(context, SaggaForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_STATUS, status)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, SaggaForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
