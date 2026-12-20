package io.github.shorelinedev.chronos.sample

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults.buttonColors
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.shorelinedev.chronos.Chronos
import io.github.shorelinedev.chronos.graph
import io.github.shorelinedev.chronos.task.TaskGraph
import io.github.shorelinedev.chronos.task.constraints.EnvironmentConstraints
import io.github.shorelinedev.chronos.task.constraints.NetworkType
import io.github.shorelinedev.chronos.task.model.taskDataOf
import io.github.shorelinedev.chronos.task.policy.BackoffPolicy
import io.github.shorelinedev.chronos.task.policy.DependentTaskPolicy
import io.github.shorelinedev.chronos.task.policy.ExistingTaskPolicy
import io.github.shorelinedev.chronos.task.policy.InputMerger
import io.github.shorelinedev.chronos.task.request.OneTimeTaskRequest
import io.github.shorelinedev.chronos.task.request.PeriodicTaskRequest
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@Suppress("ktlint:standard:function-naming")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App(chronos: Chronos) {
    val tasks by chronos
        .observeTasksByTag(tag = "sample-task")
        .collectAsState(initial = emptyList())
    val uiScope = rememberCoroutineScope()

    MaterialTheme(
        colorScheme =
            darkColorScheme(
                primary = Color(0xFF81C784),
                secondary = Color(0xFF64B5F6),
                background = Color(0xFF121212),
                surface = Color(0xFF1E1E1E),
                onBackground = Color(0xFFE0E0E0),
                onSurface = Color(0xFFE0E0E0),
            ),
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Chronos KMP Scheduler", fontWeight = FontWeight.Bold) },
                    colors =
                        TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.surface,
                        ),
                )
            },
        ) { padding ->
            Column(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .background(MaterialTheme.colorScheme.background)
                        .padding(16.dp),
            ) {
                Text(
                    text = "Real Background & Foreground Tasks",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = {
                            val req =
                                OneTimeTaskRequest
                                    .Builder(workerClass = NetworkFetchWorker::class)
                                    .setInputData(taskDataOf("url" to "https://httpbin.org/json"))
                                    .setConstraints(
                                        EnvironmentConstraints(requiredNetworkType = NetworkType.CONNECTED),
                                    ).setExpedited()
                                    .setBackoffCriteria(
                                        policy = BackoffPolicy.EXPONENTIAL,
                                        initialDelay = 5.seconds,
                                        maxRetries = 2,
                                    ).addTag(tag = "sample-task")
                                    .build()
                            chronos.enqueueTask(
                                name = "http-fetch-${req.id}",
                                policy = ExistingTaskPolicy.REPLACE,
                                request = req,
                            )
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("HTTP Fetch")
                    }

                    Button(
                        onClick = {
                            val fetchJson =
                                OneTimeTaskRequest
                                    .Builder(workerClass = NetworkFetchWorker::class)
                                    .setInputData(taskDataOf("url" to "https://httpbin.org/json"))
                                    .setConstraints(
                                        EnvironmentConstraints(requiredNetworkType = NetworkType.CONNECTED),
                                    ).addTag(tag = "sample-task")
                                    .build()
                            val fetchUuid =
                                OneTimeTaskRequest
                                    .Builder(workerClass = NetworkFetchWorker::class)
                                    .setInputData(taskDataOf("url" to "https://httpbin.org/uuid"))
                                    .setConstraints(
                                        EnvironmentConstraints(requiredNetworkType = NetworkType.CONNECTED),
                                    ).addTag(tag = "sample-task")
                                    .build()
                            val persist =
                                OneTimeTaskRequest
                                    .Builder(workerClass = FileComputeAndPersistWorker::class)
                                    .setInputMerger(InputMerger.ArrayCreating)
                                    .setInputData(taskDataOf("fileName" to "chronos_artifact_merged.txt"))
                                    .addTag(tag = "sample-task")
                                    .build()
                            val cleanup =
                                OneTimeTaskRequest
                                    .Builder(workerClass = CacheCleanupWorker::class)
                                    .setInitialDelay(2.seconds)
                                    .addTag(tag = "sample-task")
                                    .build()
                            val graph =
                                TaskGraph
                                    .merge(
                                        chronos.graph(request = fetchJson),
                                        chronos.graph(request = fetchUuid),
                                        onFailure = DependentTaskPolicy.CONTINUE_ON_FAILURE,
                                    ).followedBy(request = persist)
                                    .followedBy(request = cleanup)
                            chronos.enqueue(
                                name = "sync-pipeline",
                                policy = ExistingTaskPolicy.APPEND_OR_REPLACE,
                                graph = graph,
                            )
                        },
                        modifier = Modifier.weight(1f),
                        colors = buttonColors(containerColor = MaterialTheme.colorScheme.secondary),
                    ) {
                        Text("Sync DAG")
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = {
                            val req =
                                OneTimeTaskRequest
                                    .Builder(workerClass = LongRunningSyncWorker::class)
                                    .setInputData(taskDataOf("steps" to 10))
                                    .setTimeout(30.seconds)
                                    .addTag(tag = "sample-task")
                                    .build()
                            chronos.enqueueTask(
                                name = "long-sync",
                                policy = ExistingTaskPolicy.REPLACE,
                                request = req,
                            )
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Long Sync")
                    }

                    Button(
                        onClick = {
                            val req =
                                PeriodicTaskRequest
                                    .Builder(workerClass = CacheCleanupWorker::class, repeatInterval = 15.minutes)
                                    .setConstraints(
                                        EnvironmentConstraints(requiresBatteryNotLow = true),
                                    ).addTag(tag = "sample-task")
                                    .build()
                            chronos.enqueuePeriodicTask(
                                name = "periodic-cleanup",
                                policy = ExistingTaskPolicy.KEEP,
                                request = req,
                            )
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Periodic 15m")
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = {
                            val req =
                                OneTimeTaskRequest
                                    .Builder(workerClass = FileDownloadWorker::class)
                                    .setInputData(
                                        taskDataOf(
                                            "url" to "https://httpbin.org/bytes/65536",
                                            "fileName" to "chronos_sample_64k.bin",
                                        ),
                                    ).setConstraints(
                                        EnvironmentConstraints(requiredNetworkType = NetworkType.CONNECTED),
                                    ).setTimeout(60.seconds)
                                    .addTag(tag = "sample-task")
                                    .build()
                            chronos.enqueueTask(
                                name = "file-download-${req.id}",
                                policy = ExistingTaskPolicy.REPLACE,
                                request = req,
                            )
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Download")
                    }
                    Button(
                        onClick = {
                            uiScope.launch { chronos.pruneFinishedTasks() }
                        },
                        modifier = Modifier.weight(1f),
                        colors = buttonColors(containerColor = Color(0xFF546E7A)),
                    ) {
                        Text("Prune")
                    }
                    Button(
                        onClick = { chronos.cancelAllTasks() },
                        modifier = Modifier.weight(1f),
                        colors = buttonColors(containerColor = Color(0xFFE57373)),
                    ) {
                        Text("Cancel All")
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                Text(
                    text = "Tasks (${tasks.size})",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Spacer(modifier = Modifier.height(8.dp))

                if (tasks.isEmpty()) {
                    Box(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(text = "No tasks enqueued", color = Color.Gray)
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(tasks, key = { it.id }) { info ->
                            TaskCard(
                                info = info,
                                onCancel = { id -> chronos.cancelTaskById(id = id) },
                            )
                        }
                    }
                }
            }
        }
    }
}
