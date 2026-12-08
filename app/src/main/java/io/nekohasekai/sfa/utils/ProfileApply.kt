package io.nekohasekai.sfa.utils

import android.content.Context
import android.util.Log
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.ktx.unwrap
import java.security.MessageDigest

/**
 * One "update profile" action, reported as what actually happened to the running core.
 *
 * The kernel can answer three separate questions and this client used to ask none of them:
 *
 *  1. did the reload happen, and which revision is the instance serving now (`serviceReloadWithRequest`
 *     answers with `activeRevision` = sha256(config)[:16], the same value this object computes)?
 *  2. did the remote outbound providers refresh (`refreshRemoteProviders` answers per provider)?
 *  3. which of the two was a no-op, a partial success, or a refusal?
 *
 * The distinction that matters to the user is *saved* versus *applied*: downloading a subscription is
 * a file write, and a file write is not a reload. A profile update whose document is byte-identical is
 * still a real update when its providers handed out new nodes, which is the case this class exists to
 * make visible instead of silently doing nothing.
 */
object ProfileApply {
    private const val TAG = "ProfileApply"

    /** The kernel's per-provider refresh budget; the whole batch has its own ceiling. */
    const val DEFAULT_REFRESH_TIMEOUT_MS = 15_000L

    /** What happened to the configuration document itself. */
    sealed class ConfigVerdict {
        data class Applied(val revision: String) : ConfigVerdict()

        data class Unchanged(val revision: String) : ConfigVerdict()

        /** The document is on disk and the service is not running, so nothing was applied. */
        data class SavedOnly(val reason: SavedReason) : ConfigVerdict()

        data class Unconfirmed(val status: String) : ConfigVerdict()

        data class Superseded(val revision: String) : ConfigVerdict()

        data class Mismatch(
            val applied: String,
            val expected: String,
        ) : ConfigVerdict()

        data class Failed(val message: String) : ConfigVerdict()
    }

    enum class SavedReason {
        /** The service is stopped; the profile is what the next start will read. */
        SERVICE_STOPPED,

        /** A different service mode needs a restart, which re-reads the file at start. */
        SERVICE_RESTARTED,
    }

    /** What happened to the remote providers the running instance owns. */
    sealed class ProviderVerdict {
        data class Skipped(val reason: String) : ProviderVerdict()

        data class Unavailable(val message: String) : ProviderVerdict()

        data class Summary(val summary: ProviderRefreshSummary) : ProviderVerdict()
    }

    data class Report(
        val config: ConfigVerdict,
        val providers: ProviderVerdict,
    ) {
        /** True when the action should be presented as a failure. */
        val isError: Boolean
            get() = when (val config = config) {
                is ConfigVerdict.Failed,
                is ConfigVerdict.Unconfirmed,
                is ConfigVerdict.Superseded,
                is ConfigVerdict.Mismatch,
                -> true

                else -> when (val providers = providers) {
                    is ProviderVerdict.Unavailable -> true
                    is ProviderVerdict.Summary ->
                        providers.summary.failed > 0 ||
                            providers.summary.busy > 0 ||
                            providers.summary.unknown > 0 ||
                            providers.summary.cancelledProviders > 0 ||
                            providers.summary.partlyApplied

                    else -> false
                }
            }

        /** True when the check mark on the profile card is earned. */
        val configSettled: Boolean
            get() = when (config) {
                is ConfigVerdict.Applied, is ConfigVerdict.Unchanged -> true
                else -> false
            }
    }

    /** The kernel's revision identity for one configuration document: sha256 hex, first 16 chars. */
    fun revisionOf(content: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(content.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }.take(16)
    }

    /**
     * Applies one profile update to the running core and reports both halves.
     *
     * Runs on an IO dispatcher: every call below is a blocking command-server round trip.
     *
     * The order is deliberate and is the whole point of the operation:
     *
     *  - a reload is only performed when the document changed, because reloading an unchanged
     *    document makes the kernel LiveRefresh its providers, and then the explicit refresh below
     *    would be the second fetch of the same nodes;
     *  - the provider refresh only runs after the instance is known to serve this very revision, so
     *    "providers were refreshed" cannot be true of an instance that is still on the old document.
     */
    suspend fun apply(
        contentChanged: Boolean,
        expectedRevision: String,
        refreshTimeoutMs: Long = DEFAULT_REFRESH_TIMEOUT_MS,
    ): Report {
        var config: ConfigVerdict
        if (contentChanged) {
            config =
                try {
                    classifyReload(ReloadIdentity.reload(), expectedRevision)
                } catch (e: Exception) {
                    ConfigVerdict.Failed(e.message ?: e.toString())
                }
        } else {
            config = ConfigVerdict.Unchanged(expectedRevision)
        }

        val providers = when (config) {
            is ConfigVerdict.Applied, is ConfigVerdict.Unchanged -> refreshProviders(refreshTimeoutMs)
            is ConfigVerdict.Superseded -> ProviderVerdict.Skipped("superseded")
            is ConfigVerdict.Mismatch -> ProviderVerdict.Skipped("mismatch")
            is ConfigVerdict.Unconfirmed -> ProviderVerdict.Skipped("unconfirmed")
            is ConfigVerdict.Failed -> ProviderVerdict.Skipped("failed")
            is ConfigVerdict.SavedOnly -> ProviderVerdict.Skipped("not running")
        }

        return Report(config, providers)
    }

