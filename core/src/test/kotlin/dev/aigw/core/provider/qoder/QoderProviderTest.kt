package dev.aigw.core.provider.qoder

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import dev.aigw.core.provider.ACTION_CHECKIN
import dev.aigw.core.provider.CreditUnit
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderCapability
import dev.aigw.core.provider.ProviderHooks
import dev.aigw.core.provider.StreamingChatCall
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * QoderProvider：设备码协议、凭证解析、WASM 加密桥、以及用本地假上游跑通
 * 「信封 SSE → 标准 OpenAI SSE」的流式 / 非流式对话。
 */
class QoderProviderTest {

    private val provider = QoderProvider(QoderProducts.QODER)

    // ------------------------------------------------------------------ PKCE / 登录

    @Test
    fun `PKCE 与登录 URL 构造符合协议`() {
        val verifier = QoderPkce.newVerifier()
        assertTrue(verifier.length in 43..128, "verifier 长度 ${verifier.length}")
        assertTrue(verifier.all { it.isLetterOrDigit() || it in "-._~" }, "verifier 字符集")
        val challenge = QoderPkce.challenge(verifier)
        assertTrue(challenge.length == 43, "sha256 base64url 无 padding 应为 43 字符：${challenge.length}")
        assertTrue(!challenge.contains('=') && !challenge.contains('+') && !challenge.contains('/'))

        val ticket = provider.startDeviceAuth()
        assertTrue(ticket.loginUrl.startsWith("https://qoder.com/device/selectAccounts?"), ticket.loginUrl)
        assertTrue(ticket.loginUrl.contains("challenge_method=S256"), ticket.loginUrl)
        assertTrue(ticket.loginUrl.contains("client_id=e883ade2-e6e3-4d6d-adf7-f92ceff5fdcb"), ticket.loginUrl)
        assertTrue(ticket.loginUrl.contains("machine_id="), ticket.loginUrl)
        val session = QoderDeviceSession.decode(ticket.state)
        assertNotNull(session)
        val challengeInUrl = Regex("challenge=([^&]+)").find(ticket.loginUrl)?.groupValues?.get(1).orEmpty()
        assertEquals(challengeInUrl, QoderPkce.challenge(session.verifier), "state 里的 verifier 必须与 URL 里的 challenge 对应")

        // 中国版用另一个 clientId
        val cn = QoderProvider(QoderProducts.QODER_CN).startDeviceAuth()
        assertTrue(cn.loginUrl.startsWith("https://qoder.cn/device/selectAccounts?"), cn.loginUrl)
        assertTrue(cn.loginUrl.contains("client_id=732aef47-9cf2-46a2-95fe-4cebb5d0d1fa"), cn.loginUrl)
    }

    @Test
    fun `token 响应解析兼容登录与续期字段`() {
        val login = parseQoderTokenPayload(
            JsonParser.parseString(
                """{"token":"at-1","refresh_token":"rt-1","expires_at":1797317174,"refresh_token_expires_at":1799909174,"user_id":"u-1","user_name":"张三"}""",
            ).asJsonObject,
        )!!
        assertEquals("at-1", login.accessToken)
        assertEquals("rt-1", login.refreshToken)
        assertEquals(1797317174000L, login.expiresAt, "10 位秒要换算成毫秒")
        assertEquals("u-1", login.uid)
        assertEquals("张三", login.userName)

        val refresh = parseQoderTokenPayload(
            JsonParser.parseString("""{"device_token":"at-2","refresh_token":"rt-2","expires_at":"1797317200"}""").asJsonObject,
        )!!
        assertEquals("at-2", refresh.accessToken, "续期响应用 device_token 字段")
        assertEquals(1797317200000L, refresh.expiresAt)

        val wrapped = parseQoderTokenPayload(
            JsonParser.parseString("""{"data":{"access_token":"at-3","expires_at":"2026-12-15T10:00:00Z"}}""").asJsonObject,
        )!!
        assertEquals("at-3", wrapped.accessToken, "兼容一层 data 包装")
        assertEquals(1797328800000L, wrapped.expiresAt, "ISO 时间解析")
    }

