package io.nekohasekai.sfa.compose

/**
 * A pending route may only be navigated after NavHost has published a back-stack entry.
 *
 * Keep this decision pure so the startup ordering contract can be tested on the host JVM.
 * A route that arrives before the entry is ready is retained, not consumed or navigated early.
 */
internal fun shouldNavigatePendingRoute(
    pendingRoute: String?,
    hasBackStackEntry: Boolean,
): Boolean = pendingRoute != null && hasBackStackEntry
