package dev.aigw.core.provider.doubao

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.BrowserLoginSupport
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.ProviderCapability
import dev.aigw.core.provider.StreamFailureChatCall
import dev.aigw.core.provider.StreamingChatCall
import java.io.ByteArrayInputStream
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
 * DoubaoProvider：凭证导入、模型归一、`sent_event` 请求构造、豆包 SSE → OpenAI chunk 转换、
 * 业务错误归类，以及用本地假上游跑通流式 / 非流式对话与「额度刷新」（Cookie 有效性检查）。
 */
class DoubaoProviderTest {

    private val provider = DoubaoProvider()

    private fun account(): dev.aigw.core.provider.ProviderAccount =
        provider.importCredentials("sessionid=s1; msToken=tok-1")!!

    private fun decodeQuery(raw: String): Map<String, String> =
        raw.split('&').filter { it.isNotEmpty() }.associate { pair ->
            val i = pair.indexOf('=')
            val k = URLDecoder.decode(pair.substring(0, i), "UTF-8")
            val v = URLDecoder.decode(pair.substring(i + 1), "UTF-8")
            k to v
        }

    // ------------------------------------------------------------------ 本地假上游

    private class ChatStub(
        private val sse: String = "",
        private val contentType: String = "text/event-stream; charset=utf-8",
        private val status: Int = 200,
        private val body: String? = null,
    ) : AutoCloseable {
        data class Req(
            val method: String,
            val path: String,
            val query: String,
            val headers: Map<String, String>,
            val body: String,
        )

        val requests = CopyOnWriteArrayList<Req>()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port: Int get() = server.address.port

        init {
            server.createContext("/") { ex ->
                val raw = ex.requestBody.readBytes().toString(StandardCharsets.UTF_8)
                requests.add(
                    Req(
                        method = ex.requestMethod,
                        path = ex.requestURI.path,
                        query = ex.requestURI.rawQuery.orEmpty(),
                        headers = ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString(",") },
                        body = raw,
                    ),
                )
                val text = body ?: sse
                val bytes = text.toByteArray(StandardCharsets.UTF_8)
                ex.responseHeaders.add("Content-Type", contentType)
                ex.sendResponseHeaders(status, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            server.start()
        }

        override fun close() = server.stop(0)
    }

    /** 豆包 CMPL 帧（event_type=2001）：message.content 是 JSON 字符串，里面是 `{"text":…}` / `{"think":…}`。 */
    private fun cmpl(contentType: Int, content: JsonObject, isFinish: Boolean = false): String {
        val message = JsonObject().apply {
            addProperty("content_type", contentType)
            addProperty("content", content.toString())
        }
        val eventData = JsonObject().apply {
            addProperty("conversation_id", "cv-1")
            add("message", message)
            addProperty("is_finish", isFinish)
        }
        val payload = JsonObject().apply {
            addProperty("event_type", 2001)
            addProperty("event_data", eventData.toString())
        }
        return "event: message\ndata: $payload\n\n"
    }

    private fun fin(): String = buildString {
        append("event: message\ndata: ")
        append(JsonObject().apply { addProperty("event_type", 2003); addProperty("event_data", "") })
        append("\n\n")
    }

    private fun sseSample(): String = buildString {
        append(cmpl(2008, JsonObject().apply { addProperty("think", "先想一下") }))
        append(cmpl(2008, JsonObject().apply { addProperty("text", "你好") }))
        append(cmpl(2001, JsonObject().apply { addProperty("text", "，世界") }))
        append(fin())
    }

    // ------------------------------------------------------------------ 凭证导入

    @Test
    fun `凭证导入支持纯 sessionid、Cookie 串与 JSON`() {
        val bare = provider.importCredentials("  abc123  ")
        assertNotNull(bare)
        assertEquals("doubao", bare.providerId)
        assertTrue(bare.uid.startsWith("doubao-"), bare.uid)
        val cred1 = DoubaoCredential.parse(bare.secret)!!
        assertEquals("abc123", cred1.sessionId())
        assertEquals("abc123", cred1.cookies["sessionid_ss"], "只粘 sessionid 时补齐同值字段")
        assertEquals("abc123", cred1.cookies["sid_tt"])
        assertTrue(cred1.deviceId.isNotEmpty() && cred1.webId.isNotEmpty(), "设备参数随凭证持久化")
        assertTrue(cred1.fp.startsWith("verify_"), cred1.fp)

        val cookie = provider.importCredentials("sessionid=s1; sid_guard=xyz; msToken=m1")!!
        val cred2 = DoubaoCredential.parse(cookie.secret)!!
        assertEquals("s1", cred2.sessionId())
        assertEquals("xyz", cred2.cookies["sid_guard"])
        assertEquals("m1", cred2.cookies["msToken"])
        assertEquals("s1", cred2.cookies["sid_tt"])
        assertTrue(cred2.cookieHeader().contains("sessionid=s1"), cred2.cookieHeader())

        val json = provider.importCredentials("""{"cookies":{"sessionid":"j1","a":"b"}}""")!!
        val cred3 = DoubaoCredential.parse(json.secret)!!
        assertEquals("j1", cred3.sessionId())
        assertEquals("b", cred3.cookies["a"])

        assertNull(provider.importCredentials("   "))
        assertNull(provider.importCredentials("foo=bar; baz=qux"), "没有 sessionid 的 Cookie 串不能导入")
    }

    // ------------------------------------------------------------------ 模型

    @Test
    fun `模型目录与别名归一`() {
        assertTrue(provider.listModels(null).models.isEmpty(), "无账号不暴露模型")
        val models = provider.listModels(account()).models
        assertEquals(listOf("doubao", "doubao-think", "doubao-expert", "doubao-pro"), models.map { it.id })
        assertEquals("1", models[1].extra["reasoning"])
        assertEquals("doubao", provider.resolveModel(""))
        assertEquals("doubao-pro", provider.resolveModel("doubao-pro"), "目录里的 doubao-pro 是独立模型 key")
        assertEquals("doubao", provider.resolveModel("doubao-flash"), "未列出的别名归到 doubao")
        assertEquals("doubao", provider.resolveModel("auto"))
        assertEquals("doubao-think", provider.resolveModel("doubao-think"))
        assertEquals("doubao-think", provider.resolveModel("some-think"))
        assertEquals("doubao-expert", provider.resolveModel("豆包专家"))
    }

    @Test
    fun `多轮消息按模板拼接`() {
        val arr = JsonParser.parseString(
            """[{"role":"system","content":"你是助手"},{"role":"user","content":"问题"},{"role":"assistant","content":"回答"}]""",
        ).asJsonArray
        assertEquals(
            "<|im_start|>system\n你是助手\n<|im_end|>\n<|im_start|>user\n问题\n<|im_end|>\n<|im_start|>assistant\n回答\n<|im_end|>",
            provider.flattenMessages(arr),
        )
        val single = JsonParser.parseString("""[{"role":"user","content":[{"type":"text","text":"单条"}]}]""").asJsonArray
        assertEquals("单条", provider.flattenMessages(single))
    }

    // ------------------------------------------------------------------ 对话

    @Test
    fun `流式对话发 sent_event 并把豆包 SSE 转成 OpenAI chunk`() {
        ChatStub(sse = sseSample()).use { stub ->
            val p = DoubaoProvider(baseUrl = "http://127.0.0.1:${stub.port}")
            val call = p.openChat(
                account(),
                """{"model":"doubao-think","stream":true,"messages":[{"role":"user","content":"问个好"}]}""",
            )
            assertTrue(call is StreamingChatCall, "应为流式：${call.javaClass.simpleName} / ${call.errorBody}")
            val text = call.stream!!.readBytes().toString(Charsets.UTF_8)
            call.close()

            val chunks = text.split("\n\n").map { it.trim() }.filter { it.startsWith("data:") }
            assertEquals("data: [DONE]", chunks.last(), "必须以 [DONE] 结尾：$text")
            val objs = chunks.dropLast(1).map { JsonParser.parseString(it.removePrefix("data:").trim()).asJsonObject }
            assertEquals(4, objs.size, "think + 2 正文 + stop：$text")
            assertEquals("chat.completion.chunk", objs[0].get("object").asString)
            assertEquals("doubao-think", objs[0].get("model").asString)
            assertEquals("先想一下", objs[0].delta().get("reasoning_content").asString)
            assertEquals("你好", objs[1].delta().get("content").asString)
            assertEquals("，世界", objs[2].delta().get("content").asString)
            val last = objs[3].getAsJsonArray("choices")[0].asJsonObject
            assertEquals("stop", last.get("finish_reason").asString)

            val req = stub.requests.single()
            assertEquals("POST", req.method)
            assertEquals("/samantha/chat/completion", req.path)
            val q = decodeQuery(req.query)
            assertEquals("582478", q["aid"])
            assertEquals("1", q["samantha_web"])
            assertEquals("web", q["device_platform"])
            assertTrue(q["fp"].orEmpty().startsWith("verify_"), "fp: ${q["fp"]}")
            assertTrue(!q["device_id"].isNullOrEmpty())
            assertEquals(q["device_id"], q["tea_uuid"])
            assertEquals("tok-1", q["msToken"], "Cookie 里带 msToken 时同步进查询参数")
            assertTrue(req.headers["cookie"].orEmpty().contains("sessionid=s1"), req.headers["cookie"].orEmpty())
            assertEquals("str", req.headers["agw-js-conv"])
            assertTrue(req.headers["user-agent"].orEmpty().contains("Chrome/148"))
            assertEquals("text/event-stream", req.headers["accept"])

            val sent = JsonParser.parseString(req.body).asJsonObject
            val msg = sent.getAsJsonArray("messages")[0].asJsonObject
            assertEquals("""{"text":"问个好"}""", msg.get("content").asString)
            assertEquals(2001, msg.get("content_type").asInt)
            val opt = sent.getAsJsonObject("completion_option")
            assertEquals(true, opt.get("use_deep_think").asBoolean, "doubao-think 必须开 use_deep_think")
            assertEquals(false, opt.get("use_auto_cot").asBoolean)
            assertEquals(true, opt.get("need_create_conversation").asBoolean)
            assertEquals("7234781073513644036", sent.get("bot_id").asString)
        }
    }

    private fun JsonObject.delta(): JsonObject =
        getAsJsonArray("choices")[0].asJsonObject.getAsJsonObject("delta")

    @Test
    fun `非流式对话聚合为 OpenAI completion`() {
        ChatStub(sse = sseSample()).use { stub ->
            val p = DoubaoProvider(baseUrl = "http://127.0.0.1:${stub.port}")
            val call = p.openChat(
                account(),
                """{"model":"doubao","stream":false,"messages":[{"role":"user","content":"问个好"}]}""",
            )
            val agg = call.aggregated
            assertNotNull(agg, "非流式应聚合：${call.javaClass.simpleName} error=${call.errorBody}")
            val obj = JsonParser.parseString(agg).asJsonObject
            assertEquals("chat.completion", obj.get("object").asString)
            val message = obj.getAsJsonArray("choices")[0].asJsonObject.getAsJsonObject("message")
            assertEquals("你好，世界", message.get("content").asString)
            assertEquals("先想一下", message.get("reasoning_content").asString)
            val sent = JsonParser.parseString(stub.requests.single().body).asJsonObject
            assertEquals(false, sent.getAsJsonObject("completion_option").get("use_deep_think").asBoolean)
        }
    }

    @Test
    fun `豆包 SSE 错误帧与 gateway-error 转成 error 帧`() {
        val err = "event: message\ndata: {\"event_type\":2005,\"event_data\":\"风控拦截\"}\n\n"
        val errStream = DoubaoEventInputStream(ByteArrayInputStream(err.toByteArray(Charsets.UTF_8)), "doubao")
        val out = errStream.readBytes().toString(Charsets.UTF_8)
        val frames = out.split("\n\n").map { it.trim() }.filter { it.startsWith("data:") }
        assertEquals(2, frames.size, out)
        assertEquals("data: [DONE]", frames[1])
        val error = JsonParser.parseString(frames[0].removePrefix("data:").trim()).asJsonObject.getAsJsonObject("error")
        assertTrue(error.get("message").asString.contains("风控拦截"), error.toString())
        assertEquals("api_error", error.get("type").asString)
        assertEquals(ErrorKind.SERVER, errStream.lastError?.kind, "普通 ERR 帧无风控码按 SERVER")

        // 实测无效会话回的就是这个形状（code=Internal，message 里带 ErrorX:code=710012000 … [user invalid]）
        val gw = "event: gateway-error\ndata: {\"code\":\"Internal\",\"message\":\"ErrorX:code=710012000 stable=true message=[user invalid]\\nchain=[\\n(cause)0: Invalid User ID\\n]\"}\n\n"
        val reported = ArrayList<dev.aigw.core.provider.UpstreamError>()
        val gwStream = DoubaoEventInputStream(ByteArrayInputStream(gw.toByteArray(Charsets.UTF_8)), "doubao") { reported.add(it) }
        val out2 = gwStream.readBytes().toString(Charsets.UTF_8)
        val f2 = out2.split("\n\n").map { it.trim() }.filter { it.startsWith("data:") }
        val e2 = JsonParser.parseString(f2[0].removePrefix("data:").trim()).asJsonObject.getAsJsonObject("error")
        assertEquals("Internal", e2.get("code").asString)
        assertEquals(ErrorKind.SESSION_DEAD, gwStream.lastError?.kind, "user invalid → SESSION_DEAD")
        assertEquals(1, reported.size, "onError 回调一次")
        assertEquals(ErrorKind.SESSION_DEAD, reported[0].kind)

        val gwRisk = "event: gateway-error\ndata: {\"code\":\"710022002\",\"message\":\"risk\"}\n\n"
        val riskStream = DoubaoEventInputStream(ByteArrayInputStream(gwRisk.toByteArray(Charsets.UTF_8)), "doubao")
        riskStream.readBytes()
        assertEquals(ErrorKind.SOFT_RATE, riskStream.lastError?.kind)
    }

    @Test
    fun `非流式遇到 gateway-error 归类为 SESSION_DEAD 流失败`() {
        val gw = "event: gateway-error\ndata: {\"code\":\"Internal\",\"message\":\"ErrorX:code=710012000 message=[user invalid]\"}\n\n"
        ChatStub(sse = gw).use { stub ->
            val p = DoubaoProvider(baseUrl = "http://127.0.0.1:${stub.port}")
            val call = p.openChat(
                account(),
                """{"model":"doubao","stream":false,"messages":[{"role":"user","content":"hi"}]}""",
            )
            assertTrue(call is StreamFailureChatCall, call.javaClass.simpleName)
            assertEquals(ErrorKind.SESSION_DEAD, call.failure!!.kind)
            assertTrue(call.failure!!.message.contains("user invalid"), call.failure!!.message)
        }
    }

    @Test
    fun `流式提前收到 gateway-error 时把账号错误回报给 hooks`() {
        val gw = "event: gateway-error\ndata: {\"code\":\"Internal\",\"message\":\"ErrorX:code=710012000 message=[user invalid]\"}\n\n"
        ChatStub(sse = gw).use { stub ->
            val reported = CopyOnWriteArrayList<dev.aigw.core.provider.UpstreamError>()
            val p = DoubaoProvider(
                hooks = dev.aigw.core.provider.ProviderHooks(onAccountError = { _, _, e -> reported.add(e) }),
                baseUrl = "http://127.0.0.1:${stub.port}",
            )
            val call = p.openChat(
                account(),
                """{"model":"doubao","stream":true,"messages":[{"role":"user","content":"hi"}]}""",
            )
            assertTrue(call is StreamingChatCall, call.javaClass.simpleName)
            val text = call.stream!!.readBytes().toString(Charsets.UTF_8)
            call.close()
            assertTrue(text.contains("user invalid"), text)
            assertEquals(1, reported.size, "读到错误帧时应回调 onAccountError")
            assertEquals(ErrorKind.SESSION_DEAD, reported[0].kind)
        }
    }

    @Test
    fun `HTTP 200 返回风控 JSON 归类为 SOFT_RATE 流失败`() {
        ChatStub(
            contentType = "application/json",
            body = """{"code":710022002,"msg":"请求被风控"}""",
        ).use { stub ->
            val p = DoubaoProvider(baseUrl = "http://127.0.0.1:${stub.port}")
            val call = p.openChat(
                account(),
                """{"model":"doubao","stream":true,"messages":[{"role":"user","content":"hi"}]}""",
            )
            assertTrue(call is StreamFailureChatCall, call.javaClass.simpleName)
            assertEquals(ErrorKind.SOFT_RATE, call.failure!!.kind)
            assertTrue(call.failure!!.message.contains("请求被风控"), call.failure!!.message)
        }
    }

    @Test
    fun `错误分类规则`() {
        assertEquals(ErrorKind.SOFT_RATE, provider.classify(200, """{"code":710022002,"msg":"risk"}""").kind)
        assertEquals(ErrorKind.SOFT_RATE, provider.classify(400, """{"code":710022004,"msg":"verify"}""").kind)
        assertEquals(ErrorKind.SESSION_DEAD, provider.classify(401, "unauthorized").kind)
        assertEquals(ErrorKind.SOFT_RATE, provider.classify(429, "too many").kind)
        assertEquals(ErrorKind.SERVER, provider.classify(502, "bad gateway").kind)
        val dead = provider.classify(200, """{"code":10001,"msg":"登录已失效"}""")
        assertEquals(ErrorKind.SESSION_DEAD, dead.kind)
        assertEquals(10001L, dead.code)
        assertEquals(ErrorKind.SESSION_DEAD, provider.classify(200, """{"code":710012000,"msg":"user invalid"}""").kind)
        assertEquals(ErrorKind.CLIENT, provider.classify(400, """{"error":{"message":"bad param"}}""").kind)
    }

    // ------------------------------------------------------------------ 额度刷新（Cookie 有效性检查）

    @Test
    fun `额度刷新为 Cookie 有效性检查`() {
        assertTrue(ProviderCapability.CREDIT_REFRESH in provider.capabilities)
        ChatStub(
            contentType = "application/json",
            body = """{"data":{"user_id":"123456","nickname":"n"}}""",
        ).use { stub ->
            val p = DoubaoProvider(baseUrl = "http://127.0.0.1:${stub.port}")
            val info = p.creditInfo(account())
            assertNotNull(info)
            assertEquals(false, info.known, "豆包没有额度数字，不能编造 known=true")
            assertTrue(info.detail.contains("user_id=123456"), info.detail)
            val req = stub.requests.single()
            assertEquals("/passport/account/info/v2/", req.path, "必须带末尾斜杠，否则豆包 307")
            val q = decodeQuery(req.query)
            assertEquals("582478", q["aid"])
            assertEquals("web", q["account_sdk_source"])
            assertTrue(req.headers["cookie"].orEmpty().contains("sessionid=s1"), req.headers["cookie"].orEmpty())
        }
        // 实测失效会话的原始响应形状：user_id=0 + error_code=13 + description
        val expired = """{"data":{"description":"会话过期，请重新登录","error_code":13,"name":"account_info_error","session_key":"","user_id":0},"message":"error"}"""
        ChatStub(contentType = "application/json", body = expired).use { stub ->
            val p = DoubaoProvider(baseUrl = "http://127.0.0.1:${stub.port}")
            val info = p.creditInfo(account())
            assertNotNull(info)
            assertEquals(false, info.known)
            assertTrue(info.detail.contains("已失效") && info.detail.contains("会话过期"), info.detail)
        }
        ChatStub(status = 500, contentType = "application/json", body = "oops").use { stub ->
            val p = DoubaoProvider(baseUrl = "http://127.0.0.1:${stub.port}")
            val info = p.creditInfo(account())
            assertNotNull(info)
            assertEquals(false, info.known)
            assertTrue(info.detail.contains("HTTP 500"), info.detail)
        }
        val okNum = provider.parseAccountInfo(JsonParser.parseString("""{"data":{"user_id":987654},"message":"success"}""").asJsonObject)
        assertTrue(okNum.detail.contains("user_id=987654"), okNum.detail)
        val zero = provider.parseAccountInfo(JsonParser.parseString("""{"data":{"user_id":0}}""").asJsonObject)
        assertTrue(zero.detail.contains("已失效"), zero.detail)
        val errCode = provider.parseAccountInfo(JsonParser.parseString("""{"data":{"user_id":123,"error_code":13}}""").asJsonObject)
        assertTrue(errCode.detail.contains("已失效"), errCode.detail)
    }

    @Test
    fun `登录方式为应用内浏览器登录窗口（手机号或扫码在官方登录页完成）`() {
        assertEquals(AuthKind.BROWSER, provider.authKind, "豆包不再是粘贴凭证登录")
        val bl = provider as BrowserLoginSupport
        assertEquals("https://www.doubao.com/chat/", bl.loginStartUrl)
        assertEquals("https://www.doubao.com", bl.loginCookieUrl)
        val local = DoubaoProvider(baseUrl = "http://127.0.0.1:9999")
        assertEquals("http://127.0.0.1:9999/chat/", (local as BrowserLoginSupport).loginStartUrl)
    }
}
