package com.wangzan101.mika.core.learn.memory

/**
 * 严格会话隔离契约（Session Isolation）：
 * 每个独立会话拥有唯一的短期上下文、模型会话 ID 与局部/远程沙盒 `/workspace` 命名空间，
 * 新开会话不自动串入其他会话的原始聊天记录或临时产出，除非用户显式归属于同一项目工作区。
 */
object SessionIsolation {
    fun workspaceId(conversationId: String, sharedProjectId: String? = null): String {
        val cleanConv = conversationId.trim()
        require(cleanConv.isNotEmpty()) { "conversationId must not be blank" }
        val cleanProj = sharedProjectId?.trim()?.takeIf { it.isNotEmpty() }
        return if (cleanProj != null) "p:$cleanProj" else "c:$cleanConv"
    }

    fun isStandaloneIsolated(convA: String, convB: String): Boolean =
        convA.trim() != convB.trim() && workspaceId(convA) != workspaceId(convB)
}
