package com.podcastcam.app.util

import android.app.NotificationManager
import android.content.Context
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs

data class DeviceHealth(
    val freeStorageGb: Float,
    val lowStorage: Boolean,
    val batteryPercent: Int,
    val isCharging: Boolean,
    val lowBattery: Boolean,
    val isDndEnabled: Boolean,
)

object DeviceSafeguards {
    private const val BYTES_PER_GB = 1_000_000_000.0
    private const val LOW_STORAGE_GB = 1f
    private const val LOW_BATTERY_PERCENT = 20

    fun read(context: Context): DeviceHealth {
        val movies = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
        val storage = runCatching { StatFs(movies.absolutePath).availableBytes }
            .getOrElse { StatFs(context.filesDir.absolutePath).availableBytes }
        val freeStorage = (storage / BYTES_PER_GB).toFloat()
        val battery = context.getSystemService(BatteryManager::class.java)
        val percent = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            ?.takeIf { it in 0..100 } ?: -1
        val filter = context.getSystemService(NotificationManager::class.java)?.currentInterruptionFilter
        return DeviceHealth(
            freeStorageGb = freeStorage,
            lowStorage = freeStorage < LOW_STORAGE_GB,
            batteryPercent = percent,
            isCharging = battery?.isCharging == true,
            lowBattery = percent in 0..LOW_BATTERY_PERCENT,
            isDndEnabled = filter == NotificationManager.INTERRUPTION_FILTER_PRIORITY ||
                filter == NotificationManager.INTERRUPTION_FILTER_ALARMS ||
                filter == NotificationManager.INTERRUPTION_FILTER_NONE,
        )
    }
}
