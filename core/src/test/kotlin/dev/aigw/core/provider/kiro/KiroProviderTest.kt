package dev.aigw.core.provider.kiro

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderCapability
import dev.aigw.core.provider.ProviderHooks
import dev.aigw.core.provider.StreamFailureChatCall
import dev.aigw.core.provider.StreamingChatCall
import dev.aigw.core.provider.UpstreamError
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * KiroProvider：登录 URL / 回调换 token / 续期、OpenAI → Kiro conversationState 转换、
 * AWS Event Stream 二进制帧 → OpenAI SSE 转换（正文 / 思考链 / 工具调用 / 结算），
 * 模型目录、额度解析与错误归类（全部用本地 HttpServer 桩）。
 */
class KiroProviderTest {

    private val fixedNow = 1_797_300_000_000L

    // ------------------------------------------------------------------ AWS Event Stream 帧构造

    private fun frame(
        type: String,
        payload: String,
        messageType: String = "event",
    ): ByteArray {
        val headers = ByteArrayOutputStream()
        fun header(name: String, value: String) {
            val nb = name.toByteArray(Charsets.UTF_8)
            headers.write(nb.size)
            headers.write(nb)
            headers.write(7)
            val vb = value.toByteArray(Charsets.UTF_8)
            headers.write((vb.size shr 8) and 0xFF)
            headers.write(vb.size and 0xFF)
            headers.write(vb)
        }
        header(":message-type", messageType)
        if (messageType == "event") header(":event-type", type) else header(":exception-type", type)
        header(":content-type", "application/json")
        val body = payload.toByteArray(Charsets.UTF_8)
        val hb = headers.toByteArray()
        val total = 12 + hb.size + body.size + 4
        val out = ByteArrayOutputStream()
        fun int(v: Int) {
            out.write((v shr 24) and 0xFF)
            out.write((v shr 16) and 0xFF)
            out.write((v shr 8) and 0xFF)
            out.write(v and 0xFF)
        }
        int(total)
        int(hb.size)
        int(0)
        out.write(hb)
        out.write(body)
        int(0)
        return out.toByteArray()
    }

    // ------------------------------------------------------------------ 本地桩

    private class StubServer : AutoCloseable {
        data class Req(val method: String, val path: String, val query: String, val headers: Map<String, String>, val body: String)

        val requests = CopyOnWriteArrayList<Req>()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port: Int get() = server.address.port

        @Volatile var tokenResponse: String =
            """{"accessToken":"at-1","refreshToken":"rt-1","profileArn":"arn:aws:codewhisperer:us-east-1:699475941385:profile/PROF123","expiresIn":3600}"""
        @Volatile var refreshResponse: String =
            """{"accessToken":"at-new","refreshToken":"rt-1","expiresIn":3600,"profileArn":"arn:aws:codewhisperer:us-east-1:699475941385:profile/PROF123"}"""
        @Volatile var runtimeBytes: ByteArray = ByteArray(0)
        @Volatile var runtimeContentType: String = "application/vnd.amazon.eventstream"
        @Volatile var runtimeStatus: Int = 200
        @Volatile var runtimeErrorBody: String = ""
        @Volatile var modelsResponse: String = "{}"
        @Volatile var modelsStatus: Int = 200
        @Volatile var usageResponse: String = "{}"
        @Volatile var usageStatus: Int = 200

        init {
            server.createContext("/") { ex ->
                val body = ex.requestBody.readBytes().toString(StandardCharsets.UTF_8)
                val path = ex.requestURI.path
                requests.add(
                    Req(
                        ex.requestMethod, path, ex.requestURI.rawQuery.orEmpty(),
                        ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString(",") }, body,
                    ),
                )
                fun reply(status: Int, ct: String, text: String) {
                    val bytes = text.toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", ct)
                    ex.sendResponseHeaders(status, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
                when (path) {
                    "/generateAssistantResponse" -> {
                        if (runtimeStatus != 200) {
                            reply(runtimeStatus, "application/json", runtimeErrorBody)
                        } else {
                            ex.responseHeaders.add("Content-Type", runtimeContentType)
                            ex.sendResponseHeaders(200, runtimeBytes.size.toLong())
                            ex.responseBody.use { it.write(runtimeBytes) }
                        }
                    }
                    "/oauth/token" -> reply(200, "application/json", tokenResponse)
                    "/refreshToken" -> reply(200, "application/json", refreshResponse)
                    "/List-Available-Models" -> reply(modelsStatus, "application/json", modelsResponse)
                    "/getUsageLimits" -> reply(usageStatus, "application/json", usageResponse)
                    else -> reply(404, "text/plain", "not found")
                }
            }
            server.start()
        }

        override fun close() = server.stop(0)
    }

