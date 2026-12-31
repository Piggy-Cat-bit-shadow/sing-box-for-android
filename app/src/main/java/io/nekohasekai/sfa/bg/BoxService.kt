package io.nekohasekai.sfa.bg

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.MutableLiveData
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformEvents
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.discardPowerReportDraft
import io.nekohasekai.libbox.newCommandServer
import io.nekohasekai.libbox.newPlatformEvents
import io.nekohasekai.libbox.promoteOOMDraft
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.utils.AppLifecycleObserver
import io.nekohasekai.sfa.BuildConfig
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.compose.MainActivity
import io.nekohasekai.sfa.constant.Action
import io.nekohasekai.sfa.constant.Alert
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.ktx.hasPermission
import io.nekohasekai.sfa.utils.ActiveCoreRuntime
import io.nekohasekai.sfa.utils.AppLanguage
import io.nekohasekai.sfa.vendor.Vendor
import org.json.JSONObject
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File

class BoxService(private val service: Service, private val platformInterface: PlatformInterfaceWrapper) : CommandServerHandler {
    companion object {
        private const val PROFILE_UPDATE_INTERVAL = 15L * 60 * 1000 // 15 minutes in milliseconds
        private const val TAG = "BoxService"

// One monotonic origin per process, so a fact line can be ordered against the core's own lines without trusting
// a wall clock that the emulator moves under the test.
private val platformFactOriginNanos = SystemClock.elapsedRealtimeNanos()

/**
 * Records that a platform fact reached this process, and what happened to it.
 *
 * # Why the client has to say this
 *
 * The order the platform delivers its facts in cannot be reconstructed after the fact: the trim callback, the
 * activity lifecycle and the screen broadcast arrive on different threads, and the core's own line for a fact is
 * written after the fact has already crossed into Go. Without a line on THIS side, a gap between "the system sent
 * it" and "the core received it" is invisible, and a delivered fact that the core silently dropped looks the same
 * as a fact that was never delivered.
 *
 * Every line carries the pid, the process's monotonic clock, the event name and its value, on one debug tag, so a
 * single `adb logcat -s BoxService` gives the timeline.
 */
private fun recordPlatformFact(event: String, value: Any?) {
    // DEBUG BUILDS ONLY. These lines exist so the delivery order can be read off a device (PW08), and a release
    // build has no reason to write a line per platform fact - on a user's phone that is noise in logcat and a
    // line of state in a log a bug report may carry. `if` on a constant is folded out by the compiler, so the
    // release build carries no branch either; the replay entry point (`scripts/ci/pw08-android-order.sh`) builds
    // and installs a debug APK, which is where the lines are wanted.
    if (!BuildConfig.DEBUG) {
        return
    }
    Log.d(
        TAG,
        "platform-fact pid=${Process.myPid()} t=${SystemClock.elapsedRealtimeNanos() - platformFactOriginNanos}ns " +
            "$event=$value",
    )
}

        @OptIn(DelicateCoroutinesApi::class)
        fun start() = GlobalScope.launch(Dispatchers.Main.immediate) {
            Settings.dataStore.initialize()
            withContext(Dispatchers.IO) {
                Settings.rebuildServiceMode()
                if (Settings.autoRedirect) {
                    // The process may have been alive long enough for the launch-time answer to be
                    // stale (root granted or revoked since). Refresh it now: the TUN construction
                    // that follows reads the cached value and never waits, and this probe makes the
                    // NEXT construction read the current one.
                    requestRootProbe()
                }
            }
            val intent = Intent(Application.application, Settings.serviceClass())
            ContextCompat.startForegroundService(Application.application, intent)
        }

        fun stop() {
            Application.application.sendBroadcast(
                Intent(Action.SERVICE_CLOSE).setPackage(
                    Application.application.packageName,
                ),
            )
        }
    }

    var fileDescriptor: ParcelFileDescriptor? = null

    private val status = MutableLiveData(Status.Stopped)

    // A start can be stopped while it is still inside the Root preparation (status Starting).
    // The blocking bridge call cannot be interrupted, so the start records the generation it
    // began with and re-checks it before publishing Started; a stop bumps the generation and the
    // late start closes whatever it started instead of resurrecting the service.
    private val startGeneration = StartGeneration()

