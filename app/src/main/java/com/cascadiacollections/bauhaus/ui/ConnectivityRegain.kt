package com.cascadiacollections.bauhaus.ui

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

/**
 * Calls [onRegained] when the device's default network becomes usable again
 * (validated) after it was not, while the lifecycle it observes is started.
 *
 * Only a change counts. Registering a default-network callback reports the
 * current network at once, and a device that was online all along has nothing
 * to retry for, so that first report only records the state. A device that goes
 * offline and comes back while the app is in the background is the
 * [BauhausViewModel.retryOnReturn] case instead: the callback is unregistered
 * from stop to start.
 *
 * It asks nothing of the service itself. [onRegained] is expected to be a cheap
 * check that retries only a load that failed.
 */
class ConnectivityRegain(private val connectivityManager: ConnectivityManager?, private val onRegained: () -> Unit) :
    DefaultLifecycleObserver {

    private val tracker = ValidatedTransitions(onRegained)
    private var callback: ConnectivityManager.NetworkCallback? = null

    override fun onStart(owner: LifecycleOwner) {
        val manager = connectivityManager ?: return
        val active = manager.activeNetwork?.let(manager::getNetworkCapabilities)
        tracker.reset(online = active?.isValidated() == true)
        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                tracker.onReport(capabilities.isValidated())
            }

            override fun onLost(network: Network) {
                tracker.onReport(validated = false)
            }
        }
        // Delivered on the main thread, where the ViewModel's state is read.
        runCatching { manager.registerDefaultNetworkCallback(networkCallback, Handler(Looper.getMainLooper())) }
            .onSuccess { callback = networkCallback }
    }

    override fun onStop(owner: LifecycleOwner) {
        val _ = callback?.let { registered ->
            runCatching {
                connectivityManager?.unregisterNetworkCallback(registered)
            }
        }
        callback = null
    }

    private fun NetworkCapabilities.isValidated() = hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}

/**
 * The offline-to-online edge of a stream of "is the default network validated"
 * reports. Separate from [ConnectivityRegain] so the edge logic is testable
 * without a ConnectivityManager.
 */
internal class ValidatedTransitions(private val onRegained: () -> Unit) {
    private var online = true

    /** Starts over from a known state, without firing. */
    fun reset(online: Boolean) {
        this.online = online
    }

    fun onReport(validated: Boolean) {
        val wasOnline = online
        online = validated
        if (validated && !wasOnline) onRegained()
    }
}
