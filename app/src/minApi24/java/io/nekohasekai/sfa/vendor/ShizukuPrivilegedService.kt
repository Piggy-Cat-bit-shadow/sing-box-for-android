package io.nekohasekai.sfa.vendor

import android.content.pm.PackageInfo
import android.os.Parcel
import android.os.ParcelFileDescriptor
import io.nekohasekai.sfa.bg.IShizukuService
import io.nekohasekai.sfa.bg.ParceledListSlice
import io.nekohasekai.sfa.bg.marshalBinderTransaction
import java.io.IOException

class ShizukuPrivilegedService : IShizukuService.Stub() {

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = marshalBinderTransaction(flags) {
        super.onTransact(code, data, reply, flags)
    }

    override fun destroy() {
        System.exit(0)
    }

    override fun getInstalledPackages(flags: Int, userId: Int): ParceledListSlice<PackageInfo> {
        val allPackages = PrivilegedServiceUtils.getInstalledPackages(flags, userId)
        return ParceledListSlice(allPackages)
    }

    override fun installPackage(apk: ParcelFileDescriptor?, size: Long, userId: Int) {
        if (apk == null) throw IllegalStateException("APK file descriptor is null")
        try {
            PrivilegedServiceUtils.installPackage(apk, size, userId)
        } catch (e: InstallOutcomeUnknownException) {
            // Preserve the marker-bearing message across Binder (subclass is reconstructed as a
            // plain IllegalStateException by Parcel.readException).
            throw IllegalStateException(e.message, e)
        } catch (e: Exception) {
            // Explicit pre-commit/final failure: a normal IllegalStateException, not a transport
            // RemoteException, so the client records a retryable Failed instead of Unknown.
            throw IllegalStateException(e.message ?: e.toString(), e)
        }
    }
}
