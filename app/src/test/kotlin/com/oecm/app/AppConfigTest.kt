package com.nmlite.app

import com.nmlite.host.whitelist.AdmissionDecision
import com.nmlite.host.whitelist.AdmissionRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Duration

/**
 * 启动配置：默认值、来源优先级、以及"§9.2 凭据不入配置"这条**可执行**约束。
 *
 * ⚠️ 本组测试的重点不是"解析器能读 key=value"（那是 JDK 的事），
 *    而是三条**语义**：
 *      1. 缺省值必须是安全的那一侧（空白名单 = 拒绝一切；容量 1 = 严格串行）
 *      2. 环境变量覆盖文件（容器部署的前提）
 *      3. 配置里出现凭据 → 启动失败（不是警告：警告会被忽略，而泄漏是不可逆的）
 */
class AppConfigTest {

    private fun load(text: String, env: Map<String, String> = emptyMap()): AppConfig =
        AppConfigLoader.load(env = env, propertiesText = text)

    @Test
    @DisplayName("默认值都在安全一侧：白名单 fail-closed、容量 1（§6.4）、审计进内存（不会偷偷落盘）")
    fun `默认值`() {
        val c = load("")
        assertEquals(Path.of("plugins"), c.pluginsDir)
        assertNull(c.auditPath, "未配置审计路径时应当走内存（demo/测试），而不是悄悄写文件")
        assertEquals(1, c.deviceCapacity, "§6.4：默认容量必须是 1（严格串行）")
        assertEquals(4, c.maxConcurrent)
        assertTrue(c.admission.isEmpty)
        // ★ 空白名单 = denyAll = **拒绝一切**（误配必须表现为连不上，而不是全放行）
        assertInstanceOf(
            AdmissionDecision.IpNotAllowed::class.java,
            c.admission.toWhitelist().preCheck("10.1.0.1"),
        )
        assertInstanceOf(
            AdmissionDecision.IpNotAllowed::class.java,
            c.admission.toWhitelist().admit(AdmissionRequest("10.1.0.1", "huawei", "TKP1OM256")),
            "空白名单时即使厂商/型号都对也必须拒绝",
        )
        assertEquals(Duration.ofMinutes(10), c.sessionConfig().idleTimeout, "会话默认值来自 session 模块")
        c.sessionPendingVerification() // 不抛即可（待确认项要能被列出来）
    }

    @Test
    @DisplayName("文件读取：目录/审计/并发/容量/白名单/会话/插件配置段")
    fun `从配置文本读取`() {
        val c = load(
            """
            nmlite.plugins.dir=/opt/nmlite/plugins
            nmlite.audit.path=/var/log/nmlite/audit.jsonl
            nmlite.scheduler.maxConcurrent=8
            nmlite.scheduler.deviceCapacity=1
            admission.segments=10.1.0.0/16, 10.2.3.0/24
            admission.vendors.HUAWEI.models=TKP1OM256,TKP1OMC
            session.idleTimeout=30m
            plugin.demo.checkitem.threshold=13.4
            """.trimIndent(),
        )
        assertEquals(Path.of("/opt/nmlite/plugins"), c.pluginsDir)
        assertEquals(Path.of("/var/log/nmlite/audit.jsonl"), c.auditPath)
        assertEquals(8, c.maxConcurrent)
        assertEquals(listOf("10.1.0.0/16", "10.2.3.0/24"), c.admission.segments)
        assertEquals(mapOf("huawei" to listOf("TKP1OM256", "TKP1OMC")), c.admission.vendors, "厂商键应归一化为小写")
        assertEquals(mapOf("plugin.demo.checkitem.threshold" to "13.4"), c.pluginRaw)
        assertEquals(Duration.ofMinutes(30), c.sessionConfig().idleTimeout)
        assertEquals(mapOf("session.idleTimeout" to "30m"), c.sessionRaw)

        // 白名单真的生效：段内放行、段外拒绝
        val wl = c.admission.toWhitelist()
        assertEquals(AdmissionDecision.IpAllowed, wl.preCheck("10.1.5.5"))
        assertInstanceOf(AdmissionDecision.IpNotAllowed::class.java, wl.preCheck("10.3.0.1"))
        assertEquals(
            AdmissionDecision.Admitted,
            wl.admit(AdmissionRequest("10.1.5.5", "HUAWEI", "TKP1OM256")),
            "厂商大小写归一 + 型号精确匹配（与 DeviceWhitelist 的口径一致）",
        )
    }

    @Test
    @DisplayName("环境变量覆盖文件（容器部署的前提），且两者都能被 config show 说清来源")
    fun `环境变量优先级`() {
        val c = AppConfigLoader.load(
            env = mapOf(
                "NMLITE_PLUGINS_DIR" to "/env/plugins",
                "NMLITE_MAX_CONCURRENT" to "2",
                "NMLITE_AUDIT_PATH" to "memory",
            ),
            propertiesText = """
            nmlite.plugins.dir=/file/plugins
            nmlite.scheduler.maxConcurrent=9
            nmlite.audit.path=/file/audit.jsonl
            """.trimIndent(),
        )
        assertEquals(Path.of("/env/plugins"), c.pluginsDir)
        assertEquals(2, c.maxConcurrent)
        assertNull(c.auditPath, "audit.path=memory 是显式的『不落盘』")
        assertTrue(c.source.contains("环境"), "来源里应当体现环境变量参与：${c.source}")
    }

