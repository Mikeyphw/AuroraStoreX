/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.history

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Process
import com.aurora.store.aurx.installation.ExternalInstallPolicy
import com.aurora.store.aurx.installation.ManagedPrivilegedCommands
import rikka.shizuku.Shizuku

internal object DowngradeCapability {
    fun backend(value: DowngradeAuthorizationPolicy.Backend): ExternalInstallPolicy.Backend = when (value) {
        DowngradeAuthorizationPolicy.Backend.ROOT -> ExternalInstallPolicy.Backend.ROOT
        DowngradeAuthorizationPolicy.Backend.SHIZUKU -> ExternalInstallPolicy.Backend.SHIZUKU
    }

    @Suppress("DEPRECATION")
    fun requireAvailable(context: Context, target: DowngradeAuthorizationPolicy.Target): Int {
        require(Build.VERSION.SDK_INT >= 26 && target.baseline.user == 0 && Process.myUid() / 100_000 == 0)
        if (target.backend == DowngradeAuthorizationPolicy.Backend.SHIZUKU) {
            require(Shizuku.pingBinder() && Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED)
        }
        val app = context.packageManager.getApplicationInfo(target.packageName, 0)
        require(app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0)
        val debuggable = app.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        fun probe(vararg args: String): String {
            val reply = ManagedPrivilegedCommands.execute(backend(target.backend), args.toList(), null)
            require(reply.exit == 0 && reply.stderr.isBlank())
            return reply.stdout
        }
        val uid = requireNotNull(probe("id", "-u").trim().toIntOrNull())
        val debugBuild = Build.TYPE in setOf("userdebug", "eng") && probe("getprop", "ro.debuggable").trim() == "1"
        check(DowngradeCapabilityPolicy.allows(target.backend, Build.VERSION.SDK_INT, target.baseline.user,
            debuggable, uid, probe("pm", "help"), probe("pm", "list", "users"), debugBuild)) {
            "Downgrade backend capability unavailable"
        }
        return uid
    }
}
