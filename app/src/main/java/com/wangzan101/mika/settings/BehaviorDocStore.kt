package com.wangzan101.mika.settings

import com.wangzan101.mika.core.learn.memory.BehaviorDocPolicy
import com.wangzan101.mika.core.learn.memory.BehaviorDocValidation
import com.wangzan101.mika.core.workspace.AtomicFiles
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * 客户端内置 `BEHAVIOR.md` 文档读写管理器（私有目录 `docs/BEHAVIOR.md`，原子写）：
 * - 首次读取若文件不存在自动落地默认规范；
 * - 所有保存均经过 [BehaviorDocPolicy.validateAndNormalize]（含 `SensitiveFilter` 敏感词拦截与 2500 字上限）；
 * - 支持一键恢复默认规范；内核级不可逆红线与工具协议由底层只读锁定，不被误删破坏。
 */
class BehaviorDocStore(private val file: File) {
    private val _content = MutableStateFlow(loadOrBootstrap())
    val content: StateFlow<String> = _content.asStateFlow()

    @Synchronized
    fun save(raw: String): BehaviorDocValidation {
        val checked = BehaviorDocPolicy.validateAndNormalize(raw)
        if (checked !is BehaviorDocValidation.Valid) return checked
        writeAtomically(checked.normalized)
        _content.value = checked.normalized
        return checked
    }

    @Synchronized
    fun resetToDefault(): String {
        val def = BehaviorDocPolicy.DEFAULT_BEHAVIOR_MD
        writeAtomically(def)
        _content.value = def
        return def
    }

    fun currentText(): String = _content.value

    private fun writeAtomically(text: String) {
        file.parentFile?.mkdirs()
        AtomicFiles.write(file, text.toByteArray(Charsets.UTF_8), durable = false)
    }

    private fun loadOrBootstrap(): String {
        if (!file.isFile) {
            val def = BehaviorDocPolicy.DEFAULT_BEHAVIOR_MD
            runCatching { writeAtomically(def) }
            return def
        }
        return runCatching {
            val loaded = file.readText(Charsets.UTF_8)
            if (loaded.trimStart().startsWith(BehaviorDocPolicy.LEGACY_DEFAULT_HEADER)) {
                val upgraded = BehaviorDocPolicy.DEFAULT_BEHAVIOR_MD
                runCatching { writeAtomically(upgraded) }
                return upgraded
            }
            when (val res = BehaviorDocPolicy.validateAndNormalize(loaded)) {
                is BehaviorDocValidation.Valid -> res.normalized
                is BehaviorDocValidation.Invalid -> BehaviorDocPolicy.DEFAULT_BEHAVIOR_MD
            }
        }.getOrDefault(BehaviorDocPolicy.DEFAULT_BEHAVIOR_MD)
    }
}
