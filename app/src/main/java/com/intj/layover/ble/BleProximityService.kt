package com.intj.layover.ble

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.intj.layover.diagnostics.LayoverFileLogger
import com.intj.layover.notifications.LayoverNotificationManager

/**
 * Foreground service (`remoteMessaging` + optional `connectedDevice`) that keeps Layover's
 * online signaling WebSocket (`SignalingWS`) alive in the background for incoming messages and
 * calls even when Bluetooth is off, while also driving BLE discovery/advertising/GATT whenever
 * Bluetooth and BLE permissions are enabled.
 */
class BleProximityService : Service() {

    companion object {
        @Volatile
        var isRunning: Boolean = false
            private set

        fun syncServiceState(context: Context) {
            val appContext = context.applicationContext
            val runtime = LayoverAppRuntime.getInstance(appContext)
            if (runtime.isBackgroundListeningEligible()) {
                start(appContext)
            } else {
                stop(appContext)
            }
        }

        fun start(context: Context) {
            val appContext = context.applicationContext
            val runtime = LayoverAppRuntime.getInstance(appContext)
            if (!runtime.isBackgroundListeningEligible()) {
                LayoverFileLogger.log("BleProximityService.start skipped: not eligible (setup/session missing).")
                return
            }
            val intent = Intent(appContext, BleProximityService::class.java)
            runCatching {
                ContextCompat.startForegroundService(appContext, intent)
                LayoverFileLogger.log(
                    "BleProximityService startForegroundService requested " +
                        "(btEnabled=${runtime.isBluetoothEnabled()}, onlineSession=${runtime.hasValidOnlineSession()})."
                )
            }.onFailure { err ->
                LayoverFileLogger.logError("Failed to start BleProximityService", err)
            }
        }

        fun stop(context: Context) {
            val appContext = context.applicationContext
            runCatching {
                appContext.stopService(Intent(appContext, BleProximityService::class.java))
            }.onFailure { err ->
                LayoverFileLogger.logError("Failed to stop BleProximityService", err)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        LayoverNotificationManager.ensureChannelsCreated(this)
        LayoverAppRuntime.getInstance(applicationContext)
        LayoverFileLogger.log("BleProximityService.onCreate")
    }

    private fun resolveForegroundServiceType(hasBlePermissions: Boolean, bluetoothEnabled: Boolean): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
            if (hasBlePermissions && bluetoothEnabled) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            types
        } else {
            if (hasBlePermissions && bluetoothEnabled) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                0
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val runtime = LayoverAppRuntime.getInstance(applicationContext)
        val hasBlePerms = BlePermissionHelper.hasAllRequiredPermissions(this)
        val btEnabled = runtime.isBluetoothEnabled()
        val bluetoothActive = hasBlePerms && btEnabled

        val notification = LayoverNotificationManager.buildForegroundServiceNotification(
            context = this,
            bluetoothActive = bluetoothActive
        )
        val fgsType = resolveForegroundServiceType(
            hasBlePermissions = hasBlePerms,
            bluetoothEnabled = btEnabled
        )
        val startedForeground = runCatching {
            if (fgsType != 0) {
                startForeground(
                    LayoverNotificationManager.NOTIFICATION_ID_SERVICE,
                    notification,
                    fgsType
                )
            } else {
                startForeground(
                    LayoverNotificationManager.NOTIFICATION_ID_SERVICE,
                    notification
                )
            }
            true
        }.onFailure { err ->
            LayoverFileLogger.logError(
                "BleProximityService failed to enter foreground state (fgsType=$fgsType, bt=$btEnabled, blePerms=$hasBlePerms)",
                err
            )
        }.getOrDefault(false)

        if (!startedForeground) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (!runtime.isBackgroundListeningEligible()) {
            LayoverFileLogger.log("BleProximityService.onStartCommand: user not logged in / setup incomplete; stopping.")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        // Always keep SignalingWS alive in the background regardless of Bluetooth state
        runtime.ensureOnlineSignalingConnected()

        if (runtime.isBleDiscoveryEligible()) {
            runtime.startDiscoveryIfEligible()
        } else {
            LayoverFileLogger.log(
                "BleProximityService: running in online-only background mode " +
                    "(btEnabled=$btEnabled, blePerms=$hasBlePerms, scanning=${runtime.uiState.value.isScanning})."
            )
            runtime.bleTransport.stopDiscovery()
        }
        runtime.onProximityServiceActive()
        LayoverFileLogger.log(
            "BleProximityService active in foreground (START_STICKY, bluetoothActive=$bluetoothActive)."
        )
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val runtime = LayoverAppRuntime.getInstance(applicationContext)
        val activeCallPhase = runtime.onlineVoiceCallController.uiState.value.callPhase
        runtime.setAppInForeground(false)
        if (activeCallPhase != com.intj.layover.calling.VoiceCallPhase.IDLE) {
            LayoverFileLogger.log(
                "BleProximityService.onTaskRemoved: active call in progress (phase=$activeCallPhase); keeping service & runtime alive."
            )
            runtime.ensureOnlineSignalingConnected()
            if (runtime.isBleDiscoveryEligible()) {
                runtime.startDiscoveryIfEligible()
            }
        } else if (runtime.isBackgroundListeningEligible()) {
            LayoverFileLogger.log(
                "BleProximityService.onTaskRemoved: app swiped away; keeping foreground service & SignalingWS alive " +
                    "(btEnabled=${runtime.isBluetoothEnabled()})."
            )
            runtime.ensureOnlineSignalingConnected()
            if (runtime.isBleDiscoveryEligible()) {
                runtime.startDiscoveryIfEligible()
            }
        } else {
            LayoverFileLogger.log("BleProximityService.onTaskRemoved: not eligible for background listening; stopping.")
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isRunning = false
        LayoverFileLogger.log("BleProximityService.onDestroy")
        val runtime = LayoverAppRuntime.getInstance(applicationContext)
        if (!runtime.isAppInForeground.value || !runtime.isBluetoothEnabled()) {
            runtime.bleTransport.stopDiscovery()
        }
        if (!runtime.isAppInForeground.value) {
            runtime.releaseChatSoundPlayer()
        }
        if (runtime.onlineVoiceCallController.uiState.value.callPhase == com.intj.layover.calling.VoiceCallPhase.IDLE) {
            runtime.onlineVoiceCallController.stopAllCallTones()
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
