package com.aurora.store.aurx.installation

fun main() {
    val phases = ExternalInstallPolicy.Phase.entries
    var cases = 0
    for (a in phases) for (b in phases) for (c in phases) {
        val row = listOf(a,b,c)
        val first = row.indexOfFirst { it != ExternalInstallPolicy.Phase.RECONCILED }
        val valid = first < 0 || row.drop(first + 1).all { it == ExternalInstallPolicy.Phase.PREPARING }
        val result = runCatching { ExternalInstallPolicy.nextChild(row) }
        check(result.isSuccess == valid)
        if (valid) check(result.getOrThrow() == if (first >= 0 && row[first].active) first else null)
        cases++
    }
    check(ExternalInstallPolicy.nextChild(emptyList()) == null)
    println("PASS $cases external three-child phase combinations; empty chain")
    val tag = PrivilegedInstallPolicy.RecoveryTag("com.example.lib", "a".repeat(32))
    val session = """
        Active Session 19:
          userId=10 mOriginalInstallerUid=2000 mInstallerUid=2000 createdMillis=123
          appPackageName=com.example.lib referrerUri=${tag.uri}
          mCommitted=false mSealed=false mDestroyed=false
          params.isMultiPackage=false params.isStaged=false mParentSessionId=-1
    """.trimIndent()
    val dump = "Active install sessions:\n$session\nHistorical install sessions:\n"
    fun inspect(text: String, id: Int? = null, user: Int = 10, uid: Int = 2000, code: Int = 0, error: String = "") =
        PrivilegedInstallPolicy.recoverableSession(PrivilegedInstallPolicy.Reply(code, text, error), tag, user, uid, id)
    check(inspect(dump) == 19 && inspect(dump, 19) == 19)
    val bad = listOf("userId=10" to "userId=0", "mInstallerUid=2000" to "mInstallerUid=0", "mOriginalInstallerUid=2000" to "",
        "mCommitted=false" to "mCommitted=true", "mSealed=false" to "mSealed=true", "mDestroyed=false" to "mDestroyed=true",
        "params.isMultiPackage=false" to "params.isMultiPackage=true", "params.isStaged=false" to "params.isStaged=true",
        "mParentSessionId=-1" to "mParentSessionId=42", "appPackageName=com.example.lib" to "appPackageName=com.example.other",
        "referrerUri=${tag.uri}" to "referrerUri=aurx-install:${"b".repeat(32)}", "Active install sessions:" to "Unknown sessions:",
        "Historical install sessions:" to "", "referrerUri=${tag.uri}" to "referrerUri=${tag.uri} referrerUri=${tag.uri}")
    bad.forEach { (from, to) -> check(inspect(dump.replace(from,to)) == null) { from } }
    check(inspect(dump,20) == null && inspect(dump,user=0) == null && inspect(dump,uid=0) == null && inspect(dump,code=1) == null && inspect(dump,error="denied") == null)
    check(inspect("Active install sessions:\n$session\n${session.replace("19:","20:")}\nHistorical install sessions:") == null)
    check(inspect("Active install sessions:\nHistorical install sessions:\n$session") == null)
    check(tag.arguments() == listOf("--pkg", "com.example.lib", "--referrer", tag.uri))
    println("PASS tagged privileged recovery; ${bad.size + 7} negative ownership/state/diagnostic cases")

}
