package io.github.shorelinedev.chronos.task.request

import io.github.shorelinedev.chronos.task.constraints.EnvironmentConstraints
import io.github.shorelinedev.chronos.task.model.TaskData
import io.github.shorelinedev.chronos.task.policy.BackoffPolicy
import io.github.shorelinedev.chronos.task.policy.InputMerger
import io.github.shorelinedev.chronos.worker.TaskWorker
import kotlin.reflect.KClass
import kotlin.time.Duration

/**
 * Recurring task request that executes repeatedly at a fixed [repeatInterval] until cancelled.
 *
 * Periodic tasks reschedule automatically after both [io.github.shorelinedev.chronos.task.TaskResult.Success]
 * and terminal [io.github.shorelinedev.chronos.task.TaskResult.Failure].
 */
public class PeriodicTaskRequest internal constructor(
    override val id: String,
    override val workerClassName: String,
    override val taskData: TaskData,
    override val constraints: EnvironmentConstraints,
    override val initialDelay: Duration,
    override val timeout: Duration?,
    override val backoffPolicy: BackoffPolicy,
    override val backoffDelay: Duration,
    override val maxRetries: Int,
    override val tags: Set<String>,
    override val repeatInterval: Duration,
    override val inputMerger: InputMerger = InputMerger.Overwriting,
) : TaskRequest() {
    override val isPeriodic: Boolean = true

    /**
     * Builder for constructing a [PeriodicTaskRequest].
     *
     * @param workerClass Class reference of the [TaskWorker] that will perform the task.
     * @param repeatInterval Recurrence interval between successive task runs (must be greater than zero).
     */
    public class Builder(workerClass: KClass<out TaskWorker>, private val repeatInterval: Duration) :
        TaskRequestBuilder<PeriodicTaskRequest, Builder>(workerClass = workerClass) {

        override fun self(): Builder = this

        override fun validateSpecific() {
            require(value = repeatInterval > Duration.ZERO) {
                "repeatInterval must be greater than zero, was $repeatInterval"
            }
        }

        override fun construct(): PeriodicTaskRequest = PeriodicTaskRequest(
            id = id,
            workerClassName = resolvedWorkerClassName,
            taskData = inputData,
            constraints = constraints,
            initialDelay = initialDelay,
            timeout = timeout,
            backoffPolicy = backoffPolicy,
            backoffDelay = backoffDelay,
            maxRetries = maxRetries,
            tags = tags.toSet(),
            repeatInterval = repeatInterval,
            inputMerger = inputMerger,
        )
    }
}
