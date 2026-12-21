package dev.aigw.core.provider.qoder

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import dev.aigw.core.provider.ACTION_CHECKIN
import dev.aigw.core.provider.AggregatedChatCall
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.CreditInfo
import dev.aigw.core.provider.CreditUnit
import dev.aigw.core.provider.DeviceAuthPoll
import dev.aigw.core.provider.DeviceAuthTicket
import dev.aigw.core.provider.DeviceCodeSupport
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.FailedChatCall
import dev.aigw.core.provider.OpenAiSseAggregator
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderActionResult
import dev.aigw.core.provider.ProviderCapability
import dev.aigw.core.provider.ProviderHooks
import dev.aigw.core.provider.ProviderModel
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.QuotaPack
import dev.aigw.core.provider.StreamFailureChatCall
import dev.aigw.core.provider.StreamingChatCall
import dev.aigw.core.provider.UpstreamError
import dev.aigw.core.util.HttpSupport
import dev.aigw.core.util.bodySnippet
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * Qoder（国际版 `qoder` / 中国版 `qodercn`）反代供应商。
 *
 * 协议取自 dsh-our-free-model 的 `qoder-*.ts`（MIT，实测于 2026-09）：
 * - 登录：浏览器设备码（PKCE S256 + 轮询 `openApiBase/api/v1/deviceToken/poll`）；
 * - 续期：`openApiBase/api/v1/deviceToken/refresh`（`{refresh_token, machine_id}`）；
 * - 对话：**加密端点** `encryptedInferBase/algo/api/v2/service/pro/sse/agent_chat_generation`，
 *   请求体与 `Bearer COSY.<载荷>.<签名>` 头由客户端内嵌 WASM（[QoderWasm]）生成；
 *   响应是带 `body` 信封的 SSE（[QoderEnvelopeInputStream] 剥成标准 OpenAI SSE）；
 * - 模型：目录 key（`qfmodel` / `dmodel` / …）；目录用实测快照表（[QoderProduct.models]）；
 * - 额度：`GET {openApiBase}/sash/api/v2/me/usage`（1.5.1）；
 * - 每日积分领取（签到）：`/sash/api/v1/me/campaigns` 列表 + `…/{id}/claim`（1.6.0，设备身份头见 [QoderMachine]）。
 *
 * 未做：实时目录 RPC、排队等待重试（10605 归类为 SOFT_RATE，由网关退避/换号）。
 */
