package com.wangzan101.mika.settings

import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.core.model.ModelSession
import com.wangzan101.mika.core.model.usage.UsagePurpose

/**
 * 免费模型轮询:本地模式下主模型是免费模型、用户又没有自己设备援链时,用同一个服务商(同一地址、同一把 Key)
 * 的其他免费模型作为备援。主模型被限流、超时或不可用时,由 ModelCaller 的主模型链依次换过去,哪个能用就用哪个。
 * 用户自己配了备援链时不动它。
 */
internal val DEFAULT_FREE_MODELS = listOf(
    "cn:hy4flash-free",
    "cn:deepseek-v4.1-flash",
    "global:hy4flash-free",
    "cn:glm-5.4",
    "deepseek/deepseek-v4.1-flash-1017:free",
)

internal fun isFreeModelName(name: String, pool: List<String> = DEFAULT_FREE_MODELS): Boolean =
    name.isNotBlank() && (name.contains("free", ignoreCase = true) || name in pool)

/**
 * 轮询顺序:只用这个服务商自己列出的、名字里带 free 的模型;去掉当前模型,去重。
 * 不补部署用的默认名单:用户接的可能不是这套服务,默认名单里的模型在他那边可能不存在或要收费。
 * 当前模型名字带 free,或是本部署已知的免费模型时才轮询。
 */
internal fun freeModelPollOrder(current: String, listed: List<String>, pool: List<String> = DEFAULT_FREE_MODELS): List<String> {
    if (!isFreeModelName(current, pool)) return emptyList()
    return listed.filter { it.isNotBlank() && it != current && it.contains("free", ignoreCase = true) }.distinct()
}

internal fun ProviderStore.freeModelPollFallbacks(
    session: ModelSession,
    mainOverride: ModelChoice?,
    mainEffort: String?,
): Pair<List<ChatModel>, List<String?>> {
    val choices = effectiveRoles(mainOverride, mainEffort)
    if (choices.resolveGroup(ModelRole.Main) != null) return emptyList<ChatModel>() to emptyList()
    val cfg = configFor(ModelRole.Main, choices) ?: return emptyList<ChatModel>() to emptyList()
    if (cfg.kind != ProviderConfig.Kind.OpenAiCompat) return emptyList<ChatModel>() to emptyList()
    val p = provider(cfg.providerId)
    val order = freeModelPollOrder(cfg.model, p?.models?.map { it.id }.orEmpty())
    val models = order.map { id ->
        meteredWith(cfg.copy(model = id, name = id), ModelRole.Main, session, UsagePurpose.of(ModelRole.Main), ::checkDailyBudget)
    }
    return models to order.map { cfg.providerId }
}
