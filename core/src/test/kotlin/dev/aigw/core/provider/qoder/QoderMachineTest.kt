package dev.aigw.core.provider.qoder

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** QoderMachine：设备身份（Cosy-MachineToken / Cosy-MachineType）各来源的解析与定位。 */
class QoderMachineTest {

    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("qoder-machine-test").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun write(dir: File, rel: String, text: String): File {
        val f = File(dir, rel)
        f.parentFile.mkdirs()
        f.writeText(text, Charsets.UTF_8)
        return f
    }

    @Test
    fun `umid-cache 解析与平台校验`() {
        withTempDir { dir ->
            val ok = write(
                dir, "umid-cache.json",
                """{"version":1,"environment":0,"platform":"win32","arch":"x64","info":{"machineToken":"P1gAtk-Token","machineType":"2521abcd","machineCode":"ef12"}}""",
            )
            assertEquals(QoderMachine.Identity("P1gAtk-Token", "2521abcd"), QoderMachine.parseUmidCache(ok))

            val v2 = write(dir, "v2.json", """{"version":2,"info":{"machineToken":"a","machineType":"b"}}""")
            assertNull(QoderMachine.parseUmidCache(v2), "非 version 1 不认")

            val linux = write(dir, "linux.json", """{"version":1,"platform":"linux","arch":"x64","info":{"machineToken":"a","machineType":"b"}}""")
            assertNull(QoderMachine.parseUmidCache(linux), "别的平台的文件不用")

            val arm = write(dir, "arm.json", """{"version":1,"platform":"win32","arch":"arm64","info":{"machineToken":"a","machineType":"b"}}""")
            assertNull(QoderMachine.parseUmidCache(arm), "别的架构的文件不用")

            val noType = write(dir, "notype.json", """{"version":1,"info":{"machineToken":"a"}}""")
            assertNull(QoderMachine.parseUmidCache(noType), "缺 machineType 不能发半个头")

            val bad = write(dir, "bad.json", """{"version":1,"info":{"machineToken":"has space","machineType":"b"}}""")
            assertNull(QoderMachine.parseUmidCache(bad), "含空格的 token 不能放进 HTTP 头")

            assertNull(QoderMachine.parseUmidCache(File(dir, "missing.json")))
        }
    }

    @Test
    fun `旧版 machine_token 解析`() {
        withTempDir { dir ->
            val ok = write(dir, "machine_token.json", """{"token":"tok-1","type":"typ-1","updateAt":1774862945355}""")
            assertEquals(QoderMachine.Identity("tok-1", "typ-1"), QoderMachine.parseLegacy(ok))
            assertNull(QoderMachine.parseLegacy(write(dir, "a.json", """{"token":"tok-1"}""")))
            assertNull(QoderMachine.parseLegacy(write(dir, "b.json", """not json""")))
        }
    }

    @Test
    fun `runtime-info 输出解析`() {
        val out = "some warning line\n{\"machineToken\":\"P1gA\",\"machineType\":\"3582\",\"machineCode\":\"c1ec\",\"accountOutcome\":\"success\"}\n"
        assertEquals(QoderMachine.Identity("P1gA", "3582"), QoderMachine.parseRuntimeInfoOutput(out))
        // accountOutcome 非 success 时 token/type 依然有效（与传入的 account 字段无关）
        val invalidInput = """{"machineToken":"P1gA","machineType":"3582","accountOutcome":"invalid_input"}"""
        assertEquals(QoderMachine.Identity("P1gA", "3582"), QoderMachine.parseRuntimeInfoOutput(invalidInput))
        assertNull(QoderMachine.parseRuntimeInfoOutput("no json here"))
        assertNull(QoderMachine.parseRuntimeInfoOutput("""{"machineToken":"P1gA"}"""))
    }

    @Test
    fun `定位 runtime-info 兼容新旧两种布局并跳过半安装目录`() {
        withTempDir { home ->
            assertNull(QoderMachine.findRuntimeInfoExecutable(home), "什么都没装 → null")

            // 旧版布局：.bin/umid-<platform>-<hash>/runtime-info.exe（本机 Qoder CN 即此形态）
            val legacy = write(home, ".qoder-cn/.bin/umid-win32-x64-48d1294f147c9d89/runtime-info.exe", "stub")
            assertEquals(legacy.absoluteFile, QoderMachine.findRuntimeInfoExecutable(home)?.absoluteFile)

            // 国际版 .qoder 只有空的 .bin（半安装残留）：应继续看下一个数据目录
            File(home, ".qoder/.bin").mkdirs()
            assertEquals(legacy.absoluteFile, QoderMachine.findRuntimeInfoExecutable(home)?.absoluteFile)

            // 新版布局：可执行文件直接在 .bin/ 下，带 hex 后缀
            val named = write(home, ".qoder/.bin/runtime-info-win32-x64-abcdef0123456789.exe", "stub")
            assertEquals(named.absoluteFile, QoderMachine.findRuntimeInfoExecutable(home)?.absoluteFile)

            // 名字不规范的（非 hex 后缀）不算
            withTempDir { h2 ->
                write(h2, ".qoder/.bin/runtime-info-win32-x64-nothex.exe", "stub")
                assertNull(QoderMachine.findRuntimeInfoExecutable(h2))
                assertTrue(h2.listFiles()!!.isNotEmpty())
                assertNotNull(h2)
            }
        }
    }
}
