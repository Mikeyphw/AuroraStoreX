/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.aurora.store.aurx.verification

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipFile

internal data class ApkManifest(
    val packageName: String,
    val versionCode: Long,
    val split: String?,
    val feature: Boolean,
    val configFor: String?,
    val usesSplit: String?,
    val minSdk: Int?,
    val targetSdk: Int?,
    val splitRequired: Boolean,
    val requiredTypes: Set<String>,
    val splitTypes: Set<String>
)

/** Bounded parser of the signed binary manifest; never reads textual XML or resolves resources. */
internal object BinaryApkManifest {
    private const val ANDROID = "http://schemas.android.com/apk/res/android"
    private const val MAX_MANIFEST = 4 * 1024 * 1024
    private const val MAX_STRINGS = 100_000
    private const val MAX_ENTRIES = 65_534
    private const val MAX_CENTRAL_DIRECTORY = 32 * 1024 * 1024
    private const val MAX_DEPTH = 128
    private const val STRING = 3
    private const val INT = 16
    private const val HEX = 17
    private const val BOOL = 18
    private val identityAttributes = mapOf(
        "name" to 0x01010003,
        "versionCode" to 0x0101021b,
        "versionCodeMajor" to 0x01010576,
        "minSdkVersion" to 0x0101020c,
        "targetSdkVersion" to 0x01010270
    )

    /** Reject oversized central directories, ZIP64 and multi-disk ZIPs before ZipFile allocates. */
    private fun checkZipDirectory(file: File) {
        RandomAccessFile(file, "r").use { input ->
            val size = minOf(input.length(), 65557L).toInt()
            require(size >= 22)
            val tail = ByteArray(size)
            input.seek(input.length() - size)
            input.readFully(tail)
            val reader = Reader(tail)
            val end = (size - 22 downTo 0).firstOrNull { p ->
                reader.i32(p) == 0x06054b50 && reader.u16(p + 20) == size - p - 22
            } ?: error("Missing ZIP end record")
            require(reader.u16(end + 4) == 0 && reader.u16(end + 6) == 0)
            val count = reader.u16(end + 10)
            require(count in 1..MAX_ENTRIES && reader.u16(end + 8) == count)
            val centralSize = reader.i32(end + 12).toLong() and 0xffffffffL
            val centralStart = reader.i32(end + 16).toLong() and 0xffffffffL
            require(centralSize in (count * 46L)..MAX_CENTRAL_DIRECTORY.toLong())
            require(centralStart + centralSize == input.length() - size + end)
        }
    }

