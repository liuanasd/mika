package com.wangzan101.mika.task

import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.core.model.ModelSession
import com.wangzan101.mika.core.screen.vision.VisionProviderConfig
import com.wangzan101.mika.core.screen.vision.VisionProviderType
import com.wangzan101.mika.settings.ProviderConfig
import com.wangzan101.mika.settings.apiKey
import com.wangzan101.mika.settings.configFor
import com.wangzan101.mika.settings.ModelChoice
import com.wangzan101.mika.settings.Provider
import com.wangzan101.mika.settings.ProviderStore
import com.wangzan101.mika.settings.effectiveRoles
import com.wangzan101.mika.settings.freeModelPollFallbacks
import com.wangzan101.mika.settings.lightFallbackChain
import com.wangzan101.mika.settings.mainFallbackChain
import com.wangzan101.mika.settings.mainProviderId
import com.wangzan101.mika.settings.modelFor
import com.wangzan101.mika.settings.untestedMainProvider
import com.wangzan101.mika.settings.usableMainChoice
import com.wangzan101.mika.settings.visionFallbackChain

/** 一次任务不可变的模型路由；任务开始后设置或对话覆盖再变也不会改这份实例。 */
data class TaskModelSnapshot(
    val main: ChatModel?,
    val light: ChatModel?,
    val vision: ChatModel?,
    val mainFallbacks: List<ChatModel> = emptyList(),
    val mainProviderIds: List<String?> = emptyList(),
    val lightFallbacks: List<ChatModel> = emptyList(),
    val visionFallbacks: List<ChatModel> = emptyList(),
    val retestProvider: Provider? = null,
    val routeLightSeparately: Boolean = true,
    val conversationChoice: ModelChoice? = null,
    internal val onDemandVisionConfig: VisionProviderConfig? = null,
) {
    companion object {
        /** 在同一个 ProviderStore 锁内解析一次完整路由，避免设置写入拼出半新半旧的快照。 */
        fun capture(
            store: ProviderStore,
            session: ModelSession,
            mainOverride: ModelChoice? = null,
            mainEffort: String? = null,
        ): TaskModelSnapshot =
            synchronized(store) {
                val choices = store.effectiveRoles(mainOverride, mainEffort)
                var (mainFallbacks, fallbackProviders) = store.mainFallbackChain(session, mainOverride, mainEffort)
                if (mainFallbacks.isEmpty()) {
                    // 用户没设备援链时,免费模型自动轮询同一服务商的其他免费模型
                    val (polled, polledProviders) = store.freeModelPollFallbacks(session, mainOverride, mainEffort)
                    mainFallbacks = polled
                    fallbackProviders = polledProviders
                }
                TaskModelSnapshot(
                    main = store.modelFor(ModelRole.Main, session, mainOverride, mainEffort),
                    light = store.modelFor(ModelRole.Light, session, mainOverride, mainEffort),
                    vision = store.modelFor(ModelRole.Vision, session, mainOverride, mainEffort),
                    mainFallbacks = mainFallbacks.toList(),
                    mainProviderIds = (listOf(store.mainProviderId(mainOverride)) + fallbackProviders).toList(),
                    lightFallbacks = store.lightFallbackChain(session, mainOverride, mainEffort).toList(),
                    visionFallbacks = store.visionFallbackChain(session, mainOverride, mainEffort).toList(),
                    retestProvider = store.untestedMainProvider(mainOverride),
                    routeLightSeparately = !choices.sameModel(ModelRole.Main, ModelRole.Light),
                    conversationChoice = store.usableMainChoice(mainOverride),
                    onDemandVisionConfig = store.onDemandVisionConfig(store.configFor(ModelRole.Vision, choices)),
                )
            }
    }
}

private fun ProviderStore.onDemandVisionConfig(cfg: ProviderConfig?): VisionProviderConfig? {
    cfg ?: return null
    val type = when (cfg.kind) {
        ProviderConfig.Kind.Gemini -> VisionProviderType.GEMINI_NATIVE
        ProviderConfig.Kind.OpenAiCompat -> VisionProviderType.OPENAI_COMPATIBLE
        else -> return null
    }
    val key = apiKey(cfg.id).orEmpty()
    if (type == VisionProviderType.GEMINI_NATIVE && key.isBlank()) return null
    return VisionProviderConfig(type, cfg.baseUrl, cfg.model, key)
}
