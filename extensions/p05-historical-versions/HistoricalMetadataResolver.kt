/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.history

import com.aurora.gplayapi.PlayClient
import com.aurora.gplayapi.model.AppFile
import com.aurora.gplayapi.model.App
import com.aurora.store.data.room.download.SharedLib

/** Same client lane for full details and full-file delivery; no implicit fallback or stale URL. */
internal object HistoricalMetadataResolver {
    data class Result(val files: List<AppFile>, val libraries: List<SharedLib>)
    private fun inventory(files: List<AppFile>) = files.map { HistoricalMetadataPolicy.File(it.name, it.type.name, it.size) }

    private fun validate(app: App, packageName: String, version: Long, leaf: Boolean) {
        val deps = app.dependencies
        val libraries = deps.dependentLibraries.map { HistoricalMetadataPolicy.Library(it.packageName, it.versionCode) }
        require(!leaf || libraries.isEmpty())
        HistoricalMetadataPolicy.requireExact(packageName, version, app.packageName, app.versionCode,
            app.offerType, deps.totalSize, deps.targetSDK, libraries, deps.dependentPackages,
            app.assetPacks.isNotEmpty() || deps.assetModuleNames.isNotEmpty(), inventory(app.fileList))
    }

    @Suppress("DEPRECATION")
    private suspend fun exactDetails(client: PlayClient, packageName: String, version: Long, leaf: Boolean = false): App {
        val primary = client.apps.details(packageName)
        try {
            validate(primary, packageName, version, leaf)
            return primary
        } catch (_: IllegalArgumentException) { /* Try the independent metadata lane. */ }
        // Account-only legacy details can return a different served release. It is not a
        // historical selector: accept only independently exact complete metadata, never merge fields.
        val alternate = client.apps.fdfeDetails(packageName)
        validate(alternate, packageName, version, leaf)
        return alternate
    }

    suspend fun resolve(client: PlayClient, packageName: String, version: Long): Result {
        val exact = exactDetails(client, packageName, version)
        val libraries = exact.dependencies.dependentLibraries.map { HistoricalMetadataPolicy.Library(it.packageName, it.versionCode) }
        val delivery = client.delivery.resolveDelivery(packageName, version, exact.offerType, patchFormats = emptyList())
        HistoricalMetadataPolicy.requireDelivery(version, delivery.versionCode, inventory(exact.fileList), inventory(delivery.files))
        require(delivery.downloadAuthCookies.isEmpty() && delivery.encryption == null && !delivery.forwardLocked)
        require(delivery.files.all { it.url.isNotBlank() && it.patch == null })
        // Each library is a distinct exact release; details must match that version too. Refuse
        // nested prerequisites rather than flattening an incomplete chain.
        val resolved = libraries.map { library ->
            val metadata = exactDetails(client, library.packageName, library.version, leaf = true)
            val files = client.delivery.resolveDelivery(library.packageName, library.version, metadata.offerType, patchFormats = emptyList())
            HistoricalMetadataPolicy.requireDelivery(library.version, files.versionCode, inventory(metadata.fileList), inventory(files.files))
            require(files.downloadAuthCookies.isEmpty() && files.encryption == null && !files.forwardLocked)
            require(files.files.all { it.url.isNotBlank() && it.patch == null })
            SharedLib(library.packageName, library.version, files.files)
        }
        return Result(delivery.files, resolved)
    }
}