class QoderProvider(
    private val product: QoderProduct,
    private val hooks: ProviderHooks = ProviderHooks(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Provider, DeviceCodeSupport {

    override val id: String = product.id
    override val displayName: String = product.displayName
    override val authKind: AuthKind = AuthKind.DEVICE_CODE

    /**
     * 额度刷新（`GET {openApiBase}/sash/api/v2/me/usage`）与每日积分领取（签到，campaigns 接口）。
     */
    override val capabilities: Set<ProviderCapability> =
        setOf(ProviderCapability.CREDIT_REFRESH, ProviderCapability.CHECKIN)

    override fun hosts(): List<String> = product.hosts

    // ------------------------------------------------------------------ 额度（积分）

    override fun creditInfo(account: ProviderAccount): CreditInfo? {
        val cred = QoderCredential.parse(account.secret) ?: return null
        if (cred.accessToken.isEmpty()) return null
        val (status, text) = try {
            httpGet(product.openApiBase + "/sash/api/v2/me/usage", sashHeaders(cred))
        } catch (_: Exception) {
            return null
        }
        if (status !in 200..299) return null
        return parseUsageBalance(text)
    }

    /**
     * 额度包明细：从同一份 usage 响应拆出套餐额度 / 资源包 / 专用资源包。
     * 与 [creditInfo] 打同一个端点，只是换成「每个包 limit/used/remain」的视角。
     */
    override fun creditPacks(account: ProviderAccount): List<QuotaPack> {
        val cred = QoderCredential.parse(account.secret) ?: return emptyList()
        if (cred.accessToken.isEmpty()) return emptyList()
        val text = fetchUsageRaw(cred) ?: return emptyList()
        return parseUsagePacks(text)
    }

    /** `/sash/` 端点公共头：Bearer + `Cosy-ClientType: 10`（桌面端身份，活动接口必需）+ 机器身份对（有则带）。 */
    private fun sashHeaders(cred: QoderCredential): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        headers["Accept"] = "application/json"
        headers["Authorization"] = "Bearer ${cred.accessToken}"
        headers["Cosy-ClientType"] = CLIENT_TYPE_SASH
        headers["User-Agent"] = "Qoder"
        QoderMachine.identity()?.let {
            headers["Cosy-MachineToken"] = it.token
            headers["Cosy-MachineType"] = it.type
        }
        return headers
    }

    // ------------------------------------------------------------------ 每日积分领取（签到）

    /**
     * 领取 Qoder 每日积分（「签到」）。协议照 dsh-our-free-model `qoder-credits.ts`（MIT）：
     * - 列出活动 `GET {openApiBase}/sash/api/v1/me/campaigns`；
     * - 逐个领取 `actionType=CLAIM_BENEFIT` 且 `claimStatus=CLAIMABLE` 的活动：
     *   `POST …/me/campaigns/{campaignId}/claim`，**请求体为空串**；
     * - 幂等判据是响应体 `replayed:true`（不是 HTTP 状态码）；重复领取也回 200 但没有 benefit；
     * - 活动每日 10:00（UTC+8）刷新：刷新前看到的 `CLAIMED` 属于昨天，不能报「今天已领取」。
     */
    override fun performAction(account: ProviderAccount, action: String, payload: JsonObject): ProviderActionResult =
        when (action) {
            ACTION_CHECKIN -> claimDailyCheckin(account)
            else -> ProviderActionResult.unsupported(action)
        }

    private fun claimDailyCheckin(account: ProviderAccount): ProviderActionResult {
        val cred = QoderCredential.parse(account.secret) ?: return ProviderActionResult.failure("凭证无法解析")
        if (cred.accessToken.isEmpty()) return ProviderActionResult.failure("凭据缺少 access_token，请重新登录")
        val (status, text) = try {
            httpGet(product.openApiBase + "/sash/api/v1/me/campaigns", sashHeaders(cred))
        } catch (e: Exception) {
            return ProviderActionResult.failure("查询 Qoder 活动失败：${e.message}")
        }
        if (status !in 200..299) return ProviderActionResult.failure("查询 Qoder 活动失败（HTTP $status）")
        val campaigns = parseCampaigns(text)
            ?: return ProviderActionResult.failure("Qoder 活动响应格式异常：${text.take(120)}")

        val targets = campaigns.filter { it.actionType == "CLAIM_BENEFIT" && it.claimStatus == "CLAIMABLE" }
        if (targets.isEmpty()) {
            val claimedBefore = campaigns.any { it.actionType == "CLAIM_BENEFIT" && it.claimStatus == "CLAIMED" }
            if (claimedBefore) {
                return if (campaignRefreshedToday()) {
                    ProviderActionResult.success("今天已领取")
                } else {
                    ProviderActionResult.failure("今天的每日活动尚未刷新（每日 10:00 UTC+8 刷新），当前看到的是昨天那一轮，请稍后再来领取")
                }
            }
            // 区分「未开通每日领取」：活动里没有 CLAIM_BENEFIT 且用量响应里根本没有 addOnQuota 字段
            val usage = fetchUsageRaw(cred)
            if (usage != null && usageHasAddOnQuota(usage) == false) {
                return ProviderActionResult.failure(
                    "该账号尚未在 Qoder 侧开通每日领取（每日 100 Credits）。请先用 Qoder 官方客户端登录一次该账号，开通后再回来领取。",
                )
            }
            return ProviderActionResult.failure("当前没有可领取的 Qoder 活动")
        }

        var total = 0L
        var firstError: String? = null
        for (target in targets) {
            when (val outcome = claimCampaign(cred, target.id)) {
                is ClaimOutcome.Claimed -> total += outcome.credit
                is ClaimOutcome.Failed -> if (firstError == null) firstError = outcome.message
                ClaimOutcome.AlreadyClaimed -> Unit
            }
        }
        return when {
            total > 0 -> ProviderActionResult.success("领取成功 +$total credits")
            firstError != null -> ProviderActionResult.failure(firstError)
            else -> ProviderActionResult.success("今天已领取")
        }
    }

    internal data class QoderCampaign(
        val id: String,
        val actionType: String,
        val claimStatus: String,
        val amount: Long,
    )

    private sealed interface ClaimOutcome {
        data class Claimed(val credit: Long) : ClaimOutcome
        data object AlreadyClaimed : ClaimOutcome
        data class Failed(val message: String) : ClaimOutcome
    }

    private fun claimCampaign(cred: QoderCredential, campaignId: String): ClaimOutcome {
        val url = product.openApiBase + "/sash/api/v1/me/campaigns/" + enc(campaignId) + "/claim"
        val headers = LinkedHashMap(sashHeaders(cred)).apply { put("Content-Type", "application/json") }
        val (status, text) = try {
            // 请求体必须是空串（抓包实测 content-length: 0）
            httpPost(url, "", headers)
        } catch (e: Exception) {
            return ClaimOutcome.Failed("领取失败：${e.message}")
        }
        if (status !in 200..299) return ClaimOutcome.Failed("领取失败（HTTP $status）：${text.take(120)}")
        val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: return ClaimOutcome.Failed("领取响应不是合法 JSON：${text.take(120)}")
        if (obj.get("replayed")?.takeIf { it.isJsonPrimitive }?.asBoolean == true) return ClaimOutcome.AlreadyClaimed
        val claimStatus = obj.get("status")?.takeIf { it.isJsonPrimitive }?.asString
        if (!claimStatus.isNullOrEmpty() && claimStatus != "CLAIMED") {
            return ClaimOutcome.Failed("领取未成功（status=$claimStatus）")
        }
        val amount = obj.get("benefit")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("amount")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
        return ClaimOutcome.Claimed(amount)
    }

    /** 解析 `/sash/api/v1/me/campaigns`：`{showCampaign, claimable, campaigns:[{campaignId, actionType, claimStatus, benefit:{amount}}]}`。 */
    internal fun parseCampaigns(text: String): List<QoderCampaign>? {
        val root = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return null
        val arr = root.get("campaigns")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        val out = ArrayList<QoderCampaign>()
        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            val id = obj.get("campaignId")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
            val actionType = obj.get("actionType")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val claimStatus = obj.get("claimStatus")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val amount = obj.get("benefit")?.takeIf { it.isJsonObject }?.asJsonObject
                ?.get("amount")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
            out.add(QoderCampaign(id, actionType, claimStatus, amount))
        }
        return out
    }

    /** 活动每日 10:00（UTC+8）刷新：用算术平移取 UTC+8 的小时，不依赖本机时区。 */
    internal fun campaignRefreshedToday(nowMs: Long): Boolean =
        (((nowMs + 8 * 3600_000L) / 3600_000L) % 24L) >= 10L

    private fun campaignRefreshedToday(): Boolean = campaignRefreshedToday(nowMillis())

    private fun fetchUsageRaw(cred: QoderCredential): String? = try {
        val (status, text) = httpGet(product.openApiBase + "/sash/api/v2/me/usage", sashHeaders(cred))
        if (status in 200..299) text else null
    } catch (_: Exception) {
        null
    }

    /** 用量响应里是否存在 `qoderUsage.addOnQuota` 字段（存在=已开通每日领取，哪怕 remaining 为 0）。 */
    internal fun usageHasAddOnQuota(text: String): Boolean? {
        val root = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return null
        val usage = root.get("qoderUsage")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val addOn = usage.get("addOnQuota") ?: return false
        return !addOn.isJsonNull
    }

    // ------------------------------------------------------------------ 登录（设备码 PKCE）

    override fun startDeviceAuth(region: String): DeviceAuthTicket {
        val session = QoderDeviceSession.create()
        val url = product.authBase + "/device/selectAccounts" +
            "?challenge=" + enc(QoderPkce.challenge(session.verifier)) +
            "&challenge_method=S256" +
            "&nonce=" + enc(session.nonce) +
            "&machine_id=" + enc(session.machineId) +
            "&client_id=" + enc(product.clientId)
        return DeviceAuthTicket(loginUrl = url, state = session.encode())
    }

    override fun pollDeviceAuth(state: String, region: String): DeviceAuthPoll {
        val session = QoderDeviceSession.decode(state)
            ?: return DeviceAuthPoll.Failed("登录会话已失效，请重新发起登录")
        val url = product.openApiBase + "/api/v1/deviceToken/poll" +
            "?nonce=" + enc(session.nonce) + "&verifier=" + enc(session.verifier) + "&challenge_method=S256"
        val (status, text) = try {
            httpGet(url, mapOf("Accept" to "application/json"))
        } catch (_: Exception) {
            // 轮询期间偶发网络抖动按「继续等」处理，别让用户刚在浏览器里授权完就看到失败
            return DeviceAuthPoll.Pending
        }
        if (status == 404) return DeviceAuthPoll.Pending
        if (status !in 200..299) return DeviceAuthPoll.Failed("Qoder 登录服务返回 HTTP $status：${text.take(120)}")
        val json = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return DeviceAuthPoll.Pending
        val payload = parseQoderTokenPayload(json) ?: return DeviceAuthPoll.Pending
        if (payload.accessToken.isEmpty()) return DeviceAuthPoll.Pending
        val cred = QoderCredential(
            accessToken = payload.accessToken,
            refreshToken = payload.refreshToken.orEmpty(),
            expireTime = payload.expiresAt ?: 0L,
            refreshTokenExpireTime = payload.refreshTokenExpiresAt ?: 0L,
            machineId = session.machineId,
            uid = payload.uid.orEmpty(),
            nickname = payload.userName.orEmpty(),
        )
        val uid = cred.uid.ifEmpty { "qoder-" + sha256Hex(cred.accessToken).take(16) }
        val account = ProviderAccount(product.id, uid, cred.nickname.ifEmpty { product.displayName }, cred.toSecret())
        return DeviceAuthPoll.Success(account)
    }

    override fun refreshAccount(account: ProviderAccount, skewSeconds: Long): ProviderAccount? {
        val cred = QoderCredential.parse(account.secret) ?: return null
        if (cred.refreshToken.isEmpty()) return null
        // 未临期不续期（expireTime 未知时保守交给服务端 401 判定）
        if (cred.expireTime > 0 && cred.expireTime - nowMillis() > skewSeconds * 1000L) return null
        val body = JsonObject().apply {
            addProperty("refresh_token", cred.refreshToken)
            addProperty("machine_id", cred.machineId)
        }.toString()
        val (status, text) = try {
            httpPost(product.openApiBase + "/api/v1/deviceToken/refresh", body, jsonHeaders())
        } catch (e: Exception) {
            hooks.onLog("[${product.id}] 续期请求失败：${e.message}")
            return null
        }
        if (status !in 200..299) {
            hooks.onLog("[${product.id}] 续期失败 HTTP $status：${text.take(160)}")
            return null
        }
        val payload = parseQoderTokenPayload(runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull())
            ?: return null
        if (payload.accessToken.isEmpty()) return null
        val next = cred.copy(
            accessToken = payload.accessToken,
            refreshToken = payload.refreshToken ?: cred.refreshToken,
            expireTime = payload.expiresAt ?: cred.expireTime,
            refreshTokenExpireTime = payload.refreshTokenExpiresAt ?: cred.refreshTokenExpireTime,
            uid = cred.uid.ifEmpty { payload.uid.orEmpty() },
            nickname = cred.nickname.ifEmpty { payload.userName.orEmpty() },
        )
        hooks.onLog("[${product.id}] 凭证已续期")
        return account.copy(secret = next.toSecret(), nickname = next.nickname.ifEmpty { account.nickname })
    }

    // ------------------------------------------------------------------ 模型

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        if (account == null) return ProviderModelCatalogView(emptyList(), false, "")
        return ProviderModelCatalogView(product.models.map { m -> m.toProviderModel() }, false, "")
    }

    override fun resolveModel(requested: String): String {
        val name = requested.trim()
        if (name.isEmpty()) return product.models.firstOrNull()?.key.orEmpty()
        product.models.firstOrNull { it.key == name }?.let { return it.key }
        product.models.firstOrNull { it.name.equals(name, ignoreCase = true) }?.let { return it.key }
        return name
    }

    // ------------------------------------------------------------------ 对话

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        val cred = QoderCredential.parse(account.secret) ?: return FailedChatCall(401, "Qoder 凭证无法解析")
        if (cred.accessToken.isEmpty()) return FailedChatCall(401, "Qoder 凭据缺少 access_token，请重新登录")
        if (cred.uid.isEmpty()) return FailedChatCall(401, "Qoder 凭据缺少 uid，请重新登录该账号")
        val bodyObj = runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull()
            ?: return FailedChatCall(400, "请求体不是合法 JSON")
        val requested = bodyObj.get("model")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val modelKey = resolveModel(requested)
        val model = product.models.firstOrNull { it.key == modelKey }
        val streaming = bodyObj.get("stream")?.takeIf { it.isJsonPrimitive }?.asBoolean == true

        val payload = buildInferPayload(bodyObj, modelKey, model)
        val encrypted = try {
            QoderWasm.prepareInfer(
                host = product.encryptedInferBase,
                payloadJson = payload,
                modelKey = modelKey,
                source = "system",
                uid = cred.uid,
                securityOauthToken = cred.accessToken,
                machineId = cred.machineId.ifEmpty { "00000000-0000-0000-0000-000000000000" },
                metadataJson = product.clientMetadataJson,
            )
        } catch (e: Exception) {
            return FailedChatCall(0, "Qoder 请求加密失败：${e.message ?: e.javaClass.simpleName}")
        }

        val conn = try {
            openConnection(encrypted.url, "POST", encrypted.headers, readTimeoutMs = STREAM_READ_TIMEOUT_MS)
        } catch (e: Exception) {
            return FailedChatCall(0, "连接 Qoder 上游失败：${e.message}")
        }
        try {
            conn.doOutput = true
            conn.outputStream.use { it.write(encrypted.body.toByteArray(Charsets.UTF_8)) }
        } catch (e: Exception) {
            conn.disconnect()
            return FailedChatCall(0, "发送 Qoder 请求失败：${e.message}")
        }
        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            conn.disconnect()
            return FailedChatCall(0, "Qoder 上游无响应：${e.message}")
        }
        if (status !in 200..299) {
            val errorBody = runCatching { HttpSupport.readLimited(conn.errorStream) }.getOrDefault("")
            conn.disconnect()
            return FailedChatCall(status, errorBody)
        }
        val contentType = conn.contentType.orEmpty()
        val rawStream = conn.inputStream
        if (contentType.contains("event-stream", ignoreCase = true)) {
            val unwrapped = QoderEnvelopeInputStream(rawStream)
            if (streaming) {
                return StreamingChatCall(status, unwrapped) { conn.disconnect() }
            }
            val aggregated = try {
                OpenAiSseAggregator.aggregate(unwrapped, modelKey)
            } finally {
                runCatching { unwrapped.close() }
                conn.disconnect()
            }
            if (aggregated.isBlank()) {
                return StreamFailureChatCall(200, UpstreamError(ErrorKind.SERVER, "Qoder 上游返回空响应"))
            }
            return AggregatedChatCall(status, aggregated)
        }
        // 非 SSE：读完按 JSON 判定（200 + 业务错误码不能当正常回复）
        val text = runCatching { HttpSupport.readLimited(rawStream) }.getOrDefault("")
        conn.disconnect()
        val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
        if (obj != null && looksLikeErrorFrame(obj)) {
            return StreamFailureChatCall(status, classify(status, text))
        }
        if (text.isBlank()) return StreamFailureChatCall(status, UpstreamError(ErrorKind.SERVER, "Qoder 上游返回空响应"))
        return AggregatedChatCall(status, text)
    }

    override fun classify(status: Int, body: String): UpstreamError {
        val code = businessCodeOf(body)
        val message = errorMessageOf(body).ifEmpty { "Qoder 上游 HTTP $status" + bodySnippet(body) }
        val lower = body.lowercase()
        val kind = when {
            code == "10605" || body.contains("10605") || lower.contains("isqueued") || lower.contains("model_queued") -> ErrorKind.SOFT_RATE
            code == "110" || code == "112" || lower.contains("pricingurl") || lower.contains("quota") || body.contains("积分不足") -> ErrorKind.QUOTA
            code == "105" -> ErrorKind.SESSION_DEAD
            status == 401 -> ErrorKind.SESSION_DEAD
            status == 403 -> ErrorKind.SESSION_DEAD
            status == 402 -> ErrorKind.QUOTA
            status == 404 -> ErrorKind.NOT_FOUND
            status == 429 -> ErrorKind.SOFT_RATE
            status in 500..599 -> ErrorKind.SERVER
            else -> ErrorKind.CLIENT
        }
        return UpstreamError(kind, message, code?.toLongOrNull() ?: 0L)
    }

    override fun importCredentials(raw: String): ProviderAccount? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{")) return null
        val cred = QoderCredential.parse(trimmed) ?: return null
        if (cred.accessToken.isEmpty()) return null
        val uid = cred.uid.ifEmpty { "qoder-" + sha256Hex(cred.accessToken).take(16) }
        val nickname = cred.nickname.ifEmpty { product.displayName }
        return ProviderAccount(product.id, uid, nickname, cred.copy(uid = uid, nickname = nickname).toSecret())
    }

    // ------------------------------------------------------------------ 请求体构造

    /**
     * 把 OpenAI 请求体转成加密端点的明文 payload（结构逐项复刻 `buildQoderInferPayload`）：
     * system / developer 消息 → `system[]`；其余 → `messages[]`（含图消息 content 保持多模态数组）；
     * 最后一条 user 文本 → `chat_context.text`；`tools` 原样放顶层；`business.type=agent` 必填
     * （缺了服务端会把请求路由到故障节点）。
     */
    internal fun buildInferPayload(body: JsonObject, modelKey: String, model: QoderModel?): String {
        val requestId = java.util.UUID.randomUUID().toString()
        val isReasoning = model?.isReasoning ?: false
        val messages = body.getAsJsonArray("messages") ?: JsonArray()

        val systemParts = ArrayList<String>()
        val history = JsonArray()
        var userText = ""
        for (el in messages) {
            if (el is JsonObject) {
                val role = el.str("role")
                if (role == "user") userText = contentText(el.get("content"))
            }
        }
        for (el in messages) {
            val m = el as? JsonObject ?: continue
            val role = m.str("role")
            if (role.isEmpty()) continue
            if (role == "system" || role == "developer") {
                val text = contentText(m.get("content"))
                if (text.isNotBlank()) systemParts.add(rewriteHarnessIdentity(text))
                continue
            }
            val parts = contentParts(m.get("content"))
            val content: JsonElement = parts ?: JsonPrimitive(contentText(m.get("content")))
            val toolCalls = m.get("tool_calls")?.takeIf { it.isJsonArray && it.asJsonArray.size() > 0 }
            val toolCallId = (m.get("tool_call_id") as? JsonPrimitive)?.takeIf { it.isString }?.asString
            val isEmpty = if (parts != null) parts.size() == 0 else content.asString.isEmpty()
            if (isEmpty && toolCalls == null && toolCallId == null) continue
            val out = JsonObject()
            out.addProperty("role", role)
            out.add("content", content)
            if (toolCalls != null) out.add("tool_calls", toolCalls)
            if (toolCallId != null) out.addProperty("tool_call_id", toolCallId)
            history.add(out)
        }
        val systemText = systemParts.joinToString("\n\n")

        val parameters = JsonObject()
        val maxTokens = (body.get("max_tokens") ?: body.get("max_completion_tokens"))
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt
        if (maxTokens != null && maxTokens > 0) parameters.addProperty("max_tokens", maxTokens)
        // 推理等级：官方客户端白名单 none/low/medium/high/xhigh/max（别名 disabled/off → none），
        // 白名单外的值客户端会静默丢弃——这里同样不发，避免上游 400。
        val effortRaw = (body.get("reasoning_effort") as? JsonPrimitive)?.takeIf { it.isString }?.asString?.trim().orEmpty()
        val effort = when (effortRaw.lowercase()) {
            "disabled", "off" -> "none"
            else -> effortRaw.lowercase()
        }
        if (effort in QODER_EFFORT_LEVELS) {
            parameters.addProperty("reasoning_effort", effort)
            parameters.addProperty("enable_thinking", effort != "none")
        }

        val root = JsonObject()
        root.addProperty("request_id", requestId)
        root.addProperty("request_set_id", requestId)
        root.addProperty("chat_record_id", requestId)
        root.addProperty("session_id", java.util.UUID.randomUUID().toString())
        root.addProperty("stream", true)
        root.addProperty("chat_task", "FREE_INPUT")
        root.add(
            "chat_context",
            JsonObject().apply {
                addProperty("text", userText)
                add("features", JsonArray())
                add(
                    "extra",
                    JsonObject().apply {
                        add("context", JsonArray())
                        add(
                            "modelConfig",
                            JsonObject().apply {
                                addProperty("key", modelKey)
                                addProperty("is_reasoning", isReasoning)
                            },
                        )
                        addProperty("originalContent", userText)
                    },
                )
                addProperty("chatPrompt", "")
                add("imageUrls", JsonNull.INSTANCE)
            },
        )
        root.addProperty("is_reply", true)
        root.addProperty("is_retry", false)
        root.addProperty("source", 1)
        root.addProperty("version", "3")
        root.addProperty("agent_id", "agent_common")
        root.addProperty("task_id", "common")
        root.addProperty("session_type", product.sessionType)
        root.addProperty("aliyun_user_type", "")
        root.add(
            "model_config",
            JsonObject().apply {
                addProperty("key", modelKey)
                addProperty("display_name", model?.name ?: modelKey)
                addProperty("model", "")
                addProperty("format", "openai")
                addProperty("is_vl", model?.supportsImage ?: true)
                addProperty("is_reasoning", isReasoning)
                addProperty("api_key", "")
                addProperty("url", "")
                addProperty("source", "system")
                addProperty("max_input_tokens", model?.contextWindow ?: 200_000L)
            },
        )
        root.add("custom_model", JsonNull.INSTANCE)
        root.add(
            "system",
            if (systemText.isEmpty()) {
                JsonArray()
            } else {
                JsonArray().apply {
                    add(
                        JsonObject().apply {
                            addProperty("type", "text")
                            addProperty("text", systemText)
                        },
                    )
                }
            },
        )
        root.add("messages", history)
        val tools = body.get("tools")?.takeIf { it.isJsonArray } ?: JsonArray()
        root.add("tools", tools)
        root.add("parameters", parameters)
        root.add(
            "business",
            JsonObject().apply { addProperty("type", "agent") },
        )
        return root.toString()
    }

    // ------------------------------------------------------------------ 工具

    private fun QoderModel.toProviderModel(): ProviderModel = ProviderModel(
        id = key,
        name = name,
        contextWindow = contextWindow,
        extra = buildMap {
            if (isReasoning) put("reasoning", "1")
            if (supportsImage) put("image", "1")
            if (efforts.isNotEmpty()) put("efforts", efforts.joinToString(","))
            if (defaultEffort.isNotEmpty()) put("default_effort", defaultEffort)
            if (supportsDisable) put("supports_disable", "1")
        },
    )


    private fun JsonObject.str(key: String): String {
        val v = get(key) ?: return ""
        return if (v.isJsonPrimitive && v.asJsonPrimitive.isString) v.asString else ""
    }

    /** 消息 content → 纯文本（字符串 / text 块拼接；其它退化为空串）。 */
    private fun contentText(content: JsonElement?): String {
        if (content == null || content.isJsonNull) return ""
        if (content.isJsonPrimitive) return if (content.asJsonPrimitive.isString) content.asString else ""
        if (content is JsonArray) {
            val sb = StringBuilder()
            for (item in content) {
                val o = item as? JsonObject ?: continue
                if (o.str("type") == "text") sb.append(o.get("text")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty())
            }
            return sb.toString()
        }
        return ""
    }

    /**
     * 含图消息的 content → 多模态 parts（只搬 text 与 image_url.url / detail）；
     * 无图返回 null，让调用方继续用字符串形态（上游对字符串兼容性最好）。
     */
    private fun contentParts(content: JsonElement?): JsonArray? {
        if (content !is JsonArray) return null
        val parts = JsonArray()
        var hasImage = false
        for (item in content) {
            val block = item as? JsonObject ?: continue
            when (block.str("type")) {
                "text" -> {
                    val text = block.get("text")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                    if (text.isNotEmpty()) {
                        parts.add(JsonObject().apply { addProperty("type", "text"); addProperty("text", text) })
                    }
                }
                "image_url" -> {
                    val img = block.get("image_url") as? JsonObject ?: continue
                    val url = img.str("url")
                    if (url.isEmpty()) continue
                    parts.add(
                        JsonObject().apply {
                            addProperty("type", "image_url")
                            add(
                                "image_url",
                                JsonObject().apply {
                                    addProperty("url", url)
                                    img.str("detail").takeIf { it.isNotEmpty() }?.let { addProperty("detail", it) }
                                },
                            )
                        },
                    )
                    hasImage = true
                }
            }
        }
        return if (hasImage) parts else null
    }

    /** 两处会被 Qoder 系统提示路径拒收的默认宿主身份句，按上游插件同款方式替换。 */
    private fun rewriteHarnessIdentity(text: String): String =
        text.replace(Regex("You are an AI agent,? powered by DeepSeek Harness\\."), "You are an AI assistant.")

    private fun looksLikeErrorFrame(obj: JsonObject): Boolean {
        val code = obj.get("code")?.takeIf { it.isJsonPrimitive }?.asString
        if (code != null && code != "0" && code != "200") return true
        return obj.has("error") || obj.has("errorCode") || obj.has("errorMessage")
    }

    private fun businessCodeOf(body: String): String? {
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return null
        val direct = obj.get("code")?.takeIf { it.isJsonPrimitive }?.asString
        if (!direct.isNullOrEmpty()) return direct
        val errCode = obj.get("errorCode")?.takeIf { it.isJsonPrimitive }?.asString
        if (!errCode.isNullOrEmpty()) return errCode
        val nested = (obj.get("error") as? JsonObject)?.get("code")?.takeIf { it.isJsonPrimitive }?.asString
        if (!nested.isNullOrEmpty()) return nested
        return null
    }

    private fun errorMessageOf(body: String): String {
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return ""
        for (key in listOf("message", "errorMessage", "error_description", "msg")) {
            val v = obj.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            if (!v.isNullOrEmpty()) return v
        }
        val err = obj.get("error")
        if (err != null && err.isJsonPrimitive) return err.asString
        if (err is JsonObject) {
            val m = err.get("message")?.takeIf { it.isJsonPrimitive }?.asString
            if (!m.isNullOrEmpty()) return m
        }
        if (err != null && !err.isJsonNull) return err.toString().take(300)
        return ""
    }

    private fun jsonHeaders(): Map<String, String> = mapOf(
        "Accept" to "application/json",
        "Content-Type" to "application/json",
        "User-Agent" to "qoder/1.0.0",
    )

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
        val conn = openConnection(url, "POST", headers, readTimeoutMs = 30_000)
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

    private fun openConnection(
        url: String,
        method: String,
        headers: Map<String, String>,
        readTimeoutMs: Int,
    ): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = readTimeoutMs
        conn.instanceFollowRedirects = false
        conn.useCaches = false
        for ((k, v) in headers) conn.setRequestProperty(k, v)
        return conn
    }

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 15_000
        const val STREAM_READ_TIMEOUT_MS = 180_000
        const val CLIENT_TYPE_SASH = "10"

        /** 官方客户端允许的思考档位白名单（none=关闭思考；不在表内的值客户端与网关都静默忽略）。 */
        val QODER_EFFORT_LEVELS = setOf("none", "low", "medium", "high", "xhigh", "max")
    }
}

