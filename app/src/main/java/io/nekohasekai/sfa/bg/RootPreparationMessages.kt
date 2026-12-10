package io.nekohasekai.sfa.bg

import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.R

/**
 * Maps the kernel's Root-preparation errors to the user-visible strings. The kernel deliberately
 * returns distinct errors for "no Root service", "authorization refused", "timed out", "Root
 * service disconnected" and "could not confirm"; showing the raw Go sentence would lose the action
 * the user has to take. Unknown errors are passed through unchanged.
 */
fun rootPreparationErrorText(message: String?): String? {
    val text = message ?: return null
    val resource = when {
        text.contains("does not provide a Root service", ignoreCase = true) -> R.string.root_prepare_no_service
        text.contains("authorization was refused", ignoreCase = true) -> R.string.root_prepare_denied
        text.contains("timed out", ignoreCase = true) -> R.string.root_prepare_timeout
        text.contains("Root service disconnected", ignoreCase = true) -> R.string.root_prepare_binder
        text.contains("could not be confirmed", ignoreCase = true) -> R.string.root_prepare_unknown
        text.contains("not prepared for this start", ignoreCase = true) -> R.string.root_prepare_unknown
        else -> return message
    }
    return Application.application.getString(resource)
}
