/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.history

import com.aurora.store.aurx.installation.PrivilegedInstallPolicy as P
import com.aurora.store.aurx.installation.ExternalInstallPolicy as E
import com.aurora.store.aurx.history.DowngradeAuthorizationPolicy as A
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    val help = "  install-create [-lrtsfdg]\n    -d: allow version code downgrade (debuggable packages only)\n    --pkg: expected package\n    --referrer: URI"
    val users = "Users:\n\tUserInfo{0:Owner:13} running\n"
    var capability = 0
    for (backend in A.Backend.entries) for (api in listOf(23,25,26,36)) for (user in listOf(0,10))
        for (debug in listOf(false,true)) for (debugBuild in listOf(false,true)) for (uid in listOf(null,0,1000,2000,10000))
            for (h in listOf(help, help.replace("-d:","-x:"), help.replace("--referrer", "other"), ""))
                for (u in listOf(users, users+"UserInfo{10:Work:30} running\n", "Users:\n", users+"unknown")) {
                    val expected = api >= 26 && user == 0 && (debug || debugBuild) && h == help && u == users &&
                        (uid == 0 || backend == A.Backend.SHIZUKU && uid == 2000)
                    check(DowngradeCapabilityPolicy.allows(backend,api,user,debug,uid,h,u,debugBuild) == expected)
                    capability++
                }
    val target = A.Target("com.example.app", 12, 100, "a".repeat(64), "a".repeat(64), A.Backend.ROOT,
        A.Baseline(15,listOf("b".repeat(64)),listOf("c".repeat(64)),10,20,0))
    val nonce = "d".repeat(32)
    val tag = P.RecoveryTag(target.packageName, nonce)
    val now = 10000L
    val modes = listOf("ok", "no-approval", "expired", "receipt-write-lost", "owner-write-lost", "create-reply-lost", "writing-write-lost",
        "write-failure", "baseline-changed", "backend-changed", "commit-marker-lost", "commit-reply-lost", "commit-refused", "ack-write-lost")
    for (mode in modes) {
        var receipt = A.approve(A.challenge(target,now),target,now)
        if (mode == "no-approval") receipt = null
        var step: P.Step? = null
        val commands = mutableListOf<String>()
        val events = mutableListOf<String>()
        val result = runCatching { P.install(0,listOf(P.Artifact(null,1)),{ next,_ ->
            if (next == P.Step.CREATING) {
                receipt = A.consume(receipt,target,nonce,if (mode == "expired") now+A.TTL_MS+1 else now)
                check(receipt != null)
                events += "consumed"
                if (mode == "receipt-write-lost") throw IOException("uncertain consent write")
            }
            step = next; events += next.name
            if (mode == "owner-write-lost" && next == P.Step.CREATING || mode == "writing-write-lost" && next == P.Step.WRITING ||
                mode == "commit-marker-lost" && next == P.Step.COMMITTING || mode == "ack-write-lost" && next == P.Step.COMMIT_ACK) throw IOException("uncertain owner write")
            true
        },{ argv, writer ->
            val command = argv[1]; commands += command; events += command
            when(command) {
                "install-create" -> { check("-d" in argv && tag.uri in argv && step == P.Step.CREATING && receipt?.operationNonce == nonce)
                    if (mode == "create-reply-lost") throw IOException("unknown create")
                    P.Reply(0,"Success: created install session [17]") }
                "install-write" -> { val sink=ByteArrayOutputStream(); checkNotNull(writer)(sink); check(sink.size()==1)
                    P.Reply(if(mode=="write-failure") 1 else 0,"Success: streamed 1 bytes") }
                "install-commit" -> { check(step == P.Step.COMMITTING && receipt?.state == A.State.CONSUMED)
                    if(mode=="commit-reply-lost") throw IOException("unknown commit")
                    P.Reply(if(mode=="commit-refused") 1 else 0,"Success") }
                "install-abandon" -> P.Reply(0,"Success")
                else -> error("unexpected command")
            }
        },{_,out->out.write(7)},tag,downgrade=true,beforeCommit={
            check(receipt?.operationNonce==nonce)
            check(mode !in setOf("baseline-changed","backend-changed"))
            events += "rechecked"
        }) }
        check((result.getOrNull()==true)==(mode=="ok")) { "$mode $events" }
        val noCreate = mode in setOf("no-approval","expired","receipt-write-lost","owner-write-lost")
        check(("install-create" !in commands)==noCreate) { "$mode $events" }
        val commits = mode in setOf("ok","commit-reply-lost","commit-refused","ack-write-lost")
        check(("install-commit" in commands)==commits) { "$mode $events" }
        check(("install-abandon" in commands)==(mode in setOf("write-failure","baseline-changed","backend-changed"))) { "$mode $events" }
        check(A.consume(receipt,target,"e".repeat(32),now)==null)
        if (step == P.Step.COMMITTING || step == P.Step.COMMIT_ACK) check(!E.safeToRelease(E.Backend.ROOT,step))
    }
    println("PASS: $capability capability combinations; ${modes.size} consent/dispatch interruption scenarios")
}
