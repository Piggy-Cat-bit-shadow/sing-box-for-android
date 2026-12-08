package io.nekohasekai.sfa.utils

import android.content.Context
import android.util.Log
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.ktx.unwrap
import java.security.MessageDigest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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

    /** One apply at a time: two buttons, or a button and the scheduled worker, must not interleave. */
    private val applyMutex = Mutex()

    /** What happened to the configuration document itself. */
    sealed class ConfigVerdict {
        data class Applied(
            val revision: String,
            /** The caller's expectation was an older instance; the reload still happened. */
            val expectationWasStale: Boolean = false,
        ) : ConfigVerdict()

        data class Unchanged(val revision: String) : ConfigVerdict()

        /** The document is on disk and the running core was not asked to apply it. */
        data class SavedOnly(val reason: SavedReason) : ConfigVerdict()

        data class Unconfirmed(val reason: String) : ConfigVerdict()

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

        /** Remote control is active: the local core is not the instance being controlled. */
        REMOTE_CONTROL,
    }

    /** What happened to the remote providers the running instance owns. */
    sealed class ProviderVerdict {
        data class Skipped(val reason: String) : ProviderVerdict()

        /**
         * The core does not implement provider refresh. A capability answer, not a broken provider:
         * it must not turn a successful profile update into a failure on an older AAR.
         */
        data class Unsupported(val message: String) : ProviderVerdict()

        data class Unavailable(val message: String) : ProviderVerdict()

        data class Summary(val summary: ProviderRefreshSummary) : ProviderVerdict()
    }

    data class Report(
        val config: ConfigVerdict,
        val providers: ProviderVerdict,
    ) {
        /**
         * True when the action should be presented as a failure.
         *
         * `busy` is deliberately NOT a failure: the kernel documents a refresh that races the
         * provider's own timer as "not an error", and an old core that answers "unsupported" is a
         * capability answer, not a broken provider. A provider that *failed* is a failure.
         */
        val isError: Boolean
            get() = when (val config = config) {
                is ConfigVerdict.Failed,
                is ConfigVerdict.Unconfirmed,
                is ConfigVerdict.Mismatch,
                -> true

                else -> when (val providers = providers) {
                    is ProviderVerdict.Unsupported -> false
                    is ProviderVerdict.Unavailable -> true
                    is ProviderVerdict.Summary ->
                        providers.summary.failed > 0 ||
                            providers.summary.cancelledProviders > 0 ||
                            providers.summary.partlyApplied

                    else -> false
                }
            }

        /**
         * True when the check mark on the profile card is earned.
         *
         * Only a CONFIRMED apply earns it. "The document did not change" is not a confirmation of
         * anything: this client cannot ask the core which revision it is serving, so an unchanged
         * document whose earlier apply was interrupted would otherwise show a check mark for a
         * configuration the core never loaded.
         */
        val configSettled: Boolean
            get() = config is ConfigVerdict.Applied
    }

    /** The kernel's revision identity for one configuration document: sha256 hex, first 16 chars. */
    fun revisionOf(content: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(content.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }.take(16)
    }

    /**
     * Applies one profile update to the running core and reports both halves.
     *
     * Runs on an IO dispatcher: every call below is a blocking command-server round trip. Calls are
     * serialized, because two concurrent applies would each write the file and then ask for a
     * revision the other one already moved past.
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
    ): Report =
        applyMutex.withLock {
            if (CommandTarget.isRemote) {
                // A local profile is not the document the remote box serves. Applying it here would
                // reload somebody else's instance with our file; the local file is simply saved.
                return@withLock Report(
                    ConfigVerdict.SavedOnly(SavedReason.REMOTE_CONTROL),
                    ProviderVerdict.Skipped("remote control"),
                )
            }

            val config: ConfigVerdict =
                if (!contentChanged) {
                    ConfigVerdict.Unchanged(expectedRevision)
                } else {
                    reload(expectedRevision)
                }

            val providers =
                when (config) {
                    is ConfigVerdict.Applied, is ConfigVerdict.Unchanged -> refreshProviders(refreshTimeoutMs)
                    is ConfigVerdict.Mismatch -> ProviderVerdict.Skipped("mismatch")
                    is ConfigVerdict.Unconfirmed -> ProviderVerdict.Skipped("unconfirmed")
                    is ConfigVerdict.Failed -> ProviderVerdict.Skipped("failed")
                    is ConfigVerdict.SavedOnly -> ProviderVerdict.Skipped("not applied")
                }

            Report(config, providers)
        }

    private fun reload(expectedRevision: String): ConfigVerdict {
        val readBack =
            try {
                ReloadIdentity.reload()
            } catch (e: Exception) {
                val message = e.message ?: e.toString()
                // "The core is not running" is a save, not a failure: the file the next start reads
                // is the one just written.
                return if (looksStopped(message)) {
                    ConfigVerdict.SavedOnly(SavedReason.SERVICE_STOPPED)
                } else {
                    ConfigVerdict.Failed(message)
                }
            }
        return classifyReload(readBack, expectedRevision)
    }

    /**
     * Maps a reload read-back onto the revision this update actually wrote.
     *
     * `stale` is NOT a verdict. The kernel sets it when the instance the caller expected to find had
     * already been replaced - and it says explicitly that "the reload is still performed". Treating
     * it as "somebody else superseded this attempt" would skip the provider refresh and refuse the
     * check mark for a configuration the core did apply, which is the state every service restart
     * leaves behind: the client only refreshes its remembered instance id after a successful reload,
     * so the first reload after a restart always looks stale.
     */
    fun classifyReload(
        readBack: ServiceReloadReadBack,
        expectedRevision: String,
    ): ConfigVerdict {
        if (!readBack.supported || readBack.unconfirmed) {
            return ConfigVerdict.Unconfirmed(readBack.status.ifEmpty { "unsupported" })
        }
        if (readBack.status == "stopped" || readBack.instanceId.isEmpty()) {
            return ConfigVerdict.Failed("the core stopped instead of applying the profile")
        }
        if (readBack.activeRevision.isEmpty()) {
            return ConfigVerdict.Failed("the core named no active revision")
        }
        if (expectedRevision.isEmpty()) {
            // Without the revision this update wrote there is nothing to compare the answer against,
            // and "Applied" would claim a confirmation nobody performed.
            return ConfigVerdict.Unconfirmed("the written revision could not be read")
        }
        if (readBack.activeRevision != expectedRevision) {
            return ConfigVerdict.Mismatch(readBack.activeRevision, expectedRevision)
        }
        return ConfigVerdict.Applied(readBack.activeRevision, readBack.stale)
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
        if (!summary.supported) {
            // A core that predates the RPC answers a capability document, not a refresh report. It
            // must not be shown as "no remote providers were configured", and it is not a failure
            // either: the profile update itself succeeded.
            return ProviderVerdict.Unsupported(
                summary.reason.ifEmpty { "this core cannot report provider refreshes" },
            )
        }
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
                is ConfigVerdict.Applied -> {
                    val applied = context.getString(R.string.profile_update_applied, config.revision)
                    if (config.expectationWasStale) {
                        context.getString(R.string.profile_update_applied_stale_expectation, applied)
                    } else {
                        applied
                    }
                }

                is ConfigVerdict.Unchanged ->
                    context.getString(R.string.profile_update_unchanged)

                is ConfigVerdict.SavedOnly ->
                    when (config.reason) {
                        SavedReason.SERVICE_STOPPED ->
                            context.getString(R.string.profile_update_saved_not_running)

                        SavedReason.SERVICE_RESTARTED ->
                            context.getString(R.string.profile_update_saved_restart)

                        SavedReason.REMOTE_CONTROL ->
                            context.getString(R.string.profile_update_saved_remote_control)
                    }

                is ConfigVerdict.Unconfirmed ->
                    context.getString(R.string.profile_update_unconfirmed)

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

                is ProviderVerdict.Unsupported ->
                    context.getString(R.string.provider_refresh_unsupported, providers.message)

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
        val unresolved = summary.busy + summary.unknown
        if (!summary.partlyApplied && unresolved == 0) {
            return base
        }
        return context.getString(
            R.string.provider_refresh_partial,
            base,
            summary.pending,
            unresolved,
        )
    }
}
