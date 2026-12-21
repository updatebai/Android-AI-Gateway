package dev.aigw.core.gateway

import dev.aigw.core.provider.ProviderRegistry
import dev.aigw.core.provider.codebuddy.CodeBuddyProvider
import dev.aigw.core.provider.doubao.DoubaoProvider
import dev.aigw.core.provider.kiro.KiroProvider
import dev.aigw.core.provider.loomy.LoomyProvider
import dev.aigw.core.provider.qoder.QoderProducts
import dev.aigw.core.provider.qoder.QoderProvider
import dev.aigw.core.provider.raccoon.RaccoonProvider
import dev.aigw.core.provider.trae.TraeConstants
import dev.aigw.core.provider.trae.TraeProvider
import dev.aigw.core.provider.trae.TraeVersion

/**
 * 内置供应商的登记处。
 *
 * 新增一个内置供应商时，只在这里加一行 `register(...)`，网关与其它 provider 都不需要改。
 *
 * 自用版不再登记 ChatGPT 与 Antigravity：上游登录态/额度已不可用（见 [RetiredProviders]）。
 * 当前内置 8 家：Trae、Loomy、WorkBuddy（codebuddy）、小浣熊（raccoon）、Qoder（qoder）、
 * Qoder 中国版（qodercn）、豆包（doubao）、Kiro（kiro）；
 * 其余「可反代」API 供应商走 [PresetProviders] 预设 + 自定义供应商（官方端点 + 用户自己的 API Key）。
 */
internal fun registerBuiltinProviders(engine: GatewayEngine) {
    val registry: ProviderRegistry = engine.registry

    registry.register(
        TraeProvider(
            store = engine.store(),
            version = {
                val settings = engine.providerSettings(TraeProvider.ID)
                TraeVersion(
                    ideVersion = settings.option("ideVersion", "0.1.52"),
                    ideVersionCode = settings.option("ideVersionCode", "20260811"),
                )
            },
            defaultModel = {
                engine.providerSettings(TraeProvider.ID).defaultModel
                    .ifEmpty { TraeConstants.DEFAULT_CONFIG_NAME }
            },
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )

    registry.register(
        LoomyProvider(
            defaultModel = { engine.providerSettings(LoomyProvider.ID).defaultModel },
            nowMillis = { engine.now() },
            hooks = engine.hooks,
        ),
    )

    registry.register(
        CodeBuddyProvider(
            region = { engine.providerSettings(CodeBuddyProvider.ID).option("region", CodeBuddyProvider.REGION_CN) },
            nowMillis = { engine.now() },
            hooks = engine.hooks,
        ),
    )

    registry.register(
        RaccoonProvider(
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )

    // Qoder（国际版 / 中国版）：浏览器设备码 PKCE 登录 + 客户端 WASM 加密推理端点，见 QoderProvider。
    registry.register(
        QoderProvider(
            product = QoderProducts.QODER,
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )
    registry.register(
        QoderProvider(
            product = QoderProducts.QODER_CN,
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )

    // 豆包（www.doubao.com）：应用内网页登录后回传 Cookie（也可粘贴 Cookie 导入），
    // 对话走 /samantha/chat/completion；creditInfo 为 Cookie 有效性检查。
    registry.register(
        DoubaoProvider(
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )

    // Kiro（kiro.dev / AWS）：PKCE 浏览器授权（本地回环 3128 收回调）+ AWS Event Stream 推理端点。
    registry.register(
        KiroProvider(
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )
}
