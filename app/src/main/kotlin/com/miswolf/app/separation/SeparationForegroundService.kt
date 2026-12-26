package com.miswolf.app.separation

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat

/**
 * Callback bridge allowing [SeparationForegroundService] to coordinate pause/timeout/trim events
 * with the active [SeparationOrchestrator] and exclusivity/memory coordinators.
 */
interface SeparationServiceDelegate {
    fun onServiceStartRequested(service: SeparationForegroundService, intent: Intent?)
    fun onServiceTimeout(startId: Int, fgsType: Int)
    fun onServiceLowMemory(level: Int)
    fun onServiceStartDenied(reason: String)
}

/**
 * Android 14/15 compliant Foreground Service for background vocal separation per DD-5 §4.
 *
 * - API 35+: `ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING`
 * - API 29-34: `ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC`
 * - Handles `onTimeout(startId, fgsType)` non-blockingly (< 500ms) and calls `stopSelf(startId)`.
 * - Handles `onTrimMemory(level)` by delegating safe checkpoint pause and cache eviction.
 * - Catches `ForegroundServiceStartNotAllowedException` (API 31+) cleanly.
 */
class SeparationForegroundService : Service() {

    private val binder = LocalBinder()

    inner class LocalBinder : Binder() {
        fun getService(): SeparationForegroundService = this@SeparationForegroundService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            stopForegroundCompat()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val notification = buildNotification(progressPercent = null)
        val fgsType = resolveForegroundServiceType()

        val started = try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                fgsType,
            )
            true
        } catch (e: Exception) {
            val fallbackReason = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            ) {
                "ForegroundServiceStartNotAllowedException"
            } else {
                "Failed to enter foreground state"
            }
            activeDelegate?.onServiceStartDenied(e.message ?: fallbackReason)
            stopSelf(startId)
            false
        }

        if (!started) {
            return START_NOT_STICKY
        }

        activeDelegate?.onServiceStartRequested(this, intent)
        return START_NOT_STICKY
    }

    /**
     * API 35+ mediaProcessing/dataSync quota timeout callback.
     * MUST remain non-blocking (< 500ms) with zero fsync or chunk-completion waiting per DD-5 §4.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        try {
            activeDelegate?.onServiceTimeout(startId, fgsType)
        } finally {
            stopForegroundCompat()
            stopSelf(startId)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            activeDelegate?.onServiceLowMemory(level)
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        activeDelegate?.onServiceLowMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }

    fun updateProgressNotification(completedChunks: Int, totalChunks: Int) {
        if (totalChunks <= 0) return
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) return
        val percent = ((completedChunks.toLong() * 100L) / totalChunks.toLong()).toInt().coerceIn(0, 100)
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(percent))
    }

    fun finishService(startId: Int? = null) {
        stopForegroundCompat()
        if (startId != null) {
            stopSelf(startId)
        } else {
            stopSelf()
        }
    }

    private fun stopForegroundCompat() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(NOTIFICATION_CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            NOTIFICATION_CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(progressPercent: Int?): Notification {
        val builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("miswolf")
            .setContentText(
                if (progressPercent != null) {
                    "Separating audio ($progressPercent%)"
                } else {
                    "Preparing audio separation"
                },
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (progressPercent != null) {
            builder.setProgress(100, progressPercent, false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    companion object {
        const val NOTIFICATION_CHANNEL_ID = "miswolf_separation"
        private const val NOTIFICATION_CHANNEL_NAME = "Audio Separation"
        const val NOTIFICATION_ID = 4101
        const val ACTION_START = "com.miswolf.app.separation.ACTION_START"
        const val ACTION_STOP = "com.miswolf.app.separation.ACTION_STOP"

        @Volatile
        var activeDelegate: SeparationServiceDelegate? = null

        fun resolveForegroundServiceType(): Int {
            return if (Build.VERSION.SDK_INT >= 35) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
        }

        fun createStartIntent(context: Context): Intent {
            return Intent(context, SeparationForegroundService::class.java).apply {
                action = ACTION_START
            }
        }

        fun createStopIntent(context: Context): Intent {
            return Intent(context, SeparationForegroundService::class.java).apply {
                action = ACTION_STOP
            }
        }
    }
}