    @Test
    @DisplayName("★ §9.2：配置文件里出现凭据类键 → 启动失败（不是警告）")
    fun `凭据不得进配置文件`() {
        val offenders = listOf(
            "nmlite.device.password=hunter2",
            "device.secret=abc",
            "nmlite.apiKey=xyz",
            "some.credential=1",
            "private-key=/etc/key",
        )
        for (line in offenders) {
            val e = runCatching { load(line) }.exceptionOrNull()
            assertInstanceOf(ConfigException::class.java, e, "「$line」应当被拒：$e")
            assertTrue(e!!.message!!.contains("§9.2"), "拒绝消息要引 §9.2：${e.message}")
        }
        // 反例：名字里没有凭据语义的键不受影响（避免把规则写得过宽而误伤配置）
        load("nmlite.plugins.dir=/ok")
    }

    @Test
    @DisplayName("非法数值在启动期被拒（不进入『带着错配置跑起来』的状态）")
    fun `非法数值被拒`() {
        assertInstanceOf(ConfigException::class.java, runCatching { load("nmlite.scheduler.maxConcurrent=abc") }.exceptionOrNull())
        assertInstanceOf(ConfigException::class.java, runCatching { load("nmlite.scheduler.maxConcurrent=0") }.exceptionOrNull())
        assertInstanceOf(ConfigException::class.java, runCatching { load("nmlite.scheduler.deviceCapacity=0") }.exceptionOrNull())
        assertInstanceOf(ConfigException::class.java, runCatching { load("nmlite.demo.port=not-a-number") }.exceptionOrNull())
        // 指定了不存在的配置文件 → 也是启动期失败（打错路径不该被当成"用默认值跑"）
        assertInstanceOf(
            ConfigException::class.java,
            runCatching { AppConfigLoader.load(configPath = Path.of("/definitely/not/here-${System.nanoTime()}.properties")) }
                .exceptionOrNull(),
        )
    }

    @Test
    @DisplayName("未知键被忽略（前向兼容：新增键不该让旧版本起不来）")
    fun `未知键被忽略`() {
        val c = load("future.key=1\nanother.unknown=x")
        assertEquals(Path.of("plugins"), c.pluginsDir)
    }

    // ========================================================================
    // ⚠️⚠️ Windows 上真实踩到的坑：properties 的【反斜杠转义】
    //
    // java.util.Properties.load 把 `\` 当转义引导符。运维在 app.properties 里写
    // 一个 Windows 路径，值会被改坏，而**没有任何错误**——症状是"插件 0 个"。
    // 故这里把"值里含控制字符"当配置错误直接拒绝。
    //
    // 下面故意用【真实的】Windows 路径字面量，而不是"造一个控制字符"——
    // 前者才是运维会写的东西，也才证明这道防线拦的是真问题。
    // ========================================================================

    @Test
    @DisplayName("★ Windows 反斜杠路径被转义吃坏 ⇒ 拒绝而非静默用错值（\\n 变真换行）")
    fun `反斜杠路径被转义吃坏时拒绝`() {
        // 运维写的：nmlite.plugins.dir=C:\nmlite\plugins
        // Properties 解析出：C:<LF>mliteplugins  —— 值里混进了一个真换行
        val e = assertThrows(ConfigException::class.java) {
            load("nmlite.plugins.dir=C:\\nmlite\\plugins")
        }
        assertTrue(e.message!!.contains("控制字符"), "原因要说清是控制字符：${e.message}")
        assertTrue(e.message!!.contains("正斜杠"), "要给可执行的出路（正斜杠）：${e.message}")
    }

    @Test
    @DisplayName("★ 反斜杠路径被转义吃坏 ⇒ 拒绝（\\t 变真制表符）")
    fun `反斜杠路径被转义吃坏时拒绝_制表符`() {
        assertThrows(ConfigException::class.java) {
            load("nmlite.plugins.dir=C:\\temp\\x")
        }
    }

    @Test
    @DisplayName("正斜杠路径照常可用（这就是给 Windows 运维的建议，必须真的能走通）")
    fun `正斜杠路径可用`() {
        val c = load("nmlite.plugins.dir=C:/nmlite/plugins")
        assertEquals(Path.of("C:/nmlite/plugins"), c.pluginsDir)
    }

    @Test
    @DisplayName("转义后的反斜杠也照常可用（properties 的正当写法，不该被误杀）")
    fun `转义反斜杠可用`() {
        // properties 里写 C:\\nmlite\\plugins（双反斜杠）→ 解析出 C:\nmlite\plugins
        val c = load("nmlite.plugins.dir=C:\\\\nmlite\\\\plugins")
        assertEquals("C:\\nmlite\\plugins", c.pluginsDir.toString())
    }
}
