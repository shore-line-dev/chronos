package io.github.shorelinedev.chronos.sample

import androidx.compose.ui.window.ComposeUIViewController
import io.github.shorelinedev.chronos.Chronos
import io.github.shorelinedev.chronos.PlatformSupport
import io.github.shorelinedev.chronos.initialize
import io.github.shorelinedev.chronos.instance
import platform.UIKit.UIViewController

fun initChronos() {
    registerSampleWorkers()
    Chronos.initialize(support = PlatformSupport())
}

fun MainViewController(): UIViewController = ComposeUIViewController {
    App(chronos = Chronos.instance)
}