    // The apply request id the bridge is currently running, if any. A Stop cancels it so Go can
    // release the Root preparation and retain the old instance instead of creating a TUN.
    @Volatile
    private var activeApplyRequestId: String? = null

    private fun cancelActiveApply() {
        val requestId = activeApplyRequestId ?: return
        if (this::commandServer.isInitialized) {
            commandServer.cancelServiceChange(requestId)
        }
    }
    private val binder = ServiceBinder(status)
    private val notification = ServiceNotification(status, service)
    private lateinit var commandServer: CommandServer

    // The sink for platform facts (currently memory trims) that the core classifies. Held for the
    // life of the service, exactly like `commandServer`, and created inside the server's lifetime:
    // `NewPlatformEvents(server)` binds the server's StartedService (created with the server, not by
    // start()), and a sink created at construction would be a fact-sink for a server that could
    // still fail to start - a trim delivered into it would then be attributed to a service that
    // never ran. Creating it after `start()` makes the sink's lifetime strictly narrower.
    private lateinit var platformEvents: PlatformEvents
    private val idleModeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // The facts this service reports to the core, and the reason there is no Doze -> pause/wake
    // mapping any more.
    //
    // The core owns the device policy; Android's job is to tell it what is true. What is true is
    // "the screen is off", "the app is in the foreground", "the user unlocked the device" - not
    // "the system entered doze", which is a power-management state that does not describe user
    // interaction. This client used to translate doze into `pause()/wake()` while the core also
    // derived strategy from the platform facts, i.e. two drivers for one decision; the mature
    // client removed that translation for the same reason and reports the facts instead.
    //
    // The facts arrive on the main thread (`ProcessLifecycleOwner`, screen broadcasts) and the core
    // requires them off it, so every call goes through [idleModeScope].
    private val platformFactJobs = mutableListOf<Job>()

    private var receiverRegistered = false
    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Action.SERVICE_CLOSE -> {
                        stopService()
                    }

