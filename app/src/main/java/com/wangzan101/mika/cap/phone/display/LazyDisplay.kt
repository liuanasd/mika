package com.wangzan101.mika.cap.phone.display

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 用到时才建的虚拟屏:任务第一次打开 App、或第一次用系统命令、事件工具时由 [get] 建好,之后一直是同一块;纯对话的任务从头到尾不建。
 * [width]、[height] 是将要建的屏的尺寸,屏还没建时读屏用它们报尺寸。
 * 泛型只为让单元测试能换成假对象,产品里是 [LazyAgentDisplay]。
 */
class LazyDisplay<T : Any>(
    width: Int,
    height: Int,
    private val sizeOf: ((T) -> Pair<Int, Int>)? = null,
    private val isValid: (T) -> Boolean = { true },
    private val onRelease: ((T) -> Unit)? = null,
    private val create: suspend () -> T,
) {
    private val initialWidth = width
    private val initialHeight = height
    val width: Int get() = made?.let { sizeOf?.invoke(it)?.first } ?: initialWidth
    val height: Int get() = made?.let { sizeOf?.invoke(it)?.second } ?: initialHeight
    private val lock = Mutex()
    @Volatile private var made: T? = null

    /** 已经建好的屏;还没建时为 null。不会去建。 */
    val current: T? get() = made

    /** 取屏,第一次调用时建;若已有屏但 Surface/Display 已失效则销毁并自动重建;建失败抛出,下次再调会重试。 */
    suspend fun get(): T {
        val existing = made
        if (existing != null && isValid(existing)) return existing
        return lock.withLock {
            val cur = made
            if (cur != null && isValid(cur)) return@withLock cur
            if (cur != null) {
                runCatching { onRelease?.invoke(cur) }
                made = null
            }
            create().also { made = it }
        }
    }

    /** 显式销毁失效虚拟屏，下次 [get] 将自动重建。 */
    suspend fun invalidate() {
        lock.withLock {
            made?.let { cur -> runCatching { onRelease?.invoke(cur) } }
            made = null
        }
    }
}

typealias LazyAgentDisplay = LazyDisplay<AgentDisplay>
