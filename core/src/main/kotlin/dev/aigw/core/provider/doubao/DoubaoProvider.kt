package dev.aigw.core.provider.doubao

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import dev.aigw.core.provider.AggregatedChatCall
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.BrowserLoginSupport
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.CreditInfo
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.FailedChatCall
import dev.aigw.core.provider.OpenAiSseAggregator
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderCapability
import dev.aigw.core.provider.ProviderHooks
import dev.aigw.core.provider.ProviderModel
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.StreamFailureChatCall
import dev.aigw.core.provider.StreamingChatCall
import dev.aigw.core.provider.UpstreamError
import dev.aigw.core.util.HttpSupport
import dev.aigw.core.util.bodySnippet
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

/**
 * 豆包（Doubao，www.doubao.com）网页端反代供应商。
 *
 * 协议来自社区逆向实现（doubao2api / doubao-free-api，`/samantha/chat/completion` 纯 HTTP 路径）：
 * - 认证：豆包网页版 Cookie（核心是 `sessionid`）。`authKind = BROWSER`：界面点「登录」后由桌面外壳
 *   打开应用内浏览器登录窗口（`https://www.doubao.com/chat/` 官方登录页，支持手机号验证码 / 抖音扫码），
 *   登录完成后外壳把豆包站点的 Cookie 回传，经 [importCredentials] 解析成账号（也兼容粘贴 Cookie / JSON）；
 * - 对话：`POST {base}/samantha/chat/completion?<设备参数>`，请求体是 `sent_event` JSON
 *   （messages[].content = `{"text":…}`、content_type=2001、completion_option…），响应为 SSE：
 *   `event:` + `data:` 块，`data` 里 `event_type` 2001=CMPL（增量）、2003=FIN（结束）、
 *   2005=ERR（业务错误）；`message.content_type` 2001/10000=正文、2008/10040=思考链；
 * - 模型：`doubao`（快速）、`doubao-think`（深度思考 use_deep_think=true）、
 *   `doubao-expert`（思考+auto_cot）、`doubao-pro`（快速别名）；
 * - 额度：豆包没有额度数字接口；`creditInfo` 调 `POST /passport/account/info/v2` 做 Cookie 有效性检查，
 *   返回 `known=false` 的说明文字（不编造数字）。
 *
 * ⚠️ 豆包有风控（a_bogus / msToken / 设备指纹）：纯 HTTP 路径只带 Cookie 与设备参数，
 * 若请求带 Cookie 里的 `msToken` 会一并带上；触发风控（710022002 / 710022004）时归类为 SOFT_RATE。
 */
