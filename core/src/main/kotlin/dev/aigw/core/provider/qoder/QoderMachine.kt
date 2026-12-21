package dev.aigw.core.provider.qoder

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Qoder `/sash/` 端点（每日积分活动 / 签到）需要的设备身份头：
 * `Cosy-MachineToken` + `Cosy-MachineType`（**必须成对**，缺一服务端就不下发 `CLAIM_BENEFIT/CLAIMABLE` 活动，
 * 只剩 `VIEW_DETAILS`）。
 *
 * 解析顺序（移植自 dsh-our-free-model `qoder-machine.ts`，MIT，实测于 2026-09）：
 * 1. **实时**调本机 Qoder IDE 的 `runtime-info.exe 3 --account-stdin`（stdin 传 `{"account":""}`）生成，
 *    输出 JSON 的 `machineToken` / `machineType`。必须带第一个位置参数 `3`（environment），
 *    漏掉会拿到另一套身份；单次约 4 秒，结果进程内缓存；
 * 2. `umid-cache.json`（官方当前会话写下的缓存）：`~/.qoder/umid-cache.json`、`~/.qoder-cn/umid-cache.json`，
 *    以及 `%APPDATA%` / `%LOCALAPPDATA%` 下的 `Qoder` / `Qoder CN`，字段在 `info.machineToken` / `info.machineType`；
 * 3. 旧的 `SharedClientCache\cache\machine_token.json`（`token` / `type`，可能很旧但通常仍有效）。
 *
 * 读不到时返回 null —— 调用方照常发请求、只是不带这两个头（保守降级：未装 Qoder 客户端时
 * 服务端可能只下发 `VIEW_DETAILS` 活动，此时领取侧会如实报「没有可领取的活动」而不是谎报已领）。
 */
internal object QoderMachine {

    data class Identity(val token: String, val type: String)

    /** Qoder IDE 数据目录名（相对用户主目录）：国际版 `.qoder`、中国版 `.qoder-cn`。 */
    private val HOME_DATA_DIRS = listOf(".qoder", ".qoder-cn")

    /** `%APPDATA%` / `%LOCALAPPDATA%` 下的桌面端目录名。 */
    private val DIR_NAMES = listOf("Qoder", "Qoder CN")

    /** `runtime-info.exe` 的第一个位置参数（`environment`，对应 IDE 的 `'global'` 分支）。 */
    private const val RUNTIME_INFO_ENV = "3"
    private const val RUNTIME_INFO_TIMEOUT_MS = 20_000L

    private val RUNTIME_INFO_NAMED = Regex("^runtime-info-win32-x64-[0-9a-fA-F]+\\.exe$")

    @Volatile
    private var resolved = false

    @Volatile
    private var cached: Identity? = null

    /** 进程内缓存（同一进程内设备身份不变；单次 spawn 约 4 秒，拿不到也缓存 null）。 */
    fun identity(): Identity? {
        if (resolved) return cached
        return synchronized(this) {
            if (resolved) return cached
            val id = readFromRuntimeInfo()
                ?: umidCachePaths().firstNotNullOfOrNull { parseUmidCache(it) }
                ?: legacyPaths().firstNotNullOfOrNull { parseLegacy(it) }
            cached = id
            resolved = true
            id
        }
    }

    /** 仅供测试：清空进程内缓存。 */
    internal fun resetCacheForTest() {
        synchronized(this) {
            resolved = false
            cached = null
        }
    }

    // ------------------------------------------------------------------ 候选路径

    private fun homeDir(): File? =
        System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let { File(it) }

