/*
 * SPDX-FileCopyrightText: 2026 kenway214
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.content.SharedPreferences
import android.os.IBinder
import android.util.Log
import org.lunaris.dolby.DolbyConstants
import org.lunaris.dolby.data.DeviceStateManager
import org.lunaris.dolby.data.DolbyRepository

class DolbyEffectService : Service() {

    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    private val dolbyPrefs: SharedPreferences by lazy {
        getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
    }
    private val isDeviceStateMemoryEnabled: Boolean
        get() = dolbyPrefs.getBoolean(DolbyConstants.PREF_DEVICE_STATE_MEMORY, false)
    private val handler = Handler()
    private lateinit var repository: DolbyRepository
    private lateinit var deviceStateManager: DeviceStateManager
    private var previousActiveDevice: AudioDeviceInfo? = null
    private var playing = false
    private var earpiecePlaybackActive = false

    private val modeChangedListener = AudioManager.OnModeChangedListener { mode ->
        Log.d(TAG, "Audio mode changed: $mode")
        updateCallOrEarpieceBypass(mode)
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
            Log.d(TAG, "Devices added: ${addedDevices.map { it.productName }}")
            handleDeviceChange()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
            Log.d(TAG, "Devices removed: ${removedDevices.map { it.productName }}")
            if (isDeviceStateMemoryEnabled) {
                removedDevices.forEach { device ->
                    val key = deviceStateManager.deviceKey(device)
                    Log.d(TAG, "Snapshotting state for removed device: $key")
                    deviceStateManager.saveSnapshot(key, repository)
                }
            }
            handleDeviceChange()
        }
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            // Once when playback starts after silence. The callback fires on every change of any
            // player (a notification sound, a game's streams, a pause), and each apply wrote the
            // whole profile to the DAP effect again while audio was playing.
            val activeConfigs = configs?.filter { it.isActive }.orEmpty()
            val isActive = activeConfigs.isNotEmpty()
            earpiecePlaybackActive = activeConfigs.any { cfg ->
                cfg.audioDeviceInfos.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
            }
            updateCallOrEarpieceBypass(audioManager.mode)
            updateLeveler(activeConfigs)
            if (isActive && !playing) {
                repository.applySavedState()
            }
            playing = isActive
        }
    }

    // Leave the leveler on only while something other than short system sounds plays, so a
    // notification, ringtone or alarm on its own keeps the loudness the user set for it.
    private fun updateLeveler(activeConfigs: List<AudioPlaybackConfiguration>) {
        val mediaActive = activeConfigs.any { it.audioAttributes.usage !in SYSTEM_SOUND_USAGES }
        repository.setLevelerSuppressed(!mediaActive)
    }

    private fun isCallAudioMode(mode: Int): Boolean =
        mode == AudioManager.MODE_IN_CALL ||
        mode == AudioManager.MODE_IN_COMMUNICATION ||
        mode == AudioManager.MODE_CALL_SCREENING ||
        mode == AudioManager.MODE_CALL_REDIRECT ||
        mode == AudioManager.MODE_COMMUNICATION_REDIRECT

    private fun updateCallOrEarpieceBypass(mode: Int) {
        val shouldBypass = isCallAudioMode(mode) || earpiecePlaybackActive
        repository.setCallOrEarpieceBypass(shouldBypass)
    }

    override fun onCreate() {
        super.onCreate()
        repository = DolbyRepository.getOrNull(this) ?: run {
            stopSelf()
            return
        }
        deviceStateManager = DeviceStateManager(this)
        earpiecePlaybackActive = audioManager.activePlaybackConfigurations
            .filter { it.isActive }
            .any { cfg -> cfg.audioDeviceInfos.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE } }
        updateCallOrEarpieceBypass(audioManager.mode)
        updateLeveler(audioManager.activePlaybackConfigurations.filter { it.isActive })

        val currentDevice = getCurrentOutputDevice()
        if (currentDevice != null) {
            previousActiveDevice = currentDevice
            if (isDeviceStateMemoryEnabled) {
                val key = deviceStateManager.deviceKey(currentDevice)
                val restored = deviceStateManager.restoreSnapshot(key, repository)
                if (!restored) repository.applySavedState()
            } else {
                repository.applySavedState()
            }
        } else {
            repository.applySavedState()
        }

        audioManager.addOnModeChangedListener(mainExecutor, modeChangedListener)
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, handler)
        audioManager.registerAudioPlaybackCallback(playbackCallback, handler)
        Log.d(TAG, "Dolby effect service created")
    }

    private fun handleDeviceChange() {
        val newDevice = getCurrentOutputDevice()
        val oldDevice = previousActiveDevice

        if (oldDevice != null) {
            if (isDeviceStateMemoryEnabled) {
                val oldKey = deviceStateManager.deviceKey(oldDevice)
                Log.d(TAG, "Saving snapshot for previous device: $oldKey")
                deviceStateManager.saveSnapshot(oldKey, repository)
            }
        }

        if (newDevice != null) {
            val newKey = deviceStateManager.deviceKey(newDevice)
            if (isDeviceStateMemoryEnabled) {
                Log.d(TAG, "Restoring snapshot for new device: $newKey")
                val restored = deviceStateManager.restoreSnapshot(newKey, repository)
                if (!restored) {
                    Log.d(TAG, "First time device, applying saved state as base")
                    repository.applySavedState()
                }
            } else {
                Log.d(TAG, "Device state memory disabled, applying saved state")
                repository.applySavedState()
            }
            previousActiveDevice = newDevice
        } else {
            repository.updateSpeakerState()
            repository.applySavedState()
            previousActiveDevice = null
        }
    }

    private fun getCurrentOutputDevice(): AudioDeviceInfo? {
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)

        val priorityOrder = listOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BLE_BROADCAST,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        )

        for (type in priorityOrder) {
            val device = devices.firstOrNull { it.type == type }
            if (device != null) return device
        }
        return devices.firstOrNull()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!::repository.isInitialized) return START_NOT_STICKY
        repository.applySavedState()
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!::repository.isInitialized) return
        if (isDeviceStateMemoryEnabled) {
            previousActiveDevice?.let { device ->
                val key = deviceStateManager.deviceKey(device)
                deviceStateManager.saveSnapshot(key, repository)
            }
        }
        audioManager.removeOnModeChangedListener(modeChangedListener)
        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        audioManager.unregisterAudioPlaybackCallback(playbackCallback)
        repository.setCallOrEarpieceBypass(false)
        repository.setLevelerSuppressed(false)
        handler.removeCallbacksAndMessages(null)
        Log.d(TAG, "Dolby effect service destroyed")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "DolbyEffectService"

        private val SYSTEM_SOUND_USAGES = setOf(
            AudioAttributes.USAGE_NOTIFICATION,
            AudioAttributes.USAGE_NOTIFICATION_EVENT,
            AudioAttributes.USAGE_NOTIFICATION_RINGTONE,
            AudioAttributes.USAGE_ALARM,
            AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
            AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING,
        )

        fun start(context: Context) {
            val intent = Intent(context, DolbyEffectService::class.java)
            context.startService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, DolbyEffectService::class.java)
            context.stopService(intent)
        }
    }
}