class DoubaoProvider(
    private val hooks: ProviderHooks = ProviderHooks(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val baseUrl: String = DEFAULT_BASE_URL,
) : Provider, BrowserLoginSupport {

    override val id: String = "doubao"
    override val displayName: String = "豆包 (Doubao)"
    override val authKind: AuthKind = AuthKind.BROWSER

    /** 应用内登录窗口打开豆包对话页（未登录会自动跳官方登录页：手机号验证码 / 抖音扫码）。 */
    override val loginStartUrl: String = "$baseUrl/chat/"

    /** 外壳从这个地址读 Cookie（找 `sessionid`）判定登录完成。 */
    override val loginCookieUrl: String = baseUrl

    /** 支持「额度刷新」：实际是 Cookie 有效性 / 账号状态检查（豆包没有可查的额度数字）。 */
    override val capabilities: Set<ProviderCapability> = setOf(ProviderCapability.CREDIT_REFRESH)

    override fun hosts(): List<String> = listOf("doubao.com")

    // ------------------------------------------------------------------ 模型

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        if (account == null) return ProviderModelCatalogView(emptyList(), false, "")
        return ProviderModelCatalogView(
            MODELS.map { m ->
                ProviderModel(
                    id = m.key,
                    name = m.name,
                    contextWindow = 0,
                    extra = buildMap {
                        if (m.deepThink) put("reasoning", "1")
                        put("mode", m.modeLabel)
                    },
                )
            },
            false,
            "",
        )
    }

    override fun resolveModel(requested: String): String {
        val name = requested.trim()
        if (name.isEmpty()) return "doubao"
        MODELS.firstOrNull { it.key == name }?.let { return it.key }
        val lower = name.lowercase()
        return when {
            lower == "auto" || lower == "doubao-pro" || lower == "doubao-flash" || lower == "doubao-lite" -> "doubao"
            lower.contains("expert") || lower.contains("专家") -> "doubao-expert"
            lower.contains("think") || lower.contains("思考") -> "doubao-think"
            else -> "doubao"
        }
    }

    // ------------------------------------------------------------------ 凭证导入（浏览器登录回调 / 粘贴导入共用）

    /**
     * 把 Cookie / JSON 解析成账号。应用内浏览器登录回调传的是外壳读到的
     * `name=value; name2=value2` Cookie 串；手动粘贴也走这里。
     */

    override fun importCredentials(raw: String): ProviderAccount? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val cookies = LinkedHashMap<String, String>()
        if (trimmed.startsWith("{")) {
            val obj = runCatching { JsonParser.parseString(trimmed).asJsonObject }.getOrNull() ?: return null
            val c = obj.get("cookies")
            if (c != null && c.isJsonObject) {
                for ((k, v) in c.asJsonObject.entrySet()) {
                    if (v.isJsonPrimitive) cookies[k] = v.asString
                }
            }
            val cookieStr = obj.get("cookie")?.takeIf { it.isJsonPrimitive }?.asString
                ?: obj.get("cookieHeader")?.takeIf { it.isJsonPrimitive }?.asString
            if (cookieStr != null) cookies.putAll(parseCookieHeader(cookieStr))
            for (key in listOf("sessionid", "session_id", "sessionid_ss")) {
                val v = obj.get(key)?.takeIf { it.isJsonPrimitive }?.asString
                if (!v.isNullOrEmpty() && cookies.keys.none { it.equals("sessionid", true) }) cookies["sessionid"] = v
            }
        } else if (trimmed.contains("=")) {
            cookies.putAll(parseCookieHeader(trimmed))
        } else {
            cookies["sessionid"] = trimmed
        }
        val session = cookies.entries.firstOrNull { it.key.equals("sessionid", true) }?.value
            ?: cookies.entries.firstOrNull { it.key.equals("sessionid_ss", true) }?.value
        if (session.isNullOrEmpty()) return null
        if (cookies.keys.none { it.equals("sessionid", true) }) cookies["sessionid"] = session
        // 只粘了 sessionid 时补齐同值字段（网页端通常三个都有）
        if (cookies.keys.none { it.equals("sessionid_ss", true) }) cookies["sessionid_ss"] = session
        if (cookies.keys.none { it.equals("sid_tt", true) }) cookies["sid_tt"] = session

        val device = newDeviceParams()
        val cred = DoubaoCredential(cookies = cookies, deviceId = device.first, webId = device.second, fp = device.third)
        val uid = "doubao-" + sha256Hex(session).take(16)
        return ProviderAccount(id, uid, "豆包", cred.toSecret())
    }

    // ------------------------------------------------------------------ 额度（账号状态检查）

    override fun creditInfo(account: ProviderAccount): CreditInfo? {
        val cred = DoubaoCredential.parse(account.secret) ?: return null
        if (cred.sessionId().isEmpty()) return null
        val headers = mapOf(
            "Accept" to "application/json",
            "Cookie" to cred.cookieHeader(),
            "User-Agent" to USER_AGENT,
            "Referer" to "$baseUrl/chat/",
            "Origin" to baseUrl,
        )
        // 末尾斜杠不能省：不带时豆包回 307 到 `/passport/account/info/v2/?…`，而连接不跟随重定向
        val (status, text) = try {
            httpPost("$baseUrl/passport/account/info/v2/?aid=$AID&account_sdk_source=web", "", headers)
        } catch (e: Exception) {
            return CreditInfo(balance = 0, known = false, detail = "豆包凭证检查失败：${e.message}")
        }
        if (status !in 200..299) {
            return CreditInfo(balance = 0, known = false, detail = "豆包凭证检查失败（HTTP $status）")
        }
        val root = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: return CreditInfo(balance = 0, known = false, detail = "豆包凭证检查响应格式异常")
        return parseAccountInfo(root)
    }

    /**
     * 解析 `passport/account/info/v2/`：
     * - 有效：`{"data":{"user_id":<非 0>,…}}`；
     * - 失效：`{"data":{"description":"会话过期，请重新登录","error_code":13,"user_id":0},"message":"error"}`。
     * 豆包没有额度数字接口，这里只报 Cookie 是否有效（`known=false`）。
     */
    internal fun parseAccountInfo(root: JsonObject): CreditInfo {
        val data = root.get("data")?.takeIf { it.isJsonObject }?.asJsonObject
        val userId = data?.get("user_id")?.takeIf { it.isJsonPrimitive }?.asString
            ?: findStringField(root, "user_id")
        val errorCode = data?.get("error_code")?.takeIf { it.isJsonPrimitive }?.asString
        val description = data?.get("description")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val uidOk = !userId.isNullOrEmpty() && userId != "0"
        val codeOk = errorCode.isNullOrEmpty() || errorCode == "0"
        return if (uidOk && codeOk) {
            CreditInfo(balance = 0, known = false, detail = "豆包不提供额度数字；Cookie 有效（user_id=$userId）")
        } else {
            val reason = description.ifEmpty { "未取到豆包账号信息" }
            CreditInfo(balance = 0, known = false, detail = "Cookie 可能已失效（$reason），请重新导入")
        }
    }

    // ------------------------------------------------------------------ 对话

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        val cred = DoubaoCredential.parse(account.secret) ?: return FailedChatCall(401, "豆包凭证无法解析")
        val session = cred.sessionId()
        if (session.isEmpty()) return FailedChatCall(401, "豆包凭证缺少 sessionid，请重新导入")
        val bodyObj = runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull()
            ?: return FailedChatCall(400, "请求体不是合法 JSON")
        val requested = bodyObj.get("model")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val modelKey = resolveModel(requested)
        val mode = MODELS.firstOrNull { it.key == modelKey } ?: MODELS.first()
        val streaming = bodyObj.get("stream")?.takeIf { it.isJsonPrimitive }?.asBoolean == true

        val text = flattenMessages(bodyObj.get("messages")?.takeIf { it.isJsonArray }?.asJsonArray)
        if (text.isBlank()) return FailedChatCall(400, "消息内容为空")

        val sentEvent = buildSentEvent(text, mode)
        val url = "$baseUrl/samantha/chat/completion?" + query(cred)
        val headers = mapOf(
            "Accept" to "text/event-stream",
            "Content-Type" to "application/json",
            "Agw-Js-Conv" to "str",
            "Cookie" to cred.cookieHeader(),
            "User-Agent" to USER_AGENT,
            "Referer" to "$baseUrl/chat/",
            "Origin" to baseUrl,
        )
        val conn = try {
            openConnection(url, "POST", headers, readTimeoutMs = STREAM_READ_TIMEOUT_MS)
        } catch (e: Exception) {
            return FailedChatCall(0, "连接豆包失败：${e.message}")
        }
        try {
            conn.doOutput = true
            conn.outputStream.use { it.write(sentEvent.toString().toByteArray(Charsets.UTF_8)) }
        } catch (e: Exception) {
            conn.disconnect()
            return FailedChatCall(0, "发送豆包请求失败：${e.message}")
        }
        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            conn.disconnect()
            return FailedChatCall(0, "豆包无响应：${e.message}")
        }
        if (status !in 200..299) {
            val errorBody = runCatching { HttpSupport.readLimited(conn.errorStream) }.getOrDefault("")
            conn.disconnect()
            return FailedChatCall(status, errorBody)
        }
        val contentType = conn.contentType.orEmpty()
        val rawStream = conn.inputStream
        if (contentType.contains("event-stream", ignoreCase = true)) {
            if (streaming) {
                // 流内错误帧（如 gateway-error「user invalid」）读到即回报引擎 → 凭证失效的账号会被硬禁用
                val onError: (UpstreamError) -> Unit = { err -> hooks.onAccountError(id, account.uid, err) }
                return StreamingChatCall(status, DoubaoEventInputStream(rawStream, modelKey, onError)) { conn.disconnect() }
            }
            val transformed = DoubaoEventInputStream(rawStream, modelKey)
            val aggregated = try {
                OpenAiSseAggregator.aggregate(transformed, modelKey)
            } finally {
                runCatching { transformed.close() }
                conn.disconnect()
            }
            if (aggregated.isBlank() || OpenAiSseAggregator.isEmptyCompletion(aggregated)) {
                return StreamFailureChatCall(200, transformed.lastError ?: UpstreamError(ErrorKind.SERVER, "豆包返回空响应"))
            }
            return AggregatedChatCall(status, aggregated)
        }
        // 非 SSE：豆包在 Cookie 失效/触发风控时会直接回 JSON（HTTP 200 + code/msg）
        val raw = runCatching { HttpSupport.readLimited(rawStream) }.getOrDefault("")
        conn.disconnect()
        val obj = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
        if (obj != null && (obj.has("code") || obj.has("msg") || obj.has("message"))) {
            return StreamFailureChatCall(status, classify(status, raw))
        }
        if (raw.isBlank()) return StreamFailureChatCall(status, UpstreamError(ErrorKind.SERVER, "豆包返回空响应"))
        return AggregatedChatCall(status, raw)
    }

    override fun classify(status: Int, body: String): UpstreamError {
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
        val code = obj?.get("code")?.takeIf { it.isJsonPrimitive }?.asString
        val message = messageOf(obj, body).ifEmpty { "豆包上游 HTTP $status" + bodySnippet(body) }
        val lower = body.lowercase()
        val kind = when {
            code == "710022002" || code == "710022004" || lower.contains("710022002") || lower.contains("710022004") -> ErrorKind.SOFT_RATE
            code == "710012000" || lower.contains("710012000") || lower.contains("user invalid") || lower.contains("会话过期") -> ErrorKind.SESSION_DEAD
            status == 401 || status == 403 -> ErrorKind.SESSION_DEAD
            status == 429 -> ErrorKind.SOFT_RATE
            status in 500..599 -> ErrorKind.SERVER
            code != null && code != "0" -> ErrorKind.SESSION_DEAD
            else -> ErrorKind.CLIENT
        }
        return UpstreamError(kind, message, code?.toLongOrNull() ?: 0L)
    }

    // ------------------------------------------------------------------ 请求构造

    /**
     * OpenAI messages → 豆包单条文本。
     *
     * 单条消息直接用原文；多条按 `<|im_start|>role\n内容\n<|im_end|>` 拼接（doubao-free-api 的模板，
     * 多轮上下文由调用方完整带在 messages 里，豆包侧按无状态会话处理）。
     */
    internal fun flattenMessages(messages: JsonArray?): String {
        if (messages == null || messages.size() == 0) return ""
        if (messages.size() == 1) return contentText(messages[0])
        val sb = StringBuilder()
        for (el in messages) {
            val m = el as? JsonObject ?: continue
            val role = m.get("role")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val tag = when (role) {
                "system", "developer" -> "<|im_start|>system"
                "assistant" -> "<|im_start|>assistant"
                else -> "<|im_start|>user"
            }
            sb.append(tag).append('\n').append(contentText(el)).append('\n').append("<|im_end|>").append('\n')
        }
        return sb.toString().trim()
    }

    private fun contentText(el: JsonElement?): String {
        if (el == null || el.isJsonNull) return ""
        if (el.isJsonObject) return contentText(el.asJsonObject.get("content"))
        if (el.isJsonPrimitive) {
            val p = el.asJsonPrimitive
            if (p.isString) return p.asString
            // 传进来的就是 message.content
            return ""
        }
        if (el is JsonArray) {
            val sb = StringBuilder()
            for (item in el) {
                val o = item as? JsonObject ?: continue
                if (o.get("type")?.takeIf { it.isJsonPrimitive }?.asString == "text") {
                    sb.append(o.get("text")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty())
                }
            }
            return sb.toString()
        }
        return ""
    }

    internal fun buildSentEvent(text: String, mode: DoubaoModel): JsonObject {
        val content = JsonObject().apply { addProperty("text", text) }.toString()
        val sent = JsonObject()
        sent.add(
            "messages",
            JsonArray().apply {
                add(
                    JsonObject().apply {
                        addProperty("content", content)
                        addProperty("content_type", 2001)
                        add("attachments", JsonArray())
                        add("references", JsonArray())
                    },
                )
            },
        )
        sent.add(
            "completion_option",
            JsonObject().apply {
                addProperty("is_regen", false)
                addProperty("with_suggest", false)
                addProperty("need_create_conversation", true)
                addProperty("launch_stage", 1)
                addProperty("is_replace", false)
                addProperty("is_delete", false)
                addProperty("is_ai_playground", false)
                addProperty("memory_type", 2)
                addProperty("message_from", 0)
                addProperty("use_deep_think", mode.deepThink)
                addProperty("use_auto_cot", mode.autoCot)
                addProperty("resend_for_regen", false)
                addProperty("enable_commerce_credit", false)
            },
        )
        sent.add("evaluate_option", JsonObject().apply { addProperty("web_ab_params", "") })
        sent.addProperty("local_conversation_id", UUID.randomUUID().toString())
        sent.addProperty("local_message_id", UUID.randomUUID().toString())
        sent.addProperty("bot_id", DEFAULT_BOT_ID)
        return sent
    }

    private fun query(cred: DoubaoCredential): String {
        val params = LinkedHashMap<String, String>()
        params["aid"] = AID
        params["real_aid"] = AID
        params["device_id"] = cred.deviceId
        params["tea_uuid"] = cred.deviceId
        params["web_id"] = cred.webId
        params["device_platform"] = "web"
        params["language"] = "zh"
        params["region"] = "CN"
        params["sys_region"] = "CN"
        params["pkg_type"] = "release_version"
        params["version_code"] = "20800"
        params["pc_version"] = "2.1.7"
        params["chromium_version"] = CHROMIUM_BUILD
        params["client_platform"] = "pc_client"
        params["runtime"] = "web"
        params["runtime_version"] = "3.5.4"
        params["samantha_web"] = "1"
        params["use-olympus-account"] = "1"
        params["fp"] = cred.fp
        params["web_tab_id"] = UUID.randomUUID().toString()
        val msToken = cred.cookies.entries.firstOrNull { it.key.equals("msToken", true) }?.value
        if (!msToken.isNullOrEmpty()) params["msToken"] = msToken
        return params.entries.joinToString("&") { enc(it.key) + "=" + enc(it.value) }
    }

    // ------------------------------------------------------------------ 工具

    private fun openConnection(url: String, method: String, headers: Map<String, String>, readTimeoutMs: Int): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = readTimeoutMs
        conn.instanceFollowRedirects = false
        conn.useCaches = false
        for ((k, v) in headers) conn.setRequestProperty(k, v)
        return conn
    }

    private fun httpPost(url: String, body: String, headers: Map<String, String>): Pair<Int, String> {
        val conn = openConnection(url, "POST", headers, readTimeoutMs = 20_000)
        try {
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val text = runCatching { HttpSupport.readLimited(stream) }.getOrDefault("")
            return status to text
        } finally {
            conn.disconnect()
        }
    }

    private fun messageOf(obj: JsonObject?, body: String): String {
        if (obj == null) return ""
        for (k in listOf("msg", "message", "error_msg")) {
            val v = obj.get(k)?.takeIf { it.isJsonPrimitive }?.asString
            if (!v.isNullOrEmpty()) return v
        }
        val err = obj.get("error")
        if (err != null && err.isJsonPrimitive) return err.asString
        if (err is JsonObject) {
            val m = err.get("message")?.takeIf { it.isJsonPrimitive }?.asString
            if (!m.isNullOrEmpty()) return m
            return err.toString().take(300)
        }
        return ""
    }

    /** 在 JSON 里递归找第一个名为 [name] 的字符串/数字字段。 */
    private fun findStringField(el: JsonElement, name: String): String? {
        when {
            el.isJsonObject -> {
                val obj = el.asJsonObject
                val direct = obj.get(name)?.takeIf { it.isJsonPrimitive }?.asString
                if (!direct.isNullOrEmpty()) return direct
                for ((_, v) in obj.entrySet()) findStringField(v, name)?.let { return it }
            }
            el.isJsonArray -> for (v in el.asJsonArray) findStringField(v, name)?.let { return it }
        }
        return null
    }

    private fun parseCookieHeader(raw: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (part in raw.split(';')) {
            val item = part.trim()
            val idx = item.indexOf('=')
            if (idx <= 0) continue
            out[item.substring(0, idx).trim()] = item.substring(idx + 1).trim()
        }
        return out
    }

    private fun newDeviceParams(): Triple<String, String, String> {
        val rnd = SecureRandom()
        val chars = ('a'..'z') + ('A'..'Z') + ('0'..'9')
        fun word(n: Int): String = buildString { repeat(n) { append(chars[rnd.nextInt(chars.size)]) } }
        val fp = "verify_" + word(8) + "_" + word(4) + "_" + word(4) + "_" + word(4) + "_" + word(12)
        val deviceId = (7_000_000_000_000_000L + (rnd.nextDouble() * 999_999_999_999_999L).toLong()).toString()
        val webId = (7_600_000_000_000_000_000L + (rnd.nextDouble() * 99_999_999_999_999_999L).toLong()).toString()
        return Triple(deviceId, webId, fp)
    }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")

    // ------------------------------------------------------------------ 常量与数据类

    internal data class DoubaoModel(
        val key: String,
        val name: String,
        val deepThink: Boolean,
        val autoCot: Boolean,
        val modeLabel: String,
    )

    private companion object {
        const val DEFAULT_BASE_URL = "https://www.doubao.com"
        const val AID = "582478"
        const val DEFAULT_BOT_ID = "7234781073513644036"
        const val CHROMIUM_BUILD = "148.0.7816.0"
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/148.0.0.0 Safari/537.36"
        const val CONNECT_TIMEOUT_MS = 15_000
        const val STREAM_READ_TIMEOUT_MS = 180_000

        val MODELS = listOf(
            DoubaoModel("doubao", "豆包·快速", deepThink = false, autoCot = false, modeLabel = "快速"),
            DoubaoModel("doubao-think", "豆包·思考（深度思考）", deepThink = true, autoCot = false, modeLabel = "思考"),
            DoubaoModel("doubao-expert", "豆包·专家（深度推理）", deepThink = true, autoCot = true, modeLabel = "专家"),
            DoubaoModel("doubao-pro", "豆包 Pro（快速）", deepThink = false, autoCot = false, modeLabel = "快速"),
        )
    }
}

