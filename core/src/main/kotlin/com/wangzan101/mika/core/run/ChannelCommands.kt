package com.wangzan101.mika.core.run

import java.util.Locale

/**
 * 渠道里主人发来的整句指令。只认整句完全一致的几种写法(去掉首尾空白、不分大小写),
 * 句子里带这些字的普通消息照常当新任务,免得「停止播放音乐」这类任务被当成指令。
 * 单独的「取消」不算:它常是在回答 Mika 的选项。
 */
object ChannelCommands {
    private val STOP = setOf("停止", "停止任务", "取消任务", "全部停止", "/停止", "stop", "/stop", "/cancel")
    private val LIST_SESSIONS = setOf("/会话", "/会话列表", "会话列表", "/sessions", "/threads")
    private val NEW_SESSION = setOf("/新会话", "/新建会话", "/new", "/newsession")
    private val SWITCH_PREFIXES = listOf("/切换", "/会话", "/switch", "/use")

    fun isStop(text: String): Boolean = text.trim().lowercase(Locale.ROOT) in STOP

    fun isListSessions(text: String): Boolean = text.trim().lowercase(Locale.ROOT) in LIST_SESSIONS

    fun isNewSession(text: String): Boolean = text.trim().lowercase(Locale.ROOT) in NEW_SESSION

    /** 解析 `/切换 1` 或 `/切换 Boss` 等切换会话指令，返回去除前缀后的目标参数；非切换指令返回 null。 */
    fun switchTarget(text: String): String? {
        val trimmed = text.trim()
        val lower = trimmed.lowercase(Locale.ROOT)
        for (prefix in SWITCH_PREFIXES) {
            if (lower.startsWith(prefix) && trimmed.length > prefix.length && trimmed[prefix.length].isWhitespace()) {
                return trimmed.substring(prefix.length).trim().takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    fun isSessionCommand(text: String): Boolean =
        isListSessions(text) || isNewSession(text) || switchTarget(text) != null
}