    private fun providerFor(stub: StubServer, hooks: ProviderHooks = ProviderHooks()): KiroProvider {
        val base = "http://127.0.0.1:${stub.port}"
        return KiroProvider(
            hooks = hooks,
            nowMillis = { fixedNow },
            portalBase = base,
            authBase = base,
            runtimeUrl = "$base/generateAssistantResponse",
            managementBase = base,
            usageUrl = "$base/getUsageLimits",
        )
    }

    private val sampleUsage =
        """{"daysUntilReset":0,"subscriptionInfo":{"subscriptionTitle":"KIRO FREE","type":"Q_DEVELOPER_STANDALONE_FREE"},"usageBreakdownList":[{"resourceType":"CREDIT","unit":"INVOCATIONS","displayName":"Credit","usageLimitWithPrecision":50.0,"currentUsageWithPrecision":26.1,"usageLimit":50,"currentUsage":26,"freeTrialInfo":null}],"userInfo":{"email":"user@example.com","userId":"d-9067.user-1"}}"""

    private fun account(stub: StubServer, secret: String? = null): ProviderAccount {
        val sec = secret ?: KiroCredential(
            accessToken = "at-1", refreshToken = "rt-1",
            profileArn = "arn:aws:codewhisperer:us-east-1:699475941385:profile/PROF123",
            expiresAt = fixedNow + 3_600_000L,
        ).toSecret()
        return ProviderAccount("kiro", "d-9067.user-1", "user@example.com", sec)
    }

    private fun decodeQuery(raw: String): Map<String, String> =
        raw.split('&').filter { it.isNotEmpty() }.associate { pair ->
            val i = pair.indexOf('=')
            val k = URLDecoder.decode(pair.substring(0, i), "UTF-8")
            val v = URLDecoder.decode(pair.substring(i + 1), "UTF-8")
            k to v
        }

    // ------------------------------------------------------------------ 登录

    @Test
    fun `登录 URL 符合 Kiro 登录页 PKCE 参数`() {
        val p = KiroProvider(portalBase = "https://app.kiro.dev", nowMillis = { fixedNow })
        assertTrue(ProviderCapability.CREDIT_REFRESH in p.capabilities)
        val url = p.buildAuthUrl()
        assertTrue(url.startsWith("https://app.kiro.dev/signin?"), url)
        val q = decodeQuery(url.substringAfter('?'))
        assertTrue(q["state"].orEmpty().length >= 32, "state 应为 UUID：${q["state"]}")
        assertEquals("amp1", q["state_ext"])
        assertEquals("S256", q["code_challenge_method"])
        assertEquals(43, q["code_challenge"].orEmpty().length)
        assertEquals("http://localhost:${p.callbackPort}", q["redirect_uri"])
        assertEquals("KiroIDE", q["redirect_from"])
        assertEquals("/oauth/callback", p.callbackPath)
        assertEquals(3128, p.callbackPort)
    }

    @Test
    fun `回调换 token 并建账号（社交登录 state 带后缀）`() {
        StubServer().use { stub ->
            stub.usageResponse = sampleUsage
            val p = providerFor(stub)
            val state = decodeQuery(p.buildAuthUrl().substringAfter('?'))["state"]!!
            val cb = "http://127.0.0.1:3128/oauth/callback?login_option=github&code=THE_CODE&state=$state.ampSuffix"
            val acc = p.completeCallback(cb)
            assertEquals("kiro", acc.providerId)
            assertEquals("d-9067.user-1", acc.uid, "优先用 usage 接口的 userId")
            assertEquals("user@example.com", acc.nickname)
            val sec = KiroCredential.parse(acc.secret)!!
            assertEquals("at-1", sec.accessToken)
            assertEquals("rt-1", sec.refreshToken)
            assertEquals("arn:aws:codewhisperer:us-east-1:699475941385:profile/PROF123", sec.profileArn)
            assertEquals(fixedNow + 3_600_000L, sec.expiresAt)

            val tok = stub.requests.single { it.path == "/oauth/token" }
            val body = JsonParser.parseString(tok.body).asJsonObject
            assertEquals("THE_CODE", body.get("code").asString)
            assertTrue(body.get("code_verifier").asString.length >= 43, "应回传 PKCE code_verifier")
            assertEquals(
                "http://localhost:3128/oauth/callback?login_option=github",
                body.get("redirect_uri").asString,
                "换 token 的 redirect_uri 必须与授权时一致（带 path 与 login_option）",
            )
            assertEquals("KiroIDE", tok.headers["user-agent"])
        }
    }

