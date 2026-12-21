package io.nekohasekai.sfa.vendor

/**
 * libsu 6.0.0's `Shell.isAppGrantedRoot()` is tri-state:
 *  - true  : a root shell was already confirmed;
 *  - false : Root is impossible (no `su` found or a non-root shell was confirmed);
 *  - null  : unknown - e.g. a rooted cold process before any shell has been started. libsu scans
 *            PATH, finds `su`, and deliberately returns null until a real shell reports uid=0.
 *
 * Only an explicit false is a denial. Unknown (and true, which still does not prove a service can
 * bind) must go through the bounded `RootClient.checkRootAvailable()` probe so the user can be
 * asked for authorization and the real result is reported. The old `rootGranted == true` gate
 * rejected every cold-process Root update before ever calling su.
 */
object RootPermissionPolicy {
    enum class Decision { DENIED, PROBE }

    fun decide(isAppGrantedRoot: Boolean?): Decision =
        if (isAppGrantedRoot == false) Decision.DENIED else Decision.PROBE
}
