/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.download

import android.content.Context
import com.aurora.store.data.installer.AMInstaller
import com.aurora.store.data.installer.MicroGInstaller
import com.aurora.store.data.installer.NativeInstaller
import com.aurora.store.data.installer.RootInstaller
import com.aurora.store.data.installer.ServiceInstaller
import com.aurora.store.data.installer.SessionInstaller
import com.aurora.store.data.installer.ShizukuInstaller
import com.aurora.store.data.room.download.Download
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** Conservative inspection only: never selects a backend, requests root, or abandons a session. */
@Singleton
class DownloadInstallerOwnership @Inject constructor(
    @ApplicationContext private val context: Context,
    session: SessionInstaller,
    native: NativeInstaller,
    root: RootInstaller,
    service: ServiceInstaller,
    am: AMInstaller,
    shizuku: ShizukuInstaller,
    microG: MicroGInstaller
) {
    private val backends = listOf(session, native, root, service, am, shizuku, microG)

    internal fun owns(packageName: String, download: Download? = null): Boolean = runCatching {
        val packages = setOf(packageName) + download?.sharedLibs.orEmpty().map { it.packageName }
        context.packageManager.packageInstaller.mySessions.any { it.appPackageName == null || it.appPackageName in packages } ||
            backends.any { backend -> packages.any { backend.isAlreadyQueued(it) } }
    }.getOrDefault(true)
}