    @Test
    fun `回调校验 state 与登录方式`() {
        StubServer().use { stub ->
            val p = providerFor(stub)
            val state = decodeQuery(p.buildAuthUrl().substringAfter('?'))["state"]!!
            val badState = runCatching {
                p.completeCallback("http://127.0.0.1:3128/oauth/callback?login_option=github&code=c&state=wrong.state")
            }.exceptionOrNull()
            assertNotNull(badState)
            assertTrue(badState.message.orEmpty().contains("state"), badState.message)

            val state2 = decodeQuery(p.buildAuthUrl().substringAfter('?'))["state"]!!
            val builderId = runCatching {
                p.completeCallback("http://127.0.0.1:3128/oauth/callback?login_option=builderid&state=$state2")
            }.exceptionOrNull()
            assertNotNull(builderId)
            assertTrue(builderId.message.orEmpty().contains("GitHub"), builderId.message)

            val state3 = decodeQuery(p.buildAuthUrl().substringAfter('?'))["state"]!!
            val denied = runCatching {
                p.completeCallback("http://127.0.0.1:3128/oauth/callback?error=access_denied&state=$state3")
            }.exceptionOrNull()
            assertNotNull(denied)
            assertTrue(denied.message.orEmpty().contains("access_denied"), denied.message)
            assertTrue(stub.requests.none { it.path == "/oauth/token" }, "校验不过不能去换 token")
        }
    }

    @Test
    fun `refreshToken 续期并回写凭证`() {
        StubServer().use { stub ->
            val p = providerFor(stub)
            val near = account(
                stub,
                KiroCredential(
                    accessToken = "at-old", refreshToken = "rt-old",
                    profileArn = "arn:aws:codewhisperer:us-east-1:699475941385:profile/PROF123",
                    expiresAt = fixedNow + 10_000L,
                ).toSecret(),
            )
            val refreshed = p.refreshAccount(near, 60)
            assertNotNull(refreshed)
            assertEquals(near.uid, refreshed.uid)
            val sec = KiroCredential.parse(refreshed.secret)!!
            assertEquals("at-new", sec.accessToken)
            assertEquals("rt-1", sec.refreshToken, "以刷新接口返回的 refreshToken 为准")
            assertEquals(fixedNow + 3_600_000L, sec.expiresAt)
            val req = stub.requests.single { it.path == "/refreshToken" }
            assertEquals("rt-old", JsonParser.parseString(req.body).asJsonObject.get("refreshToken").asString)

            // 未临期不刷新
            val fresh = account(stub)
            assertNull(p.refreshAccount(fresh, 60))
        }
    }

    // ------------------------------------------------------------------ 对话

    private fun runtimeSseBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(frame("reasoningContentEvent", """{"text":"先想一下"}"""))
        out.write(frame("assistantResponseEvent", """{"content":"你好"}"""))
        out.write(frame("toolUseEvent", """{"toolUseId":"call_1","name":"get_weather"}"""))
        out.write(frame("toolUseEvent", """{"toolUseId":"call_1","name":"get_weather","input":"{\"city\":"}"""))
        out.write(frame("toolUseEvent", """{"toolUseId":"call_1","name":"get_weather","input":"\"Beijing\"}"}"""))
        out.write(frame("toolUseEvent", """{"toolUseId":"call_1","name":"get_weather","stop":true}"""))
        out.write(
            frame(
                "metadataEvent",
                """{"stopReason":"TOOL_USE","tokenUsage":{"uncachedInputTokens":10,"outputTokens":5,"totalTokens":15}}""",
            ),
        )
        out.write(frame("meteringEvent", """{"unit":"credit","unitPlural":"credits","usage":0.02}"""))
        return out.toByteArray()
    }

    private val chatWithTools =
        """{"model":"deepseek-3.2","stream":true,"messages":[
            {"role":"system","content":"你是一个助手"},
            {"role":"user","content":"北京天气？"},
            {"role":"assistant","content":"","tool_calls":[{"id":"call_0","type":"function","function":{"name":"get_weather","arguments":"{\"city\":\"Beijing\"}"}}]},
            {"role":"tool","tool_call_id":"call_0","content":"晴 25 度"},
            {"role":"user","content":"那上海呢？"}
        ],"tools":[{"type":"function","function":{"name":"get_weather","description":"查天气","parameters":{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}}}]}"""

