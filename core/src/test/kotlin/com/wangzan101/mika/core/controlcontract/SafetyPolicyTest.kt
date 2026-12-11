package com.wangzan101.mika.core.controlcontract

import java.io.File
import org.junit.Test

class SafetyPolicyTest {
    @Test fun sharedSafetyPolicy() { runSafetyFixtures() }
    fun runSafetyFixtures(): Int {
        val file = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .map { it.resolve("docs/mika-v1.2/fixtures/safety-policy-v1.tsv") }.first { it.isFile }
        val seen = mutableSetOf<String>()
        for (line in file.readLines().filter { it.isNotBlank() && !it.startsWith('#') }) {
            val c = line.split('\t'); check(c.size == 4 && seen.add(c[0]+"/"+c[1]))
            val a = c[2].split(',')
            val actual = when (c[0]) {
                "prompt" -> SafetyPolicy.mayPlace(SafetyPolicy.Source.valueOf(a[0]), a[1].toBooleanStrict(), SafetyPolicy.Use.valueOf(a[2])).toString()
                "policy" -> candidate(a[0], a[1], a[2]).name
                else -> error("unknown fixture group")
            }
            check(actual == c[3]) { "${c[0]}/${c[1]} expected=${c[3]} actual=$actual" }
        }
        check(seen.isNotEmpty()); return seen.size
    }
    private fun candidate(tool: String, v: String, mutation: String): SafetyPolicy.Decision {
        val m = ControlReferences.ScopeManifest("tenant-a", "device-a", "task-a", 2, 2, 2, "a".repeat(64),
            listOf("com.android.settings"), ControlReferences.verbs.sorted())
        val p = ControlContract.Fence("tenant-a", "device-a", "task-a", "boot-a", 2, 2, 2, 2, 2, 2, 2, 2,
            "obs-a", checkNotNull(ControlReferences.scopeDigest(m)))
        val l = ControlContract.LocalState(p, true, ControlContract.Stop.OPEN, ControlContract.Phase.RUNNING,
            ControlContract.Device.AI_OWNED, true, false, 1000, 2000)
        val f = SafetyPolicy.Facts(SafetyPolicy.Origin.CLOUD_MODEL, SafetyPolicy.Binding.REVIEWED_NATIVE,
            SafetyPolicy.Page.REVIEWED_SAFE, if (v == "OBSERVE") SafetyPolicy.Effect.REVIEWED_READ else SafetyPolicy.Effect.REVIEWED_NAVIGATION,
            "com.android.settings", "com.android.settings", true, true, true, l, p, m)
        val x = mutation.substringAfter(':', "")
        val facts = when (mutation.substringBefore(':')) {
            "none" -> f
            "origin" -> f.copy(origin = SafetyPolicy.Origin.valueOf(x))
            "binding" -> f.copy(binding = SafetyPolicy.Binding.valueOf(x))
            "page" -> f.copy(page = SafetyPolicy.Page.valueOf(x))
            "effect" -> f.copy(effect = SafetyPolicy.Effect.valueOf(x))
            "current" -> f.copy(currentPackage = x)
            "target" -> f.copy(targetPackage = x)
            "unverified" -> f.copy(targetVerified = false)
            "args" -> f.copy(exactArguments = false)
            "edge" -> f.copy(navigationEdgeReviewed = false)
            "no_local" -> f.copy(local = null)
            "no_proposal" -> f.copy(proposal = null)
            "no_manifest" -> f.copy(manifest = null)
            "scope_tenant" -> f.copy(manifest = m.copy(tenantId = "tenant-b"))
            "scope_revision" -> f.copy(manifest = m.copy(taskRevision = 3))
            "scope_auth" -> f.copy(manifest = m.copy(authEpoch = 3))
            "scope_policy" -> f.copy(manifest = m.copy(policyEpoch = 3))
            "scope_digest" -> f.copy(proposal = p.copy(scopeDigest = "b".repeat(64)))
            "scope_wider" -> { val n = m.copy(packages = listOf("com.android.settings", "com.other")); val q = p.copy(scopeDigest = checkNotNull(ControlReferences.scopeDigest(n))); f.copy(manifest = n, proposal = q, local = l.copy(fence = q)) }
            "scope_verb" -> { val n = m.copy(allowedVerbs = listOf("BACK")); val q = p.copy(scopeDigest = checkNotNull(ControlReferences.scopeDigest(n))); f.copy(manifest = n, proposal = q, local = l.copy(fence = q)) }
            "stale" -> f.copy(local = l.copy(fence = p.copy(observationId = "obs-b")))
            "privacy" -> f.copy(local = l.copy(fence = p.copy(privacyEpoch = 3)))
            "inference" -> f.copy(local = l.copy(fence = p.copy(inferenceEpoch = 3)))
            "boot" -> f.copy(local = l.copy(fence = p.copy(bootId = "boot-b")))
            "lease_epoch" -> f.copy(local = l.copy(fence = p.copy(leaseEpoch = 3)))
            "stopped" -> f.copy(local = l.copy(stop = ControlContract.Stop.STOP_REQUESTED))
            "offline" -> f.copy(local = l.copy(controlLive = false))
            "expired" -> f.copy(local = l.copy(nowElapsedMs = 2000))
            "manual" -> f.copy(local = l.copy(device = ControlContract.Device.HUMAN_OWNED))
            "pending" -> f.copy(local = l.copy(unresolvedAction = true))
            "version" -> f.copy(local = l.copy(compatible = false))
            "waiting" -> f.copy(local = l.copy(phase = ControlContract.Phase.WAIT_RECONCILE))
            "empty" -> SafetyPolicy.Facts()
            else -> error("unknown mutation $mutation")
        }
        return SafetyPolicy.screenCandidate(tool, v, facts)
    }
}
