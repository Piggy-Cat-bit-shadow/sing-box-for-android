package io.nekohasekai.sfa.vendor

/**
 * Decision after `PackageInstaller.abandonSession(sessionId)` threw.
 *
 * `PackageInstaller.getSessionInfo(int)` exists since API 21 (not API 29): the previous
 * `SDK_INT >= Q` gate left API 21-28 permanently stuck in Recovering(PendingSystemSession) when
 * the system had already discarded the session. The lookup is available on every supported API, so
 * an explicit "no such session" clears the recovery on all versions. Only a positive lookup (or a
 * lookup that itself failed) keeps the recovery state; that never silently clears an unknown
 * session.
 */
object SessionAbandonPolicy {
    const val MIN_API_WITH_SESSION_LOOKUP = 21

    fun shouldConfirmGone(sdkInt: Int): Boolean = sdkInt >= MIN_API_WITH_SESSION_LOOKUP

    fun isAlreadyGone(sessionInfoFound: Boolean?, sdkInt: Int): Boolean =
        shouldConfirmGone(sdkInt) && sessionInfoFound == false
}