    @Test
    fun `凭证序列化往返且兼容旧的 security_oauth_token 字段`() {
        val cred = QoderCredential("at", "rt", 1797317174000L, 1799909174000L, "mid", "uid", "nick")
        val parsed = QoderCredential.parse(cred.toSecret())!!
        assertEquals(cred, parsed)
        val old = QoderCredential.parse("""{"security_oauth_token":"old-at","machine_id":"m2","uid":"u2"}""")!!
        assertEquals("old-at", old.accessToken)
        assertEquals("m2", old.machineId)
    }

    // ------------------------------------------------------------------ WASM 桥

    @Test
    fun `WASM 桥生成鉴权字段并构造加密推理请求`() {
        val fields = QoderWasm.generateRuntimeAuthFields("u-test", "tok-test")
        assertTrue(fields.encryptUserInfo.isNotEmpty(), "encrypt_user_info 不应为空")
        assertTrue(fields.key.isNotEmpty(), "key 不应为空")

        val body = JsonParser.parseString(
            """{"model":"qfmodel","stream":true,"messages":[{"role":"system","content":"You are an AI agent, powered by DeepSeek Harness."},{"role":"user","content":"你好"}]}""",
        ).asJsonObject
        val model = QoderProducts.QODER.models.first { it.key == "qfmodel" }
        val payload = provider.buildInferPayload(body, "qfmodel", model)
        val payloadObj = JsonParser.parseString(payload).asJsonObject
        assertEquals("agent", payloadObj.getAsJsonObject("business").get("type").asString, "business 必填")
        assertEquals("You are an AI assistant.", payloadObj.getAsJsonArray("system")[0].asJsonObject.get("text").asString)
        assertTrue(payloadObj.getAsJsonArray("messages").none { it.asJsonObject.get("role").asString == "system" }, "system 不进 messages")

        val req = QoderWasm.prepareInfer(
            host = QoderProducts.QODER.encryptedInferBase,
            payloadJson = payload,
            modelKey = "qfmodel",
            source = "system",
            uid = "u-test",
            securityOauthToken = "tok-test",
            machineId = "11111111-2222-3333-4444-555555555555",
            metadataJson = QoderProducts.QODER.clientMetadataJson,
        )
        assertTrue(
            req.url.startsWith("https://api2.qoder.sh/algo/api/v2/service/pro/sse/agent_chat_generation?"),
            "加密端点 URL 不对：${req.url}",
        )
        assertTrue(req.url.contains("Encode=1") && req.url.contains("AgentId=agent_common"), req.url)
        val auth = req.headers.entries.firstOrNull { it.key.equals("Authorization", ignoreCase = true) }?.value.orEmpty()
        assertTrue(auth.startsWith("Bearer COSY."), "Authorization 必须由 WASM 生成：$auth")
        assertTrue(req.headers.entries.any { it.key.equals("X-Model-Key", true) && it.value == "qfmodel" }, "X-Model-Key 头")
        assertTrue(req.headers.entries.any { it.key.equals("Cosy-MachineId", true) }, "Cosy-MachineId 头")
        assertTrue(req.body.isNotEmpty() && !req.body.startsWith("{"), "请求体应为密文而不是明文 JSON")

        // 第二次调用必须仍能正常分配/释放（context 与 result 的 free 正常）
        val again = QoderWasm.prepareInfer(
            host = QoderProducts.QODER.encryptedInferBase,
            payloadJson = payload,
            modelKey = "qfmodel",
            source = "system",
            uid = "u-test",
            securityOauthToken = "tok-test",
            machineId = "11111111-2222-3333-4444-555555555555",
            metadataJson = QoderProducts.QODER.clientMetadataJson,
        )
        assertTrue(again.url.contains("agent_chat_generation") && again.body.isNotEmpty())
    }

    // ------------------------------------------------------------------ 信封 SSE