    @Test
    fun `请求体把 OpenAI 消息与工具转成 Kiro conversationState`() {
        StubServer().use { stub ->
            stub.usageResponse = sampleUsage
            stub.runtimeBytes = runtimeSseBytes()
            val p = providerFor(stub)
            val acc = account(stub)
            val cred = KiroCredential.parse(acc.secret)!!
            val body = JsonParser.parseString(chatWithTools).asJsonObject
            val req = p.buildRuntimeRequest(body, "deepseek-3.2", cred)

            assertEquals("arn:aws:codewhisperer:us-east-1:699475941385:profile/PROF123", req.get("profileArn").asString)
            val cs = req.getAsJsonObject("conversationState")
            assertEquals("vibe", cs.get("agentTaskType").asString)
            assertEquals("MANUAL", cs.get("chatTriggerType").asString)
            assertTrue(cs.get("conversationId").asString.length >= 32)
            assertTrue(cs.get("agentContinuationId").asString.length >= 32)

            val cur = cs.getAsJsonObject("currentMessage").getAsJsonObject("userInputMessage")
            assertEquals("那上海呢？", cur.get("content").asString)
            assertEquals("deepseek-3.2", cur.get("modelId").asString)
            assertEquals("AI_EDITOR", cur.get("origin").asString)
            val tools = cur.getAsJsonObject("userInputMessageContext").getAsJsonArray("tools")
            assertEquals(1, tools.size())
            val spec = tools[0].asJsonObject.getAsJsonObject("toolSpecification")
            assertEquals("get_weather", spec.get("name").asString)
            assertEquals("查天气", spec.get("description").asString)
            assertEquals("object", spec.getAsJsonObject("inputSchema").getAsJsonObject("json").get("type").asString)

            val hist = cs.getAsJsonArray("history")
            assertEquals(4, hist.size(), "系统提示对 + 用户 / 助手(工具调用)；工具结果并入下一条 user 消息：$hist")
            assertEquals("你是一个助手", hist[0].asJsonObject.getAsJsonObject("userInputMessage").get("content").asString)
            assertEquals("OK", hist[1].asJsonObject.getAsJsonObject("assistantResponseMessage").get("content").asString)
            assertEquals("北京天气？", hist[2].asJsonObject.getAsJsonObject("userInputMessage").get("content").asString)
            val a = hist[3].asJsonObject.getAsJsonObject("assistantResponseMessage")
            val tu = a.getAsJsonArray("toolUses")[0].asJsonObject
            assertEquals("call_0", tu.get("toolUseId").asString)
            assertEquals("get_weather", tu.get("name").asString)
            assertEquals("Beijing", tu.getAsJsonObject("input").get("city").asString, "toolUses[].input 必须是 JSON 对象")

            // 工具结果（role=tool）挂在紧随其后的 user 消息的 userInputMessageContext.toolResults 上
            val curCtx = cur.getAsJsonObject("userInputMessageContext")
            val tr = curCtx.getAsJsonArray("toolResults")[0].asJsonObject
            assertEquals("call_0", tr.get("toolUseId").asString)
            assertEquals("success", tr.get("status").asString)
            assertEquals("晴 25 度", tr.getAsJsonArray("content")[0].asJsonObject.get("text").asString)
        }
    }

    @Test
    fun `流式对话把事件流转成 OpenAI chunk（正文、思考链、工具调用）`() {
        StubServer().use { stub ->
            stub.runtimeBytes = runtimeSseBytes()
            val p = providerFor(stub)
            val call = p.openChat(account(stub), chatWithTools)
            assertTrue(call is StreamingChatCall, "应为流式：${call.javaClass.simpleName} / ${call.errorBody}")
            val text = call.stream!!.readBytes().toString(Charsets.UTF_8)
            call.close()

            val chunks = text.split("\n\n").map { it.trim() }.filter { it.startsWith("data:") }
            assertEquals("data: [DONE]", chunks.last(), "必须以 [DONE] 结尾：$text")
            val objs = chunks.dropLast(1).map { JsonParser.parseString(it.removePrefix("data:").trim()).asJsonObject }
            val deltas = objs.map { it.getAsJsonArray("choices")[0].asJsonObject.get("delta") as JsonObject }
            assertEquals("chat.completion.chunk", objs[0].get("object").asString)
            assertEquals("deepseek-3.2", objs[0].get("model").asString)
            assertEquals("先想一下", deltas[0].get("reasoning_content").asString)
            assertEquals("你好", deltas[1].get("content").asString)
            val tc0 = deltas[2].getAsJsonArray("tool_calls")[0].asJsonObject
            assertEquals(0, tc0.get("index").asInt)
            assertEquals("call_1", tc0.get("id").asString)
            assertEquals("function", tc0.get("type").asString)
            assertEquals("get_weather", tc0.getAsJsonObject("function").get("name").asString)
            assertEquals("", tc0.getAsJsonObject("function").get("arguments").asString)
            val arg1 = deltas[3].getAsJsonArray("tool_calls")[0].asJsonObject
            assertEquals(0, arg1.get("index").asInt)
            assertEquals("{\"city\":", arg1.getAsJsonObject("function").get("arguments").asString)
            assertTrue(!arg1.has("id"), "后续增量帧不应重复 id")
            val arg2 = deltas[4].getAsJsonArray("tool_calls")[0].asJsonObject
            assertEquals("\"Beijing\"}", arg2.getAsJsonObject("function").get("arguments").asString)
            val last = objs.last().getAsJsonArray("choices")[0].asJsonObject
            assertEquals("tool_calls", last.get("finish_reason").asString)
            val usage = objs.last().getAsJsonObject("usage")
            assertEquals(10L, usage.get("prompt_tokens").asLong)
            assertEquals(5L, usage.get("completion_tokens").asLong)
            assertEquals(15L, usage.get("total_tokens").asLong)

            val up = stub.requests.single { it.path == "/generateAssistantResponse" }
            assertEquals("POST", up.method)
            val h = up.headers
            assertEquals("Bearer at-1", h["authorization"])
            assertEquals("vibe", h["x-amzn-kiro-agent-mode"])
            assertEquals("arn:aws:codewhisperer:us-east-1:699475941385:profile/PROF123", h["x-amzn-kiro-profile-arn"])
            assertTrue(h["accept"].orEmpty().contains("application/vnd.amazon.eventstream"), h["accept"].orEmpty())
            val sent = JsonParser.parseString(up.body).asJsonObject
            assertEquals("那上海呢？", sent.getAsJsonObject("conversationState").getAsJsonObject("currentMessage")
                .getAsJsonObject("userInputMessage").get("content").asString)
        }
    }

