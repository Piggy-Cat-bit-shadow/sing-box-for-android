package io.nekohasekai.sfa.compose.screen.connections

import androidx.lifecycle.viewModelScope
import io.nekohasekai.libbox.ConnectionEvents
import io.nekohasekai.libbox.Connections
import io.nekohasekai.libbox.newConnections
import io.nekohasekai.sfa.compose.base.BaseViewModel
import io.nekohasekai.sfa.compose.base.ScreenEvent
import io.nekohasekai.sfa.compose.model.Connection
import io.nekohasekai.sfa.compose.model.ConnectionSort
import io.nekohasekai.sfa.compose.model.ConnectionStateFilter
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.utils.AppLifecycleObserver
import io.nekohasekai.sfa.utils.CommandClient
import io.nekohasekai.sfa.utils.CommandTarget
import io.nekohasekai.sfa.utils.RemoteControlManager
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ConnectionsUiState(
    val connections: List<Connection> = emptyList(),
    val hasActiveConnections: Boolean = false,
    val isLoading: Boolean = false,
    val stateFilter: ConnectionStateFilter = ConnectionStateFilter.Active,
    val sort: ConnectionSort = ConnectionSort.ByDate,
    val searchText: String = "",
    val isSearchActive: Boolean = false,
)

sealed class ConnectionsEvent : ScreenEvent {
    data class ConnectionClosed(val id: String) : ConnectionsEvent()
    data object AllConnectionsClosed : ConnectionsEvent()
}

class ConnectionsViewModel :
    BaseViewModel<ConnectionsUiState, ConnectionsEvent>(),
    CommandClient.Handler {
    private val commandClient = CommandClient(
        viewModelScope,
        CommandClient.ConnectionType.Connections,
        this,
    )

    private val _serviceStatus = MutableStateFlow(Status.Stopped)
    val serviceStatus = _serviceStatus.asStateFlow()
    private var lastServiceStatus: Status = Status.Stopped

    private val _visibleCount = MutableStateFlow(0)

    private val connectionStore =
        ConnectionStoreOwner<Connections, ConnectionEvents>(
            create = { checkNotNull(newConnections()) },
            apply = { store, events -> store.applyEvents(events) },
        )
    private val connectionUpdates = connectionStore.revisions

    override fun createInitialState() = ConnectionsUiState()

    init {
        viewModelScope.launch {
            combine(
                AppLifecycleObserver.isForeground,
                AppLifecycleObserver.isScreenOn,
                _visibleCount,
                _serviceStatus,
                combine(
                    RemoteControlManager.remoteServer,
                    RemoteControlManager.isConnected,
                ) { remoteServer, remoteConnected -> remoteServer?.id to remoteConnected },
            ) { foreground, screenOn, visibleCount, status, (remoteServerId, remoteConnected) ->
                val serviceReady = if (remoteServerId != null) remoteConnected else status == Status.Started
                val shouldConnect = foreground && screenOn && visibleCount > 0 && serviceReady
                shouldConnect to remoteServerId
            }.distinctUntilChanged().collect { (shouldConnect, _) ->
                if (shouldConnect) {
                    updateState { copy(isLoading = true) }
                    commandClient.connect()
                } else {
                    commandClient.disconnect()
                }
            }
        }
    }

    fun setVisible(visible: Boolean) {
        _visibleCount.value += if (visible) 1 else -1
    }

    override fun onCleared() {
        super.onCleared()
        commandClient.disconnect()
        connectionStore.detach().store?.close()
    }

    private suspend fun handleServiceStatusChange(status: Status) {
        if (RemoteControlManager.remoteServer.value != null) {
            return
        }
        if (status != Status.Started) {
            clearConnections()
        }
    }

    fun updateServiceStatus(status: Status) {
        if (status == lastServiceStatus) return
        lastServiceStatus = status
        viewModelScope.launch {
            _serviceStatus.emit(status)
            handleServiceStatusChange(status)
        }
    }

    fun setStateFilter(filter: ConnectionStateFilter) {
        updateState { copy(stateFilter = filter) }
    }

    fun setSort(sort: ConnectionSort) {
        updateState { copy(sort = sort) }
    }

    fun setSearchText(text: String) {
        updateState { copy(searchText = text) }
    }

    fun toggleSearch() {
        val newSearchActive = !currentState.isSearchActive
        updateState {
            copy(
                isSearchActive = newSearchActive,
                searchText = if (newSearchActive) searchText else "",
            )
        }
    }

    fun closeConnection(connectionId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                CommandTarget.useStandaloneClient { it.closeConnection(connectionId) }
                withContext(Dispatchers.Main) {
                    sendEvent(ConnectionsEvent.ConnectionClosed(connectionId))
                }
            } catch (e: Exception) {
                sendError(e)
            }
        }
    }

    fun closeAllConnections() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                CommandTarget.useStandaloneClient { it.closeConnections() }
                withContext(Dispatchers.Main) {
                    sendEvent(ConnectionsEvent.AllConnectionsClosed)
                }
            } catch (e: Exception) {
                sendError(e)
            }
        }
    }

    override fun onDisconnected() {
        // CommandClient delivers this while its generation lock is held. Detaching
        // synchronously here is what makes the next generation's first event start a new
        // store, instead of racing a delayed clear that could close that new store.
        clearConnections()
    }

    private fun clearConnections() {
        val reset = connectionStore.detach()
        releaseConnections(reset)
        viewModelScope.launch { clearRecycledConnections(reset) }
    }

    /**
     * Closing the detached store is independent from viewModelScope: onCleared may cancel the
     * scope before cleanup runs. The store has left the slot already, so this can only release
     * its own generation.
     */
    @OptIn(DelicateCoroutinesApi::class)
    private fun releaseConnections(reset: ConnectionStoreOwner.Reset<Connections>) {
        val store = reset.store ?: return
        GlobalScope.launch(Dispatchers.IO) {
            store.close()
        }
    }

    private fun clearRecycledConnections(reset: ConnectionStoreOwner.Reset<Connections>) {
        if (connectionStore.isCurrent(reset)) {
            updateState { copy(connections = emptyList(), hasActiveConnections = false, isLoading = false) }
        }
    }

    override fun writeConnectionEvents(events: ConnectionEvents) {
        connectionStore.write(events)
    }

    suspend fun collectConnections() {
        val query = uiState.map { Triple(it.stateFilter, it.sort, it.searchText) }.distinctUntilChanged()
        combine(connectionUpdates, query) { _, (filter, sort, search) ->
            connectionStore.snapshot { store ->
                store?.query(filter.libboxValue, sort.libboxValue, search, 0)?.let { page ->
                    page.items.map { Connection.from(it) } to page.hasActive
                }
            }
        }.flowOn(Dispatchers.Default).conflate().collect { snapshot ->
            val (items, hasActive) = snapshot.value ?: return@collect
            if (snapshot.revision == connectionStore.currentRevision) {
                updateState { copy(connections = items, hasActiveConnections = hasActive, isLoading = false) }
            }
        }
    }

    fun connectionDetails(id: String): Flow<Connection?> = connectionUpdates.map {
        val connection = connectionStore.read { store -> store?.get(id) }
        connection?.takeIf { it.id.isNotEmpty() }?.let { Connection.from(it) }
    }.flowOn(Dispatchers.Default)
}
