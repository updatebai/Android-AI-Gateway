package dev.aigw.core.provider.qoder

/**
 * Qoder 兜底模型目录中的一个条目。
 *
 * 数据取自 dsh-our-free-model `vendor/channel-pack/src/qoder-product.ts` 的
 * `QODER_FALLBACK_MODELS` / `QODER_CN_FALLBACK_MODELS`（实测快照，MIT）。
 * `key` 是目录 key（如 `qfmodel`），也是加密端点认的 `model` 字段。
 */
data class QoderModel(
    val key: String,
    val name: String,
    val contextWindow: Long,
    val supportsImage: Boolean,
    val isReasoning: Boolean,
    val defaultEffort: String = "",
    val supportsDisable: Boolean = false,
    /** 可选思考档位（目录 `thinking_config.enabled.efforts` 的键，原序；空 = 没有档位可选）。 */
    val efforts: List<String> = emptyList(),
)

/** Qoder 产品（国际版 / 中国版）：域名、OAuth clientId、会话类型与模型目录。 */
data class QoderProduct(
    val id: String,
    val displayName: String,
    /** 授权页所在站点（`/device/selectAccounts`）。 */
    val authBase: String,
    /** 设备码轮询 / 续期 / userinfo 的 OpenAPI 站点。 */
    val openApiBase: String,
    /** 加密推理端点所在 host（`agent_chat_generation`，不是公开 OpenAI 端点那个 host）。 */
    val encryptedInferBase: String,
    /** PKCE 设备码登录的 client_id（用错会被授权页以「参数无效」拒绝）。 */
    val clientId: String,
    /** 写入 QoderContext 的客户端元数据（`client_type=5, business_product=cli, ...`）。 */
    val clientMetadataJson: String,
    /** 加密请求体里的 `session_type`：国际版 `qodercli`，中国版 `qoder_work`。 */
    val sessionType: String,
    /** 走代理时需要匹配的上游域名后缀。 */
    val hosts: List<String>,
    val models: List<QoderModel>,
)

object QoderProducts {

    private const val METADATA_CLI =
        """{"client_type":"5","business_product":"cli","business_type":"agent","scene":"assistant"}"""

    /** Qoder 国际版（qoder.com / api2.qoder.sh）。 */
    val QODER: QoderProduct = QoderProduct(
        id = "qoder",
        displayName = "Qoder",
        authBase = "https://qoder.com",
        openApiBase = "https://openapi.qoder.sh",
        encryptedInferBase = "https://api2.qoder.sh",
        clientId = "e883ade2-e6e3-4d6d-adf7-f92ceff5fdcb",
        clientMetadataJson = METADATA_CLI,
        sessionType = "qodercli",
        hosts = listOf("qoder.com", "qoder.sh"),
        models = listOf(
            QoderModel("auto", "Auto", 200_000, supportsImage = true, isReasoning = false),
            QoderModel("ultimate", "Ultimate", 1_000_000, true, true, "high", supportsDisable = true,
                efforts = listOf("xhigh", "high", "low", "max", "medium")),
            QoderModel("performance", "Performance", 1_000_000, true, false, "medium", supportsDisable = true,
                efforts = listOf("xhigh", "high", "low", "max", "medium")),
            QoderModel("efficient", "Efficient", 1_000_000, true, false),
            QoderModel("smodel", "Sonus", 1_000_000, true, true, "high",
                efforts = listOf("xhigh", "high", "low", "max", "medium")),
            QoderModel("cmodel", "Cantus", 1_000_000, true, true, "high",
                efforts = listOf("xhigh", "high", "low", "max", "medium")),
            QoderModel("qmodel_38max", "Qwen3.8-Max", 1_000_000, true, true, "xhigh", supportsDisable = true,
                efforts = listOf("xhigh", "low", "medium")),
            QoderModel("qfmodel", "Qwen3.8-Flash", 1_000_000, true, true, "medium", supportsDisable = true,
                efforts = listOf("xhigh", "low", "medium")),
            QoderModel("qmodel_latest", "Qwen3.7-Max", 1_000_000, true, false, supportsDisable = true),
            QoderModel("qmodel", "Qwen3.7-Plus", 1_000_000, true, false, supportsDisable = true),
            QoderModel("kmodel_latest", "Kimi-K3", 1_000_000, true, false, "max",
                efforts = listOf("high", "low", "max")),
            QoderModel("kmodel", "Kimi-K2.8-Preview", 1_000_000, true, false, "max",
                efforts = listOf("high", "low", "max")),
            QoderModel("gmodel", "GLM-5.3", 1_000_000, true, true, "max",
                efforts = listOf("high", "low", "max")),
            QoderModel("gfmodel", "GLM-5.3-Flash", 1_000_000, true, true, "max",
                efforts = listOf("high", "max")),
            QoderModel("dmodel", "DeepSeek-V4-Pro", 1_000_000, true, true, "max", supportsDisable = true,
                efforts = listOf("high", "max")),
            QoderModel("dfmodel", "DeepSeek-Flash", 1_000_000, true, true, "max", supportsDisable = true,
                efforts = listOf("high", "max", "low")),
            QoderModel("mmodel", "MiniMax-M3", 1_000_000, true, false),
        ),
    )

