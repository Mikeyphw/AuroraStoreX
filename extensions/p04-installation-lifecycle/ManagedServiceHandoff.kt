/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.installation

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import com.aurora.services.IPrivilegedCallback
import com.aurora.services.IPrivilegedService
import com.aurora.store.BuildConfig
import com.aurora.store.data.installer.ServiceInstaller
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One connection and one callback binder per durable submission. No method fallback after dispatch. */
internal class ManagedServiceHandoff(private val context: Context) {
    suspend fun submit(packageName: String, files: List<File>, uris: List<Uri>): Int? {
        require(files.isNotEmpty() && files.size == uris.size)
        @Suppress("DEPRECATION")
        val serviceUid = context.packageManager.getApplicationInfo(ServiceInstaller.PRIVILEGED_EXTENSION_PACKAGE_NAME, 0).uid
        val connection = CompletableDeferred<IPrivilegedService?>()
        val result = CompletableDeferred<Int?>()
        val callback = object : IPrivilegedCallback.Stub() {
            override fun handleResult(packageNameFromService: String, returnCode: Int) {
                if (Binder.getCallingUid() == serviceUid && packageNameFromService == packageName && returnCode in 0..8) {
                    result.complete(returnCode)
                }
            }
            override fun handleResultX(packageNameFromService: String, returnCode: Int, extra: String?) {
                if (Binder.getCallingUid() == serviceUid && packageNameFromService == packageName && returnCode in 0..8) {
                    result.complete(returnCode)
                }
            }
        }
        val binding = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (name.packageName == ServiceInstaller.PRIVILEGED_EXTENSION_PACKAGE_NAME) {
                    connection.complete(IPrivilegedService.Stub.asInterface(binder))
                } else connection.complete(null)
            }
            override fun onServiceDisconnected(name: ComponentName) {
                connection.complete(null)
                result.complete(null)
            }
        }
        val intent = Intent(ServiceInstaller.PRIVILEGED_EXTENSION_SERVICE_INTENT)
            .setPackage(ServiceInstaller.PRIVILEGED_EXTENSION_PACKAGE_NAME)
        var bound = false
        try {
            // Record binding before the suspension returns, so cancellation cannot leak it.
            withContext(Dispatchers.Main + NonCancellable) {
                bound = context.bindService(intent, binding, Context.BIND_AUTO_CREATE)
            }
            if (!bound) return null
            val service = withTimeoutOrNull(30_000L) { connection.await() } ?: return null
            if (!service.hasPrivilegedPermissions()) return null
            // URI-only protocol is supported by the upstream service. Do not offer mutable
            // cache paths or retry a different method after a possibly delivered Binder call.
            service.installSplitPackageX(packageName, uris,
                ServiceInstaller.ACTION_INSTALL_REPLACE_EXISTING, BuildConfig.APPLICATION_ID, callback)
            return withTimeoutOrNull(120_000L) { result.await() }
        } finally {
            if (bound) withContext(Dispatchers.Main + NonCancellable) {
                runCatching { context.unbindService(binding) }
            }
        }
    }
}