    fun read(file: File): ApkManifest {
        checkZipDirectory(file)
        return ZipFile(file).use { zip ->
            val names = HashSet<String>()
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                require(names.size < MAX_ENTRIES && names.add(entry.name)) { "Duplicate or excess ZIP entries" }
            }
            val entry = requireNotNull(zip.getEntry("AndroidManifest.xml")) { "Missing manifest" }
            require(!entry.isDirectory && entry.size in 8L..MAX_MANIFEST.toLong())
            val bytes = zip.getInputStream(entry).use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    require(out.size() <= MAX_MANIFEST - n)
                    out.write(buffer, 0, n)
                }
                out.toByteArray()
            }
            require(bytes.size.toLong() == entry.size)
            parse(bytes)
        }
    }

    private class Reader(val bytes: ByteArray) {
        private val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun u8(p: Int): Int = bytes[p].toInt() and 255
        fun u16(p: Int): Int = buf.getShort(p).toInt() and 65535
        fun i32(p: Int): Int = buf.getInt(p)
        fun positive(p: Int): Int = i32(p).also { require(it >= 0) }
        fun chunk(p: Int, limit: Int): Chunk {
            require(p >= 0 && p <= limit - 8)
            val header = u16(p + 2)
            val size = positive(p + 4)
            require(header >= 8 && size >= header && size <= limit - p && size % 4 == 0)
            return Chunk(u16(p), p, header, p + size)
        }
    }

    private data class Chunk(val type: Int, val start: Int, val header: Int, val end: Int)
    private data class Attribute(val type: Int, val data: Int, val text: String?)
    private data class Element(val namespace: String?, val name: String)

    private class Pool(private val r: Reader, private val c: Chunk) {
        private val count = r.positive(c.start + 8)
        private val styles = r.positive(c.start + 12)
        private val utf8 = r.i32(c.start + 16) and 256 != 0
        private val start = r.positive(c.start + 20)
        private val styleStart = r.positive(c.start + 24)
        private val limit = if (styleStart == 0) c.end else c.start + styleStart
        private val cache = HashMap<Int, String>()
        private var decodedUnits = 0

        init {
            require(c.header >= 28 && count <= MAX_STRINGS && styles <= MAX_STRINGS)
            require(start >= c.header + (count + styles) * 4 && start <= c.end - c.start)
            require(styleStart == 0 || styleStart in start..(c.end - c.start))
            require(styles == 0 || styleStart != 0)
        }

        fun optional(index: Int): String? = if (index == -1) null else get(index)

        fun get(index: Int): String {
            require(index in 0 until count)
            return cache.getOrPut(index) {
                val offset = r.positive(c.start + c.header + index * 4)
                require(offset < limit - c.start - start)
                var p = c.start + start + offset
                fun len8(): Int {
                    require(p < limit)
                    val first = r.u8(p++)
                    if (first and 128 == 0) return first
                    require(p < limit)
                    return ((first and 127) shl 8) or r.u8(p++)
                }
                fun len16(): Int {
                    require(p <= limit - 2)
                    val first = r.u16(p)
                    p += 2
                    if (first and 32768 == 0) return first
                    require(p <= limit - 2)
                    val second = r.u16(p)
                    p += 2
                    return ((first and 32767) shl 16) or second
                }
                val units = if (utf8) len8() else len16()
                require(units <= 65536 && decodedUnits <= MAX_MANIFEST - units)
                decodedUnits += units
                val length = if (utf8) len8() else units * 2
                val terminator = if (utf8) 1 else 2
                require(length <= limit - p - terminator)
                require(r.u8(p + length) == 0 && (utf8 || r.u8(p + length + 1) == 0))
                val charset = if (utf8) Charsets.UTF_8 else Charsets.UTF_16LE
                val value = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(r.bytes, p, length)).toString()
                require(value.length == units && '\u0000' !in value)
                value
            }
        }
    }

    fun parse(bytes: ByteArray): ApkManifest {
        require(bytes.size in 8..MAX_MANIFEST)
        val r = Reader(bytes)
        val xml = r.chunk(0, bytes.size)
        require(xml.type == 3 && xml.header == 8 && xml.end == bytes.size)
        var pool: Pool? = null
        var resourceIds: IntArray? = null
        var root: Map<Pair<String?, String>, Attribute>? = null
        var sdk: Map<Pair<String?, String>, Attribute>? = null
        var uses: Map<Pair<String?, String>, Attribute>? = null
        val stack = ArrayList<Element>()
        val namespaces = ArrayList<Pair<Int, Int>>()
        var done = false
        var p = xml.header
        while (p < xml.end) {
            val c = r.chunk(p, xml.end)
            when (c.type) {
                1 -> {
                    require(pool == null && root == null && c.header >= 28)
                    pool = Pool(r, c)
                }
                0x0180 -> {
                    require(pool != null && root == null && resourceIds == null && c.header == 8)
                    val count = (c.end - p - 8) / 4
                    require(count <= MAX_STRINGS)
                    resourceIds = IntArray(count) { r.i32(p + 8 + it * 4) }
                }
                0x0100, 0x0101 -> {
                    val strings = requireNotNull(pool)
                    require(c.header == 16 && c.end - p == 24)
                    val pair = r.i32(p + 16) to r.i32(p + 20)
                    strings.optional(pair.first)
                    strings.get(pair.second)
                    if (c.type == 0x0100) {
                        require(!done && namespaces.size < MAX_DEPTH)
                        namespaces.add(pair)
                    } else {
                        require(namespaces.isNotEmpty() && namespaces.removeAt(namespaces.lastIndex) == pair)
                    }
                }
                0x0102 -> {
                    val strings = requireNotNull(pool)
                    require(!done && stack.size < MAX_DEPTH && c.header == 16 && c.end - p >= 36)
                    val element = Element(strings.optional(r.i32(p + 16)), strings.get(r.i32(p + 20)))
                    val start = r.u16(p + 24)
                    val stride = r.u16(p + 26)
                    val count = r.u16(p + 28)
                    require(start >= 20 && stride == 20 && count <= 4096)
                    val first = p + 16 + start
                    require(first <= c.end && count <= (c.end - first) / stride)
                    val attrs = HashMap<Pair<String?, String>, Attribute>()
                    for (i in 0 until count) {
                        val a = first + i * stride
                        val nameIndex = r.i32(a + 4)
                        val key = strings.optional(r.i32(a)) to strings.get(nameIndex)
                        val resourceId = resourceIds?.getOrNull(nameIndex) ?: 0
                        val expected = identityAttributes[key.second]
                        if (key.first == ANDROID && expected != null) require(resourceId == expected)
                        val mapped = identityAttributes.entries.firstOrNull { it.value == resourceId }
                        if (mapped != null) require(key.first == ANDROID && key.second == mapped.key)
                        val raw = strings.optional(r.i32(a + 8))
                        require(r.u16(a + 12) == 8 && r.u8(a + 14) == 0)
                        val type = r.u8(a + 15)
                        val data = r.i32(a + 16)
                        val value = if (type == STRING) strings.get(data) else null
                        require(type != STRING || raw == null || raw == value)
                        require(attrs.put(key, Attribute(type, data, value)) == null)
                    }
                    if (stack.isEmpty()) {
                        require(root == null && element == Element(null, "manifest"))
                        root = attrs
                    } else if (stack.size == 1 && element.namespace == null) {
                        when (element.name) {
                            "uses-sdk" -> {
                                require(sdk == null)
                                sdk = attrs
                            }
                            "uses-split" -> {
                                require(uses == null)
                                uses = attrs
                            }
                        }
                    }
                    stack.add(element)
                }
                0x0103 -> {
                    val strings = requireNotNull(pool)
                    require(c.header == 16 && c.end - p == 24 && stack.isNotEmpty())
                    val element = Element(strings.optional(r.i32(p + 16)), strings.get(r.i32(p + 20)))
                    require(stack.removeAt(stack.lastIndex) == element)
                    if (stack.isEmpty()) done = true
                }
                0x0104 -> require(stack.isNotEmpty() && c.header == 16 && c.end - p >= 28)
                else -> error("Unsupported binary XML chunk")
            }
            p = c.end
        }
        require(done && stack.isEmpty() && namespaces.isEmpty())
        val attrs = requireNotNull(root)
        fun text(a: Map<Pair<String?, String>, Attribute>, ns: String?, name: String): String? =
            a[ns to name]?.let { require(it.type == STRING); requireNotNull(it.text) }
        fun number(a: Map<Pair<String?, String>, Attribute>, name: String): Int? =
            a[ANDROID to name]?.let { require(it.type == INT || it.type == HEX); it.data }
        fun bool(name: String): Boolean = attrs[ANDROID to name]?.let {
            require(it.type == BOOL && (it.data == 0 || it.data == -1 || it.data == 1)); it.data != 0
        } ?: false
        fun types(name: String): Set<String> = text(attrs, ANDROID, name)?.let { raw ->
            val values = raw.split(',').map { it.trim() }
            require(values.all { it.matches(Regex("[A-Za-z0-9_.-]{1,128}")) } && values.distinct().size == values.size)
            values.toSet()
        } ?: emptySet()
        val pkg = requireNotNull(text(attrs, null, "package"))
        val low = requireNotNull(number(attrs, "versionCode")).toLong() and 0xffffffffL
        val major = number(attrs, "versionCodeMajor") ?: 0
        require(major >= 0)
        val version = (major.toLong() shl 32) or low
        require(version > 0)
        val split = text(attrs, null, "split")
        val config = text(attrs, null, "configForSplit")
        val dependency = uses?.let { requireNotNull(text(it, ANDROID, "name")) }
        val min = sdk?.let { number(it, "minSdkVersion") }
        val target = sdk?.let { number(it, "targetSdkVersion") }
        require(min == null || min > 0)
        require(target == null || target > 0)
        return ApkManifest(pkg, version, split, bool("isFeatureSplit"), config, dependency,
            min, target, bool("isSplitRequired"), types("requiredSplitTypes"), types("splitTypes"))
    }
}
