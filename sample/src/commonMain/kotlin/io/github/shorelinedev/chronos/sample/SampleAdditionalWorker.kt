package io.github.shorelinedev.chronos.sample

import io.github.shorelinedev.chronos.RegisterWorker
import io.github.shorelinedev.chronos.task.TaskResult
import io.github.shorelinedev.chronos.task.model.TaskData
import io.github.shorelinedev.chronos.worker.TaskWorker

@RegisterWorker
class SampleAdditionalWorker(inputData: TaskData) : TaskWorker(inputData = inputData) {
    override suspend fun doWork(): TaskResult = TaskResult.Success()
}

@RegisterWorker
class SampleZeroArgWorker : TaskWorker() {
    override suspend fun doWork(): TaskResult = TaskResult.Success()
}
