package io.github.shorelinedev.chronos.engine

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.PowerManager
import io.github.shorelinedev.chronos.storage.ChronosDatabase
import io.github.shorelinedev.chronos.worker.StopReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.time.Clock

/**
 * Android background daemon managing startup recovery, reactive due-time loops, and constraint wakeups.
 */
internal actual class Daemon actual constructor(
    private val coroutineScope: CoroutineScope,
    private val coordinator: TaskCoordinator,
    private val db: ChronosDatabase,
    private val clock: Clock,
    private val wakeChannel: Channel<Unit>,
) {
    private var appContext: Context? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var constraintReceiver: BroadcastReceiver? = null
    private var onError: (Throwable) -> Unit = {}
    private val dueTimeLoop =
        DueTimeLoop(
            db = db,
            coordinator = coordinator,
            clock = clock,
            onError = { error -> onError(error) },
            wakeChannel = wakeChannel,
        )

    constructor(
        coroutineScope: CoroutineScope,
        coordinator: TaskCoordinator,
        db: ChronosDatabase,
        context: Context,
        clock: Clock = Clock.System,
        onError: (Throwable) -> Unit = {},
        wakeChannel: Channel<Unit> = Channel(capacity = Channel.CONFLATED),
    ) : this(
        coroutineScope = coroutineScope,
        coordinator = coordinator,
        db = db,
        clock = clock,
        wakeChannel = wakeChannel,
    ) {
        this.appContext = context.applicationContext
        this.onError = onError
    }

    actual fun start() {
        coroutineScope.launch {
            coordinator.performStartupRecovery()
        }
        dueTimeLoop.start(coroutineScope = coroutineScope)
        registerNetworkWake()
        registerConstraintReceiver()
    }

    actual fun stop() {
        unregisterConstraintReceiver()
        unregisterNetworkWake()
        dueTimeLoop.stop()
    }

    actual fun triggerWake() {
        dueTimeLoop.triggerWake()
    }

    actual suspend fun stopTask(
        taskId: String,
        reason: StopReason,
    ) {
        coordinator.stopTask(taskId = taskId, reason = reason)
    }

    @SuppressLint("MissingPermission")
    private fun registerNetworkWake() {
        val ctx = appContext ?: return
        val cm =
            ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val callback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    dueTimeLoop.triggerWake()
                }
            }
        runCatching {
            cm.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        }
    }

    private fun unregisterNetworkWake() {
        val ctx = appContext ?: return
        val callback = networkCallback ?: return
        networkCallback = null
        val cm =
            ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching { cm.unregisterNetworkCallback(callback) }
    }

    private fun registerConstraintReceiver() {
        val ctx = appContext ?: return
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_BATTERY_OKAY)
                addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            }
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context?,
                    intent: Intent?,
                ) {
                    dueTimeLoop.triggerWake()
                }
            }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                ctx.registerReceiver(receiver, filter)
            }
            constraintReceiver = receiver
        }
    }

    private fun unregisterConstraintReceiver() {
        val ctx = appContext ?: return
        val receiver = constraintReceiver ?: return
        constraintReceiver = null
        runCatching { ctx.unregisterReceiver(receiver) }
    }
}