    @Test
    fun `非流式对话聚合成 OpenAI completion（含思考链与工具调用）`() {
        StubServer().use { stub ->
            stub.runtimeBytes = runtimeSseBytes()
            val p = providerFor(stub)
            val body = chatWithTools.replace("\"stream\":true", "\"stream\":false")
            val call = p.openChat(account(stub), body)
            val agg = call.aggregated
            assertNotNull(agg, "非流式应聚合：${call.javaClass.simpleName} error=${call.errorBody}")
            val obj = JsonParser.parseString(agg).asJsonObject
            assertEquals("chat.completion", obj.get("object").asString)
            val choice = obj.getAsJsonArray("choices")[0].asJsonObject
            assertEquals("tool_calls", choice.get("finish_reason").asString)
            val message = choice.getAsJsonObject("message")
            assertEquals("你好", message.get("content").asString)
            assertEquals("先想一下", message.get("reasoning_content").asString)
            val tc = message.getAsJsonArray("tool_calls")[0].asJsonObject
            assertEquals("call_1", tc.get("id").asString)
            assertEquals("get_weather", tc.getAsJsonObject("function").get("name").asString)
            assertEquals("{\"city\":\"Beijing\"}", tc.getAsJsonObject("function").get("arguments").asString)
        }
    }

    @Test
    fun `非流式遇到异常帧归为对应错误并返回流失败`() {
        StubServer().use { stub ->
            stub.runtimeBytes = frame("AccessDeniedException", """{"message":"Token is expired"}""", messageType = "exception")
            val p = providerFor(stub)
            val body = chatWithTools.replace("\"stream\":true", "\"stream\":false")
            val call = p.openChat(account(stub), body)
            assertTrue(call is StreamFailureChatCall, call.javaClass.simpleName)
            assertEquals(ErrorKind.SESSION_DEAD, call.failure!!.kind)
            assertTrue(call.failure!!.message.contains("Token is expired"), call.failure!!.message)
        }
        StubServer().use { stub ->
            stub.runtimeBytes = frame("ThrottlingException", """{"message":"Too many requests"}""", messageType = "exception")
            val p = providerFor(stub)
            val call = p.openChat(account(stub), chatWithTools)
            assertTrue(call is StreamingChatCall, call.javaClass.simpleName)
            val text = call.stream!!.readBytes().toString(Charsets.UTF_8)
            call.close()
            assertTrue(text.contains("Too many requests"), text)
            assertTrue(text.contains("data: [DONE]"), text)
        }
    }

    @Test
    fun `流式异常帧把账号错误回报给 hooks`() {
        StubServer().use { stub ->
            stub.runtimeBytes = frame("AccessDeniedException", """{"message":"Token is expired"}""", messageType = "exception")
            val reported = CopyOnWriteArrayList<UpstreamError>()
            val p = providerFor(stub, ProviderHooks(onAccountError = { _, _, e -> reported.add(e) }))
            val call = p.openChat(account(stub), chatWithTools)
            assertTrue(call is StreamingChatCall, call.javaClass.simpleName)
            val text = call.stream!!.readBytes().toString(Charsets.UTF_8)
            call.close()
            assertTrue(text.contains("data: [DONE]"), text)
            assertEquals(1, reported.size, "读到异常帧应回调 onAccountError")
            assertEquals(ErrorKind.SESSION_DEAD, reported[0].kind)
        }
    }

