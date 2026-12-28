package io.nekohasekai.sfa.update

import io.nekohasekai.libbox.getFDroidMirrors

data class FDroidMirror(
    val url: String,
    val name: String,
    val country: String = "",
) {
    companion object {
        val builtin by lazy {
            getFDroidMirrors().map { mirror ->
                FDroidMirror(mirror.url, mirror.name, mirror.country)
            }
        }

        val default by lazy { builtin.first { it.url == "https://f-droid.org/repo" } }

        fun fromCustom(entry: String) = FDroidMirror(entry.substringAfter('|'), entry.substringBefore('|'))
    }
}

internal data class FDroidMirrorResolution(
    val mirror: FDroidMirror,
    val clearStoredUrl: Boolean,
)

internal fun resolveFDroidMirror(
    storedUrl: String?,
    builtin: List<FDroidMirror>,
    customEntries: Iterable<String>,
    defaultMirror: () -> FDroidMirror,
): FDroidMirrorResolution {
    if (storedUrl == null) return FDroidMirrorResolution(defaultMirror(), clearStoredUrl = false)
    builtin.firstOrNull { it.url == storedUrl }?.let {
        return FDroidMirrorResolution(it, clearStoredUrl = false)
    }
    customEntries.asSequence().map(FDroidMirror::fromCustom).firstOrNull { it.url == storedUrl }?.let {
        return FDroidMirrorResolution(it, clearStoredUrl = false)
    }
    return FDroidMirrorResolution(defaultMirror(), clearStoredUrl = true)
}
