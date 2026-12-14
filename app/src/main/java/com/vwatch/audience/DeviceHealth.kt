package com.vwatch.audience

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager

/** Battery and heat readings: Phase 0 must show whether a phone survives a shift in the bag. */
class DeviceHealth(private val context: Context) {

    data class Snapshot(
        val timeMs: Long,
        val batteryPct: Int,
        val charging: Boolean,
        val batteryTempC: Float,
        /** PowerManager.THERMAL_STATUS_* (0 = none .. 6 = shutdown), or -1 below Android 10. */
        val thermalStatus: Int,
        /** Fraction of the throttling limit forecast for 10 s ahead (1.0 = throttling), or null. */
        val thermalHeadroom: Float?,
    )

    private val power = context.getSystemService(PowerManager::class.java)

    fun read(): Snapshot {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val tempTenths = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val tempC = if (tempTenths == Int.MIN_VALUE) Float.NaN else tempTenths / 10f

        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else -1
        val headroom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            power.getThermalHeadroom(10).takeUnless { it.isNaN() }
        } else null

        return Snapshot(System.currentTimeMillis(), pct, charging, tempC, thermal, headroom)
    }

    companion object {
        fun thermalName(status: Int): String = when (status) {
            0 -> "none"
            1 -> "light"
            2 -> "moderate"
            3 -> "severe"
            4 -> "critical"
            5 -> "emergency"
            6 -> "shutdown"
            else -> "n/a"
        }
    }
}
