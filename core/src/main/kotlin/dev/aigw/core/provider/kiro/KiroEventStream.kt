package dev.aigw.core.provider.kiro

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.UpstreamError
import java.io.BufferedInputStream
import java.io.InputStream
import java.util.UUID

/**
 * Kiro 运行时响应（AWS Event Stream 二进制流）→ 标准 OpenAI SSE 的转换流。
 *
 * 上游 `POST {runtime}/generateAssistantResponse` 返回 `application/vnd.amazon.eventstream`：
 * 每帧 = 4 字节总长 + 4 字节头长 + 4 字节 prelude CRC + 头部 + JSON 载荷 + 4 字节 CRC（大端）。
 * 头部是 `:message-type`（event / error / exception）与 `:event-type`（或 `:exception-type`）。
 *
 * 实测事件（2026-12，Kiro 1.7.25）：
 * - `assistantResponseEvent` `{"content":"…"}` → 正文增量；
 * - `reasoningContentEvent` `{"text":"…"}` → 思维链增量（`reasoning_content`）；
 * - `toolUseEvent` `{"toolUseId","name","input","stop"}` → OpenAI `tool_calls` 增量
 *   （同一 toolUseId 的首帧带 id+name，之后的帧只带 input 字符串片段，stop=true 收尾）；
 * - `metadataEvent` `{"stopReason":"END_TURN|TOOL_USE|…","tokenUsage":{…}}` → 结束原因与用量；
 * - `meteringEvent` / `contextUsageEvent` / `codeReferenceEvent` 等忽略；
 * - `:message-type` 为 error / exception 的帧（如 ThrottlingException）→ 归类为 [UpstreamError]，
 *   发出 OpenAI error 帧并 [DONE]。
 */