    @Test
    fun `HTTP 非 2xx 与错误分类规则`() {
        StubServer().use { stub ->
            stub.runtimeStatus = 400
            stub.runtimeErrorBody = """{"message":"Invalid model ID. Please select a different model to continue.","reason":"INVALID_MODEL_ID"}"""
            val p = providerFor(stub)
            val call = p.openChat(account(stub), chatWithTools)
            assertEquals(400, call.status)
            assertTrue(call.errorBody.contains("Invalid model ID"), call.errorBody)
            assertEquals(ErrorKind.CLIENT, p.classify(call.status, call.errorBody).kind)
        }
        val p = KiroProvider(nowMillis = { fixedNow })
        assertEquals(ErrorKind.SESSION_DEAD, p.classify(401, "unauthorized").kind)
        assertEquals(ErrorKind.SESSION_DEAD, p.classify(403, """{"message":"forbidden"}""").kind)
        assertEquals(ErrorKind.SESSION_DEAD, p.classify(400, """{"message":"Token is expired"}""").kind)
        assertEquals(ErrorKind.SOFT_RATE, p.classify(429, """{"message":"Too many requests, please wait before trying again."}""").kind)
        assertEquals(ErrorKind.SERVER, p.classify(502, "bad gateway").kind)
        assertEquals(ErrorKind.CLIENT, p.classify(400, """{"message":"Improperly formed request.","reason":"REQUEST_BODY_INVALID"}""").kind)
        assertEquals(ErrorKind.SOFT_RATE, classifyKiroStreamError("ThrottlingException", "Too many requests").kind)
        assertEquals(ErrorKind.SESSION_DEAD, classifyKiroStreamError("UnrecognizedClientException", "The security token is invalid").kind)
        assertEquals(ErrorKind.SERVER, classifyKiroStreamError("InternalServerException", "boom").kind)
        assertEquals("stop", mapKiroStopReason("END_TURN"))
        assertEquals("tool_calls", mapKiroStopReason("TOOL_USE"))
        assertEquals("length", mapKiroStopReason("MAX_TOKENS"))
    }

    // ------------------------------------------------------------------ 模型目录 / 额度 / 导入

    @Test
    fun `模型目录走控制面并可回退兜底`() {
        StubServer().use { stub ->
            stub.modelsResponse =
                """{"defaultModel":{"modelId":"deepseek-3.2"},"models":[
                    {"modelId":"deepseek-3.2","modelName":"Deepseek v3.2","tokenLimits":{"maxInputTokens":164000},"rateMultiplier":0.25,"rateUnit":"Credit"},
                    {"modelId":"glm-5","modelName":"GLM 5","tokenLimits":{"maxInputTokens":200000}}
                ],"nextToken":null}"""
            val p = providerFor(stub)
            val acc = account(stub)
            assertTrue(p.listModels(null).models.isEmpty(), "无账号不暴露模型")
            val view = p.listModels(acc)
            assertTrue(!view.fromFallback, "在线目录不应标记为兜底")
            assertEquals(listOf("deepseek-3.2", "glm-5"), view.models.map { it.id })
            assertEquals("Deepseek v3.2", view.models[0].name)
            assertEquals(164_000L, view.models[0].contextWindow)
            assertEquals("0.25 Credit", view.models[0].extra["rate"])
            val req = stub.requests.single { it.path == "/List-Available-Models" }
            val q = decodeQuery(req.query)
            assertEquals("AI_EDITOR", q["origin"])
            assertEquals("arn:aws:codewhisperer:us-east-1:699475941385:profile/PROF123", q["profileArn"])
            assertEquals("Bearer at-1", req.headers["authorization"])

            assertEquals("glm-5", p.resolveModel("GLM 5"), "显示名应映射回模型 id")
            assertEquals("deepseek-3.2", p.resolveModel("deepseek-3.2"))
            assertEquals("unknown-x", p.resolveModel("unknown-x"), "未知模型原样放行交给上游判定")
        }
        StubServer().use { stub ->
            stub.modelsStatus = 500
            val p = providerFor(stub)
            val view = p.listModels(account(stub))
            assertTrue(view.fromFallback, "在线拉取失败应回退兜底目录")
            assertTrue(view.models.any { it.id == "deepseek-3.2" }, "兜底目录含实测模型")
            assertTrue(view.models.any { it.id == "claude-sonnet-4.5" }, "兜底目录含 Claude Sonnet 4.5")
            assertTrue(view.models.any { it.id == "claude-haiku-4.5" })
            assertTrue(view.models.any { it.id == "auto" })
            assertEquals("glm-5", p.resolveModel("glm-5"))
            assertEquals("claude-sonnet-4.5", p.resolveModel("claude-sonnet-4.5"))
        }
    }

