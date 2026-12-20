# Chronos Processor (`chronos-processor`)

KSP2 compile-time annotation processor that generates zero-reflection worker factory registrations from `@RegisterWorker`.

---

## Setup

```kotlin
plugins {
    alias(libs.plugins.ksp)
}

kotlin {
    sourceSets.commonMain {
        kotlin.srcDir("build/generated/ksp/metadata/commonMain/kotlin")
    }
}

dependencies {
    add("kspCommonMainMetadata", "io.github.shorelinedev:chronos-processor:<version>")
}
```

---

## Usage

Annotate `TaskWorker` subclasses in `commonMain`:

```kotlin
@RegisterWorker
class UploadWorker(inputData: TaskData) : TaskWorker(inputData) {
    override suspend fun doWork(): TaskResult = TaskResult.Success()
}
```

Call the generated registration helper at app startup before `Chronos.initialize(...)`:

```kotlin
ChronosWorkers.registerGeneratedWorkers()
```

### Requirements
- Annotated classes must extend `TaskWorker` and have either a `(TaskData)` constructor or a zero-argument constructor.
- For manual DI (e.g. Hilt/Koin/Metro), skip `@RegisterWorker` and register factories directly on `WorkerRegistry` passed via `ChronosConfig(workerRegistry = ...)`.
