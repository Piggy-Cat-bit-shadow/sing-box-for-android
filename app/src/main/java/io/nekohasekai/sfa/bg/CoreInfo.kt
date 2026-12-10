package io.nekohasekai.sfa.bg

import io.nekohasekai.libbox.Libbox

/**
 * The identity of the core that is actually loaded in this process.
 *
 * The two ABI payloads are different builds: their provenance commits and, once the producer pins
 * an explicit version, their version atoms differ. A Gradle BuildConfig is per variant and cannot
 * answer "which ABI is running", so the version page and the crash report read the loaded Libbox.
 * The BuildConfig fields remain only as a source for older local builds.
 */
object CoreInfo {
    val version: String
        get() = runCatching { Libbox.version() }.getOrDefault("unknown")

    val commit: String
        get() = runCatching { Libbox.coreCommit().value }.getOrNull().orEmpty()

    val commitShort: String
        get() = commit.take(12)

    val abi: String
        get() = runCatching { Libbox.coreABI().value }.getOrNull().orEmpty()

    val abiDisplay: String
        get() = when (abi) {
            "arm64" -> "arm64-v8a"
            "amd64" -> "x86_64"
            else -> abi.ifEmpty { "unknown" }
        }
}
