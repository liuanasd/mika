package com.wangzan101.mika.core.screen.uistate

import kotlin.math.abs

/**
 * 当前步骤/当前界面的坐标点击防误点黑名单：
 * - 若点击后 350ms 界面连续无变化（2 次或以上）或误跳入无关应用，将失败归一化坐标 `(0..999)` 加入黑名单；
 * - 后续禁止在同一黑名单坐标区域盲点，并向模型注入明确纠错信号（优先 UI 树 ref+snapshotId 或 OCR 定位）。
 */
internal class TapBlacklist {
    data class Entry(
        val screenKey: String,
        val normX: Int,
        val normY: Int,
        val reason: String,
    )

    data class Advice(
        val blacklisted: Boolean,
        val correctiveHint: String? = null,
    )

    private val entries = mutableListOf<Entry>()
    private val unchangedStreaks = mutableListOf<Streak>()

    private data class Streak(
        val screenKey: String,
        val normX: Int,
        val normY: Int,
        var count: Int,
    )

    fun blockedReason(screenKey: String, normX: Int, normY: Int): String? {
        val hit = entries.lastOrNull {
            it.screenKey == screenKey && near(it.normX, it.normY, normX, normY)
        } ?: return null
        return "坐标 (${normX}, ${normY}) 已在当前页面防误点黑名单中（原因：${hit.reason}）。禁止在相同错点重复点击；请先调用 observe/list_elements 获取实时 UI 树元素（传 ref+snapshotId），或使用 describe / OCR 精确识别目标控件后再操作。"
    }

    fun recordOutcome(
        screenKey: String,
        normX: Int,
        normY: Int,
        changed: Boolean?,
        appSwitched: String?,
        switchedByTarget: Boolean,
    ): Advice {
        if (!appSwitched.isNullOrBlank() && !switchedByTarget) {
            addEntry(screenKey, normX, normY, "误跳入无关应用 $appSwitched")
            return Advice(
                blacklisted = true,
                correctiveHint = "检测到误跳入无关应用（$appSwitched），该坐标 (${normX}, ${normY}) 已加入黑名单；若非预期页面请先执行 phone_back 返回，并改用 UI 树 ref 或 OCR 目标文本点击。",
            )
        }
        if (changed == false) {
            val streak = unchangedStreaks.firstOrNull {
                it.screenKey == screenKey && near(it.normX, it.normY, normX, normY)
            }
            val count = if (streak != null) {
                streak.count += 1
                streak.count
            } else {
                unchangedStreaks += Streak(screenKey, normX, normY, 1)
                1
            }
            if (count >= UNCHANGED_BLACKLIST_THRESHOLD) {
                addEntry(screenKey, normX, normY, "连续 $count 次点击无界面变化")
                return Advice(
                    blacklisted = true,
                    correctiveHint = "坐标 (${normX}, ${normY}) 连续 $count 次点击后界面均无变化，已加入黑名单；请停止在该处盲点，改用 phone_list_elements (ref+snapshotId) 或 describe / OCR 重新定位。",
                )
            }
            return Advice(
                blacklisted = false,
                correctiveHint = "点击坐标 (${normX}, ${normY}) 后 350ms 界面无变化；建议优先检查 UI 树元素列表或文字识别结果后再点击，连续无响应将锁定该坐标。",
            )
        }
        if (changed == true) {
            unchangedStreaks.removeAll { it.screenKey == screenKey && near(it.normX, it.normY, normX, normY) }
        }
        return Advice(blacklisted = false)
    }

    fun clear() {
        entries.clear()
        unchangedStreaks.clear()
    }

    private fun addEntry(screenKey: String, normX: Int, normY: Int, reason: String) {
        if (entries.none { it.screenKey == screenKey && near(it.normX, it.normY, normX, normY) }) {
            entries += Entry(screenKey, normX, normY, reason)
            if (entries.size > MAX_ENTRIES) entries.removeAt(0)
        }
    }

    companion object {
        const val RADIUS_NORM = 45
        const val UNCHANGED_BLACKLIST_THRESHOLD = 2
        private const val MAX_ENTRIES = 64

        fun screenKeyOf(snap: ScreenSnapshot?): String {
            if (snap == null) return "unknown"
            val pkg = snap.packageName.orEmpty()
            val sig = snap.elements.take(10).joinToString("|") {
                "${it.ref}:${it.role}:${it.name.take(16)}"
            }
            return "$pkg#${sig.hashCode()}"
        }

        private fun near(x1: Int, y1: Int, x2: Int, y2: Int): Boolean =
            abs(x1 - x2) <= RADIUS_NORM && abs(y1 - y2) <= RADIUS_NORM
    }
}
