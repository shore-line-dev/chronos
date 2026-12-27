# Chronos Core (`chronos-core`)

[![Kotlin Multiplatform](https://img.shields.io/badge/Kotlin-Multiplatform-blue.svg?logo=kotlin)](https://kotlinlang.org/docs/multiplatform.html)
[![Android](https://img.shields.io/badge/Platform-Android-green.svg?logo=android)](https://developer.android.com/)
[![iOS](https://img.shields.io/badge/Platform-iOS-lightgrey.svg?logo=apple)](https://developer.apple.com/ios/)

**Chronos Core** is a persistence-backed background task scheduling and DAG execution library for **Kotlin Multiplatform (Android & iOS)**.

---

## Capabilities

- **Unified KMP API**: Write workers, constraints, and DAGs once in `commonMain`.
- **Room 3 SQLite Persistence**: Persists tasks, tags, outputs, progress, and dependency edges across process death and device reboots.
- **Self-Healing Recovery**: Resets orphaned `RUNNING` tasks on startup, propagates terminal chain states, and auto-prunes finished tasks older than `autoPruneFinishedAfter` (default 7 days) that have no active dependents.
- **DAG Orchestration**: Fluent `TaskGraph` (`of`, `followedBy`, `merge`) and `buildTaskGraph { ... }` DSL with cycle detection, `STOP_ON_FAILURE` / `CONTINUE_ON_FAILURE`, and `InputMerger` (`Overwriting`, `ArrayCreating`).
- **Unique Policies**: `KEEP`, `REPLACE`, `APPEND`, and `APPEND_OR_REPLACE` (for both single tasks and `TaskGraph`s).
- **Foreground & Expedited Execution**: `TaskWorker.setForeground(ForegroundInfo)` promotes Android workers to `ChronosForegroundService` and uses `BGContinuedProcessingTask` on iOS 26+. On Android, `OneTimeTaskRequest.Builder.setExpedited()` uses Android 12+ expedited `JobScheduler` jobs.
- **Real Cancellation & OS Expiration**: Cancelling by ID, tag, name, or `REPLACE` interrupts active worker coroutines (`StopReason.CANCELLED`), while OS foreground time-limit expiration (`ChronosForegroundService.onTimeout` on Android 15+ and `BGContinuedProcessingTask` expiration on iOS) stops with `StopReason.EXPIRED` and requeues the task.
- **Constraints & Backoff**: `NetworkType` (`NOT_REQUIRED`, `CONNECTED`, `UNMETERED`), `requiresCharging`, `requiresBatteryNotLow`, `requiresStorageNotLow`, `requiresDeviceIdle`, `TimeWindow`, and `LINEAR` / `EXPONENTIAL` backoff.

---

## Platform Execution Matrix

| Subsystem | Android | iOS / Apple |
|---|---|---|
| **Persistence** | Room 3 KMP (`BundledSQLiteDriver`) | Room 3 KMP (`BundledSQLiteDriver`) |
| **Execution** | `InProcessTaskExecutor` + `ChronosForegroundService` | `InProcessTaskExecutor` + `BGContinuedProcessingTask` (iOS 26+) |
| **OS Wake Trigger** | `JobScheduler` (`ChronosJobService`, persisted + expedited) | `BGTaskScheduler` (`BGAppRefreshTaskRequest` & `BGProcessingTaskRequest`) |
| **Network Checker** | `ConnectivityManager` (`NET_CAPABILITY_VALIDATED`) | `nw_path_monitor` |
| **Foreground Loop** | `DueTimeLoop` + `NetworkCallback` + power/battery/idle receivers | `DueTimeLoop` + `nw_path_monitor` + battery notification observer |

---

## Initialization

```kotlin
// Register KSP-generated (or manual) worker factories before initialize()
ChronosWorkers.registerGeneratedWorkers()

Chronos.initialize(
    support = PlatformSupport(/* context on Android */),
    config = ChronosConfig(
        maxConcurrentTasks = 4,
        autoPruneFinishedAfter = 7.days,
    ),
)
```

On Android, implement `ChronosConfigProvider` on your `Application` class so `ChronosJobService` can auto-initialize `Chronos` on cold OS wakes.

On iOS, declare `BGTaskSchedulerPermittedIdentifiers` in `Info.plist`:
```xml
<key>BGTaskSchedulerPermittedIdentifiers</key>
<array>
    <string>io.github.shorelinedev.chronos.bg_task</string>
    <string>io.github.shorelinedev.chronos.bg_processing</string>
    <string>$(PRODUCT_BUNDLE_IDENTIFIER).chronos.*</string>
</array>
<key>UIBackgroundModes</key>
<array>
    <string>fetch</string>
    <string>processing</string>
</array>
```

Copy the identifiers as shown. Xcode replaces `$(PRODUCT_BUNDLE_IDENTIFIER)` with your app's bundle ID. The wildcard entry is used by `setForeground`.

### Foreground tasks on iOS

- Requires iOS 26 or later.
- Call `setForeground` only for work the user has just started, while the app is open.
- The system shows the task's title and progress, and the user can cancel it.
- The system can stop the task at any time.
- Swiping the app away from the app switcher stops all running work.

---

## Quick Example

```kotlin
val request = OneTimeTaskRequest.Builder(DownloadWorker::class)
    .setInputData(taskDataOf("url" to "https://example.com/file.bin"))
    .setConstraints(EnvironmentConstraints(requiredNetworkType = NetworkType.CONNECTED))
    .setExpedited()
    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15.seconds, maxRetries = 3)
    .addTag("downloads")
    .build()

Chronos.instance.enqueueTask("download-file", ExistingTaskPolicy.KEEP, request)
```

For full usage including DAGs, `setForeground`, periodic work, and `TestChronos`, see the root [README.md](../README.md).