    private fun appDataRoots(): List<File> = listOfNotNull(
        System.getenv("APPDATA")?.takeIf { it.isNotBlank() }?.let { File(it) },
        System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }?.let { File(it) },
    )

    internal fun umidCachePaths(): List<File> {
        val out = ArrayList<File>()
        homeDir()?.let { home -> for (dir in HOME_DATA_DIRS) out.add(File(File(home, dir), "umid-cache.json")) }
        for (root in appDataRoots()) for (dir in DIR_NAMES) out.add(File(File(root, dir), "umid-cache.json"))
        return out
    }

    internal fun legacyPaths(): List<File> {
        val out = ArrayList<File>()
        for (root in appDataRoots()) for (dir in DIR_NAMES) {
            out.add(
                File(root, "$dir${File.separator}SharedClientCache${File.separator}cache${File.separator}machine_token.json"),
            )
        }
        return out
    }

    // ------------------------------------------------------------------ runtime-info.exe（主路径）

    /**
     * 在 [home] 下定位 `runtime-info.exe`，两种布局都认：
     * - 新版：`<home>/<dataDir>/.bin/runtime-info-win32-x64-<hex>.exe`；
     * - 旧版：`<home>/<dataDir>/.bin/umid-<platform>-<hash>/runtime-info.exe`（本机 Qoder CN 即此形态）。
     *
     * 两个数据目录都要试，某个目录半安装/残留（有 `.bin` 无 exe）时继续试下一个。
     */
    internal fun findRuntimeInfoExecutable(home: File): File? {
        for (dirName in HOME_DATA_DIRS) {
            val dataDir = File(home, dirName)
            val binDir = File(dataDir, ".bin")
            if (!dataDir.isDirectory || !binDir.isDirectory) continue
            val entries = binDir.listFiles() ?: continue
            entries.firstOrNull { f -> f.isFile && RUNTIME_INFO_NAMED.matches(f.name) }?.let { return it }
            entries.firstOrNull { f -> f.isDirectory && f.name.startsWith("umid-") && File(f, "runtime-info.exe").isFile }
                ?.let { return File(it, "runtime-info.exe") }
        }
        return null
    }

    /** 实时调 `runtime-info.exe 3 --account-stdin`；失败/超时返回 null（交给磁盘缓存退路）。 */
    private fun readFromRuntimeInfo(): Identity? {
        val home = homeDir() ?: return null
        val exe = findRuntimeInfoExecutable(home) ?: return null
        return try {
            val proc = ProcessBuilder(exe.absolutePath, RUNTIME_INFO_ENV, "--account-stdin")
                .redirectErrorStream(false)
                .start()
            val stdout = StringBuilder()
            val outReader = Thread {
                runCatching {
                    proc.inputStream.bufferedReader(Charsets.UTF_8).use { br ->
                        var line = br.readLine()
                        while (line != null) {
                            stdout.append(line).append('\n')
                            line = br.readLine()
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
            val errDrain = Thread { runCatching { proc.errorStream.readBytes() } }
                .apply { isDaemon = true; start() }
            runCatching {
                proc.outputStream.use { it.write("{\"account\":\"\"}".toByteArray(Charsets.UTF_8)) }
            }
            if (!proc.waitFor(RUNTIME_INFO_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                runCatching { proc.destroyForcibly() }
                return null
            }
            runCatching { outReader.join(2_000) }
            runCatching { errDrain.join(200) }
            parseRuntimeInfoOutput(stdout.toString())
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 解析 `runtime-info.exe` 输出（单行 JSON，可能带前缀噪声）：
     * `{"machineToken":"P1gA…","machineType":"…","machineCode":"…","accountOutcome":"success"}`。
     * 即便 `accountOutcome` 不是 success，`machineToken` / `machineType` 仍然有效（与传入的 account 字段无关）。
     */
    internal fun parseRuntimeInfoOutput(out: String): Identity? {
        val start = out.indexOf('{')
        if (start < 0) return null
        val obj = runCatching { JsonParser.parseString(out.substring(start)).asJsonObject }.getOrNull()
            ?: return null
        return fromPair(obj.str("machineToken"), obj.str("machineType"))
    }

    // ------------------------------------------------------------------ 磁盘缓存（退路）

    /** `umid-cache.json`：`{version:1, platform:"win32", arch:"x64", info:{machineToken, machineType}}`。 */
    internal fun parseUmidCache(file: File): Identity? {
        val obj = readJson(file) ?: return null
        val version = obj.get("version")?.takeIf { it.isJsonPrimitive }?.asString
        if (version != null && version != "1") return null
        val platform = obj.get("platform")?.takeIf { it.isJsonPrimitive }?.asString
        if (platform != null && !platform.equals("win32", ignoreCase = true)) return null
        val arch = obj.get("arch")?.takeIf { it.isJsonPrimitive }?.asString
        if (arch != null && arch != "x64") return null
        val info = obj.get("info")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        return fromPair(info.str("machineToken"), info.str("machineType"))
    }

    /** `machine_token.json`：`{token, type}`。 */
    internal fun parseLegacy(file: File): Identity? {
        val obj = readJson(file) ?: return null
        return fromPair(obj.str("token"), obj.str("type"))
    }

    private fun readJson(file: File): JsonObject? {
        if (!file.isFile) return null
        return runCatching { JsonParser.parseString(file.readText(Charsets.UTF_8)).asJsonObject }.getOrNull()
    }

    private fun fromPair(token: String?, type: String?): Identity? {
        // 两者都必须非空且是可放进 HTTP 头的可见 ASCII 串
        if (token.isNullOrEmpty() || type.isNullOrEmpty()) return null
        if (token.any { it.code !in 0x21..0x7e } || type.any { it.code !in 0x21..0x7e }) return null
        return Identity(token, type)
    }

    private fun JsonObject.str(key: String): String? {
        val v = get(key) ?: return null
        return if (v.isJsonPrimitive && v.asJsonPrimitive.isString) v.asString else null
    }
}
