package io.github.shorelinedev.chronos

import io.github.shorelinedev.chronos.port.NetworkChecker
import platform.Network.nw_path_get_status
import platform.Network.nw_path_is_expensive
import platform.Network.nw_path_monitor_cancel
import platform.Network.nw_path_monitor_create
import platform.Network.nw_path_monitor_set_queue
import platform.Network.nw_path_monitor_set_update_handler
import platform.Network.nw_path_monitor_start
import platform.Network.nw_path_status_satisfied
import platform.darwin.dispatch_get_main_queue
import kotlin.concurrent.Volatile

/**
 * Apple/iOS [NetworkChecker] backed by `nw_path_monitor`.
 */
internal class IosNetworkChecker(
    private val onConnectivityChanged: (() -> Unit)? = null,
) : NetworkChecker {
    @Volatile
    private var connected = false

    @Volatile
    private var expensive = false

    @Volatile
    private var hasReceivedUpdate = false

    private val monitor = nw_path_monitor_create()

    init {
        nw_path_monitor_set_queue(monitor, dispatch_get_main_queue())
        nw_path_monitor_set_update_handler(monitor) { path ->
            val wasConnected = connected
            val wasExpensive = expensive
            val newConnected = nw_path_get_status(path) == nw_path_status_satisfied
            val newExpensive = nw_path_is_expensive(path)
            connected = newConnected
            expensive = newExpensive
            hasReceivedUpdate = true
            if (newConnected && (!wasConnected || (wasExpensive && !newExpensive))) {
                onConnectivityChanged?.invoke()
            }
        }
        nw_path_monitor_start(monitor)
    }

    override fun isConnected(): Boolean = if (hasReceivedUpdate) connected else false

    override fun isUnmetered(): Boolean = if (hasReceivedUpdate) connected && !expensive else false

    fun stop() {
        nw_path_monitor_cancel(monitor)
    }
}
