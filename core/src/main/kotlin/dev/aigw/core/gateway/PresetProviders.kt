package dev.aigw.core.gateway

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * 预设「可反代」API 供应商。
 *
 * 清单来自 dsh-our-free-model 的聚合渠道注册表（`src/providers/registry.json`，MIT）：
 * 只取「官方端点 + 你自己的 API Key + OpenAI 兼容（openai-chat）」的条目（62 家），
 * 它们是标准反向代理用法 —— 在「自定义供应商」里填上 Key 即可用，
 * providerId 形如 `custom:deepseek`，模型名 `custom:deepseek/<model>`。
 *
 * 播种规则：
 * - 首次启动（或预设版本升级）把本机还没有的预设写进 `settings/custom.json`，只写一次；
 * - 已有同名自定义供应商（用户自己配的）不被覆盖；
 * - 用户删掉的预设记入 dismissed，之后不再塞回来；
 * - `apiKeys` 恒为空——Key 由用户在界面里填，不随预设分发。
 */
object PresetProviders {

    /** classpath 资源：由 `packaging` 之前的构建脚本从注册表抽取，随 core.jar 分发。 */
    const val RESOURCE = "/dev/aigw/core/gateway/preset-providers.json"

    /** 播种标记：记录已播种的预设版本与用户删掉的 key。 */
    const val MARKER_KEY = "settings/preset-providers.json"

    /** 预设清单版本；以后增删预设时 +1，升级后会补齐新增的（不会复活被删的）。 */
    const val PRESET_VERSION = 1

    data class PresetProvider(
        val key: String,
        val name: String,
        val baseUrl: String,
        val category: String,
        val models: List<String>,
    ) {
        fun toConfig(): CustomProviderConfig = CustomProviderConfig(
            key = key,
            name = name,
            baseUrl = baseUrl,
            apiKeys = emptyList(),
            protocol = CustomProviderConfig.PROTOCOL_OPENAI,
            models = models,
        )
    }

    @Volatile
    private var cache: List<PresetProvider>? = null

    /** 读取 classpath 里的预设清单；资源缺失或损坏时返回空列表（不抛异常）。 */
    fun loadPresets(): List<PresetProvider> {
        cache?.let { return it }
        synchronized(this) {
            cache?.let { return it }
            val loaded = runCatching { parsePresets(readResource()) }.getOrDefault(emptyList())
            cache = loaded
            return loaded
        }
    }

    private fun readResource(): String {
        val stream = PresetProviders::class.java.getResourceAsStream(RESOURCE) ?: return ""
        return stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun parsePresets(text: String): List<PresetProvider> {
        if (text.isBlank()) return emptyList()
        val root = JsonParser.parseString(text).asJsonObject
        val array = root.getAsJsonArray("providers") ?: return emptyList()
        val out = ArrayList<PresetProvider>()
        for (element in array) {
            val obj = runCatching { element.asJsonObject }.getOrNull() ?: continue
            val key = obj.get("key")?.asString?.trim().orEmpty()
            val baseUrl = obj.get("baseUrl")?.asString?.trim().orEmpty()
            if (key.isEmpty() || baseUrl.isEmpty()) continue
            // 防御：key 必须已是 custom provider 的规范形态，地址不能带未替换的占位符
            if (CustomProviderConfig.normalizeKey(key) != key) continue
            if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) continue
            if (baseUrl.contains('{') || baseUrl.contains('}')) continue
            val models = obj.getAsJsonArray("models")
                ?.mapNotNull { runCatching { it.asString }.getOrNull() }
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?: emptyList()
            out.add(
                PresetProvider(
                    key = key,
                    name = obj.get("name")?.asString?.trim().orEmpty().ifEmpty { key },
                    baseUrl = baseUrl,
                    category = obj.get("category")?.asString?.trim().orEmpty(),
                    models = models,
                ),
            )
        }
        return out
    }

    private data class Marker(val version: Int, val dismissed: Set<String>)

    private fun readMarker(engine: GatewayEngine): Marker? {
        val raw = engine.store().read(MARKER_KEY) ?: return null
        return runCatching {
            val obj = JsonParser.parseString(raw).asJsonObject
            val version = runCatching { obj.get("version")?.asInt ?: 0 }.getOrDefault(0)
            val dismissed = obj.getAsJsonArray("dismissed")
                ?.mapNotNull { runCatching { it.asString }.getOrNull() }
                ?.toSet()
                ?: emptySet()
            Marker(version, dismissed)
        }.getOrNull()
    }

    private fun writeMarker(engine: GatewayEngine, version: Int, dismissed: Set<String>, added: Int) {
        val obj = JsonObject().apply {
            addProperty("version", version)
            addProperty("seededAt", System.currentTimeMillis())
            addProperty("added", added)
            add("dismissed", JsonArray().apply { dismissed.sorted().forEach { add(it) } })
        }
        runCatching { engine.store().write(MARKER_KEY, obj.toString()) }
    }

    /**
     * 启动时调用一次：把预设写进自定义供应商并登记进路由表。
     *
     * @return 本次实际新增的预设数量；已播种过（同版本）时返回 0。
     */
    fun seed(engine: GatewayEngine): Int {
        val presets = loadPresets()
        if (presets.isEmpty()) return 0
        val marker = readMarker(engine)
        if (marker != null && marker.version >= PRESET_VERSION) return 0
        val dismissed = marker?.dismissed ?: emptySet()
        val existing = runCatching { engine.settingsRepository.loadCustomProviders() }.getOrDefault(emptyList())
        val existingKeys = existing.map { it.key }.toSet()
        val toAdd = presets.filter { it.key !in existingKeys && it.key !in dismissed }.map { it.toConfig() }
        if (toAdd.isNotEmpty()) {
            engine.settingsRepository.saveCustomProviders(existing + toAdd)
            engine.reloadCustomProviders()
            engine.log("已加入 ${toAdd.size} 家预设「可反代」API 供应商（在 自定义供应商 里填 Key 即可启用）")
        }
        writeMarker(engine, PRESET_VERSION, dismissed, toAdd.size)
        return toAdd.size
    }

    /** 用户删掉某个自定义供应商时调用：若是预设则记入 dismissed，之后不再被播种回来。 */
    fun markDismissed(engine: GatewayEngine, key: String) {
        val normalized = CustomProviderConfig.normalizeKey(key)
        if (normalized.isEmpty()) return
        val marker = readMarker(engine)
        val dismissed = (marker?.dismissed ?: emptySet()) + normalized
        writeMarker(engine, maxOf(marker?.version ?: 0, PRESET_VERSION), dismissed, 0)
    }
}

/**
 * 已下线的内置供应商：ChatGPT 与 Antigravity。
 *
 * 从 1.2.0 起这两家不再登记进 [ProviderRegistry]（上游登录态/额度已不可用），
 * 启动时把旧数据目录里仍残留的这两家账号从账号池里清掉，避免「账号页还挂着两个
 * 永远失败的账号」。只清理未登记为内置供应商的 id——同一进程里若有人显式注册了
 * 同名 provider（测试或后续恢复），不会被误删。
 */
object RetiredProviders {

    val IDS: List<String> = listOf("chatgpt", "antigravity")

    /** @return 清理掉的账号数量。 */
    fun sweep(engine: GatewayEngine): Int {
        var removed = 0
        for (id in IDS) {
            if (engine.registry.get(id) != null) continue
            engine.accounts(id).forEach { status ->
                if (engine.removeAccount(id, status.uid)) removed++
            }
        }
        if (removed > 0) engine.log("已清理下线的内置供应商（chatgpt / antigravity）残留账号：$removed 个")
        return removed
    }
}