/**
 * 解析 `/sash/api/v2/me/usage` 的积分余额。
 *
 * 响应（实测）：
 * ```
 * { "displayMode": "qoder",
 *   "qoderUsage": {
 *     "userQuota":  { "total": 0,   "used": 0, "remaining": 0,   "unit": "credits" },
 *     "addOnQuota": { "total": 100, "used": 0, "remaining": 100, "unit": "credits" },
 *     "dedicatedResourcePackages": [ { "name": "…", "remaining": … } ],
 *     "expiresAt": 253402214400000 } }
 * ```
 * 余额不只在 `userQuota` 里：资源包在 `addOnQuota`、专用资源包在 `dedicatedResourcePackages`，
 * 全部按 `remaining`（缺失时 total - used）求和并 clamp 到 0。
 * `displayMode=enterprise` 没有额度数字 → 返回 null（与「余额 0」区分）；一个包都解析不出也返回 null。
 */
internal fun parseUsageBalance(text: String): CreditInfo? {
    val root = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return null
    if (root.get("displayMode")?.takeIf { it.isJsonPrimitive }?.asString == "enterprise") return null
    val usage = root.get("qoderUsage") as? JsonObject ?: return null

    var total = 0.0
    val parts = ArrayList<String>()
    fun addQuota(name: String, quota: JsonElement?) {
        val obj = quota as? JsonObject ?: return
        fun num(key: String): Double? {
            val v = obj.get(key) ?: return null
            if (!v.isJsonPrimitive) return null
            val p = v.asJsonPrimitive
            return when {
                p.isNumber -> p.asDouble
                p.isString -> p.asString.trim().toDoubleOrNull()
                else -> null
            }
        }
        val remainingRaw = num("remaining")
        val totalV = num("total")
        val usedV = num("used")
        if (remainingRaw == null && totalV == null && usedV == null) return
        val remaining = (remainingRaw ?: ((totalV ?: 0.0) - (usedV ?: 0.0))).coerceAtLeast(0.0)
        total += remaining
        parts.add("$name ${formatCredits(remaining)}")
    }
    addQuota("套餐额度", usage.get("userQuota"))
    addQuota("资源包", usage.get("addOnQuota"))
    (usage.get("dedicatedResourcePackages") as? JsonArray)?.forEach { el ->
        val obj = el as? JsonObject ?: return@forEach
        val name = obj.get("name")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotEmpty() }
            ?: obj.get("id")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotEmpty() }
            ?: "专用资源包"
        addQuota(name, obj)
    }
    if (parts.isEmpty()) return null
    return CreditInfo(
        balance = Math.round(total),
        known = true,
        detail = parts.joinToString(" + ") + " credits",
        unit = CreditUnit.CREDITS,
    )
}

