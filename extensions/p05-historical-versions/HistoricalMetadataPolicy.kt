/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.history

/** Metadata is authoritative only when it describes the exact request, not a nearby release. */
internal object HistoricalMetadataPolicy {
    // Local-only discriminator carried through the existing App/Download offerType field.
    // Never passed to the Play API. The worker resolves a real offer for every attempt.
    const val REQUEST_OFFER = Int.MIN_VALUE
    data class Library(val packageName: String, val version: Long)
    data class File(val name: String, val kind: String, val bytes: Long)
    private fun validPackage(name: String) = name.length in 1..255 &&
        name.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+"))

    fun requireExact(packageName: String, requested: Long, actualPackage: String, actualVersion: Long,
        offer: Int, dependencySize: Long, dependencySdk: Int, libraries: List<Library>, packages: List<String>,
        unsupportedAssets: Boolean, files: List<File>) {
        require(validPackage(packageName) && requested > 0 && actualPackage == packageName && actualVersion == requested)
        require(offer > 0 && dependencySize > 0 && dependencySdk > 0 && !unsupportedAssets)
        require(libraries.size <= 64 && libraries.all { validPackage(it.packageName) && it.packageName != packageName && it.version > 0 })
        require(libraries.map { it.packageName }.distinct().size == libraries.size)
        require(packages.all { name -> libraries.any { it.packageName == name } })
        requireInventory(files)
    }

    private fun requireInventory(files: List<File>) {
        require(files.size in 1..256 && files.count { it.kind == "BASE" } == 1)
        require(files.all { it.kind in setOf("BASE", "SPLIT") && it.bytes in 1..(32L * 1024 * 1024 * 1024) &&
            it.name.length in 1..255 && it.name.endsWith(".apk") && it.name.none { c -> c == '/' || c == '\\' || c.isISOControl() } })
        require(files.map { it.name.lowercase(java.util.Locale.ROOT) }.distinct().size == files.size)
    }

    fun requireDelivery(requested: Long, served: Long, expected: List<File>, actual: List<File>) {
        require(requested > 0 && served == requested)
        requireInventory(expected); requireInventory(actual)
        require(expected.toSet() == actual.toSet())
    }
}
