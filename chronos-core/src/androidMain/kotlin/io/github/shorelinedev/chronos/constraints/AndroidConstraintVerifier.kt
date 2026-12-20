package io.github.shorelinedev.chronos.constraints

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import androidx.annotation.RequiresApi
import io.github.shorelinedev.chronos.AndroidNetworkChecker
import io.github.shorelinedev.chronos.port.ConstraintVerifier
import io.github.shorelinedev.chronos.port.NetworkChecker
import io.github.shorelinedev.chronos.storage.TaskEntity
import kotlin.time.Clock

/**
 * Android implementation of [ConstraintVerifier] evaluating device battery, storage, idle state, and network state.
 */
internal class AndroidConstraintVerifier(
    private val context: Context,
    private val networkChecker: NetworkChecker = AndroidNetworkChecker(context = context),
    clock: Clock = Clock.System,
) : BaseConstraintVerifier(networkChecker = networkChecker, clock = clock) {
    override suspend fun isSatisfied(entity: TaskEntity): Boolean = evaluate(entity = entity, cache = null, state = null)

    override fun newPassVerifier(): ConstraintVerifier {
        val passCache = PassCache(networkChecker = networkChecker)
        val state = AndroidPassState()
        return ConstraintVerifier { entity ->
            evaluate(entity = entity, cache = passCache, state = state)
        }
    }

    private inner class AndroidPassState {
        var charging: Boolean? = null
        var batteryNotLow: Boolean? = null
        var storageNotLow: Boolean? = null
        var deviceIdle: Boolean? = null
    }

    private fun evaluate(
        entity: TaskEntity,
        cache: PassCache?,
        state: AndroidPassState?,
    ): Boolean {
        if (!verifyTimeWindow(entity = entity)) return false
        if (!verifyNetwork(entity = entity, cache = cache)) return false
        if (entity.requiresCharging) {
            val charging = state?.charging ?: isCharging().also { state?.charging = it }
            if (!charging) return false
        }
        if (entity.requiresBatteryNotLow) {
            val notLow = state?.batteryNotLow ?: isBatteryNotLow().also { state?.batteryNotLow = it }
            if (!notLow) return false
        }
        if (entity.requiresStorageNotLow) {
            val storageOk = state?.storageNotLow ?: isStorageNotLow().also { state?.storageNotLow = it }
            if (!storageOk) return false
        }
        if (entity.requiresDeviceIdle) {
            val idle = state?.deviceIdle ?: isDeviceIdle().also { state?.deviceIdle = it }
            if (!idle) return false
        }
        return true
    }

    private fun isDeviceIdle(): Boolean {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return powerManager.isDeviceIdleMode
    }

    /**
     * Queries battery status to check whether the device is currently plugged into AC/USB/wireless power.
     *
     * Uses [BatteryManager.isCharging] on API 23+, falling back to sticky battery broadcast inspection.
     *
     * @return `true` if charging or full; `false` otherwise.
     */
    private fun isCharging(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val batteryManager =
                context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            if (batteryManager?.isCharging == true) return true
        }
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    }

    /**
     * Checks whether remaining battery capacity is above the low-battery threshold (> 15%).
     *
     * Queries [BatteryManager.EXTRA_BATTERY_LOW] on API 28+, calculates percentage from level/scale,
     * or queries [BatteryManager.BATTERY_PROPERTY_CAPACITY].
     *
     * @return `true` if battery level exceeds 15%; `false` otherwise.
     */
    private fun isBatteryNotLow(): Boolean {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val isLow = intent?.getBooleanExtra(BatteryManager.EXTRA_BATTERY_LOW, false) ?: false
            if (isLow) return false
        }
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        if (level >= 0 && scale > 0) {
            val pct = (level * 100) / scale
            return pct > LOW_BATTERY_PERCENT
        }
        val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val capacity =
            batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
        return capacity > LOW_BATTERY_PERCENT
    }

    /**
     * Checks whether available space on the app's internal data partition exceeds 100MB.
     *
     * @return `true` if free space exceeds 100MB, or if it cannot be determined; `false` otherwise.
     */
    private fun isStorageNotLow(): Boolean {
        val available =
            runCatching {
                StatFs(context.filesDir.absolutePath).availableBytes
            }.getOrNull() ?: return true

        return available > MIN_FREE_STORAGE_BYTES
    }

    private companion object {
        const val LOW_BATTERY_PERCENT = 15
        const val MIN_FREE_STORAGE_BYTES = 100_000_000L
    }
}
