package com.wangzan101.mika.cap.phone

import android.content.Context
import com.wangzan101.mika.core.cap.phone.HotIntentCatalog
import java.io.File

/**
 * Android 端热更新 Intent 映射表加载器：
 * - 优先加载 `files/intents/hot_intents.json`（无需发版即可随时热更新映射配置）；
 * - 缺失或损坏时自动回退内置 `assets/intents/hot_intents.json`。
 */
class AndroidHotIntentLoader(context: Context) {
    private val appContext = context.applicationContext
    val overrideFile: File = File(File(appContext.filesDir, "intents"), FILE_NAME)

    @Volatile private var cachedMtime: Long = -2L
    @Volatile private var cachedShortcuts: List<HotIntentCatalog.IntentShortcut> = emptyList()

    fun shortcuts(): List<HotIntentCatalog.IntentShortcut> {
        val mtime = if (overrideFile.isFile) overrideFile.lastModified() else -1L
        if (mtime == cachedMtime && cachedShortcuts.isNotEmpty()) return cachedShortcuts
        val bundled = runCatching {
            appContext.assets.open(ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrDefault("{}")
        val loaded = HotIntentCatalog.load(overrideFile, bundled)
        cachedMtime = mtime
        cachedShortcuts = loaded
        return loaded
    }

    fun match(query: String): HotIntentCatalog.IntentShortcut? =
        HotIntentCatalog.match(query, shortcuts())

    companion object {
        const val FILE_NAME = "hot_intents.json"
        const val ASSET_PATH = "intents/$FILE_NAME"
    }
}