/**
 * 把 usage 响应拆成额度包列表（额度中心「用了哪个包」的数据源）。
 *
 * 字段口径与 [parseUsageBalance] 一致：total/used 缺失按 0，remaining 缺失按 total-used。
 * `qoderUsage.expiresAt` 是毫秒时间戳（实测 253402214400000 = 9999 年，表示不过期）：
 * 换算成秒，并把 2100 年之后的「永不过期」哨兵值记作 0（不过期），免得界面显示 9999 年。
 * 套餐额度过期时间取 `expiresAt`；资源包 / 专用包没有单包过期字段，记 0（未知）。
 */
internal fun parseUsagePacks(text: String): List<QuotaPack> {
    val root = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return emptyList()
    if (root.get("displayMode")?.takeIf { it.isJsonPrimitive }?.asString == "enterprise") return emptyList()
    val usage = root.get("qoderUsage") as? JsonObject ?: return emptyList()
    val expireAt = runCatching {
        val raw = usage.get("expiresAt")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
        val seconds = if (raw > 1_000_000_000_000L) raw / 1000 else raw
        if (seconds > 4_102_444_800L) 0L else seconds.coerceAtLeast(0L)
    }.getOrDefault(0L)

    val packs = ArrayList<QuotaPack>()
    fun num(obj: JsonObject, key: String): Double? {
        val v = obj.get(key) ?: return null
        if (!v.isJsonPrimitive) return null
        val p = v.asJsonPrimitive
        return when {
            p.isNumber -> p.asDouble
            p.isString -> p.asString.trim().toDoubleOrNull()
            else -> null
        }
    }
    fun addPack(name: String, group: String, quota: JsonElement?, withExpiry: Boolean = false) {
        val obj = quota as? JsonObject ?: return
        val totalV = num(obj, "total")
        val usedV = num(obj, "used")
        val remainingRaw = num(obj, "remaining")
        if (remainingRaw == null && totalV == null && usedV == null) return
        val limit = totalV ?: ((usedV ?: 0.0) + (remainingRaw ?: 0.0))
        val used = usedV ?: ((totalV ?: 0.0) - (remainingRaw ?: 0.0)).coerceAtLeast(0.0)
        val remain = (remainingRaw ?: ((totalV ?: 0.0) - (usedV ?: 0.0))).coerceAtLeast(0.0)
        packs.add(
            QuotaPack(
                name = name,
                group = group,
                limit = Math.round(limit),
                used = Math.round(used),
                remain = Math.round(remain),
                expireAt = if (withExpiry) expireAt else 0L,
            ),
        )
    }
    addPack("套餐额度", "套餐", usage.get("userQuota"), withExpiry = true)
    addPack("资源包", "资源包", usage.get("addOnQuota"))
    (usage.get("dedicatedResourcePackages") as? JsonArray)?.forEach { el ->
        val obj = el as? JsonObject ?: return@forEach
        val name = obj.get("name")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotEmpty() }
            ?: obj.get("id")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotEmpty() }
            ?: "专用资源包"
        addPack(name, "专用资源包", obj)
    }
    return packs
}

private fun formatCredits(v: Double): String =
    if (v == Math.floor(v)) Math.round(v).toString() else String.format("%.1f", v)
