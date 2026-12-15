package io.nekohasekai.sfa.bg

import io.nekohasekai.libbox.coreABI as libboxCoreABI
import io.nekohasekai.libbox.coreCommit as libboxCoreCommit
import io.nekohasekai.libbox.version as libboxVersion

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
        get() = runCatching { libboxVersion() }.getOrDefault("unknown")

    val commit: String
        get() = runCatching { libboxCoreCommit() }.getOrNull().orEmpty()

    val commitShort: String
        get() = commit.take(12)

    val abi: String
        get() = runCatching { libboxCoreABI() }.getOrNull().orEmpty()

    val abiDisplay: String
        get() = when (abi) {
            "arm64" -> "arm64-v8a"
            "amd64" -> "x86_64"
            else -> abi.ifEmpty { "unknown" }
        }
}