    @Test
    fun `信封 SSE 被剥成标准 OpenAI SSE`() {
        val raw = listOf(
            """data:{"headers":{},"body":"{\"choices\":[{\"delta\":{\"content\":\"你\"}}]}","statusCodeValue":200,"statusCode":"OK"}""",
            "",
            """data:{"headers":{},"body":null,"statusCodeValue":200,"statusCode":"OK"}""",
            "",
            """data:{"headers":{},"body":null,"statusCodeValue":200,"statusCode":"OK"}""",
            "",
            """data:{"headers":{},"body":"{\"choices\":[{\"delta\":{\"content\":\"好\"}}]}","statusCodeValue":200,"statusCode":"OK"}""",
            "",
            "data:[DONE]",
            "",
        ).joinToString("\n")
        val out = QoderEnvelopeInputStream(raw.byteInputStream(Charsets.UTF_8)).readBytes().toString(Charsets.UTF_8)
        val dataLines = out.lines().filter { it.startsWith("data:") }
        assertEquals(3, dataLines.size, "心跳帧应被丢弃，只剩 2 个 chunk + DONE：$out")
        assertTrue(dataLines[0].contains("\"content\":\"你\""), dataLines[0])
        assertTrue(dataLines[1].contains("\"content\":\"好\""), dataLines[1])
        assertEquals("data: [DONE]", dataLines[2])

        // 业务错误帧保真转发（code 独立保留）
        val errRaw = """data:{"headers":{},"body":"{\"code\":\"10605\",\"message\":\"isQueued\"}","statusCodeValue":200,"statusCode":"OK"}""" + "\n"
        val errOut = QoderEnvelopeInputStream(errRaw.byteInputStream(Charsets.UTF_8)).readBytes().toString(Charsets.UTF_8)
        val errObj = JsonParser.parseString(errOut.removePrefix("data:").trim()).asJsonObject
        assertEquals("10605", errObj.get("code").asString, "10605 排队码必须保留在顶层")
        assertEquals("isQueued", errObj.get("message").asString, "message 原样转发")
        assertEquals("model_error", errObj.get("type").asString)
    }

    // ------------------------------------------------------------------ 本地假上游端到端

    private class StubUpstream : AutoCloseable {
        val requests = CopyOnWriteArrayList<Triple<String, Map<String, String>, String>>()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port: Int get() = server.address.port
        var streamingBody: String = defaultStream()

        init {
            server.createContext("/") { ex ->
                val bodyText = ex.requestBody.readBytes().toString(StandardCharsets.UTF_8)
                val headers = ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString(",") }
                requests.add(Triple(ex.requestURI.toString(), headers, bodyText))
                val bytes = streamingBody.toByteArray(StandardCharsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            server.start()
        }

        override fun close() = server.stop(0)

        companion object {
            fun defaultStream(): String = listOf(
                """data:{"headers":{},"body":"{\"id\":\"cmpl-1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"qfmodel\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"你好\"},\"finish_reason\":null}]}","statusCodeValue":200,"statusCode":"OK"}""",
                "",
                """data:{"headers":{},"body":null,"statusCodeValue":200,"statusCode":"OK"}""",
                "",
                """data:{"headers":{},"body":"{\"id\":\"cmpl-1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"qfmodel\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"，世界\"},\"finish_reason\":null}]}","statusCodeValue":200,"statusCode":"OK"}""",
                "",
                """data:{"headers":{},"body":"{\"id\":\"cmpl-1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"qfmodel\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":2,\"total_tokens\":7}}","statusCodeValue":200,"statusCode":"OK"}""",
                "",
                "data:[DONE]",
                "",
            ).joinToString("\n")
        }
    }

    private fun account(): ProviderAccount {
        val cred = QoderCredential("at-test", "rt-test", 0L, 0L, "11111111-2222-3333-4444-555555555555", "uid-test", "测试账号")
        return ProviderAccount("qoder", "uid-test", "测试账号", cred.toSecret())
    }

    private fun providerWithStub(stub: StubUpstream): QoderProvider {
        val product = QoderProducts.QODER.copy(encryptedInferBase = "http://127.0.0.1:${stub.port}")
        return QoderProvider(product, hooks = ProviderHooks())
    }

    @Test
    fun `流式对话走本地假上游并剥掉信封`() {
        StubUpstream().use { stub ->
            val call = providerWithStub(stub).openChat(
                account(),
                """{"model":"qfmodel","stream":true,"messages":[{"role":"user","content":"打个招呼"}]}""",
            )
            assertTrue(call is StreamingChatCall, "应为流式调用：${call.javaClass.simpleName}")
            val text = call.stream!!.readBytes().toString(Charsets.UTF_8)
            val dataLines = text.lines().filter { it.startsWith("data:") }
            assertTrue(dataLines.size == 4, "2 个 chunk + usage 末帧 + DONE：$text")
            assertTrue(dataLines[0].contains("你好"), dataLines[0])
            assertTrue(dataLines[1].contains("，世界"), dataLines[1])
            assertTrue(dataLines[3] == "data: [DONE]" || dataLines.last() == "data: [DONE]", "必须以 [DONE] 结尾：$text")
            call.close()

            val (uri, headers, body) = stub.requests.single()
            assertTrue(uri.startsWith("/algo/api/v2/service/pro/sse/agent_chat_generation?"), uri)
            assertTrue(headers["authorization"].orEmpty().startsWith("Bearer COSY."), "带 WASM 生成的 COSY 签名")
            assertTrue(headers["x-model-key"] == "qfmodel", "X-Model-Key：${headers["x-model-key"]}")
            assertTrue(body.isNotEmpty() && !body.startsWith("{"), "发往上游的应是密文")
        }
    }

