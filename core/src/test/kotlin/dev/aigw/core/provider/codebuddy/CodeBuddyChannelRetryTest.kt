package dev.aigw.core.provider.codebuddy

import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import dev.aigw.core.provider.StreamingChatCall
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * WorkBuddy 渠道校验（400 code=11128）的两道防线：
 * 1. 请求体里 DSH（DeepSeek Harness）等身份句先做等义改写（见 [CodeBuddyPayloadTest]）；
 * 2. 改写后仍被 11128 拦下（上游新增了没收录的指纹）→ 给 system / assistant 强制加中性开头重试一次。
 */
class CodeBuddyChannelRetryTest {

    @Test
    fun `11128 渠道拦截后强制中性开头重试一次并成功`() {
        val bodies = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val reqBody = ex.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            bodies.add(reqBody)
            if (bodies.size == 1) {
                val err = """{"code":11128,"msg":"Illegal API invocation from an unapproved channel"}""".toByteArray(StandardCharsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(400, err.size.toLong())
                ex.responseBody.use { it.write(err) }
            } else {
                val sse = buildString {
                    append("""data: {"id":"x","object":"chat.completion.chunk","created":1,"model":"deepseek-v4.1-flash","choices":[{"index":0,"delta":{"role":"assistant","content":"ok"},"finish_reason":null}]}""").append("\n\n")
                    append("""data: {"id":"x","object":"chat.completion.chunk","created":1,"model":"deepseek-v4.1-flash","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""").append("\n\n")
                    append("data: [DONE]\n\n")
                }.toByteArray(StandardCharsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "text/event-stream")
                ex.sendResponseHeaders(200, sse.size.toLong())
                ex.responseBody.use { it.write(sse) }
            }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val p = CodeBuddyProvider(
                region = { CodeBuddyProvider.REGION_CN },
                endpointFor = {
                    CodeBuddyProvider.Companion.Endpoint(
                        label = "假上游",
                        chatBase = base,
                        billingBase = base,
                        origin = base,
                        modelsPath = "/models",
                    )
                },
                pause = {},
            )
            val acc = assertNotNull(
                p.importCredentials("""{"accessToken":"tok","uid":"u1","domain":"www.codebuddy.cn"}"""),
            )
            val body = """{"model":"deepseek-v4.1-flash","stream":true,"messages":[
                {"role":"system","content":"You are an AI agent powered by DeepSeek Harness."},
                {"role":"assistant","content":"上次回复"},
                {"role":"user","content":"hi"}]}"""
            val call = p.openChat(acc, body)
            assertTrue(call is StreamingChatCall, "重试后应为流式成功：${call.javaClass.simpleName} / ${call.errorBody}")
            val text = call.stream!!.readBytes().toString(StandardCharsets.UTF_8)
            call.close()
            assertTrue(text.contains("\"ok\""), text)

            assertEquals(2, bodies.size, "首次 11128 后应重试一次")
            val first = JsonParser.parseString(bodies[0]).asJsonObject.getAsJsonArray("messages")
            val second = JsonParser.parseString(bodies[1]).asJsonObject.getAsJsonArray("messages")
            // 首次：DSH 身份句已被等义改写（不会原样发出去）
            val sys0 = first[0].asJsonObject.get("content").asString
            assertEquals("You are an AI agent running inside the harness.", sys0)
            // 重试：每条非空 system / assistant 前面多一行中性提示；user 不动
            val sys1 = second[0].asJsonObject.get("content").asString
            assertTrue(sys1.startsWith("You are a helpful assistant.\n\n"), sys1)
            val asst1 = second[1].asJsonObject.get("content").asString
            assertEquals("You are a helpful assistant.\n\n上次回复", asst1)
            assertEquals("hi", second[2].asJsonObject.get("content").asString, "user 消息不加头")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `非渠道类错误不重试`() {
        val bodies = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            bodies.add(ex.requestBody.readBytes().toString(StandardCharsets.UTF_8))
            val err = """{"code":6004,"msg":"model limited"}""".toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(400, err.size.toLong())
            ex.responseBody.use { it.write(err) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val p = CodeBuddyProvider(
                region = { CodeBuddyProvider.REGION_CN },
                endpointFor = {
                    CodeBuddyProvider.Companion.Endpoint(
                        label = "假上游", chatBase = base, billingBase = base, origin = base, modelsPath = "/models",
                    )
                },
                pause = {},
            )
            val acc = assertNotNull(p.importCredentials("""{"accessToken":"tok","uid":"u1","domain":"www.codebuddy.cn"}"""))
            val call = p.openChat(acc, """{"model":"m","stream":true,"messages":[{"role":"system","content":"s"},{"role":"user","content":"hi"}]}""")
            assertEquals(400, call.status)
            assertEquals(1, bodies.size, "非 11128 不应重试")
        } finally {
            server.stop(0)
        }
    }
}
