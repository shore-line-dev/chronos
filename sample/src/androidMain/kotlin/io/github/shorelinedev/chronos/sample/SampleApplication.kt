package io.github.shorelinedev.chronos.sample

import android.app.Application
import io.github.shorelinedev.chronos.Chronos
import io.github.shorelinedev.chronos.ChronosConfig
import io.github.shorelinedev.chronos.ChronosConfigProvider
import io.github.shorelinedev.chronos.PlatformSupport
import io.github.shorelinedev.chronos.initialize
import kotlin.time.Duration.Companion.days

class SampleApplication :
    Application(),
    ChronosConfigProvider {
    override val chronosConfig: ChronosConfig =
        ChronosConfig(
            maxConcurrentTasks = 4,
            autoPruneFinishedAfter = 7.days,
        )

    override fun onCreate() {
        super.onCreate()
        registerSampleWorkers()
        Chronos.initialize(
            support = PlatformSupport(context = this),
            config = chronosConfig,
        )
    }
}
