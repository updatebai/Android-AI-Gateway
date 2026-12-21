package dev.aigw.core.provider.qoder

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID

/** Qoder 账号凭证（序列化进 `ProviderAccount.secret`）。 */
internal data class QoderCredential(
    val accessToken: String,
    val refreshToken: String = "",
    val expireTime: Long = 0L,
    val refreshTokenExpireTime: Long = 0L,
    val machineId: String = "",
    val uid: String = "",
    val nickname: String = "",
) {
    /** `security_oauth_token` 与 `access_token` 双写同值（上游取用顺序是前者优先）。 */
    fun toSecret(): String = JsonObject().apply {
        addProperty("access_token", accessToken)
        addProperty("security_oauth_token", accessToken)
        if (refreshToken.isNotEmpty()) addProperty("refresh_token", refreshToken)
        if (expireTime > 0) addProperty("expire_time", expireTime)
        if (refreshTokenExpireTime > 0) addProperty("refresh_token_expire_time", refreshTokenExpireTime)
        addProperty("machine_id", machineId)
        if (uid.isNotEmpty()) addProperty("uid", uid)
        if (nickname.isNotEmpty()) addProperty("nickname", nickname)
    }.toString()

    companion object {
        fun parse(raw: String): QoderCredential? {
            val obj = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull() ?: return null
            val access = pickString(obj, "security_oauth_token", "access_token", "token").orEmpty()
            return QoderCredential(
                accessToken = access,
                refreshToken = pickString(obj, "refresh_token", "refreshToken").orEmpty(),
                expireTime = readTimestamp(obj.get("expire_time") ?: obj.get("expires_at") ?: obj.get("expiresAt")) ?: 0L,
                refreshTokenExpireTime = readTimestamp(obj.get("refresh_token_expire_time") ?: obj.get("refresh_token_expires_at")) ?: 0L,
                machineId = pickString(obj, "machine_id", "machineId").orEmpty(),
                uid = pickString(obj, "uid", "user_id", "userId").orEmpty(),
                nickname = pickString(obj, "nickname", "user_name", "userName").orEmpty(),
            )
        }
    }
}

/** 设备码轮询 / 续期响应的规范化载荷。 */
internal data class QoderTokenPayload(
    val accessToken: String = "",
    val refreshToken: String? = null,
    val expiresAt: Long? = null,
    val refreshTokenExpiresAt: Long? = null,
    val uid: String? = null,
    val userName: String? = null,
)

/**
 * 解析 token 响应：登录响应用 `token`、续期响应用 `device_token` —— 两种字段名都接受；
 * 兼容一层 `data` 包装。
 */
internal fun parseQoderTokenPayload(root: JsonObject?): QoderTokenPayload? {
    if (root == null) return null
    val sources = listOfNotNull(root, root.get("data")?.takeIf { it.isJsonObject }?.asJsonObject)
    fun pick(vararg keys: String): String? {
        for (src in sources) pickString(src, *keys)?.let { return it }
        return null
    }
    fun time(vararg keys: String): Long? {
        for (src in sources) for (k in keys) readTimestamp(src.get(k))?.let { return it }
        return null
    }
    return QoderTokenPayload(
        accessToken = pick("token", "device_token", "access_token").orEmpty(),
        refreshToken = pick("refresh_token", "refreshToken"),
        expiresAt = time("expires_at", "expiresAt"),
        refreshTokenExpiresAt = time("refresh_token_expires_at", "refreshTokenExpiresAt"),
        uid = pick("user_id", "userId"),
        userName = pick("user_name", "userName"),
    )
}

private fun pickString(obj: JsonObject, vararg keys: String): String? {
    for (k in keys) {
        val v = obj.get(k) ?: continue
        if (v.isJsonPrimitive && v.asJsonPrimitive.isString) {
            val s = v.asString
            if (s.isNotEmpty()) return s
        }
    }
    return null
}

/** 时间戳：数字按 10 位秒 / 13 位毫秒识别，字符串按数字或 ISO-8601 解析；解析不了返回 null（不填 0）。 */
internal fun readTimestamp(el: JsonElement?): Long? {
    if (el == null || el.isJsonNull || !el.isJsonPrimitive) return null
    val p = el.asJsonPrimitive
    if (p.isNumber) {
        val v = p.asDouble
        if (v > 0) return if (v < 1e12) Math.round(v * 1000) else Math.round(v)
        return null
    }
    if (p.isString) {
        val s = p.asString.trim()
        if (s.isEmpty()) return null
        s.toDoubleOrNull()?.let { v -> if (v > 0) return if (v < 1e12) Math.round(v * 1000) else Math.round(v) }
        runCatching { return Instant.parse(s).toEpochMilli() }
    }
    return null
}

/** PKCE（S256）：verifier 43..128 字符，challenge = base64url(sha256(verifier)) 无 padding。 */
internal object QoderPkce {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
    private val random = SecureRandom()

    fun newVerifier(): String {
        val len = 43 + (random.nextDouble() * 86).toInt().coerceIn(0, 85)
        val bytes = ByteArray(len).also { random.nextBytes(it) }
        val sb = StringBuilder(len)
        for (b in bytes) sb.append(ALPHABET[(b.toInt() and 0xFF) % ALPHABET.length])
        return sb.toString()
    }

    fun challenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }
}

/** 一次设备码登录的会话信息（编码进 `DeviceAuthTicket.state`，轮询时原样带回）。 */
internal data class QoderDeviceSession(
    val verifier: String,
    val nonce: String,
    val machineId: String,
) {
    fun encode(): String {
        val obj = JsonObject().apply {
            addProperty("verifier", verifier)
            addProperty("nonce", nonce)
            addProperty("machineId", machineId)
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(obj.toString().toByteArray(Charsets.UTF_8))
    }

    companion object {
        fun create(): QoderDeviceSession = QoderDeviceSession(
            verifier = QoderPkce.newVerifier(),
            nonce = UUID.randomUUID().toString(),
            machineId = UUID.randomUUID().toString(),
        )

        fun decode(state: String): QoderDeviceSession? = runCatching {
            val json = String(Base64.getUrlDecoder().decode(state), Charsets.UTF_8)
            val obj = JsonParser.parseString(json).asJsonObject
            QoderDeviceSession(
                verifier = obj.get("verifier").asString,
                nonce = obj.get("nonce").asString,
                machineId = obj.get("machineId").asString,
            )
        }.getOrNull()
    }
}
