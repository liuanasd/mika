package com.wangzan101.mika.core.controlcontract

import java.io.File
import org.junit.Test

class ControlWireTest {
    @Test fun sharedWireFixtures() { runWireFixtures() }
    fun runWireFixtures(): Int {
        val f = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .map { it.resolve("docs/mika-v1.2/fixtures/control-wire-v2.tsv") }.first { it.isFile }
        val seen = mutableSetOf<String>()
        f.readLines().filter { it.isNotBlank() && !it.startsWith('#') }.forEach { line ->
            val c = line.split('\t'); check(c.size == 4); check(seen.add(c[0] + "/" + c[1]))
            val actual = when (c[0]) {
                "wire" -> checkWire(c[2].toByteArray(Charsets.UTF_8))
                "bytes" -> checkWire(c[2].chunked(2).map { it.toInt(16).toByte() }.toByteArray())
                "size" -> { val n = c[2].substringBefore(':').toInt(); val s = c[2].substringAfter(':'); checkWire(s.padEnd(n, ' ').toByteArray(Charsets.US_ASCII)) }
                "phase" -> { val a = c[2].split(','); ControlWire.canAdvancePhase(ControlContract.Phase.valueOf(a[0]), ControlContract.Phase.valueOf(a[1]), ControlWire.Cause.valueOf(a[2]), ControlContract.Stop.valueOf(a[3]), a[4].toBooleanStrict()).toString() }
                "ack" -> { val a = c[2].split(','); ControlWire.canAdvanceAck(a[0], ControlWire.AckStage.valueOf(a[1]), ControlWire.AckStage.valueOf(a[2])).toString() }
                else -> error("unknown fixture group")
            }
            check(actual == c[3]) { "${c[0]}/${c[1]} expected=${c[3]} actual=$actual" }
        }
        check(seen.isNotEmpty()); return seen.size
    }
    private fun checkWire(bytes: ByteArray): String = when (val r = ControlWire.decode(bytes)) {
        is ControlWire.Result.Rejected -> r.code.name
        is ControlWire.Result.Accepted -> {
            val e = r.envelope
            check((ControlWire.decode(e.canonical.toByteArray(Charsets.US_ASCII)) as ControlWire.Result.Accepted).envelope == e)
            "OK:${e.contentHash}"
        }
    }
}