/** 豆包凭证：Cookie 表 + 设备参数（device_id / web_id / fp），随机生成并随凭证持久化。 */
internal data class DoubaoCredential(
    val cookies: Map<String, String>,
    val deviceId: String,
    val webId: String,
    val fp: String,
) {
    fun sessionId(): String =
        cookies.entries.firstOrNull { it.key.equals("sessionid", true) }?.value
            ?: cookies.entries.firstOrNull { it.key.equals("sessionid_ss", true) }?.value
            ?: ""

    fun cookieHeader(): String = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }

    fun toSecret(): String = JsonObject().apply {
        add("cookies", JsonObject().apply { for ((k, v) in cookies) addProperty(k, v) })
        addProperty("device_id", deviceId)
        addProperty("web_id", webId)
        addProperty("fp", fp)
    }.toString()

    companion object {
        fun parse(raw: String): DoubaoCredential? {
            val obj = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull() ?: return null
            val cookies = LinkedHashMap<String, String>()
            val c = obj.get("cookies")
            if (c != null && c.isJsonObject) {
                for ((k, v) in c.asJsonObject.entrySet()) if (v.isJsonPrimitive) cookies[k] = v.asString
            }
            if (cookies.isEmpty()) return null
            return DoubaoCredential(
                cookies = cookies,
                deviceId = obj.get("device_id")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                webId = obj.get("web_id")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                fp = obj.get("fp")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
            )
        }
    }
}