    @Test
    fun `额度解析基础额度与 ACTIVE 试用额度`() {
        assertEquals("kiro", KiroProvider().id)
        StubServer().use { stub ->
            stub.usageResponse =
                """{"subscriptionInfo":{"subscriptionTitle":"KIRO FREE"},"usageBreakdownList":[
                    {"resourceType":"CREDIT","unit":"INVOCATIONS","usageLimitWithPrecision":50.0,"currentUsageWithPrecision":26.1,
                     "freeTrialInfo":{"freeTrialStatus":"ACTIVE","usageLimitWithPrecision":500.0,"currentUsageWithPrecision":100.0}}
                ],"userInfo":{"email":"user@example.com","userId":"d-9067.user-1"}}"""
            val p = providerFor(stub)
            val info = p.creditInfo(account(stub))
            assertNotNull(info)
            assertTrue(info.known)
            assertEquals(424L, info.balance, "50+500-26.1-100 = 423.9 → 四舍五入 424")
            assertTrue(info.detail.contains("KIRO FREE"), info.detail)
            assertTrue(info.detail.contains("剩余 423.9 / 550 credits"), info.detail)
            val req = stub.requests.single { it.path == "/getUsageLimits" }
            val q = decodeQuery(req.query)
            assertEquals("AI_EDITOR", q["origin"])
            assertEquals("AGENTIC_REQUEST", q["resourceType"])
            assertEquals("true", q["isEmailRequired"])
            assertEquals("arn:aws:codewhisperer:us-east-1:699475941385:profile/PROF123", q["profileArn"], "新版客户端 UA 必须带 profileArn，否则 400")
            assertEquals("Bearer at-1", req.headers["authorization"])
        }
        StubServer().use { stub ->
            stub.usageResponse =
                """{"subscriptionInfo":{"subscriptionTitle":"KIRO FREE"},"usageBreakdownList":[
                    {"resourceType":"CREDIT","usageLimitWithPrecision":50.0,"currentUsageWithPrecision":26.1,
                     "freeTrialInfo":{"freeTrialStatus":"EXPIRED","usageLimitWithPrecision":500.0,"currentUsageWithPrecision":100.0}}
                ]}"""
            val info = providerFor(stub).creditInfo(account(stub))
            assertNotNull(info)
            assertEquals(24L, info.balance, "过期的试用额度不计入")
        }
        StubServer().use { stub ->
            stub.usageStatus = 500
            val info = providerFor(stub).creditInfo(account(stub))
            assertNotNull(info)
            assertTrue(!info.known)
            assertTrue(info.detail.contains("HTTP 500"), info.detail)
        }
        val noCredit = KiroProvider().parseUsageLimits("""{"usageBreakdownList":[{"resourceType":"OTHER"}]}""")
        assertTrue(!noCredit.known)
        assertTrue(!KiroProvider().parseUsageLimits("not json").known)
        assertNull(KiroProvider().creditInfo(ProviderAccount("kiro", "u", "n", "{}")))
    }

    @Test
    fun `粘贴导入 kiro-auth-token 文件`() {
        StubServer().use { stub ->
            stub.usageStatus = 500
            val p = providerFor(stub)
            val raw =
                """{"accessToken":"at-x","refreshToken":"rt-x","profileArn":"arn:aws:codewhisperer:us-east-1:1:profile/P9","expiresAt":"2099-01-01T00:00:00.000Z","authMethod":"social","provider":"Github"}"""
            val acc = p.importCredentials(raw)
            assertNotNull(acc)
            assertEquals("kiro", acc.providerId)
            assertEquals("P9", acc.uid, "usage 拉不到时用 profileArn 的 profile id")
            assertEquals("Kiro", acc.nickname)
            val sec = KiroCredential.parse(acc.secret)!!
            assertEquals("at-x", sec.accessToken)
            assertEquals("rt-x", sec.refreshToken)
            assertTrue(sec.expiresAt > 4_000_000_000_000L, "ISO 时间应解析成毫秒：${sec.expiresAt}")
            assertEquals("Github", sec.provider)

            assertNull(p.importCredentials("not json"))
            assertNull(p.importCredentials("""{"refreshToken":"rt-only"}"""))
            assertNull(p.importCredentials("   "))
        }
    }

