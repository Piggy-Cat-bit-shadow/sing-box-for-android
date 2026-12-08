package io.nekohasekai.sfa.utils

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNames

/**
 * One remote outbound provider's answer to a refresh request.
 *
 * The kernel reports a terminal status per provider, not a boolean: `published` (new nodes were
 * applied), `unchanged` (the document is byte-identical to the running one), `failed`, `skipped`,
 * `busy` and `cancelled`. [pendingTags] and [restartRequired] are the difference between "the
 * refresh ran" and "the refresh is visible to the groups" - a provider can be published into an
 * instance that still needs a restart before the strategy groups rebuilt around it.
 *
 * The wire names are snake_case because the kernel serializes protobuf. Both spellings are accepted
 * because the in-process `CommandServer.refreshProviders` path has historically serialized the Go
 * struct (camelCase) while the `CommandClient` path serializes the proto; asking only for one
 * spelling would silently parse every field as absent on one of them.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ProviderRefreshResult(
    val tag: String = "",
    val status: String = "",
    val reason: String = "",
    @SerialName("pending_tags")
    @JsonNames("pendingTags")
    val pendingTags: List<String> = emptyList(),
    @SerialName("restart_required")
    @JsonNames("restartRequired")
    val restartRequired: Boolean = false,
    @SerialName("requested_revision")
    @JsonNames("requestedRevision")
    val requestedRevision: Long = 0L,
    @SerialName("applied_revision")
    @JsonNames("appliedRevision")
    val appliedRevision: Long = 0L,
)

/** The batch answer of one `refreshRemoteProviders` call. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ProviderRefreshSummary(
    /**
     * False when the answering core does not implement provider refresh at all. The kernel emits a
     * capability document in that case (`{"supported":false,"reason":...}`) precisely so an old core
     * is not mistaken for one with zero providers - the default is true so a real report, which does
     * not carry the field, keeps decoding as a report.
     */
    val supported: Boolean = true,
    val reason: String = "",
    val results: List<ProviderRefreshResult> = emptyList(),
    val cancelled: Boolean = false,
    @SerialName("box_changed")
    @JsonNames("boxChanged")
    val boxChanged: Boolean = false,
) {
    val published: Int get() = count("published")

    val unchanged: Int get() = count("unchanged")

    val failed: Int get() = count("failed")

    val cancelledProviders: Int get() = count("cancelled")

    val skipped: Int get() = count("skipped")

    val busy: Int get() = count("busy")

    /** A status this client does not know. Counted, never treated as success. */
    val unknown: Int
        get() = results.count {
            it.status !in KNOWN_STATUSES
        }

    val pending: Int get() = results.count { it.pendingTags.isNotEmpty() || it.restartRequired }

    val total: Int get() = results.size

    /**
     * True when the batch needs a restart or left something unresolved. The refresh is not failed,
     * but the groups may not show what the provider published yet, so the caller must not report a
     * plain success.
     */
    val partlyApplied: Boolean
        get() = pending > 0 || boxChanged || cancelled

    private fun count(status: String): Int = results.count { it.status == status }

    companion object {
        val KNOWN_STATUSES =
            setOf("published", "unchanged", "failed", "skipped", "busy", "cancelled")

        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        /**
         * Parses a batch answer, or returns null when the core answered nothing this client can
         * read. A null answer is deliberately not "no providers": a core that predates the RPC and
         * a core with zero providers must not be displayed as the same thing.
         */
        fun parse(raw: String?): ProviderRefreshSummary? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                // A document that is neither a capability answer nor a batch report is not "a report
                // with zero providers": an empty JSON object would otherwise decode into a summary
                // whose every field is a default, and the UI would claim no providers are configured.
                val element = json.parseToJsonElement(raw)
                val obj = element as? kotlinx.serialization.json.JsonObject ?: return null
                if (!obj.containsKey("supported") && !obj.containsKey("results")) return null
                json.decodeFromJsonElement(ProviderRefreshSummary.serializer(), element)
            }.getOrNull()
        }
    }
}