    /** Qoder 中国版（qoder.cn / gateway.qoder.com.cn），clientId 与国际版不同。 */
    val QODER_CN: QoderProduct = QoderProduct(
        id = "qodercn",
        displayName = "Qoder (中国版)",
        authBase = "https://qoder.cn",
        openApiBase = "https://openapi.qoder.com.cn",
        encryptedInferBase = "https://gateway.qoder.com.cn",
        clientId = "732aef47-9cf2-46a2-95fe-4cebb5d0d1fa",
        clientMetadataJson = METADATA_CLI,
        sessionType = "qoder_work",
        hosts = listOf("qoder.cn", "qoder.com.cn"),
        models = listOf(
            QoderModel("auto", "Auto", 200_000, supportsImage = true, isReasoning = true),
            QoderModel("qmodel_38max", "Qwen3.8-Max", 1_000_000, true, true, "medium", supportsDisable = true,
                efforts = listOf("xhigh", "low", "medium")),
            QoderModel("qfmodel", "Qwen3.8-Flash", 1_000_000, true, true, "medium", supportsDisable = true,
                efforts = listOf("xhigh", "low", "medium")),
            QoderModel("qmodel_latest", "Qwen3.7-Max", 1_000_000, true, true, supportsDisable = true),
            QoderModel("qmodel", "Qwen3.7-Plus", 1_000_000, true, true, supportsDisable = true),
            QoderModel("q37fmodel", "Qwen3.7-Flash", 1_000_000, true, true),
            QoderModel("dmodel", "DeepSeek-V4-Pro", 1_000_000, true, true, "max", supportsDisable = true,
                efforts = listOf("high", "max")),
            QoderModel("dfmodel", "DeepSeek-Flash", 1_000_000, true, false, "max", supportsDisable = true,
                efforts = listOf("high", "max", "low")),
            QoderModel("gmodel", "GLM-5.3", 1_000_000, true, true, "max",
                efforts = listOf("high", "low", "max")),
            QoderModel("gfmodel", "GLM-5.3-Flash", 1_000_000, true, true, "max",
                efforts = listOf("high", "max")),
            QoderModel("gm51model", "GLM-5.2", 1_000_000, true, true, "max", supportsDisable = true,
                efforts = listOf("high", "max")),
            QoderModel("kmodel_latest", "Kimi-K3", 1_000_000, true, false, "max",
                efforts = listOf("high", "low", "max")),
            QoderModel("kmodel", "Kimi-K2.8-Preview", 1_000_000, true, true, "max",
                efforts = listOf("high", "low", "max")),
            QoderModel("mmodel", "MiniMax-M2.7", 200_000, supportsImage = false, isReasoning = false),
        ),
    )
}
