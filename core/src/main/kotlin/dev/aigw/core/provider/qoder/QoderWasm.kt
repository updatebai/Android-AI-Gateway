package dev.aigw.core.provider.qoder

import com.dylibso.chicory.runtime.HostFunction
import com.dylibso.chicory.runtime.ImportValues
import com.dylibso.chicory.runtime.Instance
import com.dylibso.chicory.wasm.Parser
import com.dylibso.chicory.wasm.types.ValueType
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.security.SecureRandom
import java.util.Base64

/**
 * Qoder 客户端内嵌 WASM（`qoder-auth-wasm.wasm`，298 KB）的 JVM 桥。
 *
 * Qoder 的真实推理走**加密端点** `{host}/algo/api/v2/service/pro/sse/agent_chat_generation`：
 * 请求体由客户端自带的这份 WASM 加密，`Authorization: Bearer COSY.<载荷>.<签名>` 也由它生成。
 * 本对象用 [Chicory](https://github.com/dylibso/chicory)（纯 Java WASM 运行时，解释执行）加载它，
 * 并按 wasm-bindgen ABI 接上 31 个宿主 import —— 逐项移植自 dsh-our-free-model 的
 * `vendor/channel-pack/src/qoder-wasm.ts`（MIT）：
 *
 * - 对象堆：`wasm-bindgen` 的 index 式 externref 表（0..1023 undefined，1024 undefined、
 *   1025 null、1026 true、1027 false，>=1028 为可回收槽位）；
 * - 两个 `getRandomValues` 方向相反（写 wasm 内存 / 调 JS 对象上的方法）；
 * - 字符串返回值布局 `ptr@0 / len@4 / errIdx@8 / isErr@12`，指针返回值布局
 *   `ptr@0 / errIdx@4 / isErr@8`；`requestresult_url(stack, ptr)` 栈指针在前；
 * - 传给 WASM 的 `&str` 入参按所有权移交，**不能**由调用方释放（否则 Rust 分配器双重释放 trap）。
 *
 * ⚠️ 解释模式（不用 chicory-compiler）：1.7.5 的编译模式对 `__wbg_requestresult_free` /
 * `__wbg_qodercontext_free` 会抛 ArrayIndexOutOfBoundsException，解释模式实测正常且每次
 * 调用在毫秒级；整个 WASM 实例无状态、单实例串行复用（[lock] 保护）。
 */
internal object QoderWasm {

    /** wasm 里 embed 的 wasm-bindgen import 模块名，必须逐字一致。 */
    private const val IMPORT_MODULE = "./qoder_auth_wasm_bg.js"
    private const val WASM_RESOURCE = "/dev/aigw/core/provider/qoder/qoder-auth-wasm.wasm"

    /** 客户端版本：写入 `Cosy-Version` 并参与签名载荷（与 dsh 插件一致）。 */
    const val CLIENT_VERSION = "1.1.49"

    /** `generate_runtime_auth_fields` 的产物：服务端识别身份的加密字段。 */
    data class AuthFields(val encryptUserInfo: String, val key: String)

