package io.nekohasekai.sfa.vendor

import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.os.Process
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.File
import java.io.IOException

object ShizukuInstaller {

    private const val SHIZUKU_PERMISSION_REQUEST_CODE = 1001

    fun isAvailable(): Boolean = try {
        Shizuku.pingBinder()
    } catch (e: Exception) {
        false
    }

    fun checkPermission(): Boolean = try {
        if (Shizuku.isPreV11()) {
            false
        } else {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }
    } catch (e: Exception) {
        false
    }

    fun requestPermission() {
        if (!isAvailable()) return
        if (!Shizuku.isPreV11()) {
            Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
        }
    }

    private fun isRunningAsRoot(): Boolean = try {
        Shizuku.getUid() == 0
    } catch (e: Exception) {
        false
    }

    suspend fun install(apkFile: File): Unit = withContext(Dispatchers.IO) {
        if (!isAvailable()) {
            throw IOException("Shizuku is not installed or not running")
        }
        if (!checkPermission()) {
            throw SecurityException("Shizuku permission not granted")
        }
        val service = try {
            ShizukuPrivilegedServiceClient.getService()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IOException(e.message ?: "Unable to connect to Shizuku service", e)
        }
        val userId = if (isRunningAsRoot()) Process.myUserHandle().hashCode() else 0
        try {
            ParcelFileDescriptor.open(apkFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                service.installPackage(pfd, apkFile.length(), userId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            // A dead binder or a revoked grant invalidates the cached user service: drop it so the
            // next attempt (after the user restores Shizuku) binds a fresh one.
            ShizukuPrivilegedServiceClient.reset()
            throw IllegalStateException(e.message ?: "Shizuku install failed", e)
        }
    }
}
