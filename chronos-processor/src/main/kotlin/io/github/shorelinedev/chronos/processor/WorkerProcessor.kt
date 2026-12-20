package io.github.shorelinedev.chronos.processor

import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.Modifier

/**
 * KSP [SymbolProcessor] that discovers [@RegisterWorker][io.github.shorelinedev.chronos.RegisterWorker]
 * annotations and generates compile-time reflection-free worker registration code.
 *
 * ### Motivation & Multiplatform Compatibility
 * Kotlin Multiplatform targets—especially iOS Darwin (Kotlin/Native)—do not support standard JVM runtime
 * reflection (`Class.forName()`, `newInstance()`). To enable seamless multiplatform background task execution,
 * Chronos uses this processor to inspect worker classes at compile time and generate a strongly-typed
 * extension function:
 * ```kotlin
 * package io.github.shorelinedev.chronos
 *
 * import io.github.shorelinedev.chronos.worker.ChronosWorkers
 * import io.github.shorelinedev.chronos.worker.WorkerRegistry
 *
 * fun WorkerRegistry.registerGeneratedWorkers() {
 *     register("com.example.ImageUploadWorker") { ImageUploadWorker(it) }
 * }
 *
 * fun ChronosWorkers.registerGeneratedWorkers() {
 *     register("com.example.ImageUploadWorker") { ImageUploadWorker(it) }
 * }
 * ```
 *
 * ### Custom Factory Handling
 * If a worker specifies a custom factory via `@RegisterWorker(factory = CustomWorkerFactory::class)`,
 * the processor emits a comment indicating that the worker requires manual registration via dependency
 * injection (e.g. Koin, Dagger, or manual registry wiring).
 *
 * @param codeGenerator KSP code generator used to create the generated Kotlin source file.
 * @param logger KSP logger for reporting build warnings, errors, and informational diagnostics.
 */
internal class WorkerProcessor(
    private val codeGenerator: CodeGenerator,
    private val logger: KSPLogger,
) : SymbolProcessor {
    /**
     * Inspects the compilation symbols for `@RegisterWorker` annotations and emits `GeneratedWorkers.kt`.
     *
     * Processes declarations:
     * 1. Filters all symbols annotated with `io.github.shorelinedev.chronos.RegisterWorker`.
     * 2. Resolves each class's fully qualified name.
     * 3. Checks if a custom factory type other than `Any` was supplied in the annotation argument.
     * 4. Generates `io.github.shorelinedev.chronos.GeneratedWorkers.kt` with the `registerGeneratedWorkers()` extension.
     *
     * @param resolver KSP symbol resolver providing access to compiler symbol tables and annotations.
     * @return Empty list since all discovered symbols are processed in a single pass without deferred symbols.
     */
    override fun process(resolver: Resolver): List<KSAnnotated> {
        val symbols = resolver.getSymbolsWithAnnotation(annotationName = REGISTER_WORKER_FQN)
        val workers = symbols.filterIsInstance<KSClassDeclaration>().toList()

        if (workers.isEmpty()) return emptyList()

        val taskWorkerType =
            resolver.getClassDeclarationByName(
                resolver.getKSNameFromString(TASK_WORKER_FQN),
            )?.asStarProjectedType()

        val statements = mutableListOf<String>()
        for (worker in workers) {
            val qualifiedName = worker.qualifiedName?.asString()
            if (qualifiedName == null) {
                logger.warn(
                    message = "Skipping @RegisterWorker class with no qualified name",
                    symbol = worker,
                )
                continue
            }
            if (worker.classKind != ClassKind.CLASS || Modifier.ABSTRACT in worker.modifiers) {
                logger.error(
                    message = "@RegisterWorker can only be applied to concrete classes: $qualifiedName",
                    symbol = worker,
                )
                continue
            }
            if (Modifier.PRIVATE in worker.modifiers) {
                logger.error(
                    message = "@RegisterWorker class must not be private: $qualifiedName",
                    symbol = worker,
                )
                continue
            }
            if (taskWorkerType != null && !taskWorkerType.isAssignableFrom(worker.asStarProjectedType())) {
                logger.error(
                    message = "@RegisterWorker class $qualifiedName must extend $TASK_WORKER_FQN",
                    symbol = worker,
                )
                continue
            }

            val annotation =
                worker.annotations.firstOrNull {
                    it.shortName.asString() == "RegisterWorker"
                }

            var hasCustomFactory = false
            val factoryArg = annotation?.arguments?.firstOrNull { it.name?.asString() == "factory" }
            val factoryValue = factoryArg?.value
            if (factoryValue is KSType) {
                val typeName = factoryValue.declaration.qualifiedName?.asString()
                if (typeName != null && typeName != "kotlin.Any") {
                    hasCustomFactory = true
                }
            }

            if (hasCustomFactory) {
                logger.info(message = "$qualifiedName uses a custom factory, register manually")
                statements.add("    // $qualifiedName uses a custom factory, register manually\n")
            } else {
                val constructors = worker.getAllFunctions().filter { it.simpleName.asString() == "<init>" }.toList()
                val hasTaskDataCtor =
                    constructors.any { ctor ->
                        ctor.parameters.size == 1 &&
                            ctor.parameters.first().type.resolve().declaration.qualifiedName?.asString() == TASK_DATA_FQN
                    }
                val hasNoArgCtor =
                    constructors.any { ctor ->
                        ctor.parameters.isEmpty() || ctor.parameters.all { it.hasDefault }
                    }
                when {
                    hasTaskDataCtor -> {
                        statements.add("    register(\"$qualifiedName\") { $qualifiedName(it) }\n")
                    }
                    hasNoArgCtor -> {
                        statements.add("    register(\"$qualifiedName\") { $qualifiedName() }\n")
                    }
                    else -> {
                        logger.error(
                            message =
                                "@RegisterWorker class $qualifiedName must declare either a constructor($TASK_DATA_FQN), " +
                                    "a zero-arg constructor, or specify a custom factory.",
                            symbol = worker,
                        )
                    }
                }
            }
        }

        val file =
            codeGenerator.createNewFile(
                dependencies =
                    Dependencies(
                        aggregating = true,
                        sources = workers.mapNotNull { it.containingFile }.toTypedArray(),
                    ),
                packageName = "io.github.shorelinedev.chronos",
                fileName = "GeneratedWorkers",
            )

        file.writer().use { writer ->
            writer.write("package io.github.shorelinedev.chronos\n\n")
            writer.write("import io.github.shorelinedev.chronos.worker.ChronosWorkers\n")
            writer.write("import io.github.shorelinedev.chronos.worker.WorkerRegistry\n\n")
            writer.write("fun WorkerRegistry.registerGeneratedWorkers() {\n")
            statements.forEach { writer.write(it) }
            writer.write("}\n\n")
            writer.write("fun ChronosWorkers.registerGeneratedWorkers() {\n")
            statements.forEach { writer.write(it) }
            writer.write("}\n")
        }

        logger.info(message = "Generated registrations for ${workers.size} worker(s) -> GeneratedWorkers.kt")

        return emptyList()
    }

    private companion object {
        const val REGISTER_WORKER_FQN = "io.github.shorelinedev.chronos.RegisterWorker"
        const val TASK_WORKER_FQN = "io.github.shorelinedev.chronos.worker.TaskWorker"
        const val TASK_DATA_FQN = "io.github.shorelinedev.chronos.task.model.TaskData"
    }
}
