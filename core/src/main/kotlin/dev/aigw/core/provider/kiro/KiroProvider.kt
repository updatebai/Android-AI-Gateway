package dev.aigw.core.provider.kiro

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import dev.aigw.core.provider.AggregatedChatCall
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.CreditInfo
import dev.aigw.core.provider.CreditUnit
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.FailedChatCall
import dev.aigw.core.provider.LoopbackOAuthSupport
import dev.aigw.core.provider.OpenAiSseAggregator
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderCapability
import dev.aigw.core.provider.ProviderHooks
import dev.aigw.core.provider.ProviderModel
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.QuotaPack
import dev.aigw.core.provider.StreamFailureChatCall
import dev.aigw.core.provider.StreamingChatCall
import dev.aigw.core.provider.UpstreamError
import dev.aigw.core.provider.queryParam
import dev.aigw.core.util.HttpSupport
import dev.aigw.core.util.bodySnippet
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * Kiro（AWS Kiro IDE，kiro.dev）反代供应商。
 *
 * 协议按本机 Kiro 1.7.25 客户端实测（2026-12-15）：
 * - 登录：Kiro 登录页（`https://app.kiro.dev/signin`）的 PKCE 授权，本地回环接收回调
 *   （`http://localhost:3128/oauth/callback`，可选 GitHub / Google），
 *   用 code 到 `https://prod.us-east-1.auth.desktop.kiro.dev/oauth/token` 换
 *   `{accessToken, refreshToken, profileArn, expiresIn}`；续期 `POST …/refreshToken {"refreshToken"}`。
 * - 对话：`POST https://q.us-east-1.amazonaws.com/generateAssistantResponse`
 *   `{conversationState, profileArn}`，头带 `Authorization: Bearer`、`x-amzn-kiro-agent-mode: vibe`、
 *   `x-amzn-kiro-profile-arn`、`Accept: application/vnd.amazon.eventstream`；
 *   响应是 AWS Event Stream 二进制流，由 [KiroEventStream] 转成 OpenAI SSE。
 * - 模型：`GET https://management.us-east-1.kiro.dev/List-Available-Models?origin=AI_EDITOR&profileArn=…`
 *   （拉不到时用实测兜底目录）。
 * - 额度：`GET https://codewhisperer.us-east-1.amazonaws.com/getUsageLimits?…&resourceType=AGENTIC_REQUEST`
 *   的 `usageBreakdownList[resourceType=CREDIT]`（含 ACTIVE 的免费试用额度）。
 * - 也支持粘贴 `~/.aws/sso/cache/kiro-auth-token.json` 导入（[importCredentials]）。
 */