    @Test
    fun `非流式对话把信封 SSE 聚合成 OpenAI completion`() {
        StubUpstream().use { stub ->
            val call = providerWithStub(stub).openChat(
                account(),
                """{"model":"qfmodel","stream":false,"messages":[{"role":"user","content":"打个招呼"}]}""",
            )
            val aggregated = call.aggregated
            assertNotNull(aggregated, "非流式应返回聚合后的完成 JSON；实际 ${call.javaClass.simpleName} error=${call.errorBody}")
            val obj = JsonParser.parseString(aggregated).asJsonObject
            assertEquals("你好，世界", obj.getAsJsonArray("choices")[0].asJsonObject.getAsJsonObject("message").get("content").asString)
            assertEquals("qfmodel", obj.get("model").asString)
        }
    }

    @Test
    fun `上游错误分类`() {
        assertEquals(ErrorKind.SOFT_RATE, provider.classify(403, """{"code":"10605","message":"{\"code\":\"10605\",\"retryAfterSeconds\":30}"}""").kind)
        assertEquals(ErrorKind.SESSION_DEAD, provider.classify(401, """{"message":"invalid token"}""").kind)
        assertEquals(ErrorKind.SESSION_DEAD, provider.classify(403, """{"code":"105","message":"auth error"}""").kind)
        assertEquals(ErrorKind.QUOTA, provider.classify(403, """{"code":"110","message":"quota exceeded"}""").kind)
        assertEquals(ErrorKind.SOFT_RATE, provider.classify(429, "too many requests").kind)
        assertEquals(ErrorKind.SERVER, provider.classify(502, "bad gateway").kind)
        assertEquals(ErrorKind.CLIENT, provider.classify(400, """{"message":"Unsupported model"}""").kind)
    }

    @Test
    fun `模型列表与别名解析`() {
        val view = provider.listModels(account())
        assertEquals(17, view.models.size, "国际版兜底目录 17 个模型")
        assertTrue(view.models.any { it.id == "qfmodel" && it.name == "Qwen3.8-Flash" && it.contextWindow == 1_000_000L })
        assertEquals("qfmodel", provider.resolveModel("qwen3.8-flash"), "显示名要能映射回目录 key")
        assertEquals("qfmodel", provider.resolveModel("qfmodel"))
        assertEquals("auto", provider.resolveModel("auto"))
        assertTrue(provider.listModels(null).models.isEmpty(), "无账号不报模型")
        assertEquals(14, QoderProvider(QoderProducts.QODER_CN).listModels(account()).models.size, "中国版 14 个模型")
    }

    // ------------------------------------------------------------------ 额度

