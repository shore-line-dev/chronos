package io.github.shorelinedev.chronos.sample

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import io.github.shorelinedev.chronos.Chronos
import io.github.shorelinedev.chronos.instance

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            App(chronos = Chronos.instance)
        }
    }
}
