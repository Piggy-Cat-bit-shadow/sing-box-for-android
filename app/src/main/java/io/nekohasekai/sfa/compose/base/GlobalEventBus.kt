package io.nekohasekai.sfa.compose.base

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * Global event bus that aggregates events from all ViewModels.
 * This allows ComposeActivity to handle all events in a centralized manner.
 *
 * A CHANNEL, not a SharedFlow, and the difference is a real defect this bus used to have. A
 * SharedFlow with `replay = 0` drops an emission when nobody is collecting at that instant, and the
 * only collector lives in the activity: while the screen rotates (or the activity is recreated) the
 * collector is gone, and a profile update that finishes in that window - it can take tens of seconds,
 * because it downloads a subscription and then waits out a provider refresh - reports its result into
 * nothing. The user then sees neither the failure reason nor a partial provider refresh.
 *
 * A channel buffers those emissions instead, so the next collector receives them. Events are still
 * consumed exactly once, which is what a one-time event means.
 */
object GlobalEventBus {
    private val _events = Channel<UiEvent>(capacity = Channel.UNLIMITED)

    val events: Flow<UiEvent> = _events.receiveAsFlow()

    /** Emit an event to the global event bus. Never blocks and never drops. */
    suspend fun emit(event: UiEvent) {
        _events.send(event)
    }

    /**
     * Try to emit an event without suspending. Returns true if the event was queued.
     *
     * The capacity is unlimited, so this only returns false for a closed bus.
     */
    fun tryEmit(event: UiEvent): Boolean = _events.trySend(event).isSuccess
}
