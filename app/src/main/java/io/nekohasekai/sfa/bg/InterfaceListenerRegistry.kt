package io.nekohasekai.sfa.bg

/**
 * Which core currently owns the default-interface listener.
 *
 * libbox hands the platform an [io.nekohasekai.libbox.InterfaceUpdateListener] through
 * `PlatformInterface.startDefaultInterfaceMonitor(listener)` and takes it away through
 * `closeDefaultInterfaceMonitor(listener)`. Storing that in ONE mutable field and answering both calls
 * with `setListener(listener)` / `setListener(null)` makes the second call a statement about the
 * *process* rather than about the caller: when a stopping core's teardown runs after a newer core has
 * already registered - headless service handing over to the VPN service, or the reverse - the older
 * core's close clears the newer core's registration. The newer core then never hears another
 * default-interface change and keeps routing to a network that has gone away, which is the "no network
 * but the UI says connected" failure.
 *
 * Nothing new is needed from the native side: `closeDefaultInterfaceMonitor` already *receives the
 * listener object*, and that object's identity is the ownership proof. This registry keys by exactly
 * that identity, so a close can only ever remove the registration it was given.
 *
 * Identity rather than equality, and `===` rather than `==`: the listener is a gomobile-generated
 * interface whose implementations do not override `equals`/`hashCode` today, and relying on that
 * implicitly would be a trap for a future implementation that does.
 *
 * Pure Kotlin and no Android types, so every interleaving is provable on the JVM.
 */
internal class InterfaceListenerRegistry<T : Any> {

    private val listeners = mutableListOf<T>()
    private val lock = Any()

    /** Idempotent for the same listener; registering it twice does not double it. */
    fun add(listener: T) {
        synchronized(lock) {
            if (listeners.none { it === listener }) listeners.add(listener)
        }
    }

    /**
     * Remove [listener], and only [listener].
     *
     * A listener that was never registered, or already removed, is a no-op - so a double close is
     * harmless and cannot take another core's registration with it.
     */
    fun remove(listener: T) {
        synchronized(lock) {
            listeners.removeAll { it === listener }
        }
    }

    fun contains(listener: T): Boolean = synchronized(lock) {
        listeners.any { it === listener }
    }

    val size: Int get() = synchronized(lock) { listeners.size }

    /**
     * The registrations live at this instant.
     *
     * A snapshot, not a live view: publication must not hold the lock while calling into the core, and
     * a listener removed while the snapshot is being delivered is allowed to receive that one last
     * notification - which is what the core does with a close that races an update anyway.
     */
    fun snapshot(): List<T> = synchronized(lock) { listeners.toList() }
}
