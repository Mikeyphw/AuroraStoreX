/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.history
import com.aurora.store.aurx.verification.SigningLineagePolicy as L
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

fun main() {
    val a = "a".repeat(64); val b = "b".repeat(64); val c = "c".repeat(64)
    val old = L.Evidence(setOf(a))
    var cases = 0
    for (api in listOf(23,27,28,35,36)) for (data in listOf(false,true)) for (rollback in listOf(false,true)) {
        val newer = L.Evidence(setOf(b), listOf(L.Node(a,data,rollback),L.Node(b,true,true)))
        check(L.permits(api,old,newer,false) == (api >= 28 && data)); cases++
        check(!L.permits(api,old,newer,true)); cases++
        check(L.permits(api,newer,old,true) == (api >= 28 && rollback && data)); cases++
        check(!L.permits(api,newer,old,false)); cases++
        check(L.permits(api,newer,newer,true)); cases++
        check(L.permits(api,newer,newer,false)); cases++
    }
    val chain = L.Evidence(setOf(c),listOf(L.Node(a,true,true),L.Node(b,true,true),L.Node(c,true,true)))
    val prefix = L.Evidence(setOf(b),listOf(L.Node(a,true,true),L.Node(b,true,true)))
    val fork = L.Evidence(setOf(b),listOf(L.Node("d".repeat(64),true,true),L.Node(b,true,true)))
    for ((x,y,want) in listOf(Triple(prefix,chain,true),Triple(fork,chain,false),Triple(old,chain,true),
        Triple(L.Evidence(setOf(b,c)),chain,false),Triple(old,L.Evidence(setOf(c),listOf(L.Node(a,true,true),L.Node(c,true,true),L.Node(c,true,true))),false),
        Triple(old,L.Evidence(setOf(c),listOf(L.Node(a,true,true),L.Node(b,true,true))),false),Triple(old,L.Evidence(setOf(c)),false))) {
        check(L.permits(36,x,y,false)==want); cases++
    }
    println("Signing lineage cases: $cases")
}