    @Test
    fun `额度查询解析用量接口并带上 Bearer 与 Cosy-ClientType`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var seenAuth = ""
        var seenClientType = ""
        server.createContext("/sash/api/v2/me/usage") { ex ->
            seenAuth = ex.requestHeaders.getFirst("Authorization").orEmpty()
            seenClientType = ex.requestHeaders.getFirst("Cosy-ClientType").orEmpty()
            val body = """{"displayMode":"qoder","qoderUsage":{"userQuota":{"total":0,"used":0,"remaining":0,"unit":"credits"},"addOnQuota":{"total":100,"used":0,"remaining":100,"unit":"credits"},"dedicatedResourcePackages":[{"name":"活动包","remaining":50}]}}"""
                .toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val p = QoderProvider(QoderProducts.QODER.copy(openApiBase = "http://127.0.0.1:${server.address.port}"))
            assertTrue(p.capabilities.contains(ProviderCapability.CREDIT_REFRESH), "要声明 CREDIT_REFRESH 才有额度刷新")
            val info = p.creditInfo(account())
            assertNotNull(info, "额度查询应返回结果")
            assertEquals(150L, info.balance, "套餐 0 + 资源包 100 + 专用包 50")
            assertTrue(info.detail.contains("资源包 100") && info.detail.contains("活动包 50"), info.detail)
            assertEquals(CreditUnit.CREDITS, info.unit)
            assertEquals("Bearer at-test", seenAuth)
            assertEquals("10", seenClientType, "sash 端点用桌面端身份 Cosy-ClientType: 10")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `额度解析区分查询失败与零余额`() {
        assertEquals(null, parseUsageBalance("""{"displayMode":"enterprise","enterpriseUsage":{"detailUrl":"https://x"}}"""), "企业版无额度数字 → null")
        assertEquals(null, parseUsageBalance("not json"), "非法响应 → null")
        assertEquals(null, parseUsageBalance("""{"displayMode":"qoder","qoderUsage":{}}"""), "一个包都解析不出 → null 而不是 0")
        val zero = parseUsageBalance("""{"displayMode":"qoder","qoderUsage":{"userQuota":{"total":0,"used":0,"remaining":0}}}""")
        assertNotNull(zero)
        assertEquals(0L, zero.balance, "明确的 0 余额要返回 0")
        assertEquals(50L, parseUsageBalance("""{"qoderUsage":{"addOnQuota":{"total":80,"used":30}}}""")?.balance, "缺 remaining 时用 total-used")
        assertEquals(0L, parseUsageBalance("""{"qoderUsage":{"userQuota":{"total":10,"used":20}}}""")?.balance, "负值 clamp 到 0")
    }

    // ------------------------------------------------------------------ 每日积分领取（签到）

    /**
     * 签到假上游：记录 (method, path, body) 与请求头；
     * `/sash/api/v1/me/campaigns`（GET 列表 / POST claim）与 `/sash/api/v2/me/usage` 各有固定响应。
     */
    private class CheckinStub(
        val campaignsJson: String,
        val claimJson: String = """{"status":"CLAIMED","replayed":false,"benefit":{"amount":100}}""",
        val usageJson: String = """{"displayMode":"qoder","qoderUsage":{"addOnQuota":{"total":100,"remaining":0}}}""",
    ) : AutoCloseable {
        val requests = CopyOnWriteArrayList<Triple<String, String, String>>()
        val headers = CopyOnWriteArrayList<Map<String, String>>()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port: Int get() = server.address.port

        init {
            server.createContext("/sash/api/v1/me/campaigns") { ex ->
                val body = ex.requestBody.readBytes().toString(StandardCharsets.UTF_8)
                requests.add(Triple(ex.requestMethod, ex.requestURI.path, body))
                headers.add(ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString(",") })
                val resp = if (ex.requestURI.path.endsWith("/claim")) claimJson else campaignsJson
                val bytes = resp.toByteArray(StandardCharsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            server.createContext("/sash/api/v2/me/usage") { ex ->
                val bytes = usageJson.toByteArray(StandardCharsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            server.start()
        }

        override fun close() = server.stop(0)
    }

    private fun atUtc8(dateTime: String): Long =
        java.time.OffsetDateTime.parse(dateTime).toInstant().toEpochMilli()

    private fun checkinProvider(port: Int, nowMs: Long = atUtc8("2026-12-15T12:00:00+08:00")): QoderProvider =
        QoderProvider(
            QoderProducts.QODER.copy(openApiBase = "http://127.0.0.1:$port"),
            hooks = ProviderHooks(),
            nowMillis = { nowMs },
        )

    private val claimableCampaigns = """{"showCampaign":true,"claimable":true,"campaigns":[
        {"campaignId":"c1","actionType":"CLAIM_BENEFIT","claimStatus":"CLAIMABLE","benefit":{"amount":100}},
        {"campaignId":"v1","actionType":"VIEW_DETAILS"}
    ]}"""

    @Test
    fun `能力声明包含签到与额度刷新`() {
        assertTrue(ProviderCapability.CHECKIN in provider.capabilities, "应支持每日签到")
        assertTrue(ProviderCapability.CREDIT_REFRESH in provider.capabilities, "应支持额度刷新")
    }

    @Test
    fun `签到领取可领活动并汇总积分`() {
        CheckinStub(campaignsJson = claimableCampaigns).use { stub ->
            val result = checkinProvider(stub.port).performAction(account(), ACTION_CHECKIN, JsonObject())
            assertTrue(result.ok, "应领取成功：${result.message}")
            assertEquals("领取成功 +100 credits", result.message)

            val claimIdx = stub.requests.indexOfFirst { it.first == "POST" }
            assertTrue(claimIdx >= 0, "应向 c1 发 claim：${stub.requests}")
            assertEquals("/sash/api/v1/me/campaigns/c1/claim", stub.requests[claimIdx].second)
            assertEquals("", stub.requests[claimIdx].third, "claim 请求体必须为空串")
            val h = stub.headers[claimIdx]
            assertEquals("Bearer at-test", h["authorization"])
            assertEquals("10", h["cosy-clienttype"], "必须带桌面端身份 Cosy-ClientType: 10")
            assertTrue(h["accept"].orEmpty().contains("application/json"), "Accept: ${h["accept"]}")
        }
    }

    @Test
    fun `刷新后看到 CLAIMED 报今天已领取`() {
        val claimed = """{"showCampaign":true,"campaigns":[
            {"campaignId":"c1","actionType":"CLAIM_BENEFIT","claimStatus":"CLAIMED","benefit":{"amount":100}}
        ]}"""
        CheckinStub(campaignsJson = claimed).use { stub ->
            val result = checkinProvider(stub.port, atUtc8("2026-12-15T12:00:00+08:00"))
                .performAction(account(), ACTION_CHECKIN, JsonObject())
            assertTrue(result.ok, result.message)
            assertEquals("今天已领取", result.message)
            assertTrue(stub.requests.none { it.first == "POST" }, "已领取不应再 POST claim")
        }
    }

    @Test
    fun `刷新前 10 点前看到 CLAIMED 不误报今天已领取`() {
        val claimed = """{"campaigns":[
            {"campaignId":"c1","actionType":"CLAIM_BENEFIT","claimStatus":"CLAIMED","benefit":{"amount":100}}
        ]}"""
        CheckinStub(campaignsJson = claimed).use { stub ->
            val result = checkinProvider(stub.port, atUtc8("2026-12-15T09:30:00+08:00"))
                .performAction(account(), ACTION_CHECKIN, JsonObject())
            assertTrue(!result.ok, "刷新前应如实报尚未刷新：${result.message}")
            assertTrue(result.message.contains("尚未刷新"), result.message)
        }
    }

    @Test
    fun `claim 响应 replayed true 视为已领取`() {
        CheckinStub(
            campaignsJson = claimableCampaigns,
            claimJson = """{"replayed":true}""",
        ).use { stub ->
            val result = checkinProvider(stub.port).performAction(account(), ACTION_CHECKIN, JsonObject())
            assertTrue(result.ok, result.message)
            assertEquals("今天已领取", result.message)
        }
    }

    @Test
    fun `没有 CLAIM_BENEFIT 且用量缺 addOnQuota 时提示未开通`() {
        CheckinStub(
            campaignsJson = """{"campaigns":[]}""",
            usageJson = """{"displayMode":"qoder","qoderUsage":{"userQuota":{"total":0,"used":0,"remaining":0}}}""",
        ).use { stub ->
            val result = checkinProvider(stub.port).performAction(account(), ACTION_CHECKIN, JsonObject())
            assertTrue(!result.ok, result.message)
            assertTrue(result.message.contains("开通"), result.message)
        }
    }

    @Test
    fun `活动解析与 10 点刷新判定`() {
        val list = provider.parseCampaigns(claimableCampaigns)!!
        assertEquals(2, list.size)
        assertEquals("c1", list[0].id)
        assertEquals("CLAIM_BENEFIT", list[0].actionType)
        assertEquals("CLAIMABLE", list[0].claimStatus)
        assertEquals(100L, list[0].amount)
        assertEquals(null, provider.parseCampaigns("not json"))
        assertEquals(emptyList(), provider.parseCampaigns("""{"showCampaign":false}"""))

        assertEquals(false, provider.campaignRefreshedToday(atUtc8("2026-12-15T09:59:59+08:00")))
        assertEquals(true, provider.campaignRefreshedToday(atUtc8("2026-12-15T10:00:00+08:00")))
        assertEquals(true, provider.campaignRefreshedToday(atUtc8("2026-12-15T23:59:59+08:00")))
        assertEquals(false, provider.campaignRefreshedToday(atUtc8("2026-12-16T00:00:00+08:00")))

        assertEquals(true, provider.usageHasAddOnQuota("""{"qoderUsage":{"addOnQuota":{"total":100,"remaining":0}}}"""))
        assertEquals(false, provider.usageHasAddOnQuota("""{"qoderUsage":{"userQuota":{"total":0}}}"""))
        assertEquals(false, provider.usageHasAddOnQuota("""{"qoderUsage":{"addOnQuota":null}}"""))
        assertEquals(null, provider.usageHasAddOnQuota("not json"))
    }

    @Test
    fun `模型目录带思考档位信息`() {
        val models = provider.listModels(account()).models
        val qf = models.first { it.id == "qfmodel" }
        assertEquals("1", qf.extra["reasoning"])
        assertEquals("xhigh,low,medium", qf.extra["efforts"])
        assertEquals("medium", qf.extra["default_effort"])
        assertEquals("1", qf.extra["supports_disable"])
        val dm = models.first { it.id == "dmodel" }
        assertEquals("high,max", dm.extra["efforts"])
        assertEquals("max", dm.extra["default_effort"])
        val qmax = models.first { it.id == "qmodel_latest" }
        assertEquals(null, qmax.extra["efforts"], "Qwen3.7-Max 没有档位可选，只有关闭思考")
        assertEquals("1", qmax.extra["supports_disable"])
        val auto = models.first { it.id == "auto" }
        assertEquals(null, auto.extra["efforts"])
        assertEquals(null, auto.extra["default_effort"])

        val cn = QoderProvider(QoderProducts.QODER_CN).listModels(account()).models
        assertEquals("xhigh,low,medium", cn.first { it.id == "qfmodel" }.extra["efforts"])
        assertEquals("high,max", cn.first { it.id == "gm51model" }.extra["efforts"])
        assertEquals(null, cn.first { it.id == "q37fmodel" }.extra["efforts"], "Qwen3.7-Flash 目录里没有 thinking_config")
    }

    @Test
    fun `额度包明细拆出套餐资源包与专用包`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/sash/api/v2/me/usage") { ex ->
            val body = """{"displayMode":"qoder","qoderUsage":{"userQuota":{"total":200,"used":50,"remaining":150,"unit":"credits"},"addOnQuota":{"total":100,"used":30,"remaining":70,"unit":"credits"},"dedicatedResourcePackages":[{"name":"活动包","remaining":50}],"expiresAt":253402214400000}}"""
                .toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val p = QoderProvider(QoderProducts.QODER.copy(openApiBase = "http://127.0.0.1:${server.address.port}"))
            val packs = p.creditPacks(account())
            assertEquals(3, packs.size)
            val meal = packs[0]
            assertEquals("套餐额度", meal.name)
            assertEquals("套餐", meal.group)
            assertEquals(200L, meal.limit)
            assertEquals(50L, meal.used)
            assertEquals(150L, meal.remain)
            assertEquals(0L, meal.expireAt, "9999 年的永不过期哨兵值记 0")
            val addon = packs[1]
            assertEquals("资源包", addon.name)
            assertEquals("资源包", addon.group)
            assertEquals(100L, addon.limit)
            assertEquals(30L, addon.used)
            assertEquals(70L, addon.remain)
            val dedicated = packs[2]
            assertEquals("活动包", dedicated.name)
            assertEquals("专用资源包", dedicated.group)
            assertEquals(50L, dedicated.remain)
        } finally {
            server.stop(0)
        }
        assertEquals(emptyList(), parseUsagePacks("""{"displayMode":"enterprise","enterpriseUsage":{}}"""))
        assertEquals(emptyList(), parseUsagePacks("not json"))
        assertEquals(emptyList(), parseUsagePacks("""{"qoderUsage":{}}"""))
        val exp = parseUsagePacks("""{"qoderUsage":{"userQuota":{"total":10,"used":2},"expiresAt":1797317174000}}""").single()
        assertEquals(8L, exp.remain, "缺 remaining 时用 total-used")
        assertEquals(1797317174L, exp.expireAt, "毫秒过期时间换算成秒")
    }
}
