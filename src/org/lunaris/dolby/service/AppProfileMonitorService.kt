/*
 * Copyright (C) 2024-2025 Lunaris AOSP
 * SPDX-FileCopyrightText: 2026 Fakhri Adi Saputra
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.service

import android.app.ActivityManager
import android.app.ActivityManager.RunningTaskInfo
import android.app.ActivityTaskManager
import android.app.Service
import android.app.TaskStackListener
import android.app.WindowConfiguration
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.RemoteException
import android.util.Log
import android.view.Display
import org.lunaris.dolby.DolbyConstants
import org.lunaris.dolby.R
import org.lunaris.dolby.data.AppProfileManager
import org.lunaris.dolby.data.DolbyRepository
import org.lunaris.dolby.utils.ToastHelper
import java.util.concurrent.atomic.AtomicReference

class AppProfileMonitorService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val switchHandler = Handler(Looper.getMainLooper())
    private lateinit var appProfileManager: AppProfileManager
    private lateinit var dolbyRepository: DolbyRepository
    private lateinit var audioManager: AudioManager
    private lateinit var activityManager: ActivityManager
    private lateinit var powerManager: PowerManager
    private val lastPackageName = AtomicReference<String?>(null)
    // The profile the user picked, and whether an app's own profile replaced it. Both are on disk:
    // the replacing profile is saved as the current one, so a service that started again (a
    // reboot in such an app) took the app's profile as the user's and never went back.
    private var originalProfile: Int = -1
    private var appProfileActive = false
    private var isMonitoring = false
    private var taskListenerRegistered = false
    private var screenReceiverRegistered = false
    private var screenInteractive = true
    private var pendingSwitchRunnable: Runnable? = null
    private var lastProfileChangeTime: Long = 0
    private var lastQueryTime = 0L

    private val settleCheckRunnable = Runnable {
        if (isMonitoring && screenInteractive) {
            checkForegroundApp()
        }
    }

    private val fallbackPollRunnable = object : Runnable {
        override fun run() {
            if (!isMonitoring || taskListenerRegistered || !screenInteractive) return
            checkForegroundApp()
            handler.postDelayed(this, CHECK_INTERVAL)
        }
    }

    private val taskStackListener = object : TaskStackListener() {
        override fun onTaskStackChanged() = scheduleTaskCheck()
        override fun onTaskMovedToFront(taskInfo: RunningTaskInfo) = scheduleTaskCheck()
        override fun onTaskRemoved(taskId: Int) = scheduleTaskCheck()
        override fun onTaskFocusChanged(taskId: Int, focused: Boolean) = scheduleTaskCheck()
    }

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenInteractive = false
                    handler.removeCallbacks(settleCheckRunnable)
                    handler.removeCallbacks(fallbackPollRunnable)
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenInteractive = true
                    if (isMonitoring) {
                        if (taskListenerRegistered) {
                            scheduleTaskCheck()
                        } else {
                            handler.post(fallbackPollRunnable)
                        }
                    }
                }
            }
        }
    }

    private fun scheduleTaskCheck() {
        if (!isMonitoring || !screenInteractive) return
        handler.removeCallbacks(settleCheckRunnable)
        handler.postDelayed(settleCheckRunnable, SETTLE_MS)
    }

    override fun onCreate() {
        super.onCreate()
        appProfileManager = AppProfileManager(this)
        dolbyRepository = DolbyRepository.getOrNull(this) ?: run {
            stopSelf()
            return
        }
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        activityManager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        screenInteractive = powerManager.isInteractive

        val prefs = getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
        appProfileActive = prefs.getBoolean(KEY_APP_PROFILE_ACTIVE, false)
        originalProfile = prefs.getInt(KEY_ORIGINAL_PROFILE, -1)
        DolbyConstants.dlog(TAG, "Service created - app profile active: $appProfileActive, original: $originalProfile")
    }

    private fun saveOriginalState() {
        getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_APP_PROFILE_ACTIVE, appProfileActive)
            .putInt(KEY_ORIGINAL_PROFILE, originalProfile)
            .commit()
    }

    /** An app with its own profile is in front: keep the user's profile first, the first time. */
    private fun enterAppProfile(profile: Int) {
        if (!appProfileActive) {
            val prefs = getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
            originalProfile = prefs.getString(DolbyConstants.PREF_PROFILE, "0")?.toIntOrNull() ?: 0
            appProfileActive = true
            saveOriginalState()
        }
        lastProfileChangeTime = System.currentTimeMillis()
        dolbyRepository.setCurrentProfile(profile)
    }

    /** Puts the user's profile back after an app with its own profile. */
    private fun leaveAppProfile() {
        if (!appProfileActive) return
        if (originalProfile >= 0) {
            DolbyConstants.dlog(TAG, "Restoring original profile $originalProfile")
            lastProfileChangeTime = System.currentTimeMillis()
            dolbyRepository.setCurrentProfile(originalProfile)
        }
        appProfileActive = false
        saveOriginalState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!::dolbyRepository.isInitialized) return START_NOT_STICKY
        when (intent?.action) {
            ACTION_START_MONITORING -> startMonitoring()
            ACTION_STOP_MONITORING -> stopMonitoring()
        }
        return START_STICKY
    }

    private fun startMonitoring() {
        if (!isMonitoring) {
            isMonitoring = true
            lastQueryTime = 0L
            screenInteractive = powerManager.isInteractive

            if (!screenReceiverRegistered) {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                }
                registerReceiver(screenStateReceiver, filter)
                screenReceiverRegistered = true
            }

            try {
                ActivityTaskManager.getService().registerTaskStackListener(taskStackListener)
                taskListenerRegistered = true
            } catch (e: RemoteException) {
                Log.w(TAG, "TaskStackListener unavailable, using fallback polling", e)
                taskListenerRegistered = false
            }

            DolbyConstants.dlog(
                TAG,
                "Started monitoring foreground app (eventDriven=$taskListenerRegistered, original=$originalProfile)"
            )
            if (taskListenerRegistered) {
                scheduleTaskCheck()
            } else if (screenInteractive) {
                handler.post(fallbackPollRunnable)
            }
        }
    }

    private fun stopMonitoring() {
        if (isMonitoring) {
            isMonitoring = false
            handler.removeCallbacks(settleCheckRunnable)
            handler.removeCallbacks(fallbackPollRunnable)

            if (taskListenerRegistered) {
                try {
                    ActivityTaskManager.getService().unregisterTaskStackListener(taskStackListener)
                } catch (e: RemoteException) {
                    Log.w(TAG, "Failed to unregister TaskStackListener", e)
                }
                taskListenerRegistered = false
            }

            if (screenReceiverRegistered) {
                runCatching { unregisterReceiver(screenStateReceiver) }
                screenReceiverRegistered = false
            }

            synchronized(this) {
                pendingSwitchRunnable?.let { switchHandler.removeCallbacks(it) }
                pendingSwitchRunnable = null
            }

            leaveAppProfile()

            DolbyConstants.dlog(TAG, "Stopped monitoring foreground app")
        }
    }

    private fun isHeadphoneConnected(): Boolean {
        return try {
            val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            devices.any { device ->
                device.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                device.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                device.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                device.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                device.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error checking headphone connection", e)
            false
        }
    }

    private fun checkForegroundApp() {
        try {
            val prefs = getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
            val headphoneOnlyMode = prefs.getBoolean("app_profile_headphone_only", false)

            if (headphoneOnlyMode && !isHeadphoneConnected()) {
                DolbyConstants.dlog(TAG, "Headphone-only mode enabled but no headphones connected, skipping profile switch")
                return
            }

            val packageName = getForegroundPackage() ?: return

            val previousPackage = lastPackageName.getAndSet(packageName)
            if (packageName == previousPackage) {
                return
            }

            DolbyConstants.dlog(TAG, "Foreground app changed: $previousPackage -> $packageName")

            synchronized(this) {
                pendingSwitchRunnable?.let { switchHandler.removeCallbacks(it) }

                pendingSwitchRunnable = Runnable {
                    synchronized(this) {
                        try {
                            if (headphoneOnlyMode && !isHeadphoneConnected()) {
                                DolbyConstants.dlog(TAG, "Headphones disconnected, aborting profile switch")
                                return@Runnable
                            }

                            val assignedProfile = appProfileManager.getAppProfile(packageName)
                            val showToasts = prefs.getBoolean("app_profile_show_toasts", true)

                            if (assignedProfile >= 0) {
                                DolbyConstants.dlog(TAG, "Switching to profile $assignedProfile for $packageName")
                                enterAppProfile(assignedProfile)
                                DolbyConstants.dlog(TAG, "App profile active - original profile remains: $originalProfile")

                                if (showToasts) {
                                    val profileName = getProfileName(assignedProfile)
                                    val appName = getAppName(packageName)
                                    ToastHelper.showToast(
                                        this@AppProfileMonitorService,
                                        "${getString(R.string.dolby_title)}: $profileName ($appName)"
                                    )
                                }
                            } else {
                                leaveAppProfile()
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error switching profile", e)
                        } finally {
                            pendingSwitchRunnable = null
                        }
                    }
                }

                switchHandler.postDelayed(pendingSwitchRunnable!!, SWITCH_DELAY)
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error checking foreground app", e)
        }
    }

    private fun getForegroundPackage(): String? {
        if (taskListenerRegistered) {
            val tasks = runCatching { activityManager.getRunningTasks(MAX_TASKS) }.getOrNull()
            val top = tasks?.firstOrNull {
                it.displayId == Display.DEFAULT_DISPLAY &&
                    it.isVisible() &&
                    it.configuration.windowConfiguration.windowingMode !in FLOATING_MODES
            }
            val pkg = top?.topActivity?.packageName ?: top?.baseActivity?.packageName
            if (pkg != null) return pkg
        }

        val usageStatsManager = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val currentTime = System.currentTimeMillis()
        val from = if (lastQueryTime > 0L) lastQueryTime else currentTime - CHECK_INTERVAL
        lastQueryTime = currentTime

        val usageEvents = usageStatsManager.queryEvents(from, currentTime)
        val event = UsageEvents.Event()

        var lastPackage: String? = null

        while (usageEvents.hasNextEvent()) {
            usageEvents.getNextEvent(event)
            if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                lastPackage = event.packageName
            }
        }

        return lastPackage
    }

    private fun getProfileName(profile: Int): String {
        val profiles = resources.getStringArray(R.array.dolby_profile_entries)
        val profileValues = resources.getStringArray(R.array.dolby_profile_values)

        return try {
            val index = profileValues.indexOfFirst { it.toInt() == profile }
            if (index >= 0) profiles[index] else getString(R.string.dolby_unknown)
        } catch (e: Exception) {
            getString(R.string.dolby_unknown)
        }
    }

    private fun getAppName(packageName: String): String {
        return try {
            val appInfo = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(appInfo).toString()
        } catch (e: Exception) {
            packageName
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        DolbyConstants.dlog(TAG, "Service destroyed")
        stopMonitoring()
    }

    companion object {
        private const val TAG = "AppProfileMonitor"
        private const val SETTLE_MS = 150L
        private const val CHECK_INTERVAL = 2000L
        private const val SWITCH_DELAY = 200L
        private const val MAX_TASKS = 8
        private val FLOATING_MODES = setOf(
            WindowConfiguration.WINDOWING_MODE_FREEFORM,
            WindowConfiguration.WINDOWING_MODE_PINNED,
        )
        private const val KEY_APP_PROFILE_ACTIVE = "app_profile_active"
        private const val KEY_ORIGINAL_PROFILE = "app_profile_original"

        const val ACTION_START_MONITORING = "org.lunaris.dolby.START_MONITORING"
        const val ACTION_STOP_MONITORING = "org.lunaris.dolby.STOP_MONITORING"

        fun startMonitoring(context: Context) {
            val intent = Intent(context, AppProfileMonitorService::class.java).apply {
                action = ACTION_START_MONITORING
            }
            context.startService(intent)
        }

        fun stopMonitoring(context: Context) {
            val intent = Intent(context, AppProfileMonitorService::class.java).apply {
                action = ACTION_STOP_MONITORING
            }
            context.startService(intent)
        }
    }
}
