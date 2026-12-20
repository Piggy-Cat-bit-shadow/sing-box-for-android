package io.nekohasekai.sfa.compose.screen.tools

import androidx.lifecycle.viewModelScope
import io.nekohasekai.libbox.VPNStatusHandler
import io.nekohasekai.libbox.VPNStatusSubscription
import io.nekohasekai.libbox.VPNStatusUpdate
import io.nekohasekai.sfa.compose.base.BaseViewModel
import io.nekohasekai.sfa.utils.CommandTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class OpenVPNStatusViewModel : BaseViewModel<OpenVPNStatusState, Nothing>() {
    @Volatile
    private var subscription: VPNStatusSubscription? = null

    override fun createInitialState() = OpenVPNStatusState()

    fun subscribe() {
        if (currentState.isSubscribed) return
        updateState { copy(isSubscribed = true) }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val session = CommandTarget.useStandaloneClient { client ->
                    if (client.getAPIVersion() < MIN_API_VERSION_VPN) {
                        viewModelScope.launch {
                            updateState { copy(endpoints = emptyList(), isSubscribed = false) }
                            subscription = null
                        }
                        return@launch
                    }
                    client.subscribeVPNStatus(
                        object : VPNStatusHandler {
                            override fun onStatusUpdate(status: VPNStatusUpdate) {
                                val endpoints = status.openVpnEndpoints()
                                viewModelScope.launch {
                                    if (!currentState.isSubscribed) return@launch
                                    updateState { copy(endpoints = endpoints) }
                                }
                            }

                            override fun onError(message: String) {
                                viewModelScope.launch {
                                    if (!currentState.isSubscribed) return@launch
                                    updateState { copy(endpoints = emptyList(), isSubscribed = false) }
                                    val current = subscription
                                    subscription = null
                                    runCatching { current?.use { it.goClose() } }
                                    sendErrorMessage(message)
                                }
                            }
                        },
                    )
                }
                if (!currentState.isSubscribed) {
                    runCatching { session?.use { it.goClose() } }
                    return@launch
                }
                subscription = session
            } catch (_: Exception) {
                viewModelScope.launch {
                    updateState { copy(endpoints = emptyList(), isSubscribed = false) }
                    val current = subscription
                    subscription = null
                    runCatching { current?.use { it.goClose() } }
                }
            }
        }
    }

    fun cancel() {
        val current = subscription
        subscription = null
        runCatching { current?.use { it.goClose() } }
        updateState { copy(endpoints = emptyList(), isSubscribed = false) }
    }

    fun endpoint(tag: String): OpenVPNEndpointData? = currentState.endpoints.firstOrNull { it.endpointTag == tag }

    suspend fun submitChallengeResponse(
        endpointTag: String,
        challengeID: String,
        username: String,
        password: String,
        secret: String,
    ): String? = withContext(Dispatchers.IO) {
        try {
            CommandTarget.useStandaloneClient {
                it.submitVPNFormResponse(
                    openVpnAuthTarget(endpointTag, challengeID),
                    openVpnFormValues(username, password, secret),
                )
            }
            null
        } catch (e: Exception) {
            e.message ?: "submit challenge response failed"
        }
    }

    override fun onCleared() {
        cancel()
        super.onCleared()
    }
}
