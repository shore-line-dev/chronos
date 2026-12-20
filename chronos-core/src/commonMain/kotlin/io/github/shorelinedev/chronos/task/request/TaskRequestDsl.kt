package io.github.shorelinedev.chronos.task.request

import io.github.shorelinedev.chronos.task.constraints.EnvironmentConstraints
import io.github.shorelinedev.chronos.task.model.TaskData
import io.github.shorelinedev.chronos.worker.TaskWorker
import kotlin.time.Duration

/**
 * DSL builder for constructing an immutable [TaskData] payload.
 */
public class TaskDataBuilder {
    private val map = LinkedHashMap<String, Any>()

    public fun put(key: String, value: String): Unit {
        map[key] = value
    }

    public fun put(key: String, value: Int): Unit {
        map[key] = value
    }

    public fun put(key: String, value: Long): Unit {
        map[key] = value
    }

    public fun put(key: String, value: Double): Unit {
        map[key] = value
    }

    public fun put(key: String, value: Float): Unit {
        map[key] = value
    }

    public fun put(key: String, value: Boolean): Unit {
        map[key] = value
    }

    public fun putStringList(key: String, value: List<String>): Unit {
        map[key] = value.toList()
    }

    public fun putIntList(key: String, value: List<Int>): Unit {
        map[key] = value.toList()
    }

    public fun putLongList(key: String, value: List<Long>): Unit {
        map[key] = value.toList()
    }

    public fun putDoubleList(key: String, value: List<Double>): Unit {
        map[key] = value.toList()
    }

    public fun putBooleanList(key: String, value: List<Boolean>): Unit {
        map[key] = value.toList()
    }

    public fun build(): TaskData = TaskData(values = map.toMap())
}

/**
 * Constructs a [TaskData] instance using the [TaskDataBuilder] DSL.
 */
public inline fun buildTaskData(block: TaskDataBuilder.() -> Unit): TaskData =
    TaskDataBuilder().apply(block).build()

/**
 * Constructs an [EnvironmentConstraints] instance using [EnvironmentConstraints.Builder].
 */
public inline fun environmentConstraints(
    block: EnvironmentConstraints.Builder.() -> Unit,
): EnvironmentConstraints = EnvironmentConstraints.Builder().apply(block).build()

/**
 * Configures input data on a [TaskRequestBuilder] via [TaskDataBuilder].
 */
public inline fun <T : TaskRequest, B : TaskRequestBuilder<T, B>> TaskRequestBuilder<T, B>.withInputData(
    block: TaskDataBuilder.() -> Unit,
): B = setInputData(inputData = buildTaskData(block))

/**
 * Configures environment constraints on a [TaskRequestBuilder] via [EnvironmentConstraints.Builder].
 */
public inline fun <T : TaskRequest, B : TaskRequestBuilder<T, B>> TaskRequestBuilder<T, B>.withConstraints(
    block: EnvironmentConstraints.Builder.() -> Unit,
): B = setConstraints(constraints = environmentConstraints(block))

/**
 * Builds a [OneTimeTaskRequest] for worker type [W] using a Kotlin DSL block.
 */
public inline fun <reified W : TaskWorker> oneTimeTaskRequest(
    block: OneTimeTaskRequest.Builder.() -> Unit = {},
): OneTimeTaskRequest = OneTimeTaskRequest.Builder(workerClass = W::class).apply(block).build()

/**
 * Builds a [PeriodicTaskRequest] for worker type [W] with the specified [repeatInterval].
 */
public inline fun <reified W : TaskWorker> periodicTaskRequest(
    repeatInterval: Duration,
    block: PeriodicTaskRequest.Builder.() -> Unit = {},
): PeriodicTaskRequest = PeriodicTaskRequest.Builder(workerClass = W::class, repeatInterval = repeatInterval).apply(block).build()
