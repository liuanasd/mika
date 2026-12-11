package com.wangzan101.mika.core.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LegacyClaimProjectionTest {
    // A wire-format example of the existing Relay claim, with no credentials or user content.
    private val workflow = """
        {
          "workflow_id":"device_info","version":2,"min_client_version":80,
          "system_prompt":"CLOUD_MANAGED",
          "scope_boundary":{"allowed_packages":["com.android.settings"],"max_steps":8,"max_duration_sec":60,"quota_per_run":8},
          "pre_conditions":{"target_package":"com.android.settings"},
          "completion_boundary":{"required_checkpoints":[],"post_conditions":{"package_name":"com.android.settings"},"evidence_schema":{"required":[]}},
          "error_boundary":{}
        }
    """.trimIndent()

    private fun claim(id: String = "task_example", status: String? = "RUNNING", extra: String = ""): String {
        val statusField = status?.let { ",\"status\":\"$it\"" }.orEmpty()
        return """{"task_id":"$id"$statusField,"input":"","workflow":$workflow$extra}"""
    }

    @Test fun acceptsExistingRelayShapeAndCompatibleExtensions() {
        val decoded = decodeLegacyClaim(claim(extra = ""","workflow_id":"device_info","workflow_version":2,"unrelated_extension":true"""))
        assertEquals("task_example", decoded.taskId)
        assertEquals("device_info", decoded.workflow.id)
        assertEquals(2, decoded.workflow.version)
        assertEquals("task_example", decodeLegacyClaim(claim()).taskId)
    }

    @Test fun rejectsMixedProtocolAndUnrunnableOrConflictingClaims() {
        listOf(
            claim(extra = ""","protocol_major":2"""),
            claim(extra = ""","protocol_minor":0"""),
            claim(status = "QUEUED"),
            claim(status = null),
            claim(status = "VERIFIED_DONE"),
            claim(id = "bad/id"),
            claim(extra = ",\"workflow_id\":\"another_scope\""),
            claim(extra = ""","workflow_version":3"""),
            claim(extra = ",\"workflow_version\":\"2\""),
            claim(extra = ""","workflow_version":null"""),
            "[]",
            """{"untrusted_body":"""
        ).forEach { data ->
            assertEquals("INVALID_CLAIM_PROJECTION", assertThrows(IllegalArgumentException::class.java) {
                decodeLegacyClaim(data)
            }.message)
        }
    }
}
