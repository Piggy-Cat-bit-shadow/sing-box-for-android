package io.nekohasekai.sfa.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FDroidMirrorSelectionTest {
    private val official = FDroidMirror("https://f-droid.org/repo", "Official")
    private val alternate = FDroidMirror("https://mirror.example/repo", "Alternate", "US")
    private val builtin = listOf(official, alternate)

    @Test
    fun selectedBuiltinMirrorIsResolvedFromItsUrl() {
        val result = resolveFDroidMirror(alternate.url, builtin, emptyList()) { official }

        assertSame(alternate, result.mirror)
        assertFalse(result.clearStoredUrl)
    }

    @Test
    fun selectedCustomMirrorIsResolvedWithItsDisplayName() {
        val result = resolveFDroidMirror(
            "https://custom.example/repo",
            builtin,
            listOf("Custom|https://custom.example/repo"),
            { official },
        )

        assertEquals("Custom", result.mirror.name)
        assertEquals("https://custom.example/repo", result.mirror.url)
        assertFalse(result.clearStoredUrl)
    }

    @Test
    fun removedBuiltinMirrorFallsBackToDefaultAndClearsStaleSetting() {
        val result = resolveFDroidMirror(alternate.url, listOf(official), emptyList()) { official }

        assertSame(official, result.mirror)
        assertTrue(result.clearStoredUrl)
    }

    @Test
    fun removedCustomMirrorFallsBackToDefaultAndClearsStaleSetting() {
        val result = resolveFDroidMirror(
            "https://custom.example/repo",
            builtin,
            listOf("Remaining|https://remaining.example/repo"),
            { official },
        )

        assertSame(official, result.mirror)
        assertTrue(result.clearStoredUrl)
    }

    @Test
    fun absentStoredSelectionUsesDefaultWithoutARemoval() {
        val result = resolveFDroidMirror(null, builtin, emptyList()) { official }

        assertSame(official, result.mirror)
        assertFalse(result.clearStoredUrl)
    }

    @Test
    fun aUrlStillSuppliedAsCustomIsNotTreatedAsRemovedBuiltin() {
        val result = resolveFDroidMirror(
            alternate.url,
            listOf(official),
            listOf("Surviving custom|${alternate.url}"),
            { official },
        )

        assertEquals("Surviving custom", result.mirror.name)
        assertFalse(result.clearStoredUrl)
    }

    @Test
    fun validSelectionDoesNotEvaluateFallbackProvider() {
        var fallbackRequests = 0
        val result = resolveFDroidMirror(alternate.url, builtin, emptyList()) {
            fallbackRequests += 1
            official
        }

        assertSame(alternate, result.mirror)
        assertEquals(0, fallbackRequests)
    }
}
