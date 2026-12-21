package io.nekohasekai.sfa.update

/** What a tap on the version row of the app settings screen does. */
enum class VersionRowClickAction {
    NONE,
    OPEN_UPDATE_AVAILABLE_DIALOG,
}

/**
 * Pure decision for the app-version row.
 *
 * The row is the same `ListItem` whether or not an update exists: the "New" badge there used to be
 * decorative because the combinedClickable click handler was empty. Keeping the answer here means
 * the wiring in Compose only has to dispatch what this returns, and the negative controls (no
 * update configured, or the badge flag without a payload) are pinned by a plain JVM test.
 */
object UpdateEntryPolicy {
    fun onVersionRowClick(hasUpdate: Boolean, hasUpdateInfo: Boolean): VersionRowClickAction {
        return if (hasUpdate && hasUpdateInfo) {
            VersionRowClickAction.OPEN_UPDATE_AVAILABLE_DIALOG
        } else {
            // Nothing to offer (or the flag is set without a payload): keep the row inert rather
            // than opening an empty dialog. Long-press is wired separately and always available.
            VersionRowClickAction.NONE
        }
    }
}