    @Test
    fun `模型目录带思考档位并按 reasoning_effort 映射 additionalModelRequestFields`() {
        StubServer().use { stub ->
            stub.modelsResponse =
                """{"models":[
                    {"modelId":"claude-sonnet-4.5","modelName":"Claude Sonnet 4.5","tokenLimits":{"maxInputTokens":200000},
                     "additionalModelRequestFieldsSchema":{"type":"object","properties":{"reasoning":{"type":"object","properties":{"effort":{"type":"string","enum":["low","medium","high"],"default":"medium"}}}}}},
                    {"modelId":"gpt-next","modelName":"GPT Next","tokenLimits":{"maxInputTokens":1000000},
                     "additionalModelRequestFieldsSchema":{"type":"object","properties":{"output_config":{"type":"object","properties":{"effort":{"type":"string","enum":["low","medium","high","xhigh"]}}}}}}
                ],"nextToken":null}"""
            val p = providerFor(stub)
            val acc = account(stub)
            val view = p.listModels(acc)
            val sonnet = view.models.first { it.id == "claude-sonnet-4.5" }
            assertEquals("1", sonnet.extra["reasoning"])
            assertEquals("low,medium,high", sonnet.extra["efforts"])
            assertEquals("medium", sonnet.extra["default_effort"])
            val gpt = view.models.first { it.id == "gpt-next" }
            assertEquals("low,medium,high,xhigh", gpt.extra["efforts"])
            assertEquals(null, gpt.extra["default_effort"], "没给 default 时不编造默认档")

            val cred = KiroCredential.parse(acc.secret)!!
            fun req(json: String, model: String = "claude-sonnet-4.5") =
                p.buildRuntimeRequest(JsonParser.parseString(json).asJsonObject, model, cred)

            val high = req("""{"model":"claude-sonnet-4.5","reasoning_effort":"high","messages":[{"role":"user","content":"hi"}]}""")
            assertEquals(
                "high",
                high.getAsJsonObject("additionalModelRequestFields").getAsJsonObject("reasoning").get("effort").asString,
            )
            val viaOutput = req(
                """{"model":"gpt-next","reasoning_effort":"xhigh","messages":[{"role":"user","content":"hi"}]}""",
                "gpt-next",
            )
            assertEquals(
                "xhigh",
                viaOutput.getAsJsonObject("additionalModelRequestFields").getAsJsonObject("output_config").get("effort").asString,
            )

            // 不在枚举内的档位 / 没带 reasoning_effort / 模型没有 schema：都不带 additionalModelRequestFields
            //（实测当前免费目录模型对任何 additionalModelRequestFields 都回 400）
            val bad = req("""{"model":"claude-sonnet-4.5","reasoning_effort":"extreme","messages":[{"role":"user","content":"hi"}]}""")
            assertTrue(!bad.has("additionalModelRequestFields"), "白名单外的档位不能发")
            val none = req("""{"model":"claude-sonnet-4.5","messages":[{"role":"user","content":"hi"}]}""")
            assertTrue(!none.has("additionalModelRequestFields"))
            val plain = req(
                """{"model":"deepseek-3.2","reasoning_effort":"high","messages":[{"role":"user","content":"hi"}]}""",
                "deepseek-3.2",
            )
            assertTrue(!plain.has("additionalModelRequestFields"), "没有 effort schema 的模型忽略 reasoning_effort")
        }
    }

    @Test
    fun `额度包明细拆出套餐额度与生效中的试用额度`() {
        StubServer().use { stub ->
            stub.usageResponse =
                """{"subscriptionInfo":{"subscriptionTitle":"KIRO FREE"},"usageBreakdownList":[
                    {"resourceType":"CREDIT","unit":"INVOCATIONS","usageLimitWithPrecision":50.0,"currentUsageWithPrecision":26.1,
                     "freeTrialInfo":{"freeTrialStatus":"ACTIVE","usageLimitWithPrecision":500.0,"currentUsageWithPrecision":100.0}}
                ],"userInfo":{"email":"user@example.com","userId":"d-9067.user-1"}}"""
            val packs = providerFor(stub).creditPacks(account(stub))
            assertEquals(2, packs.size)
            val plan = packs[0]
            assertEquals("KIRO FREE", plan.name)
            assertEquals("套餐", plan.group)
            assertEquals(50L, plan.limit)
            assertEquals(26L, plan.used)
            assertEquals(24L, plan.remain)
            val trial = packs[1]
            assertEquals("免费试用", trial.name)
            assertEquals("试用", trial.group)
            assertEquals(500L, trial.limit)
            assertEquals(100L, trial.used)
            assertEquals(400L, trial.remain)
        }
        StubServer().use { stub ->
            stub.usageResponse =
                """{"subscriptionInfo":{"subscriptionTitle":"KIRO FREE"},"usageBreakdownList":[
                    {"resourceType":"CREDIT","usageLimitWithPrecision":50,"currentUsageWithPrecision":26.1,
                     "freeTrialInfo":{"freeTrialStatus":"EXPIRED","usageLimitWithPrecision":500,"currentUsageWithPrecision":100}}
                ]}"""
            val packs = providerFor(stub).creditPacks(account(stub))
            assertEquals(1, packs.size, "过期的试用额度不列")
            assertEquals("KIRO FREE", packs[0].name)
        }
        assertEquals(emptyList(), KiroProvider().parseUsagePacks("""{"usageBreakdownList":[{"resourceType":"OTHER"}]}"""))
        assertEquals(emptyList(), KiroProvider().parseUsagePacks("not json"))
    }
}
