package com.wangzan101.mika.settings

import com.wangzan101.mika.core.learn.memory.BehaviorDocPolicy
import com.wangzan101.mika.core.learn.memory.BehaviorDocValidation
import org.junit.Assert.assertEquals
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

        reloaded.saveCustomText("优先检索邮箱与战令红点入口")
        assertNull(reloaded.config.value.activePreset)
        assertEquals("优先检索邮箱与战令红点入口", reloaded.effectivePromptText())
        assertTrue(CustomPromptStore(file).effectivePromptText().contains("战令红点"))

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
