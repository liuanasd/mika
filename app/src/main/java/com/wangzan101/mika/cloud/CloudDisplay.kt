package com.wangzan101.mika.cloud

/** Presentation only. Protocol keys can be needed in receipts/diagnostics, never as UI text or task titles. */
internal object CloudDisplay {
    private val protocol = Regex("""(?i)(?:work[ _-]?flows?|工作流|工作流程|一般探索模式|\bgeneral_explore\b|\bsystem_device_info\b|\bCLOUD_MANAGED\b|\bflywheel_hints\b|\bge_[a-f0-9]{24}\b)""")
    private val opaqueLabel = Regex("""(?i)^[a-z0-9]+(?:[_-][a-z0-9]+)+$""")
    fun text(value: String, fallback: String): String =
        if (value.isBlank() || protocol.containsMatchIn(value) || opaqueLabel.matches(value.trim())) fallback else value
}
