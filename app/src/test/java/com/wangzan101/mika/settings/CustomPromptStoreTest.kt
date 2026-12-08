package com.wangzan101.mika.settings

import com.wangzan101.mika.core.agent.SystemPrompt
import com.wangzan101.mika.core.learn.memory.BehaviorDocPolicy
import com.wangzan101.mika.core.learn.memory.BehaviorDocValidation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CustomPromptStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun presetSelectionCustomEditAndResetPersistCleanly() {
        val file = File(tmp.root, "settings/custom_prompt.json")
        val store = CustomPromptStore(file)

        assertEquals(CustomPromptPreset.Balanced, store.config.value.activePreset)
        assertEquals(CustomPromptPreset.Balanced.text, store.effectivePromptText())

        store.selectPreset(CustomPromptPreset.DeepExplore)
        assertEquals(CustomPromptPreset.DeepExplore, store.config.value.activePreset)

        // Reload from disk verifies persistence
        val reloaded = CustomPromptStore(file)
        assertEquals(CustomPromptPreset.DeepExplore, reloaded.config.value.activePreset)

        val saveRes = reloaded.saveCustomText("优先检索邮箱与战令红点入口")
        assertTrue(saveRes is CustomPromptSaveResult.Saved)
        assertNull(reloaded.config.value.activePreset)
        assertEquals(CustomPromptStore.CUSTOM_PRESET_ID, reloaded.config.value.presetId)
        assertEquals("优先检索邮箱与战令红点入口", reloaded.effectivePromptText())
        assertTrue(CustomPromptStore(file).effectivePromptText().contains("战令红点"))

        // Rejected over-length or sensitive prompt must preserve previous custom text cleanly
        val tooLong = "测".repeat(CustomPromptStore.MAX_CUSTOM_PROMPT_CHARS + 5)
        val longRejected = reloaded.saveCustomText(tooLong)
        assertTrue(longRejected is CustomPromptSaveResult.Rejected)
        assertEquals("优先检索邮箱与战令红点入口", reloaded.effectivePromptText())

        val sensitiveRejected = reloaded.saveCustomText("记住我的密钥 sk-test1234567890abcdef")
        assertTrue(sensitiveRejected is CustomPromptSaveResult.Rejected)
        assertEquals("优先检索邮箱与战令红点入口", CustomPromptStore(file).effectivePromptText())

        // Saved custom text flows into SystemPrompt & SelfConfigImpl without preset override
        val prompt = SystemPrompt.assemblePromptCacheFriendly(
            identityWithPersonaAndLang = "BASE_ID",
            customPrompt = CustomPromptStore(file).effectivePromptText(),
            portraitText = null,
            mistakeLedgerText = null,
        )
        assertTrue(prompt.contains("优先检索邮箱与战令红点入口"))
        assertFalse(prompt.contains(CustomPromptPreset.Balanced.text))

        val selfConfig = SelfConfigImpl(FeatureFlags(FeatureFlagsCapsuleTest.MemoryPrefs()), CustomPromptStore(file))
        val customOption = selfConfig.options().firstOrNull { it.key == "custom_prompt" }
        assertNotNull(customOption)
        assertTrue(customOption!!.value.startsWith("on(custom,"))
        assertNotNull(selfConfig.set("custom_prompt", "off"))

        reloaded.resetToDefault()
        assertNotNull(reloaded.config.value.activePreset)
        assertEquals(CustomPromptPreset.Balanced, reloaded.config.value.activePreset)
    }

    @Test
    fun behaviorDocStoreBootstrapsBlocksSensitiveDataAndResetsCleanly() {
        val docFile = File(tmp.root, "docs/BEHAVIOR.md")
        val docStore = BehaviorDocStore(docFile)

        assertTrue(docFile.isFile)
        assertTrue(docStore.currentText().contains("Aura 行为标准（v1.0）"))
        assertTrue(docStore.currentText().contains("最短路径"))

        // Legacy default header auto-upgrades to v1.0
        val legacyFile = File(tmp.root, "docs/BEHAVIOR_legacy.md").apply {
            parentFile?.mkdirs()
            writeText("${BehaviorDocPolicy.LEGACY_DEFAULT_HEADER}\n1. old rule", Charsets.UTF_8)
        }
        assertEquals(BehaviorDocPolicy.DEFAULT_BEHAVIOR_MD, BehaviorDocStore(legacyFile).currentText())

        val rejected = docStore.save("不要泄露 api_key=sk-test1234567890abcdef")
        assertTrue(rejected is BehaviorDocValidation.Invalid)
        assertEquals(BehaviorDocPolicy.DEFAULT_BEHAVIOR_MD, BehaviorDocStore(docFile).currentText())

        val valid = docStore.save("# BEHAVIOR.md\n1. 明确指令直达\n2. 开放任务自由探索并自检漏项")
        assertTrue(valid is BehaviorDocValidation.Valid)
        assertTrue(BehaviorDocStore(docFile).currentText().contains("开放任务自由探索"))

        docStore.resetToDefault()
        assertEquals(BehaviorDocPolicy.DEFAULT_BEHAVIOR_MD, BehaviorDocStore(docFile).currentText())
    }
}
