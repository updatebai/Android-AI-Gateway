package dev.aigw.core.provider.qoder

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

/**
 * Qoder 加密端点的响应是 SSE，但每帧多一层信封：
 *
 * ```
 * data:{"headers":{...},"body":"{\"choices\":[{\"delta\":{\"content\":\"Q\"}}]}","statusCodeValue":200,"statusCode":"OK"}
 * ```
 *
 * 内层 `body` 并未加密（只有请求体走 WASM 加密）。本流把它剥成标准 OpenAI SSE：
 * - 心跳帧（`body: null` / 空串 / `{}`）整帧丢弃（不能透传成 `data: null`，消费器会把它当业务错误）；
 * - 业务错误帧（内层带 `code`/`message`/`error`/`statusCodeValue`/`type`）保真转成
 *   `data: {"code":…,"message":…,"type":"model_error"}`（`code` 独立保留，消费方靠它识别 10605 排队）；
 * - 正常 chunk 原样输出 `data: <inner>`；`[DONE]` 原样传递；非 `data:` 行原样保留；
 * - 不是信封的帧原样透传（容错：服务端某天直接回标准帧）。
 *
 * 逻辑逐条移植自 dsh-our-free-model `src/account-envelope` 的 `unwrapQoderEnvelopeStream`（MIT）。
 */
internal class QoderEnvelopeInputStream(upstream: InputStream) : InputStream() {

    private val reader = BufferedReader(InputStreamReader(upstream, Charsets.UTF_8))
    private var pending: ByteArray = EMPTY
    private var pos = 0
    private var eof = false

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

    /** 取下一行并转换；返回 false 表示上游 EOF。 */
    private fun fill(): Boolean {
        while (!eof) {
            val line = reader.readLine()
            if (line == null) {
                eof = true
                return false
            }
            val out = transformLine(line)
            if (out.isNullOrEmpty()) continue
            pending = out.toByteArray(Charsets.UTF_8)
            pos = 0
            return true
        }
        return false
    }

    private fun transformLine(line: String): String? {
        if (line.isEmpty()) return "\n"
        if (!line.startsWith("data:")) return "$line\n"
        val payload = line.removePrefix("data:").trim()
        if (payload == "[DONE]") return "data: [DONE]\n"
        val inner = innerTextOf(payload) ?: return "data: $payload\n"
        return when (classifyInner(inner)) {
            InnerKind.HEARTBEAT -> null
            InnerKind.ERROR -> "data: ${errorFrame(inner)}\n"
            InnerKind.CHUNK -> "data: $inner\n"
        }
    }

    /** 信封里的内层帧文本；不是信封（缺 body 字段 / 解析失败）返回 null。 */
    private fun innerTextOf(payload: String): String? {
        val obj = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull() ?: return null
        val body = obj.get("body") ?: return null
        return when {
            body.isJsonPrimitive && body.asJsonPrimitive.isString -> body.asString
            else -> body.toString()
        }
    }

    private enum class InnerKind { CHUNK, ERROR, HEARTBEAT }

    private fun classifyInner(inner: String): InnerKind {
        val trimmed = inner.trim()
        if (trimmed.isEmpty()) return InnerKind.HEARTBEAT
        if (trimmed.contains("[DONE]")) return InnerKind.CHUNK
        val el = runCatching { JsonParser.parseString(trimmed) }.getOrNull() ?: return InnerKind.ERROR
        if (el.isJsonNull || !el.isJsonObject) return InnerKind.HEARTBEAT
        val obj = el.asJsonObject
        if (obj.get("choices")?.isJsonArray == true) return InnerKind.CHUNK
        if (obj.has("usage")) return InnerKind.CHUNK
        if (obj.has("code") || obj.has("message") || obj.has("error") || obj.has("statusCodeValue") || obj.has("type")) {
            return InnerKind.ERROR
        }
        return InnerKind.HEARTBEAT
    }

    /** 业务错误帧 → 保真转发（`code` 独立、`message` 原样，不拼后缀）。 */
    private fun errorFrame(inner: String): String {
        val parsed = runCatching { JsonParser.parseString(inner).asJsonObject }.getOrNull()
        val frame = JsonObject()
        parsed?.get("code")?.takeIf { !it.isJsonNull }?.let { frame.add("code", it) }
        val message = parsed?.get("message")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString ?: inner
        frame.addProperty("message", message)
        frame.addProperty("type", "model_error")
        return frame.toString()
    }

    private companion object {
        val EMPTY = ByteArray(0)
    }
}