internal class KiroEventStream(
    upstream: InputStream,
    private val model: String,
    private val onError: ((UpstreamError) -> Unit)? = null,
) : InputStream() {

    private val input = BufferedInputStream(upstream)
    private val created = System.currentTimeMillis() / 1000L
    private val id = "chatcmpl-kiro-" + UUID.randomUUID().toString().take(8)

    /** 流内出现的业务错误（首个）；无错误为 null。 */
    var lastError: UpstreamError? = null
        private set

    private var pending: ByteArray = EMPTY
    private var pos = 0
    private var eof = false
    private var finished = false
    private var finishReason: String? = null
    private var usage: JsonObject? = null
    private val toolIndexByCallId = HashMap<String, Int>()
    private var nextToolIndex = 0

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
        runCatching { input.close() }
    }

    // ------------------------------------------------------------------ 帧读取

    private fun fill(): Boolean {
        while (!eof) {
            val out = nextEventText()
            if (out == null) {
                eof = true
                val tail = if (!finished) finishFrames() else ""
                if (tail.isEmpty()) return false
                pending = tail.toByteArray(Charsets.UTF_8)
                pos = 0
                return true
            }
            if (out.isEmpty()) continue
            pending = out.toByteArray(Charsets.UTF_8)
            pos = 0
            return true
        }
        return false
    }

    /** 读一帧并转成若干 OpenAI SSE 块；流结束返回 null。 */
    private fun nextEventText(): String? {
        val prelude = readN(12) ?: return null
        val total = beInt(prelude, 0)
        val headerLen = beInt(prelude, 4)
        if (total < 16 || headerLen < 0 || headerLen > total - 16) {
            val err = UpstreamError(ErrorKind.SERVER, "Kiro 响应流格式异常")
            lastError = err
            runCatching { onError?.invoke(err) }
            return if (!finished) errorFrames("Kiro 响应流格式异常", null) else ""
        }
        val rest = readN(total - 12) ?: return null
        val payloadEnd = rest.size - 4
        val payload = if (payloadEnd > headerLen) rest.copyOfRange(headerLen, payloadEnd) else EMPTY
        return dispatchFrame(parseHeaders(rest, headerLen), payload)
    }

    private fun readN(n: Int): ByteArray? {
        if (n <= 0) return EMPTY
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) return null
            off += r
        }
        return buf
    }

    private fun parseHeaders(buf: ByteArray, end: Int): Map<String, String> {
        val out = HashMap<String, String>()
        var p = 0
        while (p < end) {
            val nameLen = buf[p].toInt() and 0xFF
            p += 1
            if (p + nameLen > end) break
            val name = String(buf, p, nameLen, Charsets.UTF_8)
            p += nameLen
            if (p >= end) break
            val vtype = buf[p].toInt() and 0xFF
            p += 1
            when (vtype) {
                0 -> out[name] = "true"
                1 -> out[name] = "false"
                2 -> p += 1
                3 -> p += 2
                4 -> {
                    if (p + 4 > end) break
                    out[name] = beInt(buf, p).toString()
                    p += 4
                }
                5 -> p += 8
                6, 7 -> {
                    if (p + 2 > end) break
                    val len = ((buf[p].toInt() and 0xFF) shl 8) or (buf[p + 1].toInt() and 0xFF)
                    p += 2
                    if (p + len > end) break
                    if (vtype == 7) out[name] = String(buf, p, len, Charsets.UTF_8)
                    p += len
                }
                8 -> p += 8
                9 -> p += 16
                else -> break
            }
        }
        return out
    }

    // ------------------------------------------------------------------ 事件分派

    private fun dispatchFrame(headers: Map<String, String>, payload: ByteArray): String {
        if (finished) return ""
        val msgType = headers[":message-type"] ?: "event"
        val eventType = headers[":event-type"].orEmpty()
        val text = String(payload, Charsets.UTF_8)
        if (msgType == "error" || msgType == "exception") {
            val exType = headers[":exception-type"] ?: headers[":error-code"] ?: eventType.ifEmpty { "KiroException" }
            return handleErrorFrame(exType, text)
        }
        val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return ""
        return when (eventType) {
            "assistantResponseEvent" -> {
                val content = obj.str("content")
                if (content.isEmpty()) "" else chunkFrame(JsonObject().apply { addProperty("content", content) })
            }
            "reasoningContentEvent" -> {
                val think = obj.str("text")
                if (think.isEmpty()) "" else chunkFrame(JsonObject().apply { addProperty("reasoning_content", think) })
            }
            "toolUseEvent" -> handleToolUse(obj)
            "metadataEvent" -> handleMetadata(obj)
            "invalidStateEvent" -> {
                val msg = obj.str("message").ifEmpty { text.take(240) }
                handleErrorFrame("InvalidStateException", obj.apply { addProperty("message", msg) }.toString())
            }
            else -> ""
        }
    }

    private fun handleToolUse(obj: JsonObject): String {
        val callId = obj.str("toolUseId")
        if (callId.isEmpty()) return ""
        val name = obj.str("name")
        val inputFragment = obj.str("input")
        val stop = obj.get("stop")?.takeIf { it.isJsonPrimitive }?.asBoolean == true
        val isNew = !toolIndexByCallId.containsKey(callId)
        val index = toolIndexByCallId.getOrPut(callId) { nextToolIndex++ }
        if (isNew) {
            val fn = JsonObject()
            if (name.isNotEmpty()) fn.addProperty("name", name)
            fn.addProperty("arguments", inputFragment)
            val call = JsonObject().apply {
                addProperty("index", index)
                addProperty("id", callId)
                addProperty("type", "function")
                add("function", fn)
            }
            return chunkFrame(JsonObject().apply { add("tool_calls", JsonArray().apply { add(call) }) })
        }
        if (stop || inputFragment.isEmpty()) return ""
        val call = JsonObject().apply {
            addProperty("index", index)
            add("function", JsonObject().apply { addProperty("arguments", inputFragment) })
        }
        return chunkFrame(JsonObject().apply { add("tool_calls", JsonArray().apply { add(call) }) })
    }

    private fun handleMetadata(obj: JsonObject): String {
        val sr = obj.str("stopReason")
        if (sr.isNotEmpty()) finishReason = mapKiroStopReason(sr)
        val tu = obj.get("tokenUsage")?.takeIf { it.isJsonObject }?.asJsonObject
        if (tu != null) {
            val prompt = num(tu, "uncachedInputTokens") + num(tu, "cacheReadInputTokens") + num(tu, "cacheWriteInputTokens")
            val completion = num(tu, "outputTokens")
            val total = num(tu, "totalTokens").let { if (it > 0) it else prompt + completion }
            usage = JsonObject().apply {
                addProperty("prompt_tokens", prompt)
                addProperty("completion_tokens", completion)
                addProperty("total_tokens", total)
            }
        }
        return ""
    }

    private fun handleErrorFrame(exceptionType: String, payloadText: String): String {
        val obj = runCatching { JsonParser.parseString(payloadText).asJsonObject }.getOrNull()
        val message = obj?.str("message")?.ifEmpty { null }
            ?: obj?.str("Message")?.ifEmpty { null }
            ?: payloadText.take(240).ifEmpty { exceptionType }
        val err = classifyKiroStreamError(exceptionType, message, obj?.str("reason"))
        lastError = err
        runCatching { onError?.invoke(err) }
        return errorFrames(message, exceptionType)
    }

    // ------------------------------------------------------------------ 输出帧

    private fun chunkFrame(delta: JsonObject): String {
        val choice = JsonObject().apply {
            addProperty("index", 0)
            add("delta", delta)
            add("finish_reason", com.google.gson.JsonNull.INSTANCE)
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
        val choice = JsonObject().apply {
            addProperty("index", 0)
            add("delta", JsonObject())
            addProperty("finish_reason", finishReason ?: "stop")
        }
        val root = JsonObject().apply {
            addProperty("id", id)
            addProperty("object", "chat.completion.chunk")
            addProperty("created", created)
            addProperty("model", model)
            add("choices", JsonArray().apply { add(choice) })
        }
        usage?.let { root.add("usage", it) }
        return "data: $root\n\n" + "data: [DONE]\n\n"
    }

    private fun errorFrames(message: String, code: String?): String {
        if (finished) return ""
        finished = true
        val payload = JsonObject().apply {
            addProperty("message", message)
            addProperty("type", "api_error")
            if (!code.isNullOrEmpty()) addProperty("code", code)
        }
        return "data: ${JsonObject().apply { add("error", payload) }}\n\n" + "data: [DONE]\n\n"
    }

    private fun JsonObject.str(key: String): String =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString.orEmpty()

    private fun num(o: JsonObject, key: String): Long =
        runCatching { o.get(key)?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L }.getOrDefault(0L)

    private fun beInt(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

    private companion object {
        val EMPTY = ByteArray(0)
    }
}

/** Kiro `metadataEvent.stopReason` → OpenAI `finish_reason`。 */
internal fun mapKiroStopReason(reason: String): String = when (reason.uppercase()) {
    "END_TURN", "STOP_SEQUENCE" -> "stop"
    "TOOL_USE" -> "tool_calls"
    "MAX_TOKENS", "CONTENT_LENGTH_EXCEEDS_THRESHOLD" -> "length"
    "CONTENT_FILTERED", "GUARDRAIL_INTERVENED" -> "content_filter"
    else -> "stop"
}

/**
 * 把 Kiro 事件流里的错误帧（`:exception-type` 或 error 帧的 `reason`）归类为统一 [UpstreamError]。
 */
internal fun classifyKiroStreamError(exceptionType: String, message: String, reason: String? = null): UpstreamError {
    val lower = message.lowercase()
    val ex = exceptionType.lowercase()
    val r = reason?.uppercase().orEmpty()
    val kind = when {
        r == "INVALID_MODEL_ID" || r == "REQUEST_BODY_INVALID" -> ErrorKind.CLIENT
        ex.contains("throttl") || r == "THROTTLING" || lower.contains("too many requests") || lower.contains("rate limit") ->
            ErrorKind.SOFT_RATE
        ex.contains("accessdenied") || ex.contains("unrecognizedclient") || ex.contains("unauthorized") ||
            ex.contains("expiredtoken") || ex.contains("invalidtoken") || ex.contains("invaliduser") ||
            lower.contains("token is expired") || lower.contains("token has expired") || lower.contains("invalid token") ||
            lower.contains("unauthorized") || lower.contains("invalid user") -> ErrorKind.SESSION_DEAD
        ex.contains("validation") -> ErrorKind.CLIENT
        else -> ErrorKind.SERVER
    }
    return UpstreamError(kind, message.ifEmpty { "Kiro 流内错误（$exceptionType）" }, 0L)
}
