package io.nekohasekai.sfa.bg

import android.net.Network
import android.os.Build
import io.nekohasekai.libbox.InterfaceUpdateListenerRef
import io.nekohasekai.sfa.Application
import java.net.NetworkInterface

/**
 * Publishes "the default interface is X" to whichever cores are listening.
 *
 * Two properties are load-bearing, and both were missing before this shape:
 *
 *  * **Ownership.** Registrations are keyed by the listener object's identity
 *    ([InterfaceListenerRegistry]), so a stopping core's `closeDefaultInterfaceMonitor` removes only
 *    its own registration. A single field made the close a statement about the process, and an older
 *    core's teardown could clear a newer core's registration.
 *  * **Freshness.** Every event opens an attempt ([InterfaceResolutionEpoch]) and a resolving loop
 *    publishes only if it still owns the newest one. The loop retries with a pause because
 *    `getLinkProperties` returns null while an interface is coming up; without the epoch a loop
 *    started on network A could finish after the device moved to network B and announce A.
 *
 * The loop stays blocking on purpose: it is called from the connectivity callback's dispatcher, and
 * making it suspend would change who awaits the answer. The epoch is what makes waiting safe.
 */
object DefaultNetworkMonitor {

    var defaultNetwork: Network? = null
    private val listeners = InterfaceListenerRegistry<InterfaceUpdateListenerRef>()
    private val leaseLock = Any()
    private val leases = mutableListOf<CloseableLease<InterfaceUpdateListenerRef>>()
    private val resolutionEpoch = InterfaceResolutionEpoch()

    /** How many 100 ms pauses a resolution may wait for an interface that is still coming up. */
    private const val RESOLUTION_ATTEMPTS = 10

    suspend fun start() {
        DefaultNetworkListener.start(this) {
            defaultNetwork = it
            checkDefaultInterfaceUpdate(it)
        }
        defaultNetwork = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Application.connectivity.activeNetwork
        } else {
            DefaultNetworkListener.get()
        }
    }

    suspend fun stop() {
        DefaultNetworkListener.stop(this)
    }

    suspend fun require(): Network {
        val network = defaultNetwork
        if (network != null) {
            return network
        }
        return DefaultNetworkListener.get()
    }

    /**
     * Register [listener] and tell it the current answer.
     *
     * The epoch is opened here too: the registration itself changes who may publish next, so an
     * in-flight resolution from before this call must not be the one that answers the new listener.
     */
    fun startListener(listener: InterfaceUpdateListenerRef) {
        synchronized(leaseLock) {
            if (leases.none { it.value === listener }) {
                leases.add(CloseableLease(listener))
            }
        }
        listeners.add(listener)
        checkDefaultInterfaceUpdate(defaultNetwork)
    }

    /**
     * Remove [listener], and only [listener] - see [InterfaceListenerRegistry].
     *
     * The epoch is opened without publishing: the answer did not change, but an in-flight resolution
     * for the departing listener must stop being a winner, or it would publish to a listener that is
     * gone. No event is sent to the remaining listeners because nothing about the network changed.
     */
    fun stopListener(listener: InterfaceUpdateListenerRef) {
        val lease = synchronized(leaseLock) {
            leases.firstOrNull { it.value === listener }?.also { leases.remove(it) }
        }
        listeners.remove(listener)
        resolutionEpoch.beginAttempt()
        if (lease != null) {
            lease.close()
        } else {
            runCatching { listener.close() }
        }
    }

    private fun checkDefaultInterfaceUpdate(newNetwork: Network?) {
        val attempt = resolutionEpoch.beginAttempt()
        if (newNetwork != null) {
            for (attemptIndex in 0 until RESOLUTION_ATTEMPTS) {
                if (!resolutionEpoch.isWinner(attempt)) {
                    // A newer event owns the answer; this loop's result describes a network the device
                    // has left. Drop it silently rather than overwrite the newer one.
                    return
                }
                val linkProperties = Application.connectivity.getLinkProperties(newNetwork)
                if (linkProperties == null) {
                    Thread.sleep(100)
                    continue
                }
                // `interfaceName` is nullable on the platform type; a link with no name yet is the
                // same state as `getLinkProperties` returning null, so it takes the same retry.
                val interfaceName = linkProperties.interfaceName ?: run {
                    Thread.sleep(100)
                    continue
                }
                val interfaceIndex: Int = try {
                    NetworkInterface.getByName(interfaceName).index
                } catch (e: Exception) {
                    Thread.sleep(100)
                    continue
                }
                if (!resolutionEpoch.isWinner(attempt)) return
                publish(interfaceName, interfaceIndex)
                return
            }
            // Every attempt lost the interface before it was resolvable. Nothing is published: the
            // previous answer (or the "no network" one) stays, which is the truthful state.
            return
        }
        if (!resolutionEpoch.isWinner(attempt)) return
        publish("", -1)
    }

    private fun publish(interfaceName: String, interfaceIndex: Int) {
        val snapshot = synchronized(leaseLock) { leases.toList() }
        for (lease in snapshot) {
            lease.use { listener ->
                listener.updateDefaultInterface(interfaceName, interfaceIndex, false, false)
            }
        }
    }
}
