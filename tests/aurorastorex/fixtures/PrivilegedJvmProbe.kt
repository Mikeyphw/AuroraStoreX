/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.installation

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import com.aurora.store.aurx.installation.PrivilegedInstallPolicy.Step

private fun channel(process: Process) = object : BoundedInstallerCommand.Channel {
    override val stdin get() = process.outputStream
    override val stdout get() = process.inputStream
    override val stderr get() = process.errorStream
    override fun waitFor() = process.waitFor()
    override fun destroy() = process.destroy()
}

fun main() = runBlocking {
    val payload = ByteArray(2_000_123) { (it % 251).toByte() }
    val sha = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it.toInt() and 255) }
    val proc = ProcessBuilder("python3", "-c", "import sys,hashlib; sys.stderr.write('x'*40000); sys.stderr.flush(); b=sys.stdin.buffer.read(); print(hashlib.sha256(b).hexdigest())").start()
    val reply = BoundedInstallerCommand.run(channel(proc), 10_000) { it.write(payload) }
    check(reply.exit == 0 && reply.stdout.trim() == sha && reply.stderr.length == 40_000)
    println("PASS: real subprocess streamed 2,000,123 exact bytes and drained concurrent stderr")
    val noisy = ProcessBuilder("python3", "-c", "print('x'*100000)").start()
    check(runCatching { BoundedInstallerCommand.run(channel(noisy), 5_000, null) }.isFailure)
    val slow = ProcessBuilder("python3", "-c", "import time; time.sleep(30)").start()
    check(runCatching { BoundedInstallerCommand.run(channel(slow), 100, null) }.isFailure)
    slow.waitFor()
    println("PASS: excessive output refusal and stalled process timeout/destroy")
    val expected = mapOf(Step.CREATING to setOf(Step.WRITING), Step.WRITING to setOf(Step.COMMITTING,Step.ABANDONED),
        Step.COMMITTING to setOf(Step.COMMIT_ACK), Step.SERVICE_CALL to setOf(Step.SERVICE_ACK,Step.SERVICE_REJECTED))
    for (from in Step.entries) for (to in Step.entries) check(PrivilegedInstallPolicy.allows(from,to) == (to in expected[from].orEmpty()))
    println("PASS: ${Step.entries.size * Step.entries.size} operation transition pairs")
    val p = PrivilegedInstallPolicy
    val artifacts = listOf(PrivilegedInstallPolicy.Artifact(null, payload.size.toLong()), PrivilegedInstallPolicy.Artifact("s", 2))
    for (mode in listOf("ok","bad-create","bad-write","write-throw","commit-throw","block-create","block-write","block-commit","commit-fail","abandon-fail")) {
        val events = mutableListOf<String>()
        val run = runCatching { p.install(10, artifacts, { step,_ ->
            events += step.name
            when (mode) { "block-create" -> step != Step.CREATING; "block-write" -> step != Step.WRITING; "block-commit" -> step != Step.COMMITTING; else -> true }
        }, { args, write ->
            events += args[1]
            when(args[1]) {
                "install-create" -> PrivilegedInstallPolicy.Reply(0, if (mode=="bad-create") "not a session [17]" else "Success: created install session [17]")
                "install-write" -> {
                    val sink = ByteArrayOutputStream(); checkNotNull(write)(sink)
                    val bytes=sink.toByteArray(); check(bytes.size.toLong()==args[3].toLong()); check(bytes.contentEquals(if (args[5]=="0.apk") payload else byteArrayOf(7,8)))
                    PrivilegedInstallPolicy.Reply(0, "Success: streamed ${if (mode=="bad-write" || mode=="abandon-fail") 0 else bytes.size} bytes")
                }
                "install-commit" -> if (mode=="commit-throw") throw IOException("commit reply lost") else PrivilegedInstallPolicy.Reply(if (mode=="commit-fail") 1 else 0, "Success")
                "install-abandon" -> PrivilegedInstallPolicy.Reply(if (mode=="abandon-fail") 1 else 0,"Success")
                else -> error("unexpected operation")
            }
        }, { split, out -> if (mode=="write-throw") throw IOException("digest mismatch"); out.write(if(split==null) payload else byteArrayOf(7,8)) }) }
        check((run.getOrNull()==true)==(mode=="ok")) { "$mode $events $run" }
        check(("install-commit" in events)==(mode in setOf("ok","commit-throw","commit-fail"))) { "$mode $events" }
        check(("install-abandon" in events)==(mode in setOf("bad-write","write-throw","abandon-fail")))
        check(("ABANDONED" in events)==(mode in setOf("bad-write","write-throw")))
        check(("COMMIT_ACK" in events)==(mode=="ok"))
    }
    println("PASS: 10 privileged execution scenarios, exact byte forwarding, no commit after bad writes or missing ownership, no abandon after uncertain commit")
}
