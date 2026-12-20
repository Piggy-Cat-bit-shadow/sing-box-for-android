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

class OpenVPNStatusViewModel : BaseViewModel<OpenVPNStatusState, Nothing>() {
    private val statusSubscription =
        StreamSubscription<VPNStatusSubscription> { it.use { sub -> sub.goClose() } }

    override fun createInitialState() = OpenVPNStatusState()

    fun subscribe() {
        if (currentState.isSubscribed) return
        val token = statusSubscription.open()
        updateState { copy(isSubscribed = true) }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val session = CommandTarget.useStandaloneClient { client ->
                    if (client.getAPIVersion() < MIN_API_VERSION_VPN) {
                        statusSubscription.discard(token) {
                            updateState { copy(endpoints = emptyList(), isSubscribed = false) }
                        }
                        return@launch
                    }
                    checkNotNull(
                        client.subscribeVPNStatus(
                            object : VPNStatusHandler {
                                override fun onStatusUpdate(status: VPNStatusUpdate) {
                                    val endpoints = status.openVpnEndpoints()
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
