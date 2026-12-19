package io.nekohasekai.sfa.utils

import android.util.Log
import io.nekohasekai.libbox.CommandClashMode
import io.nekohasekai.libbox.CommandClientHandler
import io.nekohasekai.libbox.CommandClientOptions
import io.nekohasekai.libbox.CommandConnections
import io.nekohasekai.libbox.CommandGroup
import io.nekohasekai.libbox.CommandLog
import io.nekohasekai.libbox.CommandOutbounds
import io.nekohasekai.libbox.CommandStatus
import io.nekohasekai.libbox.ConnectionEvents
import io.nekohasekai.libbox.LogEntry
import io.nekohasekai.libbox.OutboundGroup
import io.nekohasekai.libbox.OutboundGroupItem
import io.nekohasekai.libbox.StatusMessage
import io.nekohasekai.libbox.newCommandClient
import io.nekohasekai.libbox.newRemoteCommandClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

open class CommandClient(
    private val scope: CoroutineScope,
    private val connectionTypes: List<ConnectionType>,
    private val handler: Handler,
    private val localOnly: Boolean = false,
) {
    constructor(
        scope: CoroutineScope,
        connectionType: ConnectionType,
        handler: Handler,
        localOnly: Boolean = false,
    ) : this(scope, listOf(connectionType), handler, localOnly)

    private val generation =
        CommandGeneration<
            Handler,
            OutboundGroup,
            OutboundGroupItem,
            io.nekohasekai.libbox.CommandClient,
        >(
            primary = handler,
            updateGroups = { target, groups -> target.updateGroups(groups) },
            updateOutbounds = { target, outbounds -> target.updateOutbounds(outbounds) },
            targetIsCurrent = { target -> localOnly || target === CommandTarget.remoteServer },
        )

    fun addHandler(handler: Handler) {
        generation.addHandler(handler)
    }

    fun removeHandler(handler: Handler) {
        generation.removeHandler(handler)
    }

    enum class ConnectionType {
        Status,
        Groups,
        Log,
        ClashMode,
        Connections,
        Outbounds,
    }

    interface Handler {
        fun onConnected() {}

        fun onDisconnected() {}

        fun onConnectionError(message: String) {}

        fun updateStatus(status: StatusMessage) {}

        fun setDefaultLogLevel(level: Int) {}

        fun clearLogs() {}

        fun appendLogs(message: List<LogEntry>) {}

        fun updateGroups(newGroups: MutableList<OutboundGroup>) {}

        fun updateOutbounds(outbounds: List<OutboundGroupItem>) {}

        fun initializeClashMode(modeList: List<String>, currentMode: String) {}

        fun updateClashMode(newMode: String) {}

        fun writeConnectionEvents(events: ConnectionEvents) {}
    }

    fun connect() {
        val remoteServer = if (localOnly) null else CommandTarget.remoteServer
        val begin =
            generation.begin(remoteServer) { handlers ->
                handlers.forEach { it.onDisconnected() }
            }
        val ticket = begin.ticket
        val previousClient = begin.previousClient
        // A remote connect dials over the network and blocks until the probe
        // completes, so it must run off the main thread.
        scope.launch(Dispatchers.IO) {
            previousClient?.use { client ->
                runCatching {
                    client.disconnect()
                }
            }
            val newClient: io.nekohasekai.libbox.CommandClient
            try {
                val options = CommandClientOptions(
                    commands = connectionTypes.map { connectionType ->
                        when (connectionType) {
                            ConnectionType.Status -> CommandStatus
                            ConnectionType.Groups -> CommandGroup
                            ConnectionType.Log -> CommandLog
                            ConnectionType.ClashMode -> CommandClashMode
                            ConnectionType.Connections -> CommandConnections
                            ConnectionType.Outbounds -> CommandOutbounds
                        }
                    },
                    statusInterval = 1L * 1000 * 1000 * 1000,
                )
                newClient =
                    if (remoteServer != null) {
                        checkNotNull(
                            newRemoteCommandClient(
                                ClientHandler(this@CommandClient, ticket),
                                options,
                                CommandTarget.libboxOptions(remoteServer),
                            ),
                        )
                    } else {
                        checkNotNull(newCommandClient(ClientHandler(this@CommandClient, ticket), options))
                    }
                try {
                    newClient.connect()
                } catch (e: Throwable) {
                    newClient.use {
                        runCatching {
                            it.disconnect()
                        }
                    }
                    throw e
                }
            } catch (e: Exception) {
                Log.d("CommandClient", "connect failed", e)
                generation.runIfCurrent(ticket) {
                    handler.onConnectionError(e.message ?: e.toString())
                }
                return@launch
            }
            val stale = !generation.attach(ticket, newClient)
            if (stale) {
                newClient.use {
                    runCatching {
                        it.disconnect()
                    }
                }
            }
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    fun disconnect() {
        val client =
            generation.disconnect { handlers ->
                handlers.forEach { it.onDisconnected() }
            }
        if (client != null) {
            // The owning scope may already be cancelled when this is called from
            // ViewModel.onCleared, so the connection is released independently.
            GlobalScope.launch(Dispatchers.IO) {
                client.use {
                    runCatching {
                        it.disconnect()
                    }
                }
            }
        }
    }

    private class ClientHandler(
        client: CommandClient,
        private val ticket: CommandGeneration.Ticket,
    ) : CommandClientHandler {
        private val client = WeakReference(client)

        private inline fun forEachCurrent(
            crossinline block: (CommandClient, CommandClient.Handler) -> Unit,
        ) {
            val client = client.get() ?: return
            client.generation.forEachCurrent(ticket) { handler -> block(client, handler) }
        }

        override fun connected() {
            val client = client.get() ?: return
            if (client.generation.forEachCurrent(ticket) { it.onConnected() }) {
                Log.d("CommandClient", "connected")
            }
        }

        override fun disconnected(message: String) {
            val client = client.get() ?: return
            client.generation.runIfCurrent(ticket) { handlers ->
                for (handler in handlers) {
                    if (!client.generation.isCurrent(ticket)) return@runIfCurrent
                    handler.onDisconnected()
                }
                if (client.generation.isCurrent(ticket) && message.isNotEmpty()) {
                    client.handler.onConnectionError(message)
                }
                if (client.generation.isCurrent(ticket)) {
                    Log.d("CommandClient", "disconnected: $message")
                }
            }
        }

        override fun writeGroups(message: List<OutboundGroup>) {
            val client = client.get() ?: return
            client.generation.writeGroups(ticket, message)
        }

        override fun writeOutbounds(message: List<OutboundGroupItem>) {
            val client = client.get() ?: return
            client.generation.writeOutbounds(ticket, message)
        }

        override fun setDefaultLogLevel(level: Int) = forEachCurrent { _, handler ->
            handler.setDefaultLogLevel(level)
        }

        override fun clearLogs() = forEachCurrent { _, handler ->
            handler.clearLogs()
        }

        override fun writeLogs(messageList: List<LogEntry>) = forEachCurrent { _, handler ->
            handler.appendLogs(messageList)
        }

        override fun writeStatus(message: StatusMessage) = forEachCurrent { _, handler ->
            handler.updateStatus(message)
        }

        override fun initializeClashMode(modeList: List<String>, currentMode: String) =
            forEachCurrent { _, handler ->
                handler.initializeClashMode(modeList, currentMode)
            }

        override fun updateClashMode(newMode: String) = forEachCurrent { _, handler ->
            handler.updateClashMode(newMode)
        }

        override fun writeConnectionEvents(events: ConnectionEvents?) {
            events?.use { pendingEvents ->
                forEachCurrent { _, handler ->
                    handler.writeConnectionEvents(pendingEvents)
                }
            }
        }
    }
}
