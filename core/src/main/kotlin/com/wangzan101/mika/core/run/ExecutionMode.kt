package com.wangzan101.mika.core.run

/**
 * 任务执行模式（主界面 `/` 快捷菜单与任务执行管道共用）：
 * - [VirtualDisplay]：后台独立虚拟副屏执行（默认，不打扰主屏）；
 * - [MainScreen]：物理主屏幕直控（Aura 自动退至后台、顶部悬浮状态条 + 边缘呼吸流光、截屏与点击避让悬浮条）；
 * - [ComputeSandbox]：纯计算沙盒模式（直接调用 VPS 沙盒工具，不拉起手机 UI）。
 */
enum class ExecutionMode(val wire: String) {
    VirtualDisplay("virtual"),
    MainScreen("main"),
    ComputeSandbox("sandbox");

    companion object {
        fun fromWire(wire: String?): ExecutionMode =
            entries.firstOrNull { it.wire == wire } ?: VirtualDisplay
    }
}
