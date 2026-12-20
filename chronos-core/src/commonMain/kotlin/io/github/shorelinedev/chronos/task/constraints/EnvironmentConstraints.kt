package io.github.shorelinedev.chronos.task.constraints

/**
 * Device and environmental prerequisites that must be satisfied before a task is dispatched.
 */
public data class EnvironmentConstraints(
    public val requiredNetworkType: NetworkType = NetworkType.NOT_REQUIRED,
    public val requiresCharging: Boolean = false,
    public val requiresBatteryNotLow: Boolean = false,
    public val requiresStorageNotLow: Boolean = false,
    @BestEffortOnIOS("Device idle is not supported on iOS targets and behaves as a no-op.")
    public val requiresDeviceIdle: Boolean = false,
    public val allowedTimeWindow: TimeWindow? = null
) {

    /**
     * Fluent builder for assembling immutable [EnvironmentConstraints] configurations.
     */
    public class Builder {
        private var requiredNetworkType: NetworkType = NetworkType.NOT_REQUIRED
        private var requiresCharging: Boolean = false
        private var requiresBatteryNotLow: Boolean = false
        private var requiresStorageNotLow: Boolean = false
        private var requiresDeviceIdle: Boolean = false
        private var allowedTimeWindow: TimeWindow? = null

        /**
         * Sets the required network connectivity constraint.
         *
         * @param networkType Required network type (e.g. [NetworkType.CONNECTED] or [NetworkType.UNMETERED]).
         * @return This builder instance for chaining calls.
         */
        public fun setRequiredNetworkType(networkType: NetworkType): Builder =
            apply { this.requiredNetworkType = networkType }

        /**
         * Sets whether the device must be actively connected to external charging power.
         *
         * @param requiresCharging `true` if external power is required; `false` otherwise.
         * @return This builder instance for chaining calls.
         */
        public fun setRequiresCharging(requiresCharging: Boolean): Builder =
            apply { this.requiresCharging = requiresCharging }

        /**
         * Sets whether the device battery level must be above the low-battery threshold (> 15-20%).
         *
         * @param requiresBatteryNotLow `true` to defer execution when battery is low; `false` otherwise.
         * @return This builder instance for chaining calls.
         */
        public fun setRequiresBatteryNotLow(requiresBatteryNotLow: Boolean): Builder =
            apply { this.requiresBatteryNotLow = requiresBatteryNotLow }

        /**
         * Sets whether host device storage must have adequate free disk space (> 100MB).
         *
         * @param requiresStorageNotLow `true` to prevent execution on critically full disks; `false` otherwise.
         * @return This builder instance for chaining calls.
         */
        public fun setRequiresStorageNotLow(requiresStorageNotLow: Boolean): Builder =
            apply { this.requiresStorageNotLow = requiresStorageNotLow }

        /**
         * Sets whether the device must be idle before dispatching the task.
         *
         * @param requiresDeviceIdle `true` if device idle state is required; `false` otherwise.
         * @return This builder instance for chaining calls.
         */
        public fun setRequiresDeviceIdle(requiresDeviceIdle: Boolean): Builder =
            apply { this.requiresDeviceIdle = requiresDeviceIdle }

        /**
         * Restricts execution to the specified daily time-of-day window.
         *
         * @param timeWindow Allowed daily execution window, or `null` for unrestricted 24/7 execution.
         * @return This builder instance for chaining calls.
         */
        public fun setAllowedTimeWindow(timeWindow: TimeWindow?): Builder =
            apply { this.allowedTimeWindow = timeWindow }

        /**
         * Constructs the immutable [EnvironmentConstraints] configured by this builder.
         *
         * @return An immutable [EnvironmentConstraints] instance.
         */
        public fun build(): EnvironmentConstraints = EnvironmentConstraints(
            requiredNetworkType = requiredNetworkType,
            requiresCharging = requiresCharging,
            requiresBatteryNotLow = requiresBatteryNotLow,
            requiresStorageNotLow = requiresStorageNotLow,
            requiresDeviceIdle = requiresDeviceIdle,
            allowedTimeWindow = allowedTimeWindow
        )
    }
}

/**
 * Documents an API or constraint feature that operates on a best-effort basis on iOS targets.
 *
 * @property message Informational explanation regarding iOS limitations or fallback behavior.
 */
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
public annotation class BestEffortOnIOS(public val message: String = "")