/**
 * 豆包 SSE → 标准 OpenAI SSE 的转换流。
 *
 * 上游帧形如：
 * ```
 * event: message
 * data: {"event_type":2001,"event_data":"{\"conversation_id\":\"…\",\"message\":{\"content_type\":2001,\"content\":\"{\\\"text\\\":\\\"你\\\"}\"}}"}
 * ```
 * `event_type`：2001=CMPL（增量消息）、2003=FIN（结束）、2005=ERR（业务错误）；
 * `message.content_type`：2001/2003/10000=正文 `content.text`，2008=思考链 `content.think` + 可选 `text`，
 * 10040=思考链标题/内容（`think` / `finish_title` / `title` / `text`）。
 * `event: gateway-error` 或 data 里带非 0 `code` 视为错误帧。
 */
internal class DoubaoEventInputStream(
    upstream: InputStream,
    private val model: String,
    private val onError: ((UpstreamError) -> Unit)? = null,
) : InputStream() {

    /** 流内出现的业务错误（首个）；无错误为 null。非流式聚合后为空时据此区分「空响应」与具体失败原因。 */
    var lastError: UpstreamError? = null
        private set

    private val reader = BufferedReader(InputStreamReader(upstream, Charsets.UTF_8))
    private val created = System.currentTimeMillis() / 1000L
    private val id = "chatcmpl-doubao-" + UUID.randomUUID().toString().take(8)
    private var pending: ByteArray = EMPTY
    private var pos = 0
    private var eof = false
    private var finished = false
    private var eventName = ""
    private val data = StringBuilder()

    override fun read(): Int {
        if (pos >= pending.size && !fill()) return -1
        return pending[pos++].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (pos >= pending.size && !fill()) return -1
        val n = minOf(len, pending.size - pos)
        System.arraycopy(pending, pos, b, off, n)
        pos += n
        return n
    }

    override fun close() {
        runCatching { reader.close() }
    }

    private fun fill(): Boolean {
        while (!eof) {
            val line = reader.readLine()
            if (line == null) {
                eof = true
                // 顺便处理最后一个没有空行结尾的块
                val tail = if (data.isNotEmpty()) dispatch(eventName, data.toString()) else null
                val out = tail ?: if (!finished) finishFrames() else null
                if (out.isNullOrEmpty()) return false
                pending = out.toByteArray(Charsets.UTF_8)
                pos = 0
                return true
            }
            if (line.isEmpty()) {
                val out = if (data.isNotEmpty()) dispatch(eventName, data.toString()) else null
                eventName = ""
                data.setLength(0)
                if (out.isNullOrEmpty()) continue
                pending = out.toByteArray(Charsets.UTF_8)
                pos = 0
                return true
            }
            when {
                line.startsWith("event:") -> eventName = line.removePrefix("event:").trim()
                line.startsWith("data:") -> {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(line.removePrefix("data:").trim())
                }
            }
        }
        return false
    }

    private fun dispatch(event: String, raw: String): String? {
        if (finished) return null
        if (event == "gateway-error") {
            val obj = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
            val msg = obj?.get("message")?.takeIf { it.isJsonPrimitive }?.asString ?: raw
            val code = obj?.get("code")?.takeIf { it.isJsonPrimitive }?.asString
            return errorFrames(msg, code)
        }
        val obj = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull() ?: return null
        val eventType = obj.get("event_type")?.takeIf { it.isJsonPrimitive }?.asInt ?: -1
        // 非协议帧：带非 0 code 即错误
        val topCode = obj.get("code")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong
        if (eventType < 0 && topCode != null && topCode != 0L) {
            val msg = obj.get("message")?.takeIf { it.isJsonPrimitive }?.asString
                ?: obj.get("msg")?.takeIf { it.isJsonPrimitive }?.asString ?: raw.take(200)
            return errorFrames(msg, topCode.toString())
        }
        return when (eventType) {
            2003 -> finishFrames()
            2005 -> {
                val detail = obj.get("event_data")?.let { el -> if (el.isJsonPrimitive) el.asString else el.toString() }.orEmpty()
                errorFrames(detail.ifEmpty { "豆包返回 ERR 事件" }, null)
            }
            2001 -> {
                val eventData = obj.get("event_data")
                val dataObj = when {
                    eventData == null -> return null
                    eventData.isJsonObject -> eventData.asJsonObject
                    eventData.isJsonPrimitive -> runCatching { JsonParser.parseString(eventData.asString).asJsonObject }.getOrNull()
                    else -> null
                } ?: return null
                if (dataObj.get("is_finish")?.takeIf { it.isJsonPrimitive }?.asBoolean == true) return finishFrames()
                val msgEl = dataObj.get("message") ?: return null
                val msg = when {
                    msgEl.isJsonObject -> msgEl.asJsonObject
                    msgEl.isJsonPrimitive -> runCatching { JsonParser.parseString(msgEl.asString).asJsonObject }.getOrNull()
                    else -> null
                } ?: return null
                val contentType = msg.get("content_type")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
                val contentEl = msg.get("content") ?: return null
                val content = when {
                    contentEl.isJsonObject -> contentEl.asJsonObject
                    contentEl.isJsonPrimitive -> runCatching { JsonParser.parseString(contentEl.asString).asJsonObject }.getOrNull()
                    else -> null
                } ?: return null
                fun str(o: JsonObject, k: String): String =
                    o.get(k)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString.orEmpty()
                when (contentType) {
                    2001, 2003, 10000 -> chunkFrame("content", str(content, "text"))
                    2008 -> {
                        val think = str(content, "think")
                        val text = str(content, "text")
                        (if (think.isNotEmpty()) chunkFrame("reasoning_content", think) else "") +
                            (if (text.isNotEmpty()) chunkFrame("content", text) else "")
                    }
                    10040 -> {
                        val think = str(content, "think").ifEmpty { str(content, "finish_title") }
                            .ifEmpty { str(content, "title") }.ifEmpty { str(content, "text") }
                        chunkFrame("reasoning_content", think)
                    }
                    else -> null
                }
            }
            else -> null
        }
    }

    private fun chunkFrame(field: String, text: String): String {
        if (text.isEmpty()) return ""
        val delta = JsonObject().apply { addProperty(field, text) }
        return frame(delta, finishReason = null)
    }

    private fun frame(delta: JsonObject, finishReason: String?): String {
        val choice = JsonObject().apply {
            addProperty("index", 0)
            add("delta", delta)
            if (finishReason == null) add("finish_reason", com.google.gson.JsonNull.INSTANCE) else addProperty("finish_reason", finishReason)
        }
        val root = JsonObject().apply {
            addProperty("id", id)
            addProperty("object", "chat.completion.chunk")
            addProperty("created", created)
            addProperty("model", model)
            add("choices", JsonArray().apply { add(choice) })
        }
        return "data: $root\n\n"
    }

    private fun finishFrames(): String {
        if (finished) return ""
        finished = true
        return frame(JsonObject(), "stop") + "data: [DONE]\n\n"
    }

    private fun errorFrames(message: String, code: String?): String {
        if (finished) return ""
        finished = true
        val err = classifyDoubaoStreamError(code, message)
        lastError = err
        runCatching { onError?.invoke(err) }
        val payload = JsonObject().apply {
            addProperty("message", message)
            addProperty("type", "api_error")
            if (!code.isNullOrEmpty()) addProperty("code", code)
        }
        return "data: ${JsonObject().apply { add("error", payload) }}\n\n" + "data: [DONE]\n\n"
    }

    private companion object {
        val EMPTY = ByteArray(0)
    }
}

/**
 * 把豆包流内错误（`event: gateway-error` / `event_type=2005`）的 code+message 归类。
 *
 * 实测无效会话回 `event: gateway-error` + `message=ErrorX:code=710012000 … [user invalid]`；
 * 风控为 710022002 / 710022004；其余按上游 5xx 类错误处理。
 */
internal fun classifyDoubaoStreamError(code: String?, message: String): UpstreamError {
    val lower = message.lowercase()
    val kind = when {
        code == "710022002" || code == "710022004" || lower.contains("710022002") || lower.contains("710022004") -> ErrorKind.SOFT_RATE
        code == "710012000" || lower.contains("710012000") || lower.contains("user invalid") ||
            lower.contains("invalid user") || lower.contains("会话过期") || lower.contains("重新登录") -> ErrorKind.SESSION_DEAD
        else -> ErrorKind.SERVER
    }
    return UpstreamError(kind, message.ifEmpty { "豆包返回错误帧" }, code?.toLongOrNull() ?: 0L)
}