                    Intent.ACTION_USER_PRESENT -> {
                        // An unlock is the one event that says "the user is here again" without
                        // guessing: the core turns it into a nudge, not into a policy change.
                        if (::platformEvents.isInitialized) {
                            idleModeScope.launch { reportFact("device.wake", "reported") { platformEvents.reportDeviceWake() } }
                        }
                    }
                }
            }
        }

    private fun startCommandServer() {
        AppLanguage.applyCoreLocale(service)
        promoteOOMDraft()
        discardPowerReportDraft()
        val commandServer = checkNotNull(newCommandServer(this, platformInterface))
        try {
            commandServer.start()
        } catch (e: Throwable) {
            commandServer.use { it.goClose() }
            throw e
        }
        commandServer.setPlatformAutoRedirectPreparer(RootAutoRedirectPreparer)
        commandServer.setPlatformAutoRedirectPacketHandler(platformInterface)
        commandServer.setPlatformShellSessionWithStderr(platformInterface)
        this.commandServer = commandServer
        ActiveCoreRuntime.attachCommandServer(commandServer)
        // Created after start() so the sink lives strictly inside the server's lifetime. The call
        // itself binds the server's StartedService, which NewCommandServer already created; what it
        // must not do is exist for a server whose start() threw.
        platformEvents = checkNotNull(newPlatformEvents(commandServer))
        // The kernel owns the last-good transaction (persist active/last-good, repair an interrupted
        // candidate at startup); it only runs when the host names a directory. Recovery-to-last-good
        // stays OFF on purpose: with it on, a failed start silently runs the PREVIOUS document while
        // the service reports Started, and this client has no surface that says "this is not the
        // profile you selected". Persistence without the silent fallback is the part that is safe
        // to enable before that surface exists.
        runCatching {
            commandServer.configureConfigRecovery(
                File(service.filesDir, "config-recovery").absolutePath,
                false,
            )
        }.onFailure { Log.w(TAG, "android: configure config recovery: ${it.message}") }
        // Seed the facts that are already true, then keep them current. Reporting only on change
        // would leave the core with its defaults until the first screen/lifecycle event, and the
        // seed is what makes "screen is off and the app is backgrounded" the starting state instead
        // of an assumption.
        platformFactJobs +=
            idleModeScope.launch {
                reportFact("app.foreground.seed", AppLifecycleObserver.isForeground.value) {
                        platformEvents.setAppForeground(AppLifecycleObserver.isForeground.value)
                    }
                reportFact("screen.seed", AppLifecycleObserver.isScreenOn.value) {
                        platformEvents.setScreenOn(AppLifecycleObserver.isScreenOn.value)
                    }
                platformFactJobs += launch {
                    AppLifecycleObserver.isForeground.collect { foreground ->
                        reportFact("app.foreground", foreground) { platformEvents.setAppForeground(foreground) }
                    }
                }
                platformFactJobs += launch {
                    AppLifecycleObserver.isScreenOn.collect { screenOn ->
                        reportFact("screen.on", screenOn) { platformEvents.setScreenOn(screenOn) }
                    }
                }
            }
    }

    /**
     * Reports one platform fact, swallowing the race with teardown.
     *
     * `PlatformEvents.close()` makes later facts no-ops, so a fact that loses the race is not an
     * error to surface - the same contract the trim path already documents.
     */
    private inline fun reportFact(event: String, value: Any?, crossinline fact: () -> Unit) {
        recordPlatformFact("$event.invoke", value)
        val outcome = runCatching { fact() }
        recordPlatformFact("$event.return", outcome.isSuccess)
        outcome.onFailure { Log.w(TAG, "android: platform fact: ${it.message}") }
    }

    /**
     * Reports an Android trim-memory callback to the core.
     *
     * The platform's own level is passed through **unchanged**. The shared policy classifies it, and
     * a Kotlin-side mapping of `RUNNING_CRITICAL` to a destructive release would be a second
     * decision that the user's Kill Connections setting could not reach - the core asks the started
     * service whether that release is authorized, and downgrades the fact when it is not.
     *
     * `onTrimMemory` is delivered on the main thread; the core requires the fact off it, so it is
     * reported from `idleModeScope` (the same background executor the pause/wake facts use).
     */
    internal fun onTrimMemory(level: Int) {
        // Arrival first, on the platform's own thread: this is the only line that says the SYSTEM delivered the
        // callback, as opposed to the queue below having run it.
        recordPlatformFact("trim.callback", level)
        if (!::platformEvents.isInitialized) {
            recordPlatformFact("trim.dropped", "no-platform-events")
            return
        }
        idleModeScope.launch {
            // A callback can still arrive while the service is being torn down. Close() makes later
            // facts no-ops, so this is a race to swallow rather than an error to surface.
            recordPlatformFact("trim.invoke", level)
            val outcome = runCatching { platformEvents.memoryTrim(level) }
            recordPlatformFact("trim.return", outcome.isSuccess)
            outcome.onFailure { Log.w(TAG, "android: memory trim: ${it.message}") }
        }
    }

    private var lastProfileName = ""

    private suspend fun startService(startGenerationAtEntry: Long) {
        // The task may only be scheduled after a Stop. Do not even enter the bridge in that case:
        // no Go start, no TUN, no transient service.
        if (!startGeneration.isCurrent(startGenerationAtEntry)) {
            status.postValue(Status.Stopped)
            service.stopSelf()
            return
        }
        try {
            val selectedProfileId = Settings.selectedProfile
            if (selectedProfileId == -1L) {
                stopAndAlert(Alert.EmptyConfiguration)
                return
            }

            val profile = ProfileManager.get(selectedProfileId)
            if (profile == null) {
                stopAndAlert(Alert.EmptyConfiguration)
                return
            }

            val content = File(profile.typed.path).readText()
            if (content.isBlank()) {
                stopAndAlert(Alert.EmptyConfiguration)
                return
            }

            lastProfileName = profile.name
            withContext(Dispatchers.Main) {
                notification.show(lastProfileName, R.string.status_starting)
            }

            DefaultNetworkMonitor.start()

            if (Settings.autoRedirect) {
                withContext(Dispatchers.Main) {
                    notification.show(lastProfileName, R.string.status_waiting_root)
                }
            }

            val includePackage: List<String>
            val excludePackage: List<String>
            if (Vendor.isPerAppProxyAvailable() && Settings.perAppProxyEnabled) {
                val appList = Settings.getEffectivePerAppProxyList()
                if (Settings.getEffectivePerAppProxyMode() == Settings.PER_APP_PROXY_INCLUDE) {
                    includePackage = (appList + Application.application.packageName).toList()
                    excludePackage = emptyList()
                } else {
                    includePackage = emptyList()
                    excludePackage = (appList - Application.application.packageName).toList()
                }
            } else {
                includePackage = emptyList()
                excludePackage = emptyList()
            }
            val overrides = OverrideOptions(
                autoRedirect = Settings.autoRedirect,
                includePackage = includePackage,
                excludePackage = excludePackage,
                loopbackAddress = emptyList(),
            )
            val requestId = UUID.randomUUID().toString()
            activeApplyRequestId = requestId
            if (!startGeneration.isCurrent(startGenerationAtEntry)) {
                // The Stop raced the pre-bridge check; the request id is now visible to Stop,
                // but do not enter Go at all.
                activeApplyRequestId = null
                status.postValue(Status.Stopped)
                service.stopSelf()
                return
            }
            val outcomeDocument = try {
                commandServer.applyServiceChangeReportWithRequest(requestId, content, overrides)
            } catch (e: Exception) {
                if (!startGeneration.isCurrent(startGenerationAtEntry)) {
                    closeService()
                    status.postValue(Status.Stopped)
                    service.stopSelf()
                } else {
                    stopAndAlert(Alert.CreateService, rootPreparationErrorText(e.message))
                }
                return
            } finally {
                if (activeApplyRequestId == requestId) {
                    activeApplyRequestId = null
                }
            }
            ActiveCoreRuntime.recordApplyOutcome(content, outcomeDocument)
            val outcome = JSONObject(outcomeDocument)

            if (!startGeneration.isCurrent(startGenerationAtEntry)) {
                // A stop arrived while the bridge was preparing/starting. The request was
                // cancelled; close anything it may have started and do not publish Started.
                closeService()
                status.postValue(Status.Stopped)
                service.stopSelf()
                return
            }
            if (!outcome.optBoolean("ok", false)) {
                val report = outcome.optJSONObject("report")
                val reason = outcome.optString("error").ifEmpty { report?.optString("reason").orEmpty() }
                stopAndAlert(Alert.CreateService, rootPreparationErrorText(reason))
                return
            }

            if (commandServer.needWIFIState()) {
                val wifiPermission =
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                        android.Manifest.permission.ACCESS_FINE_LOCATION
                    } else {
                        android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
                    }
                if (!service.hasPermission(wifiPermission)) {
                    stopAndAlert(Alert.RequestLocationPermission)
                    return
                }
            }

            status.postValue(Status.Started)
            withContext(Dispatchers.Main) {
                notification.show(lastProfileName, R.string.status_started)
            }
            notification.start()
        } catch (e: Exception) {
            stopAndAlert(Alert.StartService, rootPreparationErrorText(e.message))
            return
        }
    }

    override fun serviceStop() {
        cancelActiveApply()
        notification.close()
        status.postValue(Status.Starting)
        val pfd = fileDescriptor
        if (pfd != null) {
            pfd.close()
            fileDescriptor = null
        }
        closeService()
    }

    override fun serviceReload() {
        runBlocking {
            serviceReload0()
        }
    }

    suspend fun serviceReload0() {
        val selectedProfileId = Settings.selectedProfile
        if (selectedProfileId == -1L) {
            stopAndAlert(Alert.EmptyConfiguration)
            return
        }

        val profile = ProfileManager.get(selectedProfileId)
        if (profile == null) {
            stopAndAlert(Alert.EmptyConfiguration)
            return
        }

        val content = File(profile.typed.path).readText()
        if (content.isBlank()) {
            stopAndAlert(Alert.EmptyConfiguration)
            return
        }
        lastProfileName = profile.name
        if (Settings.autoRedirect) {
            withContext(Dispatchers.Main) {
                notification.show(lastProfileName, R.string.status_waiting_root)
            }
        }
        val includePackage: List<String>
        val excludePackage: List<String>
        if (Vendor.isPerAppProxyAvailable() && Settings.perAppProxyEnabled) {
            val appList = Settings.getEffectivePerAppProxyList()
            if (Settings.getEffectivePerAppProxyMode() == Settings.PER_APP_PROXY_INCLUDE) {
                includePackage = (appList + Application.application.packageName).toList()
                excludePackage = emptyList()
            } else {
                includePackage = emptyList()
                excludePackage = (appList - Application.application.packageName).toList()
            }
        } else {
            includePackage = emptyList()
            excludePackage = emptyList()
        }
        val overrides = OverrideOptions(
            autoRedirect = Settings.autoRedirect,
            includePackage = includePackage,
            excludePackage = excludePackage,
            loopbackAddress = emptyList(),
        )
        val requestId = UUID.randomUUID().toString()
        activeApplyRequestId = requestId
        val outcomeDocument = try {
            commandServer.applyServiceChangeReportWithRequest(
                requestId,
                content,
                overrides,
            )
        } catch (e: Exception) {
            stopAndAlert(Alert.CreateService, rootPreparationErrorText(e.message))
            return
        } finally {
            if (activeApplyRequestId == requestId) {
                activeApplyRequestId = null
            }
        }
        ActiveCoreRuntime.recordApplyOutcome(content, outcomeDocument)
        val outcome = JSONObject(outcomeDocument)
        val ok = outcome.optBoolean("ok", false)
        if (!ok) {
            val report = outcome.optJSONObject("report")
            val retained = report?.optBoolean("retained", false) == true
            val reason = outcome.optString("error").ifEmpty { report?.optString("reason").orEmpty() }
            val message = rootPreparationErrorText(reason)
            if (retained) {
                // The daemon kept the previous instance: the client must not stop it just because
                // this reload was refused. Show the reason and leave the running configuration.
                withContext(Dispatchers.Main) {
                    binder.broadcast { callback ->
                        callback.onServiceAlert(Alert.CreateService.ordinal, message)
                    }
                    notification.show(lastProfileName, R.string.status_started)
                }
            } else {
                stopAndAlert(Alert.CreateService, message)
            }
            return
        }

        if (commandServer.needWIFIState()) {
            val wifiPermission =
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    android.Manifest.permission.ACCESS_FINE_LOCATION
                } else {
                    android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
                }
            if (!service.hasPermission(wifiPermission)) {
                stopAndAlert(Alert.RequestLocationPermission)
                return
            }
        }
    }

    override fun getSystemProxyStatus(): SystemProxyStatus = if (service is VPNService) {
        SystemProxyStatus(service.systemProxyAvailable, service.systemProxyEnabled)
    } else {
        SystemProxyStatus(available = false, enabled = false)
    }

    override fun setSystemProxyEnabled(isEnabled: Boolean) {
        serviceReload()
    }

    @RequiresApi(Build.VERSION_CODES.M)

    @OptIn(DelicateCoroutinesApi::class)
    private fun stopService() {
        cancelActiveApply()
        if (status.value == Status.Starting) {
            startGeneration.cancel()
            status.value = Status.Stopping
            notification.close()
            service.stopSelf()
            status.value = Status.Stopped
            return
        }
        if (status.value != Status.Started) return
        status.value = Status.Stopping
        if (receiverRegistered) {
            service.unregisterReceiver(receiver)
            receiverRegistered = false
        }
        notification.close()
        GlobalScope.launch(Dispatchers.IO) {
            val pfd = fileDescriptor
            if (pfd != null) {
                pfd.close()
                fileDescriptor = null
            }
            DefaultNetworkMonitor.stop()
            closeService()
            commandServer.use { it.goClose() }
            ActiveCoreRuntime.detachCommandServer(commandServer)
            discardPowerReportDraft()
            PowerReportManager.refresh()
            Settings.startedByUser = false
            Settings.dataStore.flush()
            withContext(Dispatchers.Main) {
                status.value = Status.Stopped
                service.stopSelf()
            }
        }
    }

    private fun closeService() {
        ActiveCoreRuntime.clearAppliedProfile()
        // Before the CommandServer: PlatformEvents.Close is idempotent, makes every later fact a
        // no-op and waits for a target call already in flight, so no late trim can reach a service
        // that is being closed. Every teardown path goes through here.
        if (::platformEvents.isInitialized) {
            platformEvents.goClose()
        }
        runCatching {
            commandServer.closeService()
        }.onFailure {
            commandServer.setError("android: close service: ${it.message}")
        }
    }

    private suspend fun stopAndAlert(type: Alert, message: String? = null) {
        Settings.startedByUser = false
        Settings.dataStore.flush()
        val pfd = fileDescriptor
        if (pfd != null) {
            pfd.close()
            fileDescriptor = null
        }
        DefaultNetworkMonitor.stop()
        if (::commandServer.isInitialized) {
            closeService()
            commandServer.use { it.goClose() }
            ActiveCoreRuntime.detachCommandServer(commandServer)
        }
        withContext(Dispatchers.Main) {
            if (receiverRegistered) {
                service.unregisterReceiver(receiver)
                receiverRegistered = false
            }
            notification.close()
            binder.broadcast { callback ->
                callback.onServiceAlert(type.ordinal, message)
            }
            status.value = Status.Stopped
            service.stopSelf()
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    @Suppress("SameReturnValue")
    internal fun onStartCommand(): Int {
        if (status.value != Status.Stopped) return Service.START_NOT_STICKY
        status.value = Status.Starting
        notification.show(lastProfileName, R.string.status_starting)

        if (!receiverRegistered) {
            ContextCompat.registerReceiver(
                service,
                receiver,
                IntentFilter().apply {
                    addAction(Action.SERVICE_CLOSE)
                    addAction(Intent.ACTION_USER_PRESENT)
                },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }

        val startGenerationAtEntry = startGeneration.begin()
        GlobalScope.launch(Dispatchers.IO) {
            Settings.startedByUser = true
            try {
                Application.application.setupLibbox()
                startCommandServer()
            } catch (e: Exception) {
                stopAndAlert(Alert.StartCommandServer, e.message)
                return@launch
            }
            startService(startGenerationAtEntry)
        }
        return Service.START_NOT_STICKY
    }

    internal fun onBind(): IBinder = binder

    internal fun onDestroy() {
        // Also covers a service destroyed without a stop/reload path (process teardown, crash
        // handler). Close before the scope is cancelled so an in-flight fact can settle.
        if (::platformEvents.isInitialized) {
            platformEvents.goClose()
        }
        if (::commandServer.isInitialized) {
            ActiveCoreRuntime.detachCommandServer(commandServer)
        }
        ActiveCoreRuntime.clearAppliedProfile()
        idleModeScope.cancel()
        binder.close()
    }

    internal fun onRevoke() {
        stopService()
    }

    internal fun sendNotification(notification: Notification) {
        val channel = "notification-${notification.typeID}"
        val builder =
            NotificationCompat.Builder(service, channel).setShowWhen(false)
                .setContentTitle(notification.title).setContentText(notification.body)
                .setOnlyAlertOnce(true).setSmallIcon(R.drawable.ic_menu)
                .setCategory(NotificationCompat.CATEGORY_EVENT)
                .setPriority(NotificationCompat.PRIORITY_HIGH).setAutoCancel(true)
        if (!notification.subtitle.isNullOrBlank()) {
            builder.setContentInfo(notification.subtitle)
        }
        if (!notification.openURL.isNullOrBlank()) {
            builder.setContentIntent(
                PendingIntent.getActivity(
                    service,
                    0,
                    Intent(
                        service,
                        MainActivity::class.java,
                    ).apply {
                        setAction(Action.OPEN_URL).setData(Uri.parse(notification.openURL))
                        setFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    },
                    ServiceNotification.flags,
                ),
            )
        }
        GlobalScope.launch(Dispatchers.Main) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Application.notification.createNotificationChannel(
                    NotificationChannel(
                        channel,
                        notification.typeName,
                        NotificationManager.IMPORTANCE_HIGH,
                    ),
                )
            }
            Application.notification.notify(notification.identifier, notification.typeID, builder.build())
        }
    }

    internal fun cancelNotification(identifier: String, typeID: Int) {
        GlobalScope.launch(Dispatchers.Main) {
            Application.notification.cancel(identifier, typeID)
        }
    }

    override fun triggerNativeCrash() {
        Thread {
            Thread.sleep(200)
            throw RuntimeException("debug native crash")
        }.start()
    }

    override fun writeDebugMessage(message: String) {
        Log.d("sing-box", message)
    }

    override fun connectSSHAgent(): Int = -1
}
