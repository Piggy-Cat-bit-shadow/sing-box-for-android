package io.nekohasekai.sfa.bg

import android.app.Service
import android.content.Intent
import io.nekohasekai.libbox.Notification

class ProxyService :
    Service(),
    PlatformInterfaceWrapper {
    private val service = BoxService(this, this)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = service.onStartCommand()

    // Same contract as VPNService: forward the platform's own level, never a derived one.
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        service.onTrimMemory(level)
    }

    override fun onBind(intent: Intent) = service.onBind()

    override fun onDestroy() = service.onDestroy()

    override fun sendNotification(notification: Notification) = service.sendNotification(notification)

    override fun cancelNotification(identifier: String, typeID: Int) = service.cancelNotification(identifier, typeID)
    // Upstream's App Store builds disable the loopback address; an APK install is never one.
    override fun underAppStore(): Boolean = false}
