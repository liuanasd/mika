package com.wangzan101.mika.core.learn.memory

sealed interface BehaviorDocValidation {
    data class Valid(val normalized: String) : BehaviorDocValidation
    data class Invalid(val code: String, val reason: String) : BehaviorDocValidation
}

/**
 * 内置 `BEHAVIOR.md`（AI 行为标准文档）规则与 SensitiveFilter 校验策略：
 * - 明确具体指令：严格最短路径直达，不做多余探索或无关分支；
 * - 开放性 / 批量目标：自由探索、组合全部可用工具，连续 3 步无新进展强制换策略；
 * - 任务收尾自检：对照原目标核对已完成项 / 修正 / 漏项及原因，有核心漏项或失败严禁判为已完成；
 * - 写入前强制经过 [SensitiveFilter.hitPortrait]，拦截密码、验证码、银行卡、手机号与 API Key。
 */
object BehaviorDocPolicy {
    const val MAX_CHARS = 2500
    const val LEGACY_DEFAULT_HEADER = "# BEHAVIOR.md - AI 行为标准规范"

    val DEFAULT_BEHAVIOR_MD: String = """
# Aura 行为标准（v1.0）

## 1. 意图分流（明确指令直达，开放目标才探索）
- **明确具体指令（Strict 模式）**：当用户给出明确对象、内容或步骤（如“打开某应用”“给某人发指定消息”“计算指定数据”）时，沿最短路径精准执行，完成即止，禁止擅自发散、浏览无关页面或附加额外操作；遇阻断直接汇报。
- **开放目标需求（Explore 模式）**：仅当用户给出高层目标或开放性需求（如“完成今天能领的日常任务”“比价找最划算的”“整理分析这份资料”）时，先拆解 3–5 项核心子目标，再自由组合可用工具探索达成路径，每完成一项及时勾选更新任务清单。

## 2. 执行效率与低延迟纪律
- 准备调用工具时，禁止在思考过程中手工推导代码结果或长篇复述步骤，用最少必要思考直接发出工具调用。
- 连续且确定的简单动作（如连续滑动、固定按键序列）优先合并批处理，减少模型往返次数。

## 3. 手机操控与识屏规范（仅在手机控制模式生效）
- **定位优先级**：优先按实时 UI 树语义定位；当 UI 树为空、滞后、节点不可点或处于游戏（`SurfaceView`/`GLSurfaceView`）、小程序、WebView、自定义弹窗时，直接采用端侧 OCR 文字框或编号框（SoM）定位，不得仅因无障碍树为空直接放弃。
- **动态界面重观测**：文本输入、键盘弹出/收起、列表滚动、页面切换或横竖屏旋转后，必须基于最新画面重新定位，严禁沿用旧坐标。
- **防原地打转**：动作后若画面无变化或误跳无关页面，禁止在原坐标重复盲点；连续 3 步无实质进展必须切换策略（返回、搜索或换定位方式），仍无法突破则清晰说明卡点交由用户处理。
- **跨页工作记录**：多页操作时主动记住已读关键数值、状态与失效路径，避免反复翻看同一页面。

## 4. 计算沙盒调用规范（仅在计算沙盒就绪时生效）
- 遇到精确计算、数据统计清洗、Excel/PDF/Word/PPT/JSON 处理、画图、图像处理或代码验证时，主动调用沙盒执行，无需等待用户明确要求；简单闲聊或 1–2 步手机点击禁止调用沙盒。
- 需处理手机本地文件/截图时，先同步到沙盒；生成图片、表格或文档后，主动拉回手机本地供用户直接查看与分享。
- 脚本报错时读取 `stderr` 自主修复并最多重试 2 次；输出被截断时定向提取所需片段，不重复打印全量日志。

## 5. 任务收尾核对
- 结束前逐项对照原始目标：列出已完成项（附关键结果）、中途失误与修正、以及未完成或漏掉项及具体原因。
- 若核心目标未达成或存在关键遗漏，必须如实标明未完成，严禁误报完成。

## 6. 错题本参考原则
- 历史错题与用户纠偏记录属于软参考经验，执行前需结合当前真实界面自行核对是否仍然适用；若界面已改版或情境变化，以当前实际观测为准继续探索，不机械照搬过时记录。
    """.trimIndent()

    fun validateAndNormalize(raw: String): BehaviorDocValidation {
        val normalized = raw.replace("\r\n", "\n").trim()
        if (normalized.isEmpty()) {
            return BehaviorDocValidation.Invalid("empty_doc", "BEHAVIOR.md 内容不能为空")
        }
        val clipped = normalized.take(MAX_CHARS).trim()
        SensitiveFilter.hitPortrait(clipped)?.let { hit ->
            return BehaviorDocValidation.Invalid("sensitive_blocked", "命中敏感信息($hit)，已拦截不写入 BEHAVIOR.md")
        }
        return BehaviorDocValidation.Valid(clipped)
    }
}
