package com.wangzan101.mika.core.cap.phone

/**
 * 一个任务开始时解析好的「操作节奏」:全局档位 + 设置里按应用覆盖的列表(未覆盖的 App 跟随全局)。
 * 内置 App 知识标 careful 的 App 在列表首次初始化时预置为 [OperatingPace.HUMAN](见 app 设置侧),运行时只看这份解析。
 */
class AppPacePlan(
    /** 全局档位(设置 › 干活时 › 操作节奏;评测钩子设了档位时为钩子值且覆盖为空)。 */
    val global: OperatingPace,
    /** 按应用覆盖:包名 → 档位。 */
    val overrides: Map<String, OperatingPace> = emptyMap(),
    /** 通用防封保护(设置 › 偏好 › 防封保护,App 默认开启):启用后禁止退化为纯无停顿极速并全应用保留真实触控手势。 */
    val antiBanEnabled: Boolean = false,
) {
    /** [pkg] 的实际档位:有覆盖用覆盖,否则全局;不知道包名( null)为全局。 */
    fun of(pkg: String?): OperatingPace = overrides[pkg] ?: global

    /** [pkg] 是否优先走真实触控手势与人类落指/滑动曲线。 */
    fun preferTouchGesture(pkg: String?): Boolean = antiBanEnabled || of(pkg) == OperatingPace.HUMAN

    /** [pkg] 实际生效的打字节奏(防封开启时至少使用分段拟人打字,不直接 Instant)。 */
    fun typingPace(pkg: String?): OperatingPace =
        if (antiBanEnabled && of(pkg) == OperatingPace.FAST) OperatingPace.STANDARD else of(pkg)

    /** [pkg] 实际生效的 App 节奏(防封开启时至少保持 NORMAL,不直接 FAST)。 */
    fun effectiveTempo(pkg: String?): AppTempo =
        if (antiBanEnabled && of(pkg) == OperatingPace.FAST) AppTempo.NORMAL else of(pkg).tempo

    /** [pkg] 是否限制浏览快慢(计屏数、受上限):只看用户明确设的「像人」,全局像人不连带上限(与旧版一致:上限只给 careful App)。 */
    fun capped(pkg: String?): Boolean = pkg != null && overrides[pkg] == OperatingPace.HUMAN

    /** 所有 App 都按「快」(未开防封、全局快且没有更慢的覆盖):停留可以整个关掉([AppPacing.Off])。 */
    val allFast: Boolean get() = !antiBanEnabled && global == OperatingPace.FAST && overrides.values.all { it == OperatingPace.FAST }

    /** 这个任务在 App 里一步一步操作的节奏:有覆盖或防封开启时保留停顿引擎,全局 FAST 下将 careful 停留收紧到 CAREFUL_FAST 避免长空等。 */
    fun appPacing(random: kotlin.random.Random = kotlin.random.Random.Default): AppPacing = when {
        allFast -> AppPacing.Off
        global == OperatingPace.FAST -> AppPacing.human(random, careful = AppPacing.Limits.CAREFUL_FAST)
        else -> AppPacing.human(random)
    }
}
