package dev.aigw.core.gateway

import dev.aigw.core.InMemoryKeyValueStore
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.custom.CustomProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 预设「可反代」API 供应商（1.2.0）的播种、去重、删除标记与模型目录门控。
 */
class PresetProvidersTest {

    @Test
    fun `预设数据完整且都是 OpenAI 兼容的可反代 API 供应商`() {
        val presets = PresetProviders.loadPresets()
        assertTrue(presets.size >= 50, "预设数量=${presets.size}")
        assertEquals(presets.size, presets.map { it.key }.toSet().size, "key 必须唯一")
        for (p in presets) {
            assertEquals(p.key, CustomProviderConfig.normalizeKey(p.key), "key 必须已规范化：${p.key}")
            assertTrue(p.baseUrl.startsWith("https://") || p.baseUrl.startsWith("http://"), p.key)
            assertTrue(!p.baseUrl.contains('{') && !p.baseUrl.contains('}'), "${p.key} 的 baseUrl 含占位符")
            assertTrue(p.name.isNotBlank(), p.key)
            assertTrue(p.models.isNotEmpty(), "${p.key} 没有模型")
            assertTrue(p.key != "chatgpt" && p.key != "antigravity", "已下线的内置供应商不应出现在预设里")
        }
        val keys = presets.map { it.key }.toSet()
        assertTrue("deepseek" in keys && "open_router" in keys && "gemini" in keys && "nvidia_nim" in keys)
    }

    @Test
    fun `首次启动把预设写进自定义供应商且只写一次`() {
        val engine = GatewayEngine(InMemoryKeyValueStore())
        val added = PresetProviders.seed(engine)
        assertEquals(PresetProviders.loadPresets().size, added)
        val saved = engine.settingsRepository.loadCustomProviders()
        assertEquals(added, saved.size)
        assertTrue(saved.all { it.apiKeys.isEmpty() }, "预设不携带 Key")
        assertNotNull(engine.registry.get("custom:deepseek"), "预设应登记进路由表")

        // 第二次启动：标记已写，不重复播种
        assertEquals(0, PresetProviders.seed(engine))
        assertEquals(added, engine.settingsRepository.loadCustomProviders().size)
    }

    @Test
    fun `已有同名自定义供应商不被预设覆盖`() {
        val engine = GatewayEngine(InMemoryKeyValueStore())
        engine.settingsRepository.saveCustomProviders(
            listOf(
                CustomProviderConfig(
                    key = "deepseek",
                    name = "我的 DeepSeek",
                    baseUrl = "https://my.relay.example/v1",
                    apiKeys = listOf("sk-1"),
                    models = listOf("m"),
                ),
            ),
        )
        PresetProviders.seed(engine)
        val mine = engine.settingsRepository.loadCustomProviders().first { it.key == "deepseek" }
        assertEquals("我的 DeepSeek", mine.name)
        assertEquals("https://my.relay.example/v1", mine.baseUrl)
        assertEquals(listOf("sk-1"), mine.apiKeys)
    }

    @Test
    fun `删掉的预设被标记后升级重播种也不会复活`() {
        val engine = GatewayEngine(InMemoryKeyValueStore())
        PresetProviders.seed(engine)
        PresetProviders.markDismissed(engine, "deepseek")
        engine.settingsRepository.saveCustomProviders(
            engine.settingsRepository.loadCustomProviders().filterNot { it.key == "deepseek" },
        )
        engine.reloadCustomProviders()

        // 模拟以后预设版本升级（版号回到 0 触发重新播种）
        val store = engine.store()
        val marker = com.google.gson.JsonParser.parseString(store.read(PresetProviders.MARKER_KEY)!!).asJsonObject
        marker.addProperty("version", 0)
        store.write(PresetProviders.MARKER_KEY, marker.toString())
        PresetProviders.seed(engine)

        val keys = engine.settingsRepository.loadCustomProviders().map { it.key }
        assertTrue("deepseek" !in keys, "被用户删掉的预设不应被塞回来")
        assertTrue("open_router" in keys, "其它未删除的预设仍可补齐")
    }

    @Test
    fun `未填 Key 的预设不占模型目录_填了 Key 才出现`() {
        val engine = GatewayEngine(InMemoryKeyValueStore())
        engine.registry.register(
            CustomProvider(
                CustomProviderConfig(
                    key = "deepseek",
                    name = "DeepSeek",
                    baseUrl = "https://api.deepseek.com",
                    apiKeys = emptyList(),
                    models = listOf("deepseek-chat"),
                ),
            ),
        )
        fun customModels(): List<String> =
            engine.modelsStreaming { }.models.map { it.fullId }.filter { it.startsWith("custom:deepseek/") }

        assertTrue(customModels().isEmpty(), "没有账号（没填 Key）时不应上报模型")
        assertTrue(engine.modelsStreaming { }.models.size < 500, "未填 Key 的预设不应把目录灌爆")

        engine.pool.upsert(
            ProviderAccount("custom:deepseek", CustomProvider.uidOf("sk-x"), "DeepSeek", CustomProvider.secretOf("sk-x")),
        )
        assertEquals(listOf("custom:deepseek/deepseek-chat"), customModels())
    }

    @Test
    fun `填 Key 保存后模型目录快照立即失效，不用等 60 秒`() {
        val engine = GatewayEngine(InMemoryKeyValueStore())
        val bare = CustomProviderConfig(
            key = "deepseek", name = "DeepSeek", baseUrl = "https://api.deepseek.com",
            apiKeys = emptyList(), models = listOf("deepseek-chat"),
        )
        engine.settingsRepository.saveCustomProviders(listOf(bare))
        engine.reloadCustomProviders()
        assertTrue(engine.models().none { it.fullId == "custom:deepseek/deepseek-chat" }, "没填 Key 时目录里没有它")

        val withKey = bare.copy(apiKeys = listOf("sk-x"))
        engine.settingsRepository.saveCustomProviders(listOf(withKey))
        engine.syncCustomAccounts(withKey)
        engine.reloadCustomProviders()
        assertTrue(
            engine.models().any { it.fullId == "custom:deepseek/deepseek-chat" },
            "reloadCustomProviders 后模型快照必须立即失效，下一次 /v1/models 就能看到",
        )
    }

    @Test
    fun `已下线的内置供应商不再登记且残留账号被清理`() {
        val engine = GatewayEngine(InMemoryKeyValueStore())
        assertTrue(engine.registry.get("chatgpt") == null, "ChatGPT 应已下线")
        assertTrue(engine.registry.get("antigravity") == null, "Antigravity 应已下线")
        assertNotNull(engine.registry.get("trae"))
        assertNotNull(engine.registry.get("codebuddy"))
        assertNotNull(engine.registry.get("loomy"))
        assertNotNull(engine.registry.get("raccoon"))

        // 旧数据目录里残留的两家账号（直接写进池模拟升级前的数据）
        engine.pool.upsert(ProviderAccount("chatgpt", "u1", "旧 ChatGPT", "{}"))
        engine.pool.upsert(ProviderAccount("antigravity", "u2", "旧 Antigravity", "{}"))
        engine.pool.upsert(ProviderAccount("trae", "u3", "Trae", "{}"))

        val removed = RetiredProviders.sweep(engine)
        assertEquals(2, removed)
        assertTrue(engine.accounts("chatgpt").isEmpty())
        assertTrue(engine.accounts("antigravity").isEmpty())
        assertEquals(1, engine.accounts("trae").size, "未下线的供应商账号不受影响")
    }
}
