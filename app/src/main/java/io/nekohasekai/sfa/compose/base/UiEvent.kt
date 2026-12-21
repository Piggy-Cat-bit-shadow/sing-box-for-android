package io.nekohasekai.sfa.compose.base

import io.nekohasekai.sfa.utils.ProfileApply
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Base sealed class for all UI events in the application.
 * These are one-time events that should trigger UI actions.
 */
sealed class UiEvent {
    data class ErrorMessage(val message: String) : UiEvent()

    /**
     * The outcome of one profile update, as the core reported it. A snackbar is the right surface for
     * this: it is transient like the action, and an error dialog would block the list the user is
     * working in when only one provider of several failed.
     */
    data class ProfileUpdateReported(val report: ProfileApply.Report) : UiEvent()

    /** A non-blocking notice, e.g. a subscription update that had to fall back to a direct fetch. */
    data class Notice(val message: String) : UiEvent()

    data class OpenUrl(val url: String) : UiEvent()

    data class EditProfile(val profileId: Long) : UiEvent()

    data class Navigate(val route: String) : UiEvent()

    object RequestStartService : UiEvent()

    data class ApplyServiceChange(val mode: Mode) : UiEvent() {
        enum class Mode {
            Reload,
            Restart,
        }
    }
}

/**
 * Interface for screen-specific events that don't need global handling
 */
interface ScreenEvent

interface EventHandler<T : UiEvent> {
    val events: SharedFlow<T>

    suspend fun sendEvent(event: T)
}

class UiEventHandler<T : UiEvent> : EventHandler<T> {
    private val _events = MutableSharedFlow<T>()
    override val events: SharedFlow<T> = _events.asSharedFlow()

    override suspend fun sendEvent(event: T) {
        _events.emit(event)
    }
}
