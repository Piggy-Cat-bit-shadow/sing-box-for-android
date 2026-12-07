package io.nekohasekai.sfa.compose.model

/**
 * One COMPLETE url-test outcome, exactly as the kernel reports it.
 *
 * The delay and [completedAt] belong to the SAME probe and are only ever copied out of one snapshot
 * entry. Keeping the two together is what makes "tested and failed" distinguishable from "never
 * tested" without a `-1` sentinel or a magic threshold. The kernel reuses the existing
 * `urlTestDelay` / `urlTestTime` wire fields:
 *
 *  - `delay > 0`, valid time: the last probe succeeded — show the delay;
 *  - `delay == 0`, valid time: the last probe genuinely failed — show the localized "timeout";
 *  - no entry at all: never probed — keep the existing untested placeholder.
 *
 * A zero time means "no result", never the epoch: the raw proto field is a Unix second count whose
 * absence is 0, so [isTerminal] tests it explicitly instead of treating any object as tested.
 *
 * Ported from `satelite-one` `core/UrlTestResult.kt` (`933365e7`), whose behaviour is the mature
 * compatibility source this client has to inherit. Only the pure data layer is taken: it has no
 * Compose, resource or core dependency, so it is unit-testable on the JVM without a device.
 */
data class UrlTestResult(val delay: Int, val completedAt: Long) {
    /**
     * A finished probe, success or failure.
     *
     * A positive delay is itself proof that a probe ran, so it counts even when the producer left
     * the completion time at zero. The kernel writes the pair together, so that state only comes
     * from an older producer or a hand-built fixture — but rendering it as "never tested" would
     * hide a delay the user already paid for.
     */
    val isTerminal: Boolean get() = completedAt > 0L || delay > 0

    val isSuccess: Boolean get() = isTerminal && delay > 0

    /** A finished probe that produced no delay: the unified "timeout" display. */
    val isTimeout: Boolean get() = isTerminal && delay <= 0
}

/** The complete result this member carries, or null when it was never probed. */
fun GroupItem.urlTestResult(): UrlTestResult? =
    if (urlTestTime > 0L || urlTestDelay > 0) UrlTestResult(urlTestDelay, urlTestTime) else null

/**
 * The tag → complete result map of ONE full outbounds snapshot.
 *
 * A member without a terminal result is ABSENT rather than mapped to zero, so "never tested" and
 * "tested and failed" stay distinguishable at every layer. Every kernel push carries the whole
 * outbound list, so replacing the map with this value also bounds it to the current outbounds and
 * drops tags that are gone from the snapshot — there is no second, ever-growing cache.
 */
fun urlTestResultsOf(snapshot: List<GroupItem>): Map<String, UrlTestResult> =
    snapshot.mapNotNull { item ->
        item.urlTestResult()?.let { result -> item.tag to result }
    }.toMap()

/**
 * The replacement result map for one outbounds snapshot, or null when the snapshot carries no
 * measurement information and the previous map must be kept.
 *
 * `SubscribeOutbounds` sends a zero-length list when the service is no longer STARTED, and a running
 * config always has at least one outbound. Treating that stop frame as a measurement would erase
 * the results the user just obtained — including an offline test's result at the moment its
 * temporary core stops, which would make the wait pointless. A non-empty snapshot, however, is
 * authoritative: a tag it lists with no result has none on this instance, and a tag it no longer
 * lists is gone.
 */
fun urlTestResultsUpdate(snapshot: List<GroupItem>): Map<String, UrlTestResult>? =
    if (snapshot.isEmpty()) null else urlTestResultsOf(snapshot)

/**
 * The one display decision shared by the node badge, the detail sheet and the dashboard.
 *
 * Kept as a pure three-way value (and not as strings) so the policy can be unit-tested without
 * Compose, resources or a core. The caller only maps it to its already-localized labels.
 */
enum class UrlTestDisplay { Untested, Timeout, Delay }

fun urlTestDisplay(result: UrlTestResult?): UrlTestDisplay = when {
    result == null || !result.isTerminal -> UrlTestDisplay.Untested
    result.delay > 0 -> UrlTestDisplay.Delay
    else -> UrlTestDisplay.Timeout
}

/** Same decision for the two raw fields, for callers that hold them separately. */
fun urlTestDisplay(delay: Int, completedAt: Long): UrlTestDisplay =
    urlTestDisplay(if (completedAt > 0L || delay > 0) UrlTestResult(delay, completedAt) else null)

/**
 * Pick the result that describes one member of a group with type [groupType].
 *
 * A URLTest group measures every member against its OWN target, and the kernel puts that scoped
 * pair on the group's member. A tag-level entry may have been written by a probe against another
 * target, so the scoped pair always wins and the tag-level one is only a fallback. Every other
 * group has no target of its own; both halves describe the same tag-level result, so the newer
 * COMPLETE pair wins (a tie keeps the group snapshot). Comparing completion times here — rather
 * than testing `delay > 0` — is what stops a fresh failure from being replaced by an older success.
 */
fun resultForMember(
    groupType: String,
    scoped: UrlTestResult?,
    global: UrlTestResult?,
): UrlTestResult? = if (groupType.equals("urltest", ignoreCase = true)) {
    scoped ?: global
} else {
    when {
        scoped == null -> global
        global == null -> scoped
        global.completedAt > scoped.completedAt -> global
        else -> scoped
    }
}
