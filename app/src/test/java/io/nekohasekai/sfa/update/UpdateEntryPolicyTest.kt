package io.nekohasekai.sfa.update

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * U-01: the version row answers a click only when an actual update payload is present. The old
 * wiring had an empty click handler, which is exactly [VersionRowClickAction.NONE]; the first test
 * would fail against it (red) and pass once the row dispatches the existing update dialog (green).
 */
class UpdateEntryPolicyTest {
    @Test
    fun aNewVersionBadgeWithPayloadOpensTheUpdateDialog() {
        assertEquals(
            VersionRowClickAction.OPEN_UPDATE_AVAILABLE_DIALOG,
            UpdateEntryPolicy.onVersionRowClick(hasUpdate = true, hasUpdateInfo = true),
        )
    }

    @Test
    fun noUpdateMeansNoDialog() {
        assertEquals(
            VersionRowClickAction.NONE,
            UpdateEntryPolicy.onVersionRowClick(hasUpdate = false, hasUpdateInfo = false),
        )
        assertEquals(
            VersionRowClickAction.NONE,
            UpdateEntryPolicy.onVersionRowClick(hasUpdate = false, hasUpdateInfo = true),
        )
    }

    @Test
    fun aFlagWithoutUpdatePayloadCannotOpenAnEmptyDialog() {
        assertEquals(
            VersionRowClickAction.NONE,
            UpdateEntryPolicy.onVersionRowClick(hasUpdate = true, hasUpdateInfo = false),
        )
    }
}
