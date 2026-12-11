package com.wangzan101.mika.core.controlcontract

import com.wangzan101.mika.core.controlcontract.ControlContract as C
import java.io.File
import org.junit.Test

class ControlContractTest {
    @Test fun sharedFixtures() { runFixtures() }

    companion object {
        private const val FIXTURE = "docs/mika-v1.2/fixtures/control-contract-v2.tsv"
        private fun fixture(): File = generateSequence(File(".").canonicalFile) { it.parentFile }
            .map { File(it, FIXTURE) }.firstOrNull { it.isFile } ?: error("Missing shared ICD fixture")

        fun runFixtures(): Int {
            val seen = mutableSetOf<String>()
            val rows = fixture().readLines().filter { it.isNotBlank() && !it.startsWith("#") }
            check(rows.isNotEmpty())
            for (row in rows) {
                val cols = row.split('\t')
                check(cols.size == 4 && seen.add(cols[0] + ":" + cols[1])) { "Invalid or duplicate row: $row" }
                val (group, name, input, expected) = cols
                val a = input.split(',')
                val actual = when (group) {
                    "preflight" -> preflight(input).name
                    "lease" -> C.conservativeDeadline(a[0].toLong(), a[1].toLong())?.toString() ?: "null"
                    "version" -> {
                        val caps = C.requiredCapabilities
                        val offered = when (a[3]) {
                            "missing" -> caps - "stop_v1"
                            "optional" -> caps + "future_optional"
                            "unknown" -> caps + "future_required"
                            "full" -> caps
                            else -> error("Unknown version fixture")
                        }
                        val required = if (a[3] == "unknown") setOf("future_required") else caps
                        C.compatible(a[0].toInt(), a[1].toInt(), a[2].toInt(), offered, required).toString()
                    }
                    "stop" -> C.canAdvanceStop(C.Stop.valueOf(a[0]), C.Stop.valueOf(a[1]), a[2].toBooleanStrict(), a[3].toBooleanStrict()).toString()
                    "action" -> C.canAdvanceAction(C.Action.valueOf(a[0]), C.Action.valueOf(a[1]), C.Proof.valueOf(a[2])).toString()
                    else -> error("Unknown fixture group: $group")
                }
                check(actual == expected) { "$group/$name expected=$expected actual=$actual" }
            }
            return rows.size
        }

        private fun preflight(input: String): C.Check {
            val f = C.Fence("tenant-a", "device-a", "task-a", "boot-a", 2, 2, 2, 2, 2, 2, 2, 2, "obs-a", "a".repeat(64))
            var s = C.LocalState(f, true, C.Stop.OPEN, C.Phase.RUNNING, C.Device.AI_OWNED, true, false, 1000, 2000)
            var p = f
            when (input) {
                "none" -> Unit
                "tenant" -> p = p.copy(tenantId = "tenant-b")
                "device" -> p = p.copy(deviceId = "device-b")
                "task" -> p = p.copy(taskId = "task-b")
                "boot" -> p = p.copy(bootId = "boot-b")
                "service" -> p = p.copy(serviceEpoch = 1)
                "lease" -> p = p.copy(leaseEpoch = 1)
                "revision" -> p = p.copy(taskRevision = 1)
                "auth" -> p = p.copy(authEpoch = 1)
                "stop_epoch" -> p = p.copy(stopEpoch = 1)
                "policy" -> p = p.copy(policyEpoch = 1)
                "inference" -> p = p.copy(inferenceEpoch = 1)
                "privacy" -> p = p.copy(privacyEpoch = 1)
                "observation" -> p = p.copy(observationId = "obs-b")
                "scope" -> p = p.copy(scopeDigest = "b".repeat(64))
                "zero" -> p = p.copy(leaseEpoch = 0)
                "overflow" -> p = p.copy(leaseEpoch = C.MAX_COUNTER + 1)
                "legacy" -> p = p.copy(tenantId = "default")
                "bad_scope" -> p = p.copy(scopeDigest = "bad")
                "version" -> s = s.copy(compatible = false)
                "requested" -> s = s.copy(stop = C.Stop.STOP_REQUESTED)
                "fenced" -> s = s.copy(stop = C.Stop.STOP_FENCED)
                "confirmed" -> s = s.copy(stop = C.Stop.STOP_CONFIRMED)
                "offline" -> s = s.copy(controlLive = false)
                "expired" -> s = s.copy(nowElapsedMs = 2000)
                "clock" -> s = s.copy(nowElapsedMs = -1)
                "waiting" -> s = s.copy(phase = C.Phase.WAIT_UNLOCK)
                "manual" -> s = s.copy(device = C.Device.HUMAN_OWNED)
                "pending" -> s = s.copy(unresolvedAction = true)
                else -> error("Unknown preflight fixture: $input")
            }
            return C.checkPreflight(s, p)
        }
    }
}
