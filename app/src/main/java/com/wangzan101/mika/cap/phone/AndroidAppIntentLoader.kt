package com.wangzan101.mika.cap.phone

import android.content.Context
import com.wangzan101.mika.core.agent.AppIntentRouter
import java.io.File

/**
 * 通用配置驱动 `app_intents.json` 加载器：
 * - 优先加载可热替换的 `files/intents/app_intents.json`；
 * - 缺失或损坏时回退内置 `assets/intents/app_intents.json`（仅含标准 Android 系统页与通用模板）。
 */
class AndroidAppIntentLoader(context: Context) {
    private val appContext = context.applicationContext
    val overrideFile: File = File(File(appContext.filesDir, "intents"), FILE_NAME)

    @Volatile private var cachedMtime: Long = -2L
    @Volatile private var cachedRoutes: List<AppIntentRouter.Route> = emptyList()

    fun routes(): List<AppIntentRouter.Route> {
        val mtime = if (overrideFile.isFile) overrideFile.lastModified() else -1L
        if (mtime == cachedMtime && cachedRoutes.isNotEmpty()) return cachedRoutes
        val bundled = runCatching {
            appContext.assets.open(ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrDefault("{}")
        val loaded = AppIntentRouter.load(overrideFile, bundled)
        cachedMtime = mtime
        cachedRoutes = loaded
        return loaded
    }

    companion object {
        const val FILE_NAME = "app_intents.json"
        const val ASSET_PATH = "intents/$FILE_NAME"
    }
}