    /** `prepareInferRequest` 的产物：加密端点 URL / 请求头 / 已加密请求体。 */
    data class EncryptedRequest(
        val url: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private val lock = Any()

    @Volatile
    private var engine: Engine? = null

    private fun engine(): Engine {
        engine?.let { return it }
        synchronized(lock) {
            engine?.let { return it }
            val created = Engine()
            engine = created
            return created
        }
    }

    /** 生成运行时鉴权字段（`encrypt_user_info` / `key`）：QoderContext 需要它们。 */
    fun generateRuntimeAuthFields(uid: String, securityOauthToken: String): AuthFields = synchronized(lock) {
        engine().authFields(uid, securityOauthToken)
    }

    /**
     * 构造一次加密推理请求（url / headers / body）。
     *
     * 返回的 `headers` 必须原样透传：其中的 `Authorization` 是 WASM 生成的
     * `Bearer COSY.<载荷>.<签名>`，换成普通 Bearer token 会被服务端 403 `Signature invalid`。
     */
    fun prepareInfer(
        host: String,
        payloadJson: String,
        modelKey: String,
        source: String,
        uid: String,
        securityOauthToken: String,
        machineId: String,
        metadataJson: String,
        clientVersion: String = CLIENT_VERSION,
    ): EncryptedRequest = synchronized(lock) {
        engine().prepareInfer(host, payloadJson, modelKey, source, uid, securityOauthToken, machineId, metadataJson, clientVersion)
    }

    // ------------------------------------------------------------------ 引擎

    private object UndefinedVal
    private object NullVal

    /** 指向 wasm 线性内存的 Uint8Array 视图（不持有数据）。 */
    private class U8View(val ptr: Int, val len: Int)

    /** 独立分配的 Uint8Array（`new Uint8Array(n)`）。 */
    private class OwnedBytes(val bytes: ByteArray)

    /** JS Map（`requestresult_headers` 返回它）。 */
    private class JsMapVal(val map: LinkedHashMap<String, Any?> = LinkedHashMap())

    /** 伪 JS 对象：只提供 getrandom 探针需要的 `globalThis.crypto` / `process`。 */
    private class JsObjVal(val kind: String, val props: MutableMap<String, Any?> = HashMap())

    private class JsErrorVal(val message: String) {
        override fun toString(): String = "JsError($message)"
    }

    private class Engine {
        private val heap = ArrayList<Any?>(1152)
        private var firstFree: Int
        private val random = SecureRandom()
        private val instance: Instance
        private val globalThis: JsObjVal

        init {
            // wasm-bindgen 对象堆：1024 个 undefined，再 push 四个哨兵
            repeat(1024) { heap.add(UndefinedVal) }
            heap.add(UndefinedVal) // 1024
            heap.add(NullVal)      // 1025
            heap.add(true)         // 1026
            heap.add(false)        // 1027
            firstFree = heap.size  // 1028

            globalThis = JsObjVal("globalThis").apply {
                props["crypto"] = JsObjVal("crypto")
                props["process"] = JsObjVal("process").apply { props["versions"] = JsObjVal("versions") }
            }
            push(globalThis)

            val module = Parser.parse(wasmBytes())
            val imports = ImportValues.builder().addFunction(*hostFunctions()).build()
            instance = Instance.builder(module).withImportValues(imports).build()
        }

        // ---------------------------------------------------------- 对象堆

        private fun push(value: Any?): Int {
            if (firstFree == heap.size) heap.add(heap.size + 1)
            val index = firstFree
            firstFree = heap[index] as Int
            heap[index] = value
            return index
        }

        private fun take(index: Int): Any? {
            val value = heap[index]
            // 索引 < 1028 是哨兵（undefined/null/true/false），不可回收
            if (index >= 1028) {
                heap[index] = firstFree
                firstFree = index
            }
            return value
        }

        private fun get(index: Int): Any? = heap[index]

        // ---------------------------------------------------------- 内存与字符串

        private fun readStr(ptr: Int, len: Int): String =
            String(instance.memory().readBytes(ptr, len), Charsets.UTF_8)

        /** 写入 UTF-8 字符串，返回指针（入参所有权交给 WASM，调用方不得释放）。 */
        private fun writeStr(text: String): Int {
            val bytes = text.toByteArray(Charsets.UTF_8)
            val ptr = instance.export("__wbindgen_export2").apply(bytes.size.toLong(), 1L)[0].toInt()
            instance.memory().write(ptr, bytes)
            return ptr
        }

        private fun stackPush(): Int = instance.export("__wbindgen_add_to_stack_pointer").apply(-16L)[0].toInt()

        private fun stackPop() {
            instance.export("__wbindgen_add_to_stack_pointer").apply(16L)
        }

        private fun freeBuffer(ptr: Int, len: Int) {
            if (ptr != 0) instance.export("__wbindgen_export4").apply(ptr.toLong(), len.toLong(), 1L)
        }

        private fun bytesOf(value: Any?): ByteArray = when (value) {
            is U8View -> instance.memory().readBytes(value.ptr, value.len)
            is OwnedBytes -> value.bytes
            else -> ByteArray(0)
        }

        private fun fillRandom(ptr: Int, len: Int) {
            val bytes = ByteArray(len)
            random.nextBytes(bytes)
            instance.memory().write(ptr, bytes)
        }

        // ---------------------------------------------------------- 调用约定

        /** 字符串返回值型导出：栈上 16 字节 `ptr@0 / len@4 / valIdx@8 / isErr@12`。 */
        private fun callStringExport(name: String, vararg fixedArgs: Long): String {
            val stack = stackPush()
            var ptr = 0
            var len = 0
            try {
                val args = LongArray(1 + fixedArgs.size)
                args[0] = stack.toLong()
                System.arraycopy(fixedArgs, 0, args, 1, fixedArgs.size)
                instance.export(name).apply(*args)
                ptr = instance.memory().readInt(stack)
                len = instance.memory().readInt(stack + 4)
                val errIdx = instance.memory().readInt(stack + 8)
                val isErr = instance.memory().readInt(stack + 12)
                if (isErr != 0) throw IllegalStateException("Qoder WASM 错误：${get(errIdx)}")
                return if (ptr != 0) readStr(ptr, len) else ""
            } finally {
                stackPop()
                if (ptr != 0) freeBuffer(ptr, len)
            }
        }

        /** 指针返回值型导出：栈上 `ptr@0 / errIdx@4 / isErr@8`。 */
        private fun callPointerExport(name: String, vararg fixedArgs: Long): Long {
            val stack = stackPush()
            try {
                val args = LongArray(1 + fixedArgs.size)
                args[0] = stack.toLong()
                System.arraycopy(fixedArgs, 0, args, 1, fixedArgs.size)
                instance.export(name).apply(*args)
                val ptr = instance.memory().readInt(stack)
                val errIdx = instance.memory().readInt(stack + 4)
                val isErr = instance.memory().readInt(stack + 8)
                if (isErr != 0) throw IllegalStateException("Qoder WASM 错误：${get(errIdx)}")
                return ptr.toLong()
            } finally {
                stackPop()
            }
        }

        /** `requestresult_*` 的字符串读取：`ptr@0 / len@4`（无 isErr 字段）。 */
        private fun readResultString(name: String, resultPtr: Long): String {
            val stack = stackPush()
            var ptr = 0
            var len = 0
            try {
                instance.export(name).apply(stack.toLong(), resultPtr)
                ptr = instance.memory().readInt(stack)
                len = instance.memory().readInt(stack + 4)
                return if (ptr != 0) readStr(ptr, len) else ""
            } finally {
                stackPop()
                if (ptr != 0) freeBuffer(ptr, len)
            }
        }

        // ---------------------------------------------------------- 对外步骤

        fun authFields(uid: String, token: String): AuthFields {
            val payload = JsonObject().apply {
                addProperty("uid", uid)
                addProperty("security_oauth_token", token)
                addProperty("organization_id", "")
                add("organization_tags", JsonArray())
                addProperty("data_policy_agreed", false)
            }.toString()
            val ptr = writeStr(payload)
            val raw = callStringExport("generate_runtime_auth_fields", ptr.toLong(), payload.toByteArray(Charsets.UTF_8).size.toLong())
            val obj = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
                ?: throw IllegalStateException("Qoder WASM 鉴权字段不是合法 JSON：${raw.take(120)}")
            return AuthFields(
                encryptUserInfo = obj.get("encrypt_user_info")?.asString.orEmpty(),
                key = obj.get("key")?.asString.orEmpty(),
            )
        }

        fun prepareInfer(
            host: String,
            payloadJson: String,
            modelKey: String,
            source: String,
            uid: String,
            securityOauthToken: String,
            machineId: String,
            metadataJson: String,
            clientVersion: String,
        ): EncryptedRequest {
            val fields = authFields(uid, securityOauthToken)
            val userInfo = JsonObject().apply {
                addProperty("uid", uid)
                addProperty("encrypt_user_info", fields.encryptUserInfo)
                addProperty("key", fields.key)
                addProperty("organization_id", "")
                add("organization_tags", JsonArray())
                addProperty("data_policy_agreed", false)
            }.toString()

            val machinePtr = writeStr(machineId)
            val verPtr = writeStr(clientVersion)
            val userPtr = writeStr(userInfo)
            val metaPtr = writeStr(metadataJson)
            // 参数顺序：(stack, machineId, len, version, len, userInfo, len, clientMeta, len)
            val ctx = callPointerExport(
                "qodercontext_new",
                machinePtr.toLong(), machineId.toByteArray(Charsets.UTF_8).size.toLong(),
                verPtr.toLong(), clientVersion.toByteArray(Charsets.UTF_8).size.toLong(),
                userPtr.toLong(), userInfo.toByteArray(Charsets.UTF_8).size.toLong(),
                metaPtr.toLong(), metadataJson.toByteArray(Charsets.UTF_8).size.toLong(),
            )
            try {
                val hostPtr = writeStr(host)
                val bodyPtr = writeStr(payloadJson)
                val keyPtr = writeStr(modelKey)
                val sourcePtr = writeStr(source)
                // (stack, ctx, host, len, body, len, modelKey, len, source, len)
                val result = callPointerExport(
                    "qodercontext_prepareInferRequest",
                    ctx,
                    hostPtr.toLong(), host.toByteArray(Charsets.UTF_8).size.toLong(),
                    bodyPtr.toLong(), payloadJson.toByteArray(Charsets.UTF_8).size.toLong(),
                    keyPtr.toLong(), modelKey.toByteArray(Charsets.UTF_8).size.toLong(),
                    sourcePtr.toLong(), source.toByteArray(Charsets.UTF_8).size.toLong(),
                )
                try {
                    // 参数顺序：(栈指针, ptr) —— 与直觉相反
                    val url = readResultString("requestresult_url", result)
                    val body = readResultString("requestresult_body", result)
                    val headersIdx = instance.export("requestresult_headers").apply(result)[0].toInt()
                    val headers = LinkedHashMap<String, String>()
                    val map = get(headersIdx)
                    if (map is JsMapVal) {
                        for ((k, v) in map.map) headers[k] = if (v is String) v else v?.toString().orEmpty()
                    }
                    return EncryptedRequest(url = url, headers = headers, body = body)
                } finally {
                    runCatching { instance.export("__wbg_requestresult_free").apply(result) }
                }
            } finally {
                runCatching { instance.export("__wbg_qodercontext_free").apply(ctx) }
            }
        }

        // ---------------------------------------------------------- 宿主 import（31 个）

        private fun fn(name: String, nArgs: Int, returns: Boolean, body: (LongArray) -> LongArray?): HostFunction {
            val params = List(nArgs) { ValueType.I32 }
            val results = if (returns) listOf(ValueType.I32) else emptyList()
            return HostFunction(IMPORT_MODULE, name, params, results) { _, args -> body(args) }
        }

        private fun exportLong(v: Long): LongArray = longArrayOf(v)

        private fun hostFunctions(): Array<HostFunction> = arrayOf(
            fn("__wbindgen_object_drop_ref", 1, false) { a -> take(a[0].toInt()); null },
            fn("__wbindgen_object_clone_ref", 1, true) { a -> exportLong(push(get(a[0].toInt())).toLong()) },
            fn("__wbindgen_cast_0000000000000001", 2, true) { a -> exportLong(push(U8View(a[0].toInt(), a[1].toInt())).toLong()) },
            fn("__wbindgen_cast_0000000000000002", 2, true) { a -> exportLong(push(readStr(a[0].toInt(), a[1].toInt())).toLong()) },
            fn("__wbg_set_08463b1df38a7e29", 3, true) { a ->
                val target = get(a[0].toInt())
                val value = get(a[1].toInt())
                val third = get(a[2].toInt())
                when (target) {
                    is U8View -> {
                        val src = bytesOf(value)
                        val offset = (third as? Number)?.toInt() ?: 0
                        instance.memory().write(target.ptr + offset, src)
                    }
                    is JsMapVal -> if (value is String) target.map[value] = third
                }
                exportLong(push(UndefinedVal).toLong())
            },
            // 两个 getRandomValues 方向相反：这个是「写 wasm 内存」
            fn("__wbg_getRandomValues_d49329ff89a07af1", 2, false) { a -> fillRandom(a[0].toInt(), a[1].toInt()); null },
            fn("__wbg_crypto_38df2bab126b63dc", 1, true) { a ->
                val obj = get(a[0].toInt())
                exportLong(push((obj as? JsObjVal)?.props?.get("crypto") ?: UndefinedVal).toLong())
            },
            fn("__wbg_process_44c7a14e11e9f69e", 1, true) { _ -> exportLong(push(UndefinedVal).toLong()) },
            fn("__wbg_versions_276b2795b1c6a219", 1, true) { _ -> exportLong(push(UndefinedVal).toLong()) },
            fn("__wbg_node_84ea875411254db1", 1, true) { _ -> exportLong(push(UndefinedVal).toLong()) },
            fn("__wbg_require_b4edbdcf3e2a1ef0", 0, true) { _ -> exportLong(push(UndefinedVal).toLong()) },
            fn("__wbg_msCrypto_bd5a034af96bcba6", 1, true) { _ -> exportLong(push(UndefinedVal).toLong()) },
            // 这个是「调 JS 对象上的 getRandomValues(Uint8Array)」
            fn("__wbg_getRandomValues_c44a50d8cfdaebeb", 2, false) { a ->
                when (val arg = get(a[1].toInt())) {
                    is U8View -> fillRandom(arg.ptr, arg.len)
                    is OwnedBytes -> random.nextBytes(arg.bytes)
                }
                null
            },
            fn("__wbg_randomFillSync_6c25eac9869eb53c", 2, false) { _ -> null },
            fn("__wbg_call_d578befcc3145dee", 3, true) { _ -> exportLong(push(UndefinedVal).toLong()) },
            fn("__wbg_new_with_length_9cedd08484b73942", 1, true) { a -> exportLong(push(OwnedBytes(ByteArray(a[0].toInt()))).toLong()) },
            fn("__wbg_length_0c32cb8543c8e4c8", 1, true) { a ->
                val n = when (val o = get(a[0].toInt())) {
                    is U8View -> o.len
                    is OwnedBytes -> o.bytes.size
                    is String -> o.length
                    else -> 0
                }
                exportLong(n.toLong())
            },
            fn("__wbg_prototypesetcall_3e05eb9545565046", 3, false) { a ->
                val src = bytesOf(get(a[2].toInt()))
                val len = minOf(a[1].toInt(), src.size)
                instance.memory().write(a[0].toInt(), src.copyOf(len))
                null
            },
            fn("__wbg_subarray_0f98d3fb634508ad", 3, true) { a ->
                val s = a[1].toInt()
                val e = a[2].toInt()
                val sub: Any = when (val o = get(a[0].toInt())) {
                    is U8View -> U8View(o.ptr + s, e - s)
                    is OwnedBytes -> OwnedBytes(o.bytes.copyOfRange(s, minOf(e, o.bytes.size)))
                    else -> UndefinedVal
                }
                exportLong(push(sub).toLong())
            },
            fn("__wbg_new_99cabae501c0a8a0", 0, true) { _ -> exportLong(push(JsMapVal()).toLong()) },
            HostFunction(
                IMPORT_MODULE,
                "__wbg_now_88621c9c9a4f3ffc",
                emptyList<ValueType>(),
                listOf<ValueType>(ValueType.F64),
            ) { _, _ -> longArrayOf(java.lang.Double.doubleToRawLongBits(System.currentTimeMillis().toDouble())) },
            fn("__wbg_static_accessor_GLOBAL_THIS_a1248013d790bf5f", 0, true) { _ -> exportLong(push(globalThis).toLong()) },
            fn("__wbg_static_accessor_GLOBAL_f2e0f995a21329ff", 0, true) { _ -> exportLong(push(globalThis).toLong()) },
            fn("__wbg_static_accessor_SELF_24f78b6d23f286ea", 0, true) { _ -> exportLong(push(globalThis).toLong()) },
            fn("__wbg_static_accessor_WINDOW_59fd959c540fe405", 0, true) { _ -> longArrayOf(0L) },
            fn("__wbg___wbindgen_throw_81fc77679af83bc6", 2, false) { a ->
                throw IllegalStateException("Qoder WASM throw: " + readStr(a[0].toInt(), a[1].toInt()))
            },
            fn("__wbg_Error_2e59b1b37a9a34c3", 2, true) { a ->
                exportLong(push(JsErrorVal(readStr(a[0].toInt(), a[1].toInt()))).toLong())
            },
            fn("__wbg___wbindgen_is_object_40c5a80572e8f9d3", 1, true) { a ->
                val o = get(a[0].toInt())
                val isObj = o is JsObjVal || o is JsMapVal || o is OwnedBytes || o is U8View || o is JsErrorVal
                exportLong(if (isObj) 1L else 0L)
            },
            fn("__wbg___wbindgen_is_string_b29b5c5a8065ba1a", 1, true) { a -> exportLong(if (get(a[0].toInt()) is String) 1L else 0L) },
            fn("__wbg___wbindgen_is_function_49868bde5eb1e745", 1, true) { _ -> longArrayOf(0L) },
            fn("__wbg___wbindgen_is_undefined_c0cca72b82b86f4d", 1, true) { a -> exportLong(if (get(a[0].toInt()) === UndefinedVal) 1L else 0L) },
        )
    }

    private val wasmBytesCache: ByteArray by lazy {
        val stream = QoderWasm::class.java.getResourceAsStream(WASM_RESOURCE)
            ?: throw IllegalStateException("缺少 Qoder WASM 资源：$WASM_RESOURCE")
        stream.use { it.readBytes() }
    }

    private fun wasmBytes(): ByteArray = wasmBytesCache

    /** base64url（无 padding）——PKCE challenge 与登录 state 用。 */
    internal fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}
