package io.nekohasekai.sfa.compose.screen.tools

import androidx.lifecycle.viewModelScope
import io.nekohasekai.libbox.VPNStatusHandler
import io.nekohasekai.libbox.VPNStatusSubscription
import io.nekohasekai.libbox.VPNStatusUpdate
import io.nekohasekai.sfa.compose.base.BaseViewModel
import io.nekohasekai.sfa.utils.CommandTarget
import io.nekohasekai.sfa.utils.StreamSubscription
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class OpenConnectStatusViewModel : BaseViewModel<OpenConnectStatusState, Nothing>() {
    private val statusSubscription =
        StreamSubscription<VPNStatusSubscription> { it.use { sub -> sub.goClose() } }

    override fun createInitialState() = OpenConnectStatusState()

    fun subscribe() {
        if (currentState.isSubscribed) return
        val token = statusSubscription.open()
        updateState { copy(isSubscribed = true) }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val session = CommandTarget.useStandaloneClient { client ->
                    val apiVersion = client.getAPIVersion()
                    if (apiVersion < MIN_API_VERSION_VPN) {
                        statusSubscription.discard(token) {
                            updateState { copy(endpoints = emptyList(), isSubscribed = false) }
                        }
                        return@launch
                    }
                    checkNotNull(
                        client.subscribeVPNStatus(
                            object : VPNStatusHandler {
                                override fun onStatusUpdate(status: VPNStatusUpdate) {
                                    val endpoints = status.openConnectEndpoints()
                                    if (!statusSubscription.isCurrent(token)) return
                                    viewModelScope.launch {
                                        if (!statusSubscription.isCurrent(token)) return@launch
                                        if (!currentState.isSubscribed) return@launch
                                        updateState { copy(endpoints = endpoints) }
                                    }
                                }

                                override fun onError(message: String) {
                                    statusSubscription.discard(token) {
                                        updateState { copy(endpoints = emptyList(), isSubscribed = false) }
                                        sendErrorMessage(message)
                                    }
                                }
                            },
                        ),
                    )
                }
                statusSubscription.store(token, session)
            } catch (_: Exception) {
                statusSubscription.discard(token) {
                    updateState { copy(endpoints = emptyList(), isSubscribed = false) }
                }
            }
        }
    }

    fun cancel() {
        statusSubscription.close()
        updateState { copy(endpoints = emptyList(), isSubscribed = false) }
    }

    fun endpoint(tag: String): OpenConnectEndpointData? = currentState.endpoints.firstOrNull { it.endpointTag == tag }

    suspend fun submitAuthFormResponse(endpointTag: String, challengeID: String, values: Map<String, String>): String? = withContext(Dispatchers.IO) {
        try {
            CommandTarget.useStandaloneClient {
                it.submitVPNFormResponse(
                    openConnectAuthTarget(endpointTag, challengeID),
                    openConnectFormValues(values),
                )
            }
            null
        } catch (e: Exception) {
            e.message ?: "submit auth form failed"
        }
    }

    fun submitBrowserResponse(endpointTag: String, challengeID: String, result: OpenConnectBrowserResultData) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                CommandTarget.useStandaloneClient {
                    it.submitVPNBrowserResponse(
                        openConnectAuthTarget(endpointTag, challengeID),
                        openConnectBrowserResult(result),
                    )
                }
            } catch (exception: Exception) {
                sendErrorMessage(exception.message ?: "submit browser authentication result failed")
            }
        }
    }

    fun cancelAuthChallenge(endpointTag: String, challengeID: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                CommandTarget.useStandaloneClient {
                    it.cancelVPNAuthChallenge(openConnectAuthTarget(endpointTag, challengeID))
                }
            } catch (exception: Exception) {
                sendErrorMessage(exception.message ?: "cancel authentication failed")
            }
        }
    }

    override fun onCleared() {
        cancel()
        super.onCleared()
    }
}
