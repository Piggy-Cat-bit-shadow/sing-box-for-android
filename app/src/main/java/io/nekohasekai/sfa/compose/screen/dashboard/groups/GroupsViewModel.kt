package io.nekohasekai.sfa.compose.screen.dashboard.groups

import androidx.lifecycle.viewModelScope
import io.nekohasekai.libbox.OutboundGroup
import io.nekohasekai.sfa.compose.base.BaseViewModel
import io.nekohasekai.sfa.compose.base.ScreenEvent
import io.nekohasekai.sfa.compose.model.Group
import io.nekohasekai.sfa.compose.model.mergeGroups
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.utils.AppLifecycleObserver
import io.nekohasekai.sfa.utils.CommandClient
import io.nekohasekai.sfa.utils.CommandTarget
import io.nekohasekai.sfa.utils.RemoteControlManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

data class GroupsUiState(
    val groups: List<Group> = emptyList(),
    val isLoading: Boolean = false,
    val expandedGroups: Set<String> = emptySet(),
    val testingGroups: Set<String> = emptySet(),
    val showCloseConnectionsSnackbar: Boolean = false,
)

sealed class GroupsEvent : ScreenEvent {
    data class GroupSelected(val groupTag: String, val itemTag: String) : GroupsEvent()
}

/**
 * The kernel's read-back for one selection, decoded from the JSON document
 * `CommandClient.SelectOutboundWithRequest` returns.
 *
 * A tag is not an attempt: two taps on one group share the group tag, so a late answer for the
 * first could settle the second. `requestId` names the attempt, `appliedOutboundTag` is what the
 * group actually holds afterwards (not what was asked for) and `appliedRevision` is the state the
 * next attempt must be judged against. `supported == false` is a capability answer from a core
 * that predates the identity fields - the selection was performed, but nobody can confirm it.
 */
@Serializable
private data class SelectOutboundReadBack(
    val supported: Boolean = false,
    val unconfirmed: Boolean = false,
    val requestId: Long = 0,
    val appliedOutboundTag: String? = null,
    val appliedRevision: Long = 0,
    val stale: Boolean = false,
)

