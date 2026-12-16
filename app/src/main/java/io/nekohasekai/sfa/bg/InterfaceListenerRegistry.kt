package io.nekohasekai.sfa.bg

/**
 * Which core currently owns an interface-update listener registration.
 *
 * sing-ffi creates a fresh Kotlin wrapper for every Go-to-host crossing, so wrapper identity is
 * not stable across `startDefaultInterfaceMonitor(listener)` and the matching
 * `closeDefaultInterfaceMonitor(listener)`. The core now carries a stable registration identity:
 * both wrappers answer [io.nekohasekai.libbox.InterfaceUpdateListenerRef.identity] with the same
 * value, and that value is what this registry keys by.
 *
 * Ownership is separate from lookup:
 *  - the wrapper stored at registration is released exactly once when the registration is removed
 *    (or the duplicate registration is refused);
 *  - the temporary wrapper carried by a close call is released exactly once by that call, whether or
 *    not an ID was found;
 *  - publication takes a lease snapshot, so an unregister racing a notification waits for the
 *    in-flight use to finish before releasing the stored wrapper.
 *
 * Pure Kotlin and no Android types, so every interleaving is provable on the JVM.
 */
internal class InterfaceListenerRegistry<T : AutoCloseable> {

    private class Registration<T : AutoCloseable>(
        val id: Long,
        val listener: T,
        val lease: CloseableLease<T>,
    )

    private val registrations = mutableListOf<Registration<T>>()
    private val lock = Any()

    /**
     * Register [listener] under [id]. A duplicate ID is refused and its temporary wrapper is
     * released immediately; a valid registration keeps the wrapper until unregister or close.
     */
    fun register(id: Long, listener: T): Boolean {
        val duplicateListener = synchronized(lock) {
            val existing = registrations.firstOrNull { it.id == id }
            if (existing != null) {
                existing.listener
            } else {
                registrations.add(Registration(id, listener, CloseableLease(listener)))
                null
            }
        }
        if (duplicateListener != null) {
            // A fresh wrapper for an already-registered ID owns its own reference and must be
            // released; the same object is the entry's stored wrapper and must not be closed here.
            if (duplicateListener !== listener) {
                closeQuietly(listener)
            }
            return false
        }
        return true
    }

    /**
     * Atomically remove the registration for [id].
     *
     * Both the stored wrapper (through its lease) and the temporary close wrapper are released,
     * each once. An unknown or already-removed ID still releases only the temporary wrapper and
     * never touches another core's registration.
     */
    fun unregister(id: Long, temporaryListener: T): Boolean {
        val registration = synchronized(lock) {
            val index = registrations.indexOfFirst { it.id == id }
            if (index < 0) {
                null
            } else {
                registrations.removeAt(index)
            }
        }
        if (registration == null) {
            closeQuietly(temporaryListener)
            return false
        }
        if (registration.listener !== temporaryListener) {
            closeQuietly(temporaryListener)
        }
        closeQuietly(registration.lease)
        return true
    }

    fun contains(id: Long): Boolean = synchronized(lock) {
        registrations.any { it.id == id }
    }

    val size: Int get() = synchronized(lock) { registrations.size }

    /**
     * Deliver [block] to a snapshot of all live registrations.
     *
     * The registry lock is not held while calling into a core. Each call runs under its lease;
     * a concurrent unregister marks the lease closed and waits for this in-flight use before the
     * stored wrapper is released. A notification that starts after the unregister therefore never
     * reaches the removed listener.
     */
    fun publish(block: (T) -> Unit) {
        val snapshot = synchronized(lock) { registrations.map { it.lease } }
        for (lease in snapshot) {
            lease.use(block)
        }
    }

    private fun closeQuietly(lease: CloseableLease<T>) {
        runCatching { lease.close() }
    }

    private fun closeQuietly(listener: T) {
        runCatching { listener.close() }
    }
}
