package com.intj.layover.ble

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

object BlePermissionHelper {

    private const val API_LEVEL_S = 31
    private const val API_LEVEL_TIRAMISU = 33

    fun getRequiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
            )
        }
    }

    fun getWifiHotspotPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.NEARBY_WIFI_DEVICES,
            )
        } else {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
            )
        }
    }

    /**
     * Returns all Nearby permissions required for `BlePermissionRecoveryCard` checks and runtime
     * permission requests on the given Android API level:
     * - API 33+ (Android 13+): `BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`,
     *   and `NEARBY_WIFI_DEVICES`.
     * - API 31–32 (Android 12): `BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`.
     * - API < 31: `ACCESS_FINE_LOCATION`.
     */
    @SuppressLint("InlinedApi")
    fun getNearbyRecoveryPermissionsForSdk(sdkInt: Int): Array<String> {
        return when {
            sdkInt >= API_LEVEL_TIRAMISU -> arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.NEARBY_WIFI_DEVICES,
            )
            sdkInt >= API_LEVEL_S -> arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
            else -> arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
            )
        }
    }

    fun getNearbyRecoveryPermissions(): Array<String> =
        getNearbyRecoveryPermissionsForSdk(Build.VERSION.SDK_INT)

    fun hasAllNearbyRecoveryPermissions(context: Context): Boolean {
        return getNearbyRecoveryPermissions().all { permission ->
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun getMissingNearbyRecoveryPermissions(context: Context): Array<String> {
        return getNearbyRecoveryPermissions().filter { permission ->
            ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED
        }.toTypedArray()
    }

    fun getAllLaunchPermissions(): Array<String> {
        return (getRequiredPermissions().toList() + getWifiHotspotPermissions().toList())
            .distinct()
            .toTypedArray()
    }

    fun hasAllRequiredPermissions(context: Context): Boolean {
        return getRequiredPermissions().all { permission ->
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun getMissingRequiredPermissions(context: Context): Array<String> {
        return getRequiredPermissions().filter { permission ->
            ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED
        }.toTypedArray()
    }

    fun hasWifiHotspotPermissions(context: Context): Boolean {
        return getWifiHotspotPermissions().all { permission ->
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun getMissingWifiHotspotPermissions(context: Context): List<String> {
        return getWifiHotspotPermissions().filter { permission ->
            ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED
        }
    }

    fun hasAllLaunchPermissions(context: Context): Boolean {
        return hasAllRequiredPermissions(context) && hasWifiHotspotPermissions(context)
    }

    fun getNotificationPermissionOrNull(): String? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.POST_NOTIFICATIONS
        } else {
            null
        }
    }

    fun hasPostNotificationsRuntimePermission(context: Context): Boolean {
        val perm = getNotificationPermissionOrNull() ?: return true
        return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }

    fun areNotificationsEnabled(context: Context): Boolean {
        return runCatching { NotificationManagerCompat.from(context).areNotificationsEnabled() }
            .getOrDefault(true)
    }

    fun hasNotificationPermission(context: Context): Boolean {
        return hasPostNotificationsRuntimePermission(context) && areNotificationsEnabled(context)
    }

    fun hasRecordAudioPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun hasCameraPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun hasVideoCallPermissions(context: Context): Boolean {
        return hasRecordAudioPermission(context) && hasCameraPermission(context)
    }

    fun getVideoCallPermissions(): Array<String> {
        return arrayOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA
        )
    }

    fun getMissingVideoCallPermissions(context: Context): Array<String> {
        return getVideoCallPermissions().filter { permission ->
            ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED
        }.toTypedArray()
    }
}