class GroupsViewModel(private val sharedCommandClient: CommandClient? = null) :
    BaseViewModel<GroupsUiState, GroupsEvent>(),
    CommandClient.Handler {
    private val commandClient: CommandClient
    private val isUsingSharedClient: Boolean

    private val _serviceStatus = MutableStateFlow(Status.Stopped)
    val serviceStatus = _serviceStatus.asStateFlow()
    private var lastServiceStatus: Status = Status.Stopped

    private val selectionLedger = GroupSelectionLedger()
    private val selectionJson = Json { ignoreUnknownKeys = true }

    init {
        if (sharedCommandClient != null) {
            commandClient = sharedCommandClient
            isUsingSharedClient = true
            commandClient.addHandler(this)
        } else {
            commandClient =
                CommandClient(
                    viewModelScope,
                    CommandClient.ConnectionType.Groups,
                    this,
                )
            isUsingSharedClient = false
        }

        viewModelScope.launch {
            combine(
                AppLifecycleObserver.isForeground,
                RemoteControlManager.remoteServer,
                RemoteControlManager.isConnected,
                _serviceStatus,
            ) { foreground, remoteServer, remoteConnected, status ->
                SessionTarget(
                    connect = foreground &&
                        if (remoteServer != null) remoteConnected else status == Status.Started,
                    remoteServerId = remoteServer?.id,
                )
            }.distinctUntilChanged().collect { target ->
                if (target.connect) {
                    if (isUsingSharedClient) {
                        commandClient.addHandler(this@GroupsViewModel)
                    } else {
                        updateState { copy(isLoading = true) }
                        commandClient.connect()
                    }
                } else {
                    resetSelectionState(clearGroups = false)
                    if (isUsingSharedClient) {
                        commandClient.removeHandler(this@GroupsViewModel)
                    } else {
                        commandClient.disconnect()
                    }
                }
            }
        }
    }

    private data class SessionTarget(val connect: Boolean, val remoteServerId: Long?)

    override fun createInitialState() = GroupsUiState()

    override fun onCleared() {
        super.onCleared()
        selectionLedger.reset()
        if (isUsingSharedClient) {
            commandClient.removeHandler(this)
        } else {
            commandClient.disconnect()
        }
    }

    private fun handleServiceStatusChange(status: Status) {
        if (RemoteControlManager.remoteServer.value != null) {
            return
        }
        if (status != Status.Started) {
            resetSelectionState(clearGroups = true)
        }
    }

    /**
     * Invalidates in-flight selections and their revisions at a connection generation boundary.
     * The UI state is updated under the ledger lock by asynchronous read-backs/group snapshots;
     * this reset is therefore the linearization point that makes them stale.
     */
    private fun resetSelectionState(clearGroups: Boolean) {
        selectionLedger.reset()
        updateState {
            copy(
                groups = if (clearGroups) emptyList() else groups,
                isLoading = if (clearGroups) false else isLoading,
                testingGroups = emptySet(),
                showCloseConnectionsSnackbar = false,
            )
        }
    }

    fun updateServiceStatus(status: Status) {
        if (status == lastServiceStatus) {
            return
        }
        lastServiceStatus = status
        viewModelScope.launch {
            _serviceStatus.emit(status)
            handleServiceStatusChange(status)
        }
    }

    fun toggleGroupExpand(groupTag: String) {
        val newExpanded = !uiState.value.expandedGroups.contains(groupTag)
        updateState {
            val newExpandedGroups = if (newExpanded) {
                expandedGroups + groupTag
            } else {
                expandedGroups - groupTag
            }
            copy(expandedGroups = newExpandedGroups)
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                CommandTarget.useStandaloneClient { it.setGroupExpand(groupTag, newExpanded) }
            }
        }
    }

    fun toggleAllGroups() {
        val groups = uiState.value.groups
        val allCollapsed = uiState.value.expandedGroups.isEmpty()
        val newExpanded = allCollapsed

        updateState {
            if (allCollapsed) {
                copy(expandedGroups = groups.map { it.tag }.toSet())
            } else {
                copy(expandedGroups = emptySet())
            }
        }

        viewModelScope.launch(Dispatchers.IO) {
            groups.forEach { group ->
                runCatching {
                    CommandTarget.useStandaloneClient { it.setGroupExpand(group.tag, newExpanded) }
                }
            }
        }
    }

    fun selectGroupItem(groupTag: String, itemTag: String) {
        // Check if this is actually a different selection
        val currentGroup = uiState.value.groups.find { it.tag == groupTag }
        if (currentGroup?.selected == itemTag) {
            // Same item selected, no need to do anything
            return
        }

        val attempt = selectionLedger.begin(groupTag, itemTag)
        // Optimistic, but only while the attempt is in flight: `settleSelection` removes the
        // pending entry, and `updateGroups` stops overlaying the moment it is gone.
        updateState {
            copy(
                groups =
                groups.map { group ->
                    if (group.tag == groupTag) group.copy(selected = itemTag) else group
                },
            )
        }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val document =
                    CommandTarget.useStandaloneClient {
                        it.selectOutboundWithRequest(
                            groupTag,
                            itemTag,
                            attempt.requestId,
                            attempt.expectedRevision,
                        )
                    }
                val readBack =
                    runCatching {
                        selectionJson.decodeFromString<SelectOutboundReadBack>(document)
                    }.getOrNull()
                withContext(Dispatchers.Main) {
                    settleSelection(attempt, readBack)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (selectionLedger.fail(attempt)) {
                        sendError(e)
                    }
                }
            }
        }
    }

    /**
     * Applies the kernel's read-back for one attempt, if it still owns the row.
     *
     * The row follows `appliedOutboundTag` - what the group HOLDS - not what was requested: a hard
     * switch or a refusing group can end somewhere else. A late answer for a replaced attempt, and
     * an answer from a core that cannot confirm identity, change nothing.
     */
    private fun settleSelection(
        attempt: GroupSelectionLedger.Attempt,
        readBack: SelectOutboundReadBack?,
    ) {
        val settlement =
            selectionLedger.settle(
                attempt,
                supported = readBack?.supported == true,
                unconfirmed = readBack?.unconfirmed == true,
                appliedOutboundTag = readBack?.appliedOutboundTag,
                appliedRevision = readBack?.appliedRevision ?: 0L,
            )
        if (settlement !is GroupSelectionLedger.Settlement.Applied) {
            // Capability answer: the selection was sent, but this core cannot say which attempt it
            // was. The groups stream is the authority; no revision is invented here.
            return
        }
        selectionLedger.withCurrentGeneration(attempt.generation) {
            updateState {
                copy(
                    groups =
                    groups.map { group ->
                        if (group.tag == settlement.groupTag) {
                            group.copy(selected = settlement.appliedTag)
                        } else {
                            group
                        }
                    },
                    showCloseConnectionsSnackbar = true,
                )
            }
            sendEvent(GroupsEvent.GroupSelected(settlement.groupTag, settlement.appliedTag))
        }
    }

    fun closeConnections() {
        val generation = selectionLedger.currentGeneration()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                CommandTarget.useStandaloneClient { it.closeConnections() }
                withContext(Dispatchers.Main) {
                    selectionLedger.withCurrentGeneration(generation) {
                        dismissCloseConnectionsSnackbar()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    selectionLedger.withCurrentGeneration(generation) {
                        dismissCloseConnectionsSnackbar()
                        sendError(e)
                    }
                }
            }
        }
    }

    fun dismissCloseConnectionsSnackbar() {
        updateState {
            copy(showCloseConnectionsSnackbar = false)
        }
    }

    fun urlTest(outboundTag: String) {
        val generation = selectionLedger.currentGeneration()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                CommandTarget.useStandaloneClient { it.urlTest(outboundTag) }
            } catch (e: Exception) {
                selectionLedger.withCurrentGeneration(generation) {
                    sendError(e)
                }
            }
        }
    }

    fun urlTestGroup(groupTag: String) {
        val generation = selectionLedger.currentGeneration()
        updateState { copy(testingGroups = testingGroups + groupTag) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                CommandTarget.useStandaloneClient { it.urlTest(groupTag) }
            } catch (e: Exception) {
                selectionLedger.withCurrentGeneration(generation) {
                    sendError(e)
                }
            } finally {
                withContext(Dispatchers.Main) {
                    selectionLedger.withCurrentGeneration(generation) {
                        updateState { copy(testingGroups = testingGroups - groupTag) }
                    }
                }
            }
        }
    }

    // CommandClient.Handler implementation
    override fun onConnected() {
        resetSelectionState(clearGroups = false)
    }

    override fun onDisconnected() {
        // CommandClient delivers this inside its generation lock before the next generation can
        // dispatch. Reset the attempts and publish the empty list synchronously at that boundary.
        resetSelectionState(clearGroups = true)
    }

    override fun updateGroups(newGroups: MutableList<OutboundGroup>) {
        val generation = selectionLedger.currentGeneration()
        viewModelScope.launch(Dispatchers.Default) {
            val currentGroups = uiState.value.groups
            val mergedGroups = newGroups.mergeGroups(currentGroups)

            withContext(Dispatchers.Main) {
                selectionLedger.withPendingIfCurrent(generation) { pending ->
                    updateState {
                        val initialExpandedGroups = if (expandedGroups.isEmpty() && currentGroups.isEmpty()) {
                            mergedGroups.filter { it.isExpand }.map { it.tag }.toSet()
                        } else {
                            expandedGroups
                        }
                        // The stream can arrive before the read-back and show the pre-selection
                        // member. Overlay only the attempts that are still in flight - a settled
                        // or failed attempt has no entry, so the stream is free to correct the row.
                        val withPending =
                            mergedGroups.map { group ->
                                pending[group.tag]?.let { selection ->
                                    group.copy(selected = selection)
                                } ?: group
                            }
                        copy(
                            groups = if (withPending == groups) groups else withPending,
                            expandedGroups = initialExpandedGroups,
                            isLoading = false,
                        )
                    }
                }
            }
        }
    }
}
