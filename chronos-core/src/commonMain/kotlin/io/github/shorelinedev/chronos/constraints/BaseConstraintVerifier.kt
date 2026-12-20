package io.github.shorelinedev.chronos.constraints

import io.github.shorelinedev.chronos.port.ConstraintVerifier
import io.github.shorelinedev.chronos.port.NetworkChecker
import io.github.shorelinedev.chronos.storage.TaskEntity
import io.github.shorelinedev.chronos.task.constraints.NetworkType
import io.github.shorelinedev.chronos.task.constraints.TimeWindow
import kotlin.time.Clock

/**
 * Common base class providing platform-agnostic constraint checking logic.
 *
 * Implements shared network connectivity verification against [NetworkChecker] and
 * time-of-day execution window verification using [TimeWindow]. Platform-specific subclasses
 * extend this class to add hardware monitoring (battery level, charging status, available storage).
 *
 * @param networkChecker Optional platform network checker for inspecting active connectivity.
 * @param clock Clock abstraction used for time window comparisons. Defaults to [Clock.System].
 */
internal abstract class BaseConstraintVerifier(
    private val networkChecker: NetworkChecker? = null,
    private val clock: Clock = Clock.System
) : ConstraintVerifier {

    protected class PassCache(
        private val networkChecker: NetworkChecker?,
    ) {
        private var connected: Boolean? = null
        private var unmetered: Boolean? = null

        fun isConnected(): Boolean =
            connected ?: (networkChecker?.isConnected() ?: true).also { connected = it }

        fun isUnmetered(): Boolean =
            unmetered ?: ((networkChecker?.isConnected() ?: true) && (networkChecker?.isUnmetered() ?: true))
                .also { unmetered = it }
    }

    protected fun verifyNetwork(entity: TaskEntity, cache: PassCache? = null): Boolean {
        if (entity.networkType == NetworkType.NOT_REQUIRED) return true
        if (networkChecker == null) return true
        return when (entity.networkType) {
            NetworkType.NOT_REQUIRED -> true
            NetworkType.CONNECTED -> cache?.isConnected() ?: networkChecker.isConnected()
            NetworkType.UNMETERED -> cache?.isUnmetered() ?: (networkChecker.isConnected() && networkChecker.isUnmetered())
        }
    }

    /**
     * Evaluates whether the current clock time falls within the allowed daily execution window.
     *
     * If any window component ([TaskEntity.windowStartHour], [TaskEntity.windowEndHour],
     * [TaskEntity.windowTimeZone]) is omitted, the task has no time restrictions and returns `true`.
     * Handles both same-day windows (e.g. 09:00 to 17:00) and overnight wrapping windows
     * (e.g. 22:00 to 06:00).
     *
     * @param entity The persistent task representation containing optional time window parameters.
     * @return `true` if the current time falls within the window or if no window is defined;
     *   `false` if outside the allowed hours or if time calculation fails.
     */
    protected fun verifyTimeWindow(entity: TaskEntity): Boolean {
        val start = entity.windowStartHour ?: return true
        val end = entity.windowEndHour ?: return true
        val timeZone = entity.windowTimeZone ?: return true
        return runCatching {
            TimeWindow(startHour = start, endHour = end, timeZone = timeZone)
                .contains(now = clock.now())
        }.getOrDefault(defaultValue = false)
    }
}