class KiroProvider(
    private val hooks: ProviderHooks = ProviderHooks(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val portalBase: String = DEFAULT_PORTAL_BASE,
    private val authBase: String = DEFAULT_AUTH_BASE,
    private val runtimeUrl: String = DEFAULT_RUNTIME_URL,
    private val managementBase: String = DEFAULT_MANAGEMENT_BASE,
    private val usageUrl: String = DEFAULT_USAGE_URL,
) : Provider, LoopbackOAuthSupport {

    override val id: String = "kiro"
    override val displayName: String = "Kiro (AWS)"
    override val authKind: AuthKind = AuthKind.OAUTH_LOOPBACK
    override val capabilities: Set<ProviderCapability> = setOf(ProviderCapability.CREDIT_REFRESH)

    override fun hosts(): List<String> = listOf("kiro.dev", "amazonaws.com")

    /** Kiro 登录页把 `http://localhost:<port>` 当作 redirect_uri；用它自己端口表的第一个。 */
    override val callbackPort: Int get() = CALLBACK_PORT
    override val callbackPath: String get() = CALLBACK_PATH

    @Volatile
    private var catalogCache: List<KiroModel>? = null

    // ------------------------------------------------------------------ 登录（PKCE 授权码 + 本地回环）

    private class PendingLogin(val state: String, val verifier: String)

    @Volatile
    private var pendingLogin: PendingLogin? = null

    override fun buildAuthUrl(): String {
        val state = UUID.randomUUID().toString()
        val verifier = b64Url(ByteArray(32).also { SecureRandom().nextBytes(it) })
        val challenge = b64Url(sha256(verifier.toByteArray(Charsets.UTF_8)))
        pendingLogin = PendingLogin(state, verifier)
        val redirectUri = "http://localhost:$callbackPort"
        val query = "state=${enc(state)}&state_ext=amp1&code_challenge=${enc(challenge)}&code_challenge_method=S256" +
            "&redirect_uri=${enc(redirectUri)}&redirect_from=KiroIDE"
        return "$portalBase/signin?$query"
    }

    override fun exchangeCode(code: String): ProviderAccount =
        throw IllegalStateException("Kiro 登录需要完整回调 URL（state / login_option）")

    override fun completeCallback(callbackUrl: String): ProviderAccount {
        val pending = pendingLogin ?: throw IllegalStateException("登录会话已过期，请重新点击登录")
        val error = queryParamDecoded(callbackUrl, "error")
        if (!error.isNullOrEmpty()) {
            val desc = queryParamDecoded(callbackUrl, "error_description").orEmpty()
            throw IllegalStateException("Kiro 授权未通过：$error" + (if (desc.isNotEmpty()) "（$desc）" else ""))
        }
        val loginOption = queryParamDecoded(callbackUrl, "login_option").orEmpty().lowercase()
        val rawState = queryParamDecoded(callbackUrl, "state").orEmpty()
        // 社交登录回传的 state 末尾会拼 `.<deviceId>` 后缀
        val state = if (loginOption == "github" || loginOption == "google") {
            rawState.substringBeforeLast('.', rawState)
        } else {
            rawState
        }
        if (state != pending.state) throw IllegalStateException("授权 state 不匹配，请重新发起登录")
        if (loginOption != "github" && loginOption != "google") {
            throw IllegalStateException("Kiro 目前仅支持在登录页选择 GitHub / Google 账号登录（Builder ID / 企业 IdC 暂不支持）")
        }
        val code = queryParamDecoded(callbackUrl, "code")
        if (code.isNullOrEmpty()) throw IllegalStateException("回调里没有 code 参数")
        val providerName = if (loginOption == "google") "Google" else "Github"
        val redirectUri = "http://localhost:$callbackPort$callbackPath?login_option=$loginOption"
        val payload = JsonObject().apply {
            addProperty("code", code)
            addProperty("code_verifier", pending.verifier)
            addProperty("redirect_uri", redirectUri)
        }
        val (status, text) = try {
            httpPost("$authBase/oauth/token", payload.toString(), mapOf("User-Agent" to "KiroIDE"))
        } catch (e: Exception) {
            throw IllegalStateException("Kiro 换取凭证失败：${e.message}")
        }
        if (status !in 200..299) throw IllegalStateException("Kiro 换取凭证失败（HTTP $status）${bodySnippet(text)}")
        val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: throw IllegalStateException("Kiro 凭证响应格式异常")
        val access = obj.str("accessToken")
        if (access.isEmpty()) throw IllegalStateException("Kiro 凭证响应缺少 accessToken")
        val expiresIn = obj.lng("expiresIn") ?: 3600L
        val cred = KiroCredential(
            accessToken = access,
            refreshToken = obj.str("refreshToken"),
            profileArn = obj.str("profileArn"),
            expiresAt = nowMillis() + expiresIn.coerceAtLeast(60L) * 1000L,
            authMethod = "social",
            provider = providerName,
        )
        pendingLogin = null
        return buildAccount(cred)
    }

    override fun refreshAccount(account: ProviderAccount, skewSeconds: Long): ProviderAccount? {
        val cred = KiroCredential.parse(account.secret) ?: return null
        if (cred.refreshToken.isEmpty()) return null
        val now = nowMillis()
        if (cred.expiresAt > 0 && cred.expiresAt - now > skewSeconds * 1000L) return null
        val payload = JsonObject().apply { addProperty("refreshToken", cred.refreshToken) }
        val (status, text) = try {
            httpPost("$authBase/refreshToken", payload.toString(), mapOf("User-Agent" to "KiroIDE"))
        } catch (_: Exception) {
            return null
        }
        if (status !in 200..299) return null
        val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return null
        val newAccess = obj.str("accessToken")
        if (newAccess.isEmpty()) return null
        val expiresIn = obj.lng("expiresIn") ?: 3600L
        val updated = cred.copy(
            accessToken = newAccess,
            refreshToken = obj.str("refreshToken").ifEmpty { cred.refreshToken },
            profileArn = obj.str("profileArn").ifEmpty { cred.profileArn },
            expiresAt = now + expiresIn.coerceAtLeast(60L) * 1000L,
        )
        return account.copy(secret = updated.toSecret())
    }

    /** 粘贴 `kiro-auth-token.json`（`~/.aws/sso/cache/kiro-auth-token.json`）导入。 */
    override fun importCredentials(raw: String): ProviderAccount? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val root = runCatching { JsonParser.parseString(trimmed).asJsonObject }.getOrNull() ?: return null
        val cred = KiroCredential.fromTokenJson(root, nowMillis()) ?: return null
        return buildAccount(cred)
    }

    private fun buildAccount(cred0: KiroCredential): ProviderAccount {
        val info = fetchUsageInfo(cred0)
        val email = info?.first.orEmpty()
        val userId = info?.second.orEmpty()
        val cred = if (email.isNotEmpty()) cred0.copy(email = email) else cred0
        val uid = userId
            .ifEmpty { profileIdOf(cred.profileArn) }
            .ifEmpty { "kiro-" + sha256Hex((cred.profileArn + "|" + cred.refreshToken).toByteArray(Charsets.UTF_8)).take(12) }
        val nickname = email.ifEmpty { "Kiro" }
        return ProviderAccount(id, uid, nickname, cred.toSecret())
    }

    // ------------------------------------------------------------------ 模型目录

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        if (account == null) return ProviderModelCatalogView(emptyList(), false, "")
        val cred = KiroCredential.parse(account.secret)
        if (cred != null && cred.accessToken.isNotEmpty()) {
            val live = fetchAvailableModels(cred)
            if (!live.isNullOrEmpty()) {
                catalogCache = live
                return ProviderModelCatalogView(live.map { it.toProviderModel() }, false, "")
            }
        }
        catalogCache?.let { if (it.isNotEmpty()) return ProviderModelCatalogView(it.map { m -> m.toProviderModel() }, true, "") }
        return ProviderModelCatalogView(FALLBACK_MODELS.map { it.toProviderModel() }, true, "")
    }

    private fun fetchAvailableModels(cred: KiroCredential): List<KiroModel>? {
        val out = ArrayList<KiroModel>()
        var nextToken: String? = null
        var pages = 0
        do {
            val q = StringBuilder("origin=AI_EDITOR")
            if (cred.profileArn.isNotEmpty()) q.append("&profileArn=").append(enc(cred.profileArn))
            if (!nextToken.isNullOrEmpty()) q.append("&nextToken=").append(enc(nextToken))
            val (status, text) = try {
                httpGet("$managementBase/List-Available-Models?$q", managementHeaders(cred))
            } catch (_: Exception) {
                return null
            }
            if (status !in 200..299) return null
            val root = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return null
            val arr = root.get("models")?.takeIf { it.isJsonArray }?.asJsonArray
            if (arr != null) {
                for (el in arr) {
                    val o = el as? JsonObject ?: continue
                    val modelId = o.str("modelId")
                    if (modelId.isEmpty()) continue
                    val name = o.str("modelName").ifEmpty { modelId }
                    val ctx = o.get("tokenLimits")?.takeIf { it.isJsonObject }?.asJsonObject
                        ?.get("maxInputTokens")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
                    val rate = o.get("rateMultiplier")?.takeIf { it.isJsonPrimitive }?.asString
                    val rateLabel = if (rate.isNullOrEmpty()) "" else "$rate ${o.str("rateUnit")}".trim()
                    // 推理等级：只有 additionalModelRequestFieldsSchema 里声明了 effort 枚举的模型才带档位
                    val schema = o.get("additionalModelRequestFieldsSchema")?.takeIf { it.isJsonObject }?.asJsonObject
                    val effort = parseEffortSchema(schema)
                    out.add(
                        KiroModel(
                            id = modelId,
                            name = name,
                            maxInputTokens = ctx,
                            effortPath = effort?.first.orEmpty(),
                            effortLevels = effort?.second.orEmpty(),
                            defaultEffort = effort?.third.orEmpty(),
                            rate = rateLabel,
                        ),
                    )
                }
            }
            nextToken = root.get("nextToken")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            pages += 1
        } while (!nextToken.isNullOrEmpty() && pages < 5)
        return out
    }

    override fun resolveModel(requested: String): String {
        val name = requested.trim()
        if (name.isEmpty()) return name
        val known = catalogCache ?: FALLBACK_MODELS
        known.firstOrNull { it.id == name }?.let { return it.id }
        val lower = name.lowercase()
        known.firstOrNull { it.id.lowercase() == lower }?.let { return it.id }
        known.firstOrNull { it.name.lowercase() == lower }?.let { return it.id }
        return name
    }

    /**
     * 从模型目录的 `additionalModelRequestFieldsSchema` 解析推理等级：
     * `{properties:{reasoning|output_config:{properties:{effort:{enum:[…],default:…}}}}}`。
     * 返回 (schemaPath, levels, defaultLevel)；没有 effort 枚举返回 null。
     */
    internal fun parseEffortSchema(schema: JsonObject?): Triple<String, List<String>, String>? {
        if (schema == null) return null
        val props = schema.get("properties")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        for (path in listOf("reasoning", "output_config")) {
            val node = props.get(path)?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val effortNode = node.get("properties")?.takeIf { it.isJsonObject }?.asJsonObject
                ?.get("effort")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val levels = effortNode.get("enum")?.takeIf { it.isJsonArray }?.asJsonArray
                ?.mapNotNull { el -> (el as? JsonPrimitive)?.takeIf { it.isString }?.asString?.trim() }
                ?.filter { it.isNotEmpty() }
                ?: emptyList()
            if (levels.isEmpty()) continue
            val defaultLevel = effortNode.get("default")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString.orEmpty()
            return Triple(path, levels, defaultLevel)
        }
        return null
    }

    // ------------------------------------------------------------------ 对话

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        val cred = KiroCredential.parse(account.secret) ?: return FailedChatCall(401, "Kiro 凭证无法解析")
        if (cred.accessToken.isEmpty()) return FailedChatCall(401, "Kiro 凭证缺少 accessToken，请重新登录")
        val bodyObj = runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull()
            ?: return FailedChatCall(400, "请求体不是合法 JSON")
        val requested = bodyObj.get("model")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val modelKey = resolveModel(requested)
        val streaming = bodyObj.get("stream")?.takeIf { it.isJsonPrimitive }?.asBoolean == true
        val requestBody = try {
            buildRuntimeRequest(bodyObj, modelKey, cred)
        } catch (e: IllegalArgumentException) {
            return FailedChatCall(400, e.message ?: "请求参数不合法")
        }
        val headers = runtimeHeaders(cred)
        val conn = try {
            openConnection(runtimeUrl, "POST", headers, RUNTIME_READ_TIMEOUT_MS)
        } catch (e: Exception) {
            return FailedChatCall(0, "连接 Kiro 失败：${e.message}")
        }
        try {
            conn.doOutput = true
            conn.outputStream.use { it.write(requestBody.toString().toByteArray(Charsets.UTF_8)) }
        } catch (e: Exception) {
            conn.disconnect()
            return FailedChatCall(0, "发送 Kiro 请求失败：${e.message}")
        }
        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            conn.disconnect()
            return FailedChatCall(0, "Kiro 无响应：${e.message}")
        }
        if (status !in 200..299) {
            val errorBody = runCatching { HttpSupport.readLimited(conn.errorStream) }.getOrDefault("")
            conn.disconnect()
            return FailedChatCall(status, errorBody)
        }
        val contentType = conn.contentType.orEmpty()
        val rawStream = conn.inputStream
        if (contentType.contains("json", ignoreCase = true)) {
            val raw = runCatching { HttpSupport.readLimited(rawStream) }.getOrDefault("")
            conn.disconnect()
            if (raw.isBlank()) return StreamFailureChatCall(status, UpstreamError(ErrorKind.SERVER, "Kiro 返回空响应"))
            return StreamFailureChatCall(status, classify(status, raw))
        }
        if (streaming) {
            // 流内错误（如 AccessDeniedException / token 过期）读到即回报引擎 → 凭证失效的账号会被硬禁用
            val onError: (UpstreamError) -> Unit = { err -> hooks.onAccountError(id, account.uid, err) }
            return StreamingChatCall(status, KiroEventStream(rawStream, modelKey, onError)) { conn.disconnect() }
        }
        val transformed = KiroEventStream(rawStream, modelKey)
        val aggregated = try {
            OpenAiSseAggregator.aggregate(transformed, modelKey)
        } finally {
            runCatching { transformed.close() }
            conn.disconnect()
        }
        if (aggregated.isBlank() || OpenAiSseAggregator.isEmptyCompletion(aggregated)) {
            return StreamFailureChatCall(200, transformed.lastError ?: UpstreamError(ErrorKind.SERVER, "Kiro 返回空响应"))
        }
        return AggregatedChatCall(status, aggregated)
    }

    override fun classify(status: Int, body: String): UpstreamError {
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
        val reason = obj?.str("reason")?.ifEmpty { null }
        val message = obj?.str("message")?.ifEmpty { null }
            ?: obj?.str("Message")?.ifEmpty { null }
            ?: body.trim().take(240).ifEmpty { null }
            ?: "Kiro 上游 HTTP $status"
        val lower = body.lowercase()
        val kind = when {
            status == 401 || status == 403 -> ErrorKind.SESSION_DEAD
            lower.contains("token") && (lower.contains("expired") || lower.contains("invalid")) &&
                (status == 400 || status == 401) -> ErrorKind.SESSION_DEAD
            status == 429 || reason == "THROTTLING" || lower.contains("too many requests") -> ErrorKind.SOFT_RATE
            reason == "INVALID_MODEL_ID" || status == 400 -> ErrorKind.CLIENT
            status in 500..599 -> ErrorKind.SERVER
            else -> ErrorKind.CLIENT
        }
        return UpstreamError(kind, message, 0L)
    }

    // ------------------------------------------------------------------ 请求构造（OpenAI → Kiro conversationState）

    internal fun buildRuntimeRequest(body: JsonObject, modelKey: String, cred: KiroCredential): JsonObject {
        val messages = body.get("messages")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: throw IllegalArgumentException("缺少 messages")
        val systemParts = ArrayList<String>()
        val seq = ArrayList<Turn>()
        val pendingToolResults = ArrayList<JsonObject>()

        fun flushToolsAsUser() {
            if (pendingToolResults.isEmpty()) return
            val t = Turn("user")
            t.toolResults.addAll(pendingToolResults)
            pendingToolResults.clear()
            appendTurn(seq, t)
        }

        for (el in messages) {
            val m = el as? JsonObject ?: continue
            when (m.str("role").lowercase()) {
                "system", "developer" -> {
                    val text = contentText(m.get("content"))
                    if (text.isNotEmpty()) systemParts.add(text)
                }
                "user" -> {
                    val t = Turn("user")
                    t.content = contentText(m.get("content"))
                    if (pendingToolResults.isNotEmpty()) {
                        t.toolResults.addAll(pendingToolResults)
                        pendingToolResults.clear()
                    }
                    appendTurn(seq, t)
                }
                "assistant" -> {
                    flushToolsAsUser()
                    val t = Turn("assistant")
                    t.content = contentText(m.get("content"))
                    val calls = m.get("tool_calls")?.takeIf { it.isJsonArray }?.asJsonArray
                    if (calls != null) {
                        var i = 0
                        for (cEl in calls) {
                            val c = cEl as? JsonObject ?: continue
                            val fn = c.get("function")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                            val name = fn.str("name")
                            if (name.isEmpty()) continue
                            val id = c.str("id").ifEmpty { "call_${i + 1}" }
                            t.toolUses.add(
                                JsonObject().apply {
                                    addProperty("toolUseId", id)
                                    addProperty("name", name)
                                    add("input", parseArgumentsObject(fn.get("arguments")))
                                },
                            )
                            i += 1
                        }
                    }
                    appendTurn(seq, t)
                }
                "tool" -> {
                    val id = m.str("tool_call_id")
                    if (id.isEmpty()) continue
                    pendingToolResults.add(
                        JsonObject().apply {
                            addProperty("toolUseId", id)
                            add(
                                "content",
                                JsonArray().apply {
                                    add(JsonObject().apply { addProperty("text", contentText(m.get("content"))) })
                                },
                            )
                            addProperty("status", "success")
                        },
                    )
                }
            }
        }
        flushToolsAsUser()

        if (seq.isEmpty()) throw IllegalArgumentException("消息内容为空")
        // 末尾必须是 user：以 assistant 结尾时（预填 / 续写）补一条续写指令
        if (seq.last().role != "user") {
            appendTurn(seq, Turn("user").apply { content = "Please continue." })
        }
        // history 以 user 开头（孤立的前置 assistant 丢弃）
        while (seq.size > 1 && seq.first().role != "user") seq.removeAt(0)

        val current = seq.removeAt(seq.size - 1)
        val history = ArrayList<JsonObject>()
        if (systemParts.isNotEmpty()) {
            history.add(historyUser(systemParts.joinToString("\n"), modelKey, emptyList()))
            history.add(JsonObject().apply { add("assistantResponseMessage", JsonObject().apply { addProperty("content", "OK") }) })
        }
        for (t in seq) {
            if (t.role == "user") {
                history.add(historyUser(t.content, modelKey, t.toolResults))
            } else {
                val a = JsonObject().apply { addProperty("content", t.content) }
                if (t.toolUses.isNotEmpty()) a.add("toolUses", JsonArray().apply { t.toolUses.forEach { add(it) } })
                history.add(JsonObject().apply { add("assistantResponseMessage", a) })
            }
        }

        val tools = convertTools(body)
        val currentUser = JsonObject().apply {
            addProperty("content", current.content)
            addProperty("modelId", modelKey)
            addProperty("origin", "AI_EDITOR")
            val ctx = JsonObject()
            if (current.toolResults.isNotEmpty()) {
                ctx.add("toolResults", JsonArray().apply { current.toolResults.forEach { add(it) } })
            }
            if (tools != null) ctx.add("tools", tools)
            if (ctx.size() > 0) add("userInputMessageContext", ctx)
        }
        val state = JsonObject().apply {
            addProperty("agentContinuationId", UUID.randomUUID().toString())
            addProperty("agentTaskType", "vibe")
            addProperty("chatTriggerType", "MANUAL")
            addProperty("conversationId", UUID.randomUUID().toString())
            add("currentMessage", JsonObject().apply { add("userInputMessage", currentUser) })
            if (history.isNotEmpty()) add("history", JsonArray().apply { history.forEach { add(it) } })
        }
        val root = JsonObject().apply {
            add("conversationState", state)
            if (cred.profileArn.isNotEmpty()) addProperty("profileArn", cred.profileArn)
        }
        // 推理等级（OpenAI `reasoning_effort`）→ Kiro `additionalModelRequestFields.<path>.effort`。
        // 只有模型目录 schema 声明了 effort 枚举才发：实测当前免费目录（claude-sonnet-4.5 / deepseek-3.2 等）
        // 对该字段一律 400「additionalModelRequestFields is not supported for this model」，无 schema 时静默忽略。
        val effortRaw = body.get("reasoning_effort")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.trim().orEmpty()
        if (effortRaw.isNotEmpty()) {
            val spec = (catalogCache ?: FALLBACK_MODELS).firstOrNull {
                it.id == modelKey && it.effortPath.isNotEmpty() && it.effortLevels.isNotEmpty()
            }
            val level = spec?.effortLevels?.firstOrNull { it.equals(effortRaw, ignoreCase = true) }
            if (spec != null && level != null) {
                root.add(
                    "additionalModelRequestFields",
                    JsonObject().apply {
                        add(spec.effortPath, JsonObject().apply { addProperty("effort", level) })
                    },
                )
            }
        }
        return root
    }

    private class Turn(val role: String) {
        var content: String = ""
        val toolResults = ArrayList<JsonObject>()
        val toolUses = ArrayList<JsonObject>()
    }

    private fun appendTurn(seq: MutableList<Turn>, turn: Turn) {
        val last = seq.lastOrNull()
        if (last != null && last.role == turn.role) {
            if (turn.content.isNotEmpty()) {
                last.content = if (last.content.isEmpty()) turn.content else last.content + "\n" + turn.content
            }
            last.toolResults += turn.toolResults
            last.toolUses += turn.toolUses
        } else {
            seq.add(turn)
        }
    }

    private fun historyUser(content: String, modelKey: String, toolResults: List<JsonObject>): JsonObject {
        val u = JsonObject().apply {
            addProperty("content", content)
            addProperty("modelId", modelKey)
            addProperty("origin", "AI_EDITOR")
        }
        if (toolResults.isNotEmpty()) {
            u.add(
                "userInputMessageContext",
                JsonObject().apply { add("toolResults", JsonArray().apply { toolResults.forEach { add(it) } }) },
            )
        }
        return JsonObject().apply { add("userInputMessage", u) }
    }

    /** OpenAI `tools[{type:function,function:{name,description,parameters}}]` → Kiro `tools[{toolSpecification}]`。 */
    internal fun convertTools(body: JsonObject): JsonArray? {
        val tools = body.get("tools")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        val out = JsonArray()
        for (el in tools) {
            val o = el as? JsonObject ?: continue
            val fn = o.get("function")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val name = fn.str("name").trim()
            if (name.isEmpty()) continue
            val desc = fn.str("description").let { if (it.length > 10_000) it.take(10_000) else it }
            val params = fn.get("parameters")?.takeIf { it.isJsonObject }?.asJsonObject
                ?: JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject())
                }
            val spec = JsonObject().apply {
                addProperty("name", name)
                if (desc.isNotEmpty()) addProperty("description", desc)
                add("inputSchema", JsonObject().apply { add("json", params) })
            }
            out.add(JsonObject().apply { add("toolSpecification", spec) })
        }
        return if (out.size() > 0) out else null
    }

    /** OpenAI 消息 content：字符串或 `[{type:"text",text:"…"}]` 数组 → 纯文本。 */
    internal fun contentText(el: JsonElement?): String {
        if (el == null || el.isJsonNull) return ""
        if (el.isJsonPrimitive) return if (el.asJsonPrimitive.isString) el.asString else ""
        if (el is JsonArray) {
            val sb = StringBuilder()
            for (item in el) {
                val o = item as? JsonObject ?: continue
                if (o.str("type") == "text") sb.append(o.str("text"))
            }
            return sb.toString()
        }
        return ""
    }

    private fun parseArgumentsObject(el: JsonElement?): JsonObject {
        if (el == null || el.isJsonNull) return JsonObject()
        if (el.isJsonObject) return el.asJsonObject
        if (el.isJsonPrimitive && el.asJsonPrimitive.isString) {
            val s = el.asString.trim()
            if (s.startsWith("{")) {
                runCatching { JsonParser.parseString(s).asJsonObject }.getOrNull()?.let { return it }
            }
        }
        return JsonObject()
    }

    // ------------------------------------------------------------------ 额度

    override fun creditInfo(account: ProviderAccount): CreditInfo? {
        var cred = KiroCredential.parse(account.secret) ?: return null
        if (cred.accessToken.isEmpty()) return null
        // 额度刷新不走引擎的 freshAccount：token 已过期 / 临期时先就地续一次（不落盘，refreshToken 不轮换）
        if (cred.refreshToken.isNotEmpty() && (cred.expiresAt <= 0L || cred.expiresAt - nowMillis() <= 60_000L)) {
            refreshAccount(account, 60)?.let { updated -> KiroCredential.parse(updated.secret)?.let { cred = it } }
        }
        val url = "$usageUrl?${usageQuery(cred)}"
        val (status, text) = try {
            httpGet(url, usageHeaders(cred))
        } catch (e: Exception) {
            return CreditInfo(0, known = false, detail = "Kiro 额度查询失败：${e.message}")
        }
        if (status !in 200..299) return CreditInfo(0, known = false, detail = "Kiro 额度查询失败（HTTP $status）")
        return parseUsageLimits(text)
    }

    /**
     * 额度包明细：付费套餐额度一条、ACTIVE 的免费试用额度一条（过期试用不列）。
     * 与 [creditInfo] 打同一个 usage 端点，只是换成「每个包 limit/used/remain」的视角。
     */
    override fun creditPacks(account: ProviderAccount): List<QuotaPack> {
        var cred = KiroCredential.parse(account.secret) ?: return emptyList()
        if (cred.accessToken.isEmpty()) return emptyList()
        if (cred.refreshToken.isNotEmpty() && (cred.expiresAt <= 0L || cred.expiresAt - nowMillis() <= 60_000L)) {
            refreshAccount(account, 60)?.let { updated -> KiroCredential.parse(updated.secret)?.let { cred = it } }
        }
        val url = "$usageUrl?${usageQuery(cred)}"
        val (status, text) = try {
            httpGet(url, usageHeaders(cred))
        } catch (e: Exception) {
            hooks.onLog("Kiro 拉取额度包失败：${e.message ?: "未知错误"}")
            return emptyList()
        }
        if (status !in 200..299) return emptyList()
        return parseUsagePacks(text)
    }

    internal fun parseUsageLimits(text: String): CreditInfo {
        val root = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: return CreditInfo(0, known = false, detail = "Kiro 额度响应格式异常")
        val list = root.get("usageBreakdownList")?.takeIf { it.isJsonArray }?.asJsonArray
        val credit = list?.mapNotNull { it as? JsonObject }?.firstOrNull { it.str("resourceType") == "CREDIT" }
            ?: return CreditInfo(0, known = false, detail = "未取到 Kiro 额度条目")
        var limit = credit.dbl("usageLimitWithPrecision") ?: credit.dbl("usageLimit") ?: 0.0
        var used = credit.dbl("currentUsageWithPrecision") ?: credit.dbl("currentUsage") ?: 0.0
        val ft = credit.get("freeTrialInfo")?.takeIf { it.isJsonObject }?.asJsonObject
        if (ft != null && ft.str("freeTrialStatus").equals("ACTIVE", ignoreCase = true)) {
            limit += ft.dbl("usageLimitWithPrecision") ?: ft.dbl("usageLimit") ?: 0.0
            used += ft.dbl("currentUsageWithPrecision") ?: ft.dbl("currentUsage") ?: 0.0
        }
        val remaining = (limit - used).coerceAtLeast(0.0)
        val plan = root.get("subscriptionInfo")?.takeIf { it.isJsonObject }?.asJsonObject?.str("subscriptionTitle").orEmpty()
        val detail = buildString {
            if (plan.isNotEmpty()) append(plan).append(" · ")
            append("剩余 ").append(fmtCredits(remaining)).append(" / ").append(fmtCredits(limit)).append(" credits")
        }
        return CreditInfo(balance = Math.round(remaining), known = true, detail = detail, unit = CreditUnit.CREDITS)
    }

    /**
     * 把 usage 响应拆成额度包列表。
     *
     * 付费包名取 `subscriptionInfo.subscriptionTitle`（如 KIRO FREE），免费试用包只在
     * `freeTrialStatus=ACTIVE` 时列出（与 [parseUsageLimits] 的计入规则一致）；
     * 上游没给包级过期时间，expireAt 记 0（未知）。
     */
    internal fun parseUsagePacks(text: String): List<QuotaPack> {
        val root = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return emptyList()
        val list = root.get("usageBreakdownList")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        val credit = list.mapNotNull { it as? JsonObject }.firstOrNull { it.str("resourceType") == "CREDIT" }
            ?: return emptyList()
        val plan = root.get("subscriptionInfo")?.takeIf { it.isJsonObject }?.asJsonObject?.str("subscriptionTitle").orEmpty()
        val packs = ArrayList<QuotaPack>()
        fun addPack(name: String, group: String, src: JsonObject) {
            val limit = src.dbl("usageLimitWithPrecision") ?: src.dbl("usageLimit") ?: 0.0
            val used = src.dbl("currentUsageWithPrecision") ?: src.dbl("currentUsage") ?: 0.0
            if (limit <= 0.0 && used <= 0.0) return
            packs.add(
                QuotaPack(
                    name = name,
                    group = group,
                    limit = Math.round(limit),
                    used = Math.round(used),
                    remain = Math.round((limit - used).coerceAtLeast(0.0)),
                ),
            )
        }
        addPack(plan.ifEmpty { "套餐额度" }, "套餐", credit)
        val ft = credit.get("freeTrialInfo")?.takeIf { it.isJsonObject }?.asJsonObject
        if (ft != null && ft.str("freeTrialStatus").equals("ACTIVE", ignoreCase = true)) {
            addPack("免费试用", "试用", ft)
        }
        return packs
    }

    /** getUsageLimits 的查询串：新版客户端 UA 下必须带 `profileArn`，否则 400「Invalid profileArn.」。 */
    private fun usageQuery(cred: KiroCredential): String {
        val q = StringBuilder("isEmailRequired=true&origin=AI_EDITOR&resourceType=AGENTIC_REQUEST")
        if (cred.profileArn.isNotEmpty()) q.append("&profileArn=").append(enc(cred.profileArn))
        return q.toString()
    }

    private fun fetchUsageInfo(cred: KiroCredential): Pair<String, String>? {
        return try {
            val url = "$usageUrl?${usageQuery(cred)}"
            val (status, text) = httpGet(url, usageHeaders(cred))
            if (status !in 200..299) return null
            val root = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return null
            val info = root.get("userInfo")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            info.str("email") to info.str("userId")
        } catch (_: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------ HTTP 与请求头

    private fun runtimeHeaders(cred: KiroCredential): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        h["Authorization"] = "Bearer ${cred.accessToken}"
        h["Content-Type"] = "application/json"
        h["Accept"] = "application/vnd.amazon.eventstream"
        h["User-Agent"] = RUNTIME_UA
        h["x-amz-user-agent"] = RUNTIME_X_UA
        h["amz-sdk-invocation-id"] = UUID.randomUUID().toString()
        h["amz-sdk-request"] = "attempt=1; max=1"
        h["x-amzn-kiro-agent-mode"] = "vibe"
        if (cred.profileArn.isNotEmpty()) h["x-amzn-kiro-profile-arn"] = cred.profileArn
        return h
    }

    private fun managementHeaders(cred: KiroCredential): Map<String, String> = mapOf(
        "Authorization" to "Bearer ${cred.accessToken}",
        "Accept" to "application/json",
        "User-Agent" to MANAGEMENT_UA,
        "amz-sdk-invocation-id" to UUID.randomUUID().toString(),
        "amz-sdk-request" to "attempt=1; max=1",
    )

    private fun usageHeaders(cred: KiroCredential): Map<String, String> = mapOf(
        "Authorization" to "Bearer ${cred.accessToken}",
        "Accept" to "*/*",
        "x-amz-user-agent" to USAGE_X_UA,
        "User-Agent" to USAGE_UA,
        "amz-sdk-invocation-id" to UUID.randomUUID().toString(),
        "amz-sdk-request" to "attempt=1; max=1",
    )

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

    private fun httpGet(url: String, headers: Map<String, String>): Pair<Int, String> {
        val conn = openConnection(url, "GET", headers, readTimeoutMs = 20_000)
        try {
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val text = runCatching { HttpSupport.readLimited(stream) }.getOrDefault("")
            return status to text
        } finally {
            conn.disconnect()
        }
    }

    private fun httpPost(url: String, body: String, headers: Map<String, String>): Pair<Int, String> {
        val all = LinkedHashMap<String, String>()
        all["Content-Type"] = "application/json"
        all["Accept"] = "application/json"
        all.putAll(headers)
        val conn = openConnection(url, "POST", all, readTimeoutMs = 20_000)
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

    // ------------------------------------------------------------------ 工具

    private fun queryParamDecoded(url: String, name: String): String? {
        val raw = queryParam(url, name) ?: return null
        return runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
    }

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")

    private fun b64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun sha256Hex(bytes: ByteArray): String = sha256(bytes).joinToString("") { "%02x".format(it) }

    private fun fmtCredits(v: Double): String {
        val r = Math.round(v * 10.0) / 10.0
        return if (Math.abs(r - Math.round(r)) < 1e-9) Math.round(r).toString() else String.format("%.1f", r)
    }

    private fun profileIdOf(profileArn: String): String =
        if (profileArn.contains(":profile/")) profileArn.substringAfterLast(":profile/").substringBefore('/') else ""

    private fun JsonObject.str(key: String): String =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString.orEmpty()

    private fun JsonObject.lng(key: String): Long? =
        runCatching { get(key)?.takeIf { it.isJsonPrimitive }?.asLong }.getOrNull()

    private fun JsonObject.dbl(key: String): Double? =
        runCatching { get(key)?.takeIf { it.isJsonPrimitive }?.asDouble }.getOrNull()

    // ------------------------------------------------------------------ 常量与兜底模型

    internal data class KiroModel(
        val id: String,
        val name: String,
        val maxInputTokens: Long,
        /** 推理等级在 additionalModelRequestFields 里的路径（`reasoning` / `output_config`）；空 = 不支持。 */
        val effortPath: String = "",
        val effortLevels: List<String> = emptyList(),
        val defaultEffort: String = "",
        val rate: String = "",
    ) {
        fun toProviderModel(): ProviderModel = ProviderModel(
            id = id,
            name = name,
            contextWindow = maxInputTokens,
            extra = buildMap {
                if (effortLevels.isNotEmpty()) {
                    put("reasoning", "1")
                    put("efforts", effortLevels.joinToString(","))
                    if (defaultEffort.isNotEmpty()) put("default_effort", defaultEffort)
                }
                if (rate.isNotEmpty()) put("rate", rate)
            },
        )
    }

    private companion object {
        const val CALLBACK_PORT = 3128
        const val CALLBACK_PATH = "/oauth/callback"
        const val DEFAULT_PORTAL_BASE = "https://app.kiro.dev"
        const val DEFAULT_AUTH_BASE = "https://prod.us-east-1.auth.desktop.kiro.dev"
        const val DEFAULT_RUNTIME_URL = "https://q.us-east-1.amazonaws.com/generateAssistantResponse"
        const val DEFAULT_MANAGEMENT_BASE = "https://management.us-east-1.kiro.dev"
        const val DEFAULT_USAGE_URL = "https://codewhisperer.us-east-1.amazonaws.com/getUsageLimits"
        const val CONNECT_TIMEOUT_MS = 15_000
        const val RUNTIME_READ_TIMEOUT_MS = 180_000

        const val KIRO_IDE_VERSION = "1.7.25"
        const val KIRO_IDE_COMMIT = "f7c00bf010162ed148f1914400dad76249d4199a"
        const val KIRO_CLIENT = "KiroIDE-$KIRO_IDE_VERSION-$KIRO_IDE_COMMIT"
        const val RUNTIME_UA =
            "aws-sdk-js/3.900.0 ua/2.1 os/windows#10.0.26100 lang/js md/nodejs#20.18.0 api/kiro-runtime#2026-01-13 m/E $KIRO_CLIENT"
        const val RUNTIME_X_UA = "aws-sdk-js/3.900.0 $KIRO_CLIENT"
        const val MANAGEMENT_UA =
            "aws-sdk-js/3.900.0 ua/2.1 os/windows#10.0.26100 lang/js md/nodejs#20.18.0 api/kiro-controlplane#2024-10-25 m/E $KIRO_CLIENT"
        const val USAGE_UA =
            "aws-sdk-js/1.0.0 ua/2.1 os/windows#10.0.26100 lang/js md/nodejs#20.18.0 api/codewhispererruntime#1.0.0 m/E KiroIDE-$KIRO_IDE_VERSION"
        const val USAGE_X_UA = "aws-sdk-js/1.0.0 KiroIDE-$KIRO_IDE_VERSION"

        /**
         * 兜底模型目录（2026-12-15 经海外出口实测；拉不到在线目录时使用）。
         *
         * 注意：在线目录按出口 IP 过滤——中国大陆直连只有 5 个开源模型（deepseek/minimax/glm/qwen），
         * 走海外出口才返回完整 8 个（多出 auto、claude-sonnet-4.5、claude-haiku-4.5）。
         * 网关默认跟随 Windows 系统代理（[dev.aigw.core.gateway.SystemProxy]），开着代理时在线目录即完整。
         */
        val FALLBACK_MODELS = listOf(
            KiroModel("auto", "Auto", 1_000_000),
            KiroModel("claude-sonnet-4.5", "Claude Sonnet 4.5", 200_000),
            KiroModel("claude-haiku-4.5", "Claude Haiku 4.5", 200_000),
            KiroModel("deepseek-3.2", "Deepseek v3.2", 164_000),
            KiroModel("minimax-m2.5", "MiniMax M2.5", 196_000),
            KiroModel("minimax-m2.1", "MiniMax M2.1", 196_000),
            KiroModel("glm-5", "GLM 5", 200_000),
            KiroModel("qwen3-coder-next", "Qwen3 Coder Next", 256_000),
        )
    }
}

/** Kiro 凭证（对应 `~/.aws/sso/cache/kiro-auth-token.json` 与 OAuth 响应）。 */
internal data class KiroCredential(
    val accessToken: String,
    val refreshToken: String = "",
    val profileArn: String = "",
    /** epoch 毫秒；0 表示未知（下次使用前会先刷新）。 */
    val expiresAt: Long = 0L,
    val authMethod: String = "social",
    val provider: String = "",
    val email: String = "",
) {
    fun toSecret(): String = JsonObject().apply {
        addProperty("access_token", accessToken)
        addProperty("refresh_token", refreshToken)
        addProperty("profile_arn", profileArn)
        addProperty("expires_at", expiresAt)
        addProperty("auth_method", authMethod)
        addProperty("provider", provider)
        if (email.isNotEmpty()) addProperty("email", email)
    }.toString()

    companion object {
        fun parse(raw: String): KiroCredential? {
            val obj = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull() ?: return null
            val access = pick(obj, "access_token", "accessToken")
            if (access.isEmpty()) return null
            return KiroCredential(
                accessToken = access,
                refreshToken = pick(obj, "refresh_token", "refreshToken"),
                profileArn = pick(obj, "profile_arn", "profileArn"),
                expiresAt = readEpochMs(obj.get("expires_at") ?: obj.get("expiresAt")),
                authMethod = pick(obj, "auth_method", "authMethod").ifEmpty { "social" },
                provider = pick(obj, "provider"),
                email = pick(obj, "email"),
            )
        }

        /** 解析用户粘贴的 `kiro-auth-token.json`（camelCase + `expiresAt` 为 ISO 字符串或毫秒）。 */
        fun fromTokenJson(obj: JsonObject, nowMs: Long): KiroCredential? {
            val access = pick(obj, "accessToken", "access_token")
            if (access.isEmpty()) return null
            var expiresAt = readEpochMs(obj.get("expiresAt") ?: obj.get("expires_at"))
            if (expiresAt == 0L) {
                val expiresIn = runCatching { obj.get("expiresIn")?.takeIf { it.isJsonPrimitive }?.asLong }.getOrNull() ?: 0L
                if (expiresIn > 0) expiresAt = nowMs + expiresIn * 1000L
            }
            return KiroCredential(
                accessToken = access,
                refreshToken = pick(obj, "refreshToken", "refresh_token"),
                profileArn = pick(obj, "profileArn", "profile_arn"),
                expiresAt = expiresAt,
                authMethod = pick(obj, "authMethod", "auth_method").ifEmpty { "social" },
                provider = pick(obj, "provider"),
                email = pick(obj, "email"),
            )
        }

        private fun pick(obj: JsonObject, vararg keys: String): String {
            for (k in keys) {
                val v = obj.get(k) ?: continue
                if (v.isJsonPrimitive && v.asJsonPrimitive.isString) return v.asString
            }
            return ""
        }

        private fun readEpochMs(el: JsonElement?): Long {
            if (el == null || !el.isJsonPrimitive) return 0L
            val p = el.asJsonPrimitive
            if (p.isNumber) {
                val n = runCatching { p.asLong }.getOrNull() ?: return 0L
                return if (n in 1..100_000_000_000L) n * 1000L else n
            }
            if (p.isString) {
                val s = p.asString.trim()
                if (s.isEmpty()) return 0L
                s.toLongOrNull()?.let { n -> return if (n in 1..100_000_000_000L) n * 1000L else n }
                return runCatching { Instant.parse(s).toEpochMilli() }.getOrDefault(0L)
            }
            return 0L
        }
    }
}