    /** Maps a reload read-back onto the revision this update actually wrote. */
    fun classifyReload(
        readBack: ServiceReloadReadBack,
        expectedRevision: String,
    ): ConfigVerdict {
        if (!readBack.supported || readBack.unconfirmed) {
            return ConfigVerdict.Unconfirmed(readBack.status)
        }
        if (readBack.stale) {
            return ConfigVerdict.Superseded(readBack.activeRevision)
        }
        if (readBack.status == "stopped" || readBack.instanceId.isEmpty()) {
            return ConfigVerdict.Failed("the core stopped instead of applying the profile")
        }
        if (readBack.activeRevision.isEmpty()) {
            return ConfigVerdict.Failed("the core named no active revision")
        }
        if (expectedRevision.isNotEmpty() && readBack.activeRevision != expectedRevision) {
            return ConfigVerdict.Mismatch(readBack.activeRevision, expectedRevision)
        }
        return ConfigVerdict.Applied(readBack.activeRevision)
    }

    /**
     * Asks the running instance to refresh every remote provider, and reads the per-provider answer.
     *
     * An empty tag list means "all providers" to the kernel; the timeout is per provider. The raw
     * answer is parsed rather than trusted, because "the RPC returned" is not "the nodes changed".
     */
    fun refreshProviders(refreshTimeoutMs: Long = DEFAULT_REFRESH_TIMEOUT_MS): ProviderVerdict {
        val raw =
            try {
                CommandTarget.standaloneClient()
                    .refreshRemoteProviders("", refreshTimeoutMs)
                    .unwrap
            } catch (e: Exception) {
                val message = e.message ?: e.toString()
                Log.w(TAG, "refreshRemoteProviders failed: $message")
                return if (looksStopped(message)) {
                    ProviderVerdict.Skipped("not running")
                } else {
                    ProviderVerdict.Unavailable(message)
                }
            }
        Log.d(TAG, "refreshRemoteProviders -> $raw")
        val summary =
            ProviderRefreshSummary.parse(raw)
                ?: return ProviderVerdict.Unavailable("the answer could not be read")
        return ProviderVerdict.Summary(summary)
    }

    private fun looksStopped(message: String): Boolean {
        val normalized = message.lowercase()
        return normalized.contains("not started") ||
            normalized.contains("not running") ||
            normalized.contains("stopped")
    }

    /**
     * Renders a report as the lines the user sees. Two lines at most: the configuration verdict and
     * the provider verdict, because the two are separate facts and one must not overwrite the other.
     */
    fun describe(
        context: Context,
        report: Report,
    ): List<String> {
        val configLine =
            when (val config = report.config) {
                is ConfigVerdict.Applied ->
                    context.getString(R.string.profile_update_applied, config.revision)

                is ConfigVerdict.Unchanged ->
                    context.getString(R.string.profile_update_unchanged)

                is ConfigVerdict.SavedOnly ->
                    when (config.reason) {
                        SavedReason.SERVICE_STOPPED ->
                            context.getString(R.string.profile_update_saved_not_running)

                        SavedReason.SERVICE_RESTARTED ->
                            context.getString(R.string.profile_update_saved_restart)
                    }

                is ConfigVerdict.Unconfirmed ->
                    context.getString(R.string.profile_update_unconfirmed)

                is ConfigVerdict.Superseded ->
                    context.getString(R.string.profile_update_superseded)

                is ConfigVerdict.Mismatch ->
                    context.getString(
                        R.string.profile_update_revision_mismatch,
                        config.applied,
                        config.expected,
                    )

                is ConfigVerdict.Failed ->
                    context.getString(R.string.profile_update_failed, config.message)
            }

        val providerLine =
            when (val providers = report.providers) {
                is ProviderVerdict.Skipped -> null

                is ProviderVerdict.Unavailable ->
                    context.getString(R.string.provider_refresh_unavailable, providers.message)

                is ProviderVerdict.Summary -> describeSummary(context, providers.summary)
            }

        return listOfNotNull(configLine, providerLine)
    }

    private fun describeSummary(
        context: Context,
        summary: ProviderRefreshSummary,
    ): String {
        if (summary.boxChanged) {
            return context.getString(R.string.provider_refresh_box_changed)
        }
        if (summary.cancelled) {
            return context.getString(R.string.provider_refresh_cancelled)
        }
        if (summary.total == 0) {
            return context.getString(R.string.provider_refresh_none)
        }
        val base =
            context.getString(
                R.string.provider_refresh_summary,
                summary.published,
                summary.unchanged,
                summary.failed,
                summary.skipped,
            )
        if (!summary.partlyApplied) {
            return base
        }
        return context.getString(
            R.string.provider_refresh_partial,
            base,
            summary.pending,
            summary.busy + summary.unknown,
        )
    }
}
