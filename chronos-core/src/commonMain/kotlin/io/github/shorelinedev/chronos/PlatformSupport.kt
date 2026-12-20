package io.github.shorelinedev.chronos

/**
 * Platform-specific environment bindings required to construct and initialize Chronos.
 *
 * Encapsulates target-specific context and system services:
 * - **Android:** Wraps an Android [android.content.Context] (e.g. `ApplicationContext`), used for SQLite database
 *   creation, `JobScheduler` wake scheduling, and system service monitoring.
 * - **iOS/Apple:** Parameterless constructor initializing Apple Foundation and `BGTaskScheduler` infrastructure.
 *
 * @see Chronos.Companion.initialize
 */
public expect class PlatformSupport
