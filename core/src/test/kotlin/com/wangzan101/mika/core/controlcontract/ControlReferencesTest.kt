package com.wangzan101.mika.core.controlcontract

import java.io.File
import org.junit.Test

class ControlReferencesTest {
    @Test fun sharedReferences() { runReferences() }
    fun runReferences(): Int {
        val f = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .map { it.resolve("docs/mika-v1.2/fixtures/control-refs-v2.tsv") }.first { it.isFile }
        val seen = mutableSetOf<String>()
        for (line in f.readLines().filter { it.isNotBlank() && !it.startsWith('#') }) {
            val c = line.split('\t'); check(c.size == 4 && seen.add(c[0]+"/"+c[1]))
            val a = c[2].split(',')
            fun cursor(i: Int) = ControlReferences.Cursor(a[i].toLong(), a[i+1])
            fun offered(s: String) = if (s.toBooleanStrict()) setOf(ControlReferences.CAPABILITY) else emptySet()
            val actual = when (c[0]) {
                "wire" -> when (val r = ControlWire.decode(c[2].toByteArray(Charsets.US_ASCII))) {
                    is ControlWire.Result.Rejected -> r.code.name
                    is ControlWire.Result.Accepted -> { check((ControlWire.decode(r.envelope.canonical.toByteArray(Charsets.US_ASCII)) as ControlWire.Result.Accepted).envelope == r.envelope); "OK:"+r.envelope.contentHash }
                }
                "match" -> { val x = c[2].split('|'); val m = ControlReferences.ScopeManifest("tenant-a", "device-a", "task-a", 3,4,6,"a".repeat(64),listOf("com.a","com.b"),listOf("OBSERVE","BACK")); ControlWire.matchesProposal(x[0].toByteArray(),x[1].toByteArray(),x[2].toByteArray(),m,x[3]).toString() }
                "direction" -> ControlReferences.allowsDirection(ControlWire.Kind.valueOf(a[0]), ControlReferences.Peer.valueOf(a[1]), a[2].toBooleanStrict()).toString()
                "select" -> ControlReferences.selectRefs(offered(a[0]), offered(a[1])).toString()
                "profile" -> { fun caps(s: String) = s.split('|').filter { it.isNotEmpty() }.toSet()
                    ControlReferences.negotiateProfile(caps(a[0]),caps(a[1]),caps(a[2]),caps(a[3])).name }
                "scope" -> { val s = c[2].split(';'); ControlReferences.scopeDigest(ControlReferences.ScopeManifest(s[0],"device-a","task-a",s[3].toLong(),s[4].toLong(),s[5].toLong(),s[6],s[1].split('|'),s[2].split('|'))) ?: "null" }
                "event" -> ControlReferences.classifyEvent(cursor(0),a[2].toLong(),a[3],a[4].takeUnless { it == "-" }).name
                "prefix" -> ControlReferences.nextPrefix(cursor(0),a[2].toLong(),a[3])?.prefix ?: "null"
                "ack_cursor" -> ControlReferences.acceptsAck(cursor(0),a[2].toLong(),cursor(3),a[5]).toString()
                else -> error("unknown fixture group")
            }
            check(actual == c[3]) { "${c[0]}/${c[1]} expected=${c[3]} actual=$actual" }
        }
        check(seen.isNotEmpty()); return seen.size
    }
}
