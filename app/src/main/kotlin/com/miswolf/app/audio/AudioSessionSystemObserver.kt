package com.miswolf.app.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.miswolf.app.diagnostics.DiagnosticRingLogger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Snapshot of the active audio route used for BT HFP warning detection and
 * calibration profile composite keying (`inputDeviceType:outputDeviceType:sampleRateHz`).
 */
data class AudioRouteSnapshot(
    val inputDeviceType: Int,
    val outputDeviceType: Int,
    val sampleRateHz: Int,
    val isBtMic: Boolean,
) {
    fun compositeRouteKey(): String = "$inputDeviceType:$outputDeviceType:$sampleRateHz"
}

/**
 * Observes Android system audio lifecycle events for active recording/playback sessions:
 * - [AudioFocusRequest] (`GAIN`, `LOSS`, `LOSS_TRANSIENT`, `LOSS_TRANSIENT_CAN_DUCK`)
 * - [AudioManager.ACTION_AUDIO_BECOMING_NOISY] (headset unplug / BT disconnect)
 * - [AudioDeviceCallback] with 300ms main-looper debounce for route switches and BT HFP detection
 */
class AudioSessionSystemObserver(
    private val context: Context,
    private val onFocusLost: (transient: Boolean) -> Unit,
    private val onFocusGained: () -> Unit = {},
    private val onBecomingNoisy: () -> Unit,
    private val onRouteChanged: (AudioRouteSnapshot) -> Unit,
    private val logger: DiagnosticRingLogger = DiagnosticRingLogger.shared,
    private val focusRequest: AtomicReference<AudioFocusRequest?> = AtomicReference(null),
) {
    private val appContext: Context = context.applicationContext
    private val audioManager: AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val registered = AtomicBoolean(false)
    private val lastOwnedRequest = AtomicReference<AudioFocusRequest?>(null)
    private val noisyRegistered = AtomicBoolean(false)
    private val deviceCallbackRegistered = AtomicBoolean(false)
    private var lastRouteSnapshot: AudioRouteSnapshot? = null

    private val routeDebounceRunnable = Runnable {
        val snapshot = queryCurrentRouteSnapshot()
        if (snapshot != lastRouteSnapshot) {
            lastRouteSnapshot = snapshot
            onRouteChanged(snapshot)
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                logger.info(TAG, "ACTION_AUDIO_BECOMING_NOISY received")
                onBecomingNoisy()
            }
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            scheduleDebouncedRouteRefresh()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            scheduleDebouncedRouteRefresh()
        }
    }

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                logger.info(TAG, "Audio focus lost permanently")
                onFocusLost(false)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                logger.info(TAG, "Audio focus lost transiently")
                onFocusLost(true)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // Singing recording cannot safely duck without corrupting capture; treat as transient pause/stop.
                logger.info(TAG, "Audio focus lost transiently (can duck)")
                onFocusLost(true)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                logger.info(TAG, "Audio focus gained")
                onFocusGained()
            }
        }
    }

    fun startObserving() {
        if (!registered.compareAndSet(false, true)) return
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                noisyReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            noisyRegistered.set(true)
        }.onFailure { err ->
            logger.warn(TAG, "Failed to register noisy receiver: ${err.message}")
        }
        runCatching {
            audioManager?.registerAudioDeviceCallback(deviceCallback, mainHandler)
            if (audioManager != null) deviceCallbackRegistered.set(true)
        }.onFailure { err ->
            logger.warn(TAG, "Failed to register audio device callback: ${err.message}")
        }
        val initial = queryCurrentRouteSnapshot()
        lastRouteSnapshot = initial
        onRouteChanged(initial)
    }

    fun stopObserving(abandonFocus: Boolean = true) {
        if (abandonFocus) {
            abandonAudioFocus()
        }
        if (!registered.compareAndSet(true, false)) return
        mainHandler.removeCallbacks(routeDebounceRunnable)
        if (noisyRegistered.compareAndSet(true, false)) {
            runCatching { appContext.unregisterReceiver(noisyReceiver) }
        }
        if (deviceCallbackRegistered.compareAndSet(true, false)) {
            runCatching { audioManager?.unregisterAudioDeviceCallback(deviceCallback) }
        }
    }

    /**
     * Requests audio focus before starting recording or playback.
     * Returns true if granted or if AudioManager is unavailable in host unit tests.
     */
    fun requestAudioFocus(exclusiveForRecording: Boolean): Boolean {
        val manager = audioManager ?: return true
        val focusGain = if (exclusiveForRecording) {
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
        } else {
            AudioManager.AUDIOFOCUS_GAIN
        }
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val req = AudioFocusRequest.Builder(focusGain)
            .setAudioAttributes(attrs)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener(focusChangeListener, mainHandler)
            .build()
        val result = runCatching { manager.requestAudioFocus(req) }
            .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            return false
        }
        val prev = focusRequest.getAndSet(req)
        val prevOwned = lastOwnedRequest.getAndSet(req)
        if (prev != null && prev !== prevOwned) {
            runCatching { manager.abandonAudioFocusRequest(prev) }
        }
        return true
    }

    fun abandonAudioFocus() {
        val manager = audioManager ?: return
        lastOwnedRequest.set(null)
        val req = focusRequest.getAndSet(null) ?: return
        runCatching { manager.abandonAudioFocusRequest(req) }
    }

    fun queryCurrentRouteSnapshot(): AudioRouteSnapshot = queryCurrentRouteSnapshot(audioManager)

    private fun scheduleDebouncedRouteRefresh() {
        mainHandler.removeCallbacks(routeDebounceRunnable)
        mainHandler.postDelayed(routeDebounceRunnable, ROUTE_DEBOUNCE_MS)
    }

    companion object {
        private const val TAG = "AudioSessionSystemObserver"
        private const val ROUTE_DEBOUNCE_MS = 300L
        private const val DEFAULT_SAMPLE_RATE_HZ = 48_000

        fun queryCurrentRouteSnapshot(context: Context): AudioRouteSnapshot {
            val manager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            return queryCurrentRouteSnapshot(manager)
        }

        fun queryCurrentRouteSnapshot(manager: AudioManager?): AudioRouteSnapshot {
        if (manager == null) {
            return AudioRouteSnapshot(
                inputDeviceType = AudioDeviceInfo.TYPE_BUILTIN_MIC,
                outputDeviceType = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                sampleRateHz = DEFAULT_SAMPLE_RATE_HZ,
                isBtMic = false,
            )
        }

        val inputs = runCatching { manager.getDevices(AudioManager.GET_DEVICES_INPUTS) }.getOrNull().orEmpty()
        val outputs = runCatching { manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull().orEmpty()

        val btCommActive = isBluetoothCommActive(manager)
        val activeInput = selectPreferredInput(inputs, btCommActive)
        val activeOutput = selectPreferredOutput(outputs)
        val isBtMic = activeInput != null && isBluetoothMicType(activeInput.type, btCommActive)

        val propRate = runCatching {
            manager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()
        }.getOrNull()
        val sampleRateHz = if (propRate != null && propRate in 8_000..192_000) {
            propRate
        } else {
            DEFAULT_SAMPLE_RATE_HZ
        }

        return AudioRouteSnapshot(
            inputDeviceType = activeInput?.type ?: AudioDeviceInfo.TYPE_BUILTIN_MIC,
            outputDeviceType = activeOutput?.type ?: AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            sampleRateHz = sampleRateHz,
            isBtMic = isBtMic,
        )
    }



        private fun isBluetoothCommActive(manager: AudioManager): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val commType = runCatching { manager.communicationDevice?.type }.getOrNull()
                commType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    commType == AudioDeviceInfo.TYPE_BLE_HEADSET
            } else {
                @Suppress("DEPRECATION")
                runCatching { manager.isBluetoothScoOn }.getOrDefault(false)
            }
        }

        private fun isBluetoothMicType(type: Int, btCommActive: Boolean): Boolean {
            if (!btCommActive) return false
            if (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                type == AudioDeviceInfo.TYPE_BLE_HEADSET
            ) {
                return true
            }
            return false
        }

        private fun selectPreferredInput(
            inputs: Array<out AudioDeviceInfo>,
            btCommActive: Boolean,
        ): AudioDeviceInfo? {
            if (inputs.isEmpty()) return null
            return inputs.firstOrNull { isBluetoothMicType(it.type, btCommActive) }
                ?: inputs.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_DEVICE
                }
                ?: inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                ?: inputs.firstOrNull()
        }

        private fun selectPreferredOutput(outputs: Array<out AudioDeviceInfo>): AudioDeviceInfo? {
            if (outputs.isEmpty()) return null
            return outputs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE
            }
                ?: outputs.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            (it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                                it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER))
                }
                ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?: outputs.firstOrNull()
        }
    }
}
