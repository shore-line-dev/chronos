# Chronos

Persistent, constraint-aware background task scheduling and DAG execution for **Kotlin Multiplatform (Android & iOS)** — built as a native WorkManager alternative without wrapping Android WorkManager.

- **Android:** Room 3 SQLite + `JobScheduler` (`ChronosJobService`, persisted across reboots, expedited support) + `ChronosForegroundService` (`setForeground`)
- **iOS:** Room 3 SQLite + `BGTaskScheduler` (`BGAppRefreshTaskRequest` & `BGProcessingTaskRequest`) + `nw_path_monitor`
- **Zero-reflection worker factories:** Compile-time KSP registration via `@RegisterWorker`

---

## Modules

| Module | Purpose |
|---|---|
| `chronos-core` | Core scheduler, Room 3 persistence, DAG engine, Android & iOS platform adapters |
| `chronos-processor` | KSP2 processor generating `ChronosWorkers.registerGeneratedWorkers()` from `@RegisterWorker` |
| `chronos-testing` | Deterministic in-memory `TestChronos` & `FakeClock` for unit tests |
| `sample` | Compose Multiplatform app with real HTTP fetch, streaming file download, DAG pipeline, foreground sync, and periodic cleanup |

---

## Setup

### 1. Gradle (`commonMain` + KSP)

```kotlin
// shared/build.gradle.kts
plugins {
    alias(libs.plugins.ksp)
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("io.github.shorelinedev:chronos-core:<version>")
        }
        commonTest.dependencies {
            implementation("io.github.shorelinedev:chronos-testing:<version>")
        }
    }
    sourceSets.commonMain {
        kotlin.srcDir("build/generated/ksp/metadata/commonMain/kotlin")
    }
}

dependencies {
    add("kspCommonMainMetadata", "io.github.shorelinedev:chronos-processor:<version>")
}
```

### 2. Initialize at App Startup

#### Android (`Application`)
Implementing `ChronosConfigProvider` allows `ChronosJobService` to auto-initialize after OS cold wakes:

```kotlin
class MyApplication : Application(), ChronosConfigProvider {
    override val chronosConfig = ChronosConfig(
        maxConcurrentTasks = 4,
        autoPruneFinishedAfter = 7.days,
    )

    override fun onCreate() {
        super.onCreate()
        ChronosWorkers.registerGeneratedWorkers()
        Chronos.initialize(
            support = PlatformSupport(context = this),
            config = chronosConfig,
        )
    }
}
```

#### iOS (`Swift` + `Kotlin` + `Info.plist`)
Call `initChronos()` inside `App.init()` before launch completes:

```kotlin
fun initChronos() {
    ChronosWorkers.registerGeneratedWorkers()
    Chronos.initialize(support = PlatformSupport())
}
```

Add permitted identifiers to `Info.plist`:
```xml
<key>BGTaskSchedulerPermittedIdentifiers</key>
<array>
    <string>io.github.shorelinedev.chronos.bg_task</string>
    <string>io.github.shorelinedev.chronos.bg_processing</string>
</array>
<key>UIBackgroundModes</key>
<array>
    <string>fetch</string>
    <string>processing</string>
</array>
```

---

## Usage

### 1. Define a Worker

```kotlin
@RegisterWorker
class SyncWorker(inputData: TaskData) : TaskWorker(inputData) {
    override suspend fun doWork(): TaskResult {
        setForeground(ForegroundInfo(notificationId = 1001, title = "Syncing data"))
        setProgress(taskDataOf("status" to "Uploading..."))

        // Periodically check currentCoroutineContext().ensureActive() in loops
        return TaskResult.Success(taskDataOf("synced" to 42))
    }

    override suspend fun onStopped(reason: StopReason) {
        // Runs in NonCancellable context on CANCELLED, TIMEOUT, or EXPIRED
    }
}
```

### 2. Enqueue One-Time, Expedited, or Periodic Tasks

```kotlin
val chronos = Chronos.instance

val upload = OneTimeTaskRequest.Builder(SyncWorker::class)
    .setInputData(taskDataOf("userId" to "123"))
    .setConstraints(
        EnvironmentConstraints(
            requiredNetworkType = NetworkType.CONNECTED,
            requiresCharging = false,
            requiresBatteryNotLow = true,
        )
    )
    .setExpedited()
    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, initialDelay = 10.seconds, maxRetries = 3)
    .addTag("sync")
    .build()

chronos.enqueueTask("user-sync", ExistingTaskPolicy.KEEP, upload)

val cleanup = PeriodicTaskRequest.Builder(CleanupWorker::class, repeatInterval = 15.minutes)
    .setConstraints(EnvironmentConstraints(requiresBatteryNotLow = true))
    .build()

chronos.enqueuePeriodicTask("cache-cleanup", ExistingTaskPolicy.KEEP, cleanup)
```

### 3. Build & Enqueue a DAG (`TaskGraph`)

```kotlin
val branchA = chronos.graph(fetchUsers)
val branchB = chronos.graph(fetchFeed)

val graph = TaskGraph
    .merge(branchA, branchB, onFailure = DependentTaskPolicy.CONTINUE_ON_FAILURE)
    .followedBy(mergeAndPersist) // configure InputMerger.ArrayCreating on mergeAndPersist

chronos.enqueue("home-sync", ExistingTaskPolicy.APPEND_OR_REPLACE, graph)
```

### 4. Observe & Cancel

```kotlin
chronos.observeTask(upload.id).collect { info ->
    println("State=${info?.state} Progress=${info?.progress}")
}

chronos.cancelTaskById(upload.id)
chronos.cancelTaskByTag("sync")
chronos.cancelTaskByName("home-sync")
```

### 5. Testing (`chronos-testing`)

```kotlin
val registry = WorkerRegistry().apply { registerGeneratedWorkers() }
val testChronos = TestChronos(registry = registry)
Chronos.setForTesting(testChronos)

testChronos.enqueueTask("sync", ExistingTaskPolicy.REPLACE, upload)
testChronos.runPendingTasksNow()
assertEquals(TaskState.SUCCEEDED, testChronos.getTask(upload.id)?.state)
```
