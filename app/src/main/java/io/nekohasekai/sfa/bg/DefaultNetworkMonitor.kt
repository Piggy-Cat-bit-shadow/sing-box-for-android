package io.nekohasekai.sfa.bg

import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import io.nekohasekai.libbox.InterfaceUpdateListenerRef
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.vendor.DefaultNetworkVpnPolicy
import java.net.NetworkInterface

/**
 * Publishes "the default interface is X" to whichever cores are listening.
 *
 * Two properties are load-bearing, and both were missing before this shape:
 *
 *  * **Ownership.** Registrations are keyed by the core-provided stable registration identity
 *    ([InterfaceListenerRegistry]), not by the FFI wrapper object. A stopping core's
 *    `closeDefaultInterfaceMonitor` removes only its own registration even though sing-ffi creates a
 *    fresh wrapper for each Go-to-host crossing.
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
    private val resolutionEpoch = InterfaceResolutionEpoch()

    /** How many 100 ms pauses a resolution may wait for an interface that is still coming up. */
    private const val RESOLUTION_ATTEMPTS = 10

    suspend fun start() {
        defaultNetwork = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Application.connectivity.activeNetwork?.takeUnless(::isVPN)
        } else {
            null
        }
        DefaultNetworkListener.start(this) {
            defaultNetwork = it
            checkDefaultInterfaceUpdate(it)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            defaultNetwork = DefaultNetworkListener.get()
        }
    }

    private fun isVPN(network: Network): Boolean {
        val capabilities = Application.connectivity.getNetworkCapabilities(network)
        return DefaultNetworkVpnPolicy.isVpn(
            hasNetworkCapabilities = capabilities != null,
            hasVpnTransport = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true,
        )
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
     * The identity comes from the core's registration object, so the matching close call can be
     * routed back to this entry even though it carries a different FFI wrapper. The epoch is opened
     * here too: the registration itself changes who may publish next, so an in-flight resolution
     * from before this call must not be the one that answers the new listener.
     */
    fun startListener(listener: InterfaceUpdateListenerRef) {
        val id = listener.identity()
        if (!listeners.register(id, listener)) {
            return
        }
        checkDefaultInterfaceUpdate(defaultNetwork)
    }

    /**
     * Remove the registration identified by [listener]'s stable registration identity, and only that
     * registration - see [InterfaceListenerRegistry]. The wrapper passed to this call is temporary
     * (the FFI creates a fresh wrapper on every crossing), so it is released independently of the
     * wrapper stored at start.
     *
     * The epoch is opened without publishing: the answer did not change, but an in-flight resolution
     * for the departing listener must stop being a winner, or it would publish to a listener that is
     * gone. No event is sent to the remaining listeners because nothing about the network changed.
     * Both the registered wrapper and this call's temporary wrapper are released by the registry.
     */
    fun stopListener(listener: InterfaceUpdateListenerRef) {
        val id = listener.identity()
        resolutionEpoch.beginAttempt()
        listeners.unregister(id, listener)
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
        listeners.publish { listener ->
            listener.updateDefaultInterface(interfaceName, interfaceIndex, false, false)
        }
    }
}
