/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.download

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Bounds each response before any payload bytes are committed to a partial file. */
internal object TransferPolicy {
    const val MAX_BYTES = 8L * 1024 * 1024 * 1024
    private val range = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)")

    data class Plan(val offset: Long, val total: Long)

    class InvalidResponse : IOException("Inconsistent download response")
    class IncompleteResponse(cause: IOException? = null) : IOException("Download response ended early", cause)

    fun singleHeader(values: List<String>): String? {
        if (values.size > 1) throw InvalidResponse()
        return values.singleOrNull()
    }

    fun plan(
        offset: Long,
        status: Int,
        contentRange: String?,
        length: Long,
        encoding: String?,
        expected: Long?,
        maximum: Long
    ): Plan {
        fun valid(ok: Boolean) {
            if (!ok) throw InvalidResponse()
        }
        valid(maximum in 1..MAX_BYTES && offset in 0..maximum && length >= -1)
        valid(expected == null || expected in 1..maximum)
        valid(encoding == null || encoding.equals("identity", ignoreCase = true))
        val result = when (status) {
            200 -> {
                valid(contentRange == null)
                val total = expected ?: length
                valid(total in 1..maximum && (length == -1L || length == total))
                Plan(0, total)
            }
            206 -> {
                val match = contentRange?.let(range::matchEntire) ?: throw InvalidResponse()
                val start = match.groupValues[1].toLongOrNull() ?: throw InvalidResponse()
                val end = match.groupValues[2].toLongOrNull() ?: throw InvalidResponse()
                val total = match.groupValues[3].toLongOrNull() ?: throw InvalidResponse()
                valid(offset > 0 && start == offset && total in 1..maximum)
                valid(start < total && end == total - 1)
                valid(expected == null || expected == total)
                valid(length == -1L || length == total - start)
                Plan(start, total)
            }
            else -> throw InvalidResponse()
        }
        return result
    }

    /** Pre-write bound, including a final read to detect excess data before promotion. */
    suspend fun copy(
        input: InputStream,
        output: OutputStream,
        plan: Plan,
        checkpoint: suspend () -> Unit,
        progress: suspend (Long) -> Unit
    ) {
        require(plan.offset in 0 until plan.total && plan.total <= MAX_BYTES)
        val buffer = ByteArray(64 * 1024)
        var remaining = plan.total - plan.offset
        while (true) {
            checkpoint()
            val n = try {
                input.read(buffer, 0, minOf(buffer.size.toLong(), remaining + 1).toInt())
            } catch (failure: IOException) {
                throw IncompleteResponse(failure)
            }
            if (n < 0) break
            if (n == 0 || n.toLong() > remaining) throw InvalidResponse()
            checkpoint()
            output.write(buffer, 0, n)
            remaining -= n
            progress(n.toLong())
        }
        if (remaining != 0L) throw IncompleteResponse()
    }

    fun validName(name: String): Boolean = name.length in 1..255 &&
        name.matches(Regex("[A-Za-z0-9_][A-Za-z0-9_.+-]*")) &&
        listOf(".tmp", ".identity", ".patch", ".patched").none { name.endsWith(it, ignoreCase = true) }

    fun validPackage(name: String): Boolean = name.length in 1..255 &&
        name.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))
}
