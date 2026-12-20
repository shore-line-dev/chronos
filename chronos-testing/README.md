# Chronos Testing (`chronos-testing`)

Deterministic, in-memory test doubles for `chronos-core` without SQLite files, background daemons, or OS schedulers.

---

## Setup

```kotlin
commonTest.dependencies {
    implementation("io.github.shorelinedev:chronos-testing:<version>")
}
```

---

## Usage

```kotlin
@BeforeTest
fun setUp() {
    val registry = WorkerRegistry().apply { registerGeneratedWorkers() }
    val clock = FakeClock(initialMs = 1_000L)
    val chronos = TestChronos(registry = registry, clock = clock)
    Chronos.setForTesting(chronos)
}

@Test
fun retryWithBackoffAdvancesDeterministically() = runTest {
    val chronos = Chronos.instance as TestChronos
    val req = OneTimeTaskRequest.Builder(RetryWorker::class)
        .setBackoffCriteria(BackoffPolicy.LINEAR, initialDelay = 10.seconds, maxRetries = 2)
        .build()

    chronos.enqueueTask("retry-job", ExistingTaskPolicy.REPLACE, req)
    chronos.runPendingTasksNow()
    assertEquals(TaskState.RETRYING, chronos.getTask(req.id)?.state)

    chronos.clock.advanceBy(10.seconds)
    chronos.runPendingTasksNow()
}
```

### Key APIs
- **`TestChronos(registry, clock, constraintEvaluator)`**: In-memory `Chronos` implementation supporting one-time, periodic, unique (`KEEP`, `REPLACE`, `APPEND`, `APPEND_OR_REPLACE`), and `TaskGraph` DAG execution.
- **`FakeClock`**: Controllable `kotlin.time.Clock` (`advanceBy(duration)`, `setNow(epochMs)`).
- **`constraintEvaluator`**: Lambda to simulate satisfied/unsatisfied device constraints during `runPendingTasksNow()`.
