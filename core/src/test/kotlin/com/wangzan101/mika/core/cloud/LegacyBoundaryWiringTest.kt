package com.wangzan101.mika.core.cloud

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.cloud.GeneralExploreBoundary.Verdict
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement
import com.wangzan101.mika.core.tool.AgentTool
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.tool.ToolRegistry
import org.junit.Assert.*
import org.junit.Test

class LegacyBoundaryWiringTest {
    private val settings = GeneralExploreBoundary.SETTINGS
    private val denied = Verdict.Deny("GENERAL_ACTION_NOT_ALLOWED")
    private val forbidden = Verdict.Deny("GENERAL_EXPLICITLY_FORBIDDEN")
    private val write = Part.ToolCall("c", "phone_type_text", """{"x":500,"y":500,"text":"example"}""")
    private fun workflow(rules: List<String>) = CloudWorkflow(
        GeneralExploreBoundary.ID, 1, 83, "CLOUD_MANAGED", CloudScope(setOf(settings), 10, 60, 10),
        CloudPreconditions(settings), CloudCompletion(emptyList(), CloudPostconditions(settings), CloudEvidence(emptySet())),
        CloudErrors(), executionPolicy = CloudExecutionPolicy(
            GeneralExploreBoundary.PROFILE, "ge_" + "a".repeat(24), rules, "inspection_only"),
    ).also { it.validate(89) }

    private fun screen(label: String) = ScreenSnapshot("p1", settings, listOf(
        UiElement("@e1", "button", label, 500, 500, listOf(0, 400, 999, 600), null, true, false, false),
    ), 1000, 1000)

    @Test fun legacyWriteCanOnlyHaltOrHandOffAndNeverAuthorize() {
        val profile = workflow(emptyList())
        val valid = screen("发送")
        assertEquals(Verdict.ManualOnly, GeneralExploreBoundary.check(profile, write, valid))
        for (invalid in listOf(null, screen("普通按钮"), valid.copy(protected = true),
            valid.copy(changedDuringRead = true), valid.copy(packageName = "other.app"))) {
            assertEquals(denied, GeneralExploreBoundary.check(profile, write, invalid))
        }
        val observe = Part.ToolCall("read", "phone_observe", "{}")
        assertEquals(Verdict.Allow, GeneralExploreBoundary.check(profile, observe, valid))
    }

    @Test fun explicitForbidsStillOverrideManualHandoff() {
        for ((label, rules) in mapOf(
            "发送" to listOf("forbid_send_resume", "forbid_send_message", "forbid_submit"),
            "立即支付" to listOf("forbid_payment", "forbid_submit"),
            "删除" to listOf("forbid_delete"),
        )) for (rule in rules) {
            assertEquals(rule, forbidden, GeneralExploreBoundary.check(workflow(listOf(rule)), write, screen(label)))
        }
    }

    @Test fun registryRejectsIdenticallyNamedWrappersAndMissingNativeBindings() {
        val tools = toolDispatcher(FakeScreen(), deepLinks = true, allowPinnedSettings = true)
        val observe = checkNotNull(tools.declared("phone_observe"))
        val link = checkNotNull(tools.declared("phone_open_link"))
        val native = listOf(observe, link)
        val clones = native.map { original -> object : AgentTool by original {} }
        val linkArgs = """{"action":"android.settings.SETTINGS","package":"com.android.settings"}"""
        val counterfeit = ToolRegistry(tools.ctx, clones, canonicalNative = { name -> native.single { it.name == name } })
        val unbound = ToolRegistry(tools.ctx, native, canonicalNative = { null })
        for (registry in listOf(counterfeit, unbound)) {
            assertNull(registry.nativeCandidate("phone_observe", "{}"))
            assertFalse(registry.pinnedSettingsLink(linkArgs))
        }
        val read = Part.ToolCall("r", "phone_observe", "{}")
        assertFalse(tools.admissibleLegacyCall(read))
        var active = true
        tools.bindLegacySettings { active }
        assertTrue(tools.admissibleLegacyCall(read))
        assertFalse(tools.admissibleLegacyCall(Part.ToolCall("r2", "phone_observe", """{"extra":1}""")))
        active = false
        assertFalse(tools.admissibleLegacyCall(read))
    }
}
