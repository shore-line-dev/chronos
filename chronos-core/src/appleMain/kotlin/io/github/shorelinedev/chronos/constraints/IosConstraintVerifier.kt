package io.github.shorelinedev.chronos.constraints

import io.github.shorelinedev.chronos.port.ConstraintVerifier
import io.github.shorelinedev.chronos.port.NetworkChecker
import io.github.shorelinedev.chronos.storage.TaskEntity
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSystemFreeSize
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSNumber
import platform.UIKit.UIDevice
import platform.UIKit.UIDeviceBatteryState
import kotlin.time.Clock

/**
 * Apple/iOS implementation of [ConstraintVerifier] evaluating device state and network connectivity.
 */
internal class IosConstraintVerifier(
    private val networkChecker: NetworkChecker,
    clock: Clock = Clock.System,
) : BaseConstraintVerifier(networkChecker = networkChecker, clock = clock) {

    override suspend fun isSatisfied(entity: TaskEntity): Boolean =
        evaluate(entity = entity, cache = null, state = null)

    override fun newPassVerifier(): ConstraintVerifier {
        val passCache = PassCache(networkChecker = networkChecker)
        val state = IosPassState()
        return ConstraintVerifier { entity ->
            evaluate(entity = entity, cache = passCache, state = state)
        }
    }

    private class IosPassState {
        var battery: BatterySnapshot? = null
        var storageNotLow: Boolean? = null
    }

    private suspend fun evaluate(
        entity: TaskEntity,
        cache: PassCache?,
        state: IosPassState?,
    ): Boolean {
        if (!verifyTimeWindow(entity = entity)) return false
        if (!verifyNetwork(entity = entity, cache = cache)) return false
        if (entity.requiresCharging || entity.requiresBatteryNotLow) {
            val battery = state?.battery ?: readBattery().also { state?.battery = it }
            if (entity.requiresCharging && !battery.isCharging) return false
            if (entity.requiresBatteryNotLow && !battery.isNotLow) return false
        }
        if (entity.requiresStorageNotLow) {
            val storageOk = state?.storageNotLow ?: isStorageNotLow().also { state?.storageNotLow = it }
            if (!storageOk) return false
        }
        return true
    }

    private suspend fun readBattery(): BatterySnapshot =
        withContext(Dispatchers.Main) {
            val device = UIDevice.currentDevice
            if (!device.batteryMonitoringEnabled) {
                device.batteryMonitoringEnabled = true
            }
            BatterySnapshot(state = device.batteryState, level = device.batteryLevel)
        }

    private data class BatterySnapshot(
        val state: UIDeviceBatteryState,
        val level: Float,
    ) {
        val isCharging: Boolean
            get() =
                state == UIDeviceBatteryState.UIDeviceBatteryStateCharging ||
                    state == UIDeviceBatteryState.UIDeviceBatteryStateFull

        val isNotLow: Boolean
            get() = level !in 0.0f..<LOW_BATTERY_THRESHOLD
    }

    /**
     * Checks whether available filesystem disk space in the sandbox home directory exceeds 100MB.
     *
     * @return `true` if free disk space exceeds 100MB; `false` otherwise.
     */
    @OptIn(ExperimentalForeignApi::class)
    private fun isStorageNotLow(): Boolean {
        val attributes =
            NSFileManager.defaultManager.attributesOfFileSystemForPath(
                NSHomeDirectory(),
                error = null,
            )
        val freeSize =
            (attributes?.get(NSFileSystemFreeSize) as? NSNumber)?.longLongValue ?: return true
        return freeSize > MIN_FREE_STORAGE_BYTES
    }

    private companion object {
        const val LOW_BATTERY_THRESHOLD = 0.20f
        const val MIN_FREE_STORAGE_BYTES = 100_000_000L
    }
}
