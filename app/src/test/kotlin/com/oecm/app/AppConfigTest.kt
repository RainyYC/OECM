package com.oecm.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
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
    @TempDir
    lateinit var tmp: Path

    /**
     * 内联配置（`propertiesText`）**必须给锚点**（t76）：不给 ⇒ 相对路径会响亮失败，
     * 而这正是我们要的语义（不许退回 cwd —— 那会让"读的是哪个库"取决于站在哪）。
     */
    private fun load(
        text: String,
        env: Map<String, String> = emptyMap(),
    ): AppConfig = AppConfigLoader.load(env = env, propertiesText = text, baseDir = tmp)

    @Test
    @DisplayName("默认值都在安全一侧：设备表为空（fail-closed）、容量 1（§6.4）、审计进内存（不会偷偷落盘）")
    fun `默认值`() {
        val c = load("")
        // ⚠️ t76：默认值是**相对配置文件目录**的（不是相对 cwd）⇒ 内联配置时就是 baseDir 下。
        assertEquals(tmp.resolve("plugins"), c.pluginsDir, "插件目录默认值锚在配置目录上（不是 cwd）")
        assertNull(c.auditPath, "未配置审计路径时应当走内存（demo/测试），而不是悄悄写文件")
        assertEquals(1, c.deviceCapacity, "§6.4：默认容量必须是 1（严格串行）")
        assertEquals(4, c.maxConcurrent)
        // ★ §9.7 删除后，fail-closed 的载体换成**设备表**：空表 ⇒ 没有在册设备
        assertTrue(c.devices.isEmpty(), "默认没有任何在册设备")
        assertInstanceOf(
            com.oecm.host.device.ConnectDecision.Refused::class.java,
            com.oecm.host.device.DeviceRegistry
                .of(c.devices)
                .decide("anything", { null }),
            "空设备表必须拒绝一切目标（与删除前「空白名单拒绝一切」同一条语义）",
        )
        assertEquals(Duration.ofMinutes(10), c.sessionConfig().idleTimeout, "会话默认值来自 session 模块")
        c.sessionPendingVerification() // 不抛即可（待确认项要能被列出来）
    }

    @Test
    @DisplayName("文件读取：目录/审计/并发/容量/白名单/会话/插件配置段")
    fun `从配置文本读取`() {
        val c =
            load(
                """
                oecm.plugins.dir=/opt/oecm/plugins
                oecm.audit.path=/var/log/oecm/audit.jsonl
                oecm.scheduler.maxConcurrent=8
                oecm.scheduler.deviceCapacity=1
                session.idleTimeout=30m
                plugin.demo.checkitem.threshold=13.4
                """.trimIndent(),
            )
        assertEquals(Path.of("/opt/oecm/plugins"), c.pluginsDir)
        assertEquals(Path.of("/var/log/oecm/audit.jsonl"), c.auditPath)
        assertEquals(8, c.maxConcurrent)
        assertEquals(mapOf("plugin.demo.checkitem.threshold" to "13.4"), c.pluginRaw)
        assertEquals(Duration.ofMinutes(30), c.sessionConfig().idleTimeout)
        assertEquals(mapOf("session.idleTimeout" to "30m"), c.sessionRaw)
    }

    @Test
    @DisplayName("★★ 遗留 `admission.*` 键 ⇒ **启动失败**，且报错说清「该机制已删除」（不是静默忽略）")
    fun `admission 遗留键拒绝启动`() {
        val e =
            assertThrows(ConfigException::class.java) {
                load(
                    """
                    admission.segments=10.1.0.0/16
                    admission.vendors.HUAWEI.models=TKP1OM256
                    """.trimIndent(),
                )
            }
        val msg = e.message.orEmpty()
        assertTrue(msg.contains("已删除"), "要说清机制被删了：$msg")
        assertTrue(msg.contains("§9.7"), "要点名是哪一节：$msg")
        assertTrue(msg.contains("admission.segments"), "要列出**具体键**（运维照删即可）：$msg")
        assertTrue(msg.contains("设备表"), "要给出替代（准入面现在是设备表）：$msg")
        // ★ 反向对照：同样内容、**删掉那两个键**之后必须能正常加载
        val ok = load("""oecm.plugins.dir=/opt/oecm/plugins""")
        assertEquals(Path.of("/opt/oecm/plugins"), ok.pluginsDir)
    }

    @Test
    @DisplayName("★ 反向对照：`admission` 只是**前缀**才拒 —— 形近但不同的键（如 oecm.admissionMode）不受影响")
    fun `不是无条件拒绝含 admission 字样的键`() {
        val c = load("""plugin.demo.admissionMode=strict""")
        assertEquals(mapOf("plugin.demo.admissionMode" to "strict"), c.pluginRaw)
    }

    @Test
    @DisplayName("环境变量覆盖文件（容器部署的前提），且两者都能被 config show 说清来源")
    fun `环境变量优先级`() {
        val c =
            AppConfigLoader.load(
                // ⚠️ t76：内联配置也要给锚点（默认值现在锚在配置目录上，不再落 cwd）。
                baseDir = tmp,
                env =
                    mapOf(
                        "OECM_PLUGINS_DIR" to "/env/plugins",
                        "OECM_MAX_CONCURRENT" to "2",
                        "OECM_AUDIT_PATH" to "memory",
                    ),
                propertiesText =
                    """
                    oecm.plugins.dir=/file/plugins
                    oecm.scheduler.maxConcurrent=9
                    oecm.audit.path=/file/audit.jsonl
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
        val offenders =
            listOf(
                "oecm.device.password=hunter2",
                "device.secret=abc",
                "oecm.apiKey=xyz",
                "some.credential=1",
                "private-key=/etc/key",
            )
        for (line in offenders) {
            val e = runCatching { load(line) }.exceptionOrNull()
            assertInstanceOf(ConfigException::class.java, e, "「$line」应当被拒：$e")
            assertTrue(e!!.message!!.contains("§9.2"), "拒绝消息要引 §9.2：${e.message}")
        }
        // 反例：名字里没有凭据语义的键不受影响（避免把规则写得过宽而误伤配置）
        load("oecm.plugins.dir=/ok")
    }

    @Test
    @DisplayName("非法数值在启动期被拒（不进入『带着错配置跑起来』的状态）")
    fun `非法数值被拒`() {
        assertInstanceOf(
            ConfigException::class.java,
            runCatching {
                load("oecm.scheduler.maxConcurrent=abc")
            }.exceptionOrNull(),
        )
        assertInstanceOf(
            ConfigException::class.java,
            runCatching { load("oecm.scheduler.maxConcurrent=0") }.exceptionOrNull(),
        )
        assertInstanceOf(
            ConfigException::class.java,
            runCatching { load("oecm.scheduler.deviceCapacity=0") }.exceptionOrNull(),
        )
        assertInstanceOf(
            ConfigException::class.java,
            runCatching { load("oecm.demo.port=not-a-number") }.exceptionOrNull(),
        )
        // 指定了不存在的配置文件 → 也是启动期失败（打错路径不该被当成"用默认值跑"）
        assertInstanceOf(
            ConfigException::class.java,
            runCatching {
                AppConfigLoader.load(
                    configPath = Path.of("/definitely/not/here-${System.nanoTime()}.properties"),
                )
            }.exceptionOrNull(),
        )
    }

    @Test
    @DisplayName("★ 巡检前置哨兵开关：默认开（产品决定）；只认 true/false，别的一律启动期拒绝")
    fun `sentry startOnInspection`() {
        // ① 默认 = 开。产品决定是"触发巡检就打一遍哨兵光"，缺省必须是它，
        //    否则"没配"会静默退化成"不触发"，而 #9 读到的就是旧值。
        assertTrue(load("").sentryStartOnInspection, "默认必须是开")

        // ② 显式关掉（行为与没有该功能时一致）
        assertFalse(load("oecm.sentry.startOnInspection=false").sentryStartOnInspection)
        // ③ 显式打开（大小写不敏感，这是运维手写配置时的常态）
        assertTrue(load("oecm.sentry.startOnInspection=TRUE").sentryStartOnInspection)

        // ④ 不是 true/false 一律拒绝：这是一条**写路径**（会往设备写 sentry-state=START），
        //    猜 yes/1/on 的语义，猜错的形态是"我配了却发现它按默认跑"。
        listOf("yes", "1", "on", "enabled", "是").forEach { bad ->
            val ex = runCatching { load("oecm.sentry.startOnInspection=$bad") }.exceptionOrNull()
            assertInstanceOf(
                ConfigException::class.java,
                ex,
                "'$bad' 必须被拒（不能静默按默认跑）：$ex",
            )
            assertTrue(
                ex!!.message!!.contains(ConfigKeys.SENTRY_START_ON_INSPECTION),
                "错误消息要点名是哪个键：${ex.message}",
            )
        }
    }

    @Test
    @DisplayName("未知键被忽略（前向兼容：新增键不该让旧版本起不来）")
    fun `未知键被忽略`() {
        val c = load("future.key=1\nanother.unknown=x")
        assertEquals(tmp.resolve("plugins"), c.pluginsDir)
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
        // 运维写的：oecm.plugins.dir=C:\net\oecm\plugins
        // Properties 解析出：C:<LF>etoecmplugins —— 值里混进了一个真换行（`\o`/`\p` 未知 ⇒ 反斜杠被丢掉）
        //
        // ⚠️⚠️ 示例里的 `net` 是「**按含哪个转义来挑**，不是按项目名挑」：
        //    这条路径原来是「品牌名当目录名」的形态 —— 它之所以能触发本防线，
        //    **只是因为旧品牌名恰好以 n 开头**、凑出了 `\n`。
        //    凑出了 `\n`。改名之后它变成 `C:\oecm\plugins`：`\o` 是**未知转义**，
        //    Properties 只是静默把反斜杠丢掉，值里**没有**控制字符 ⇒ 这道防线**不再响**。
        //    本次是「用例变红」发现的（不幸中的万幸）；换名字时若碰巧落到别的已知转义上，
        //    它就会**静默通过** —— 那才是真正坏的形态。
        //    ⇒ 教训：测试夹具里的路径不要借项目名的「巧合」，要显式挑转义。
        val e =
            assertThrows(ConfigException::class.java) {
                load("oecm.plugins.dir=C:\\net\\oecm\\plugins")
            }
        assertTrue(e.message!!.contains("控制字符"), "原因要说清是控制字符：${e.message}")
        assertTrue(e.message!!.contains("正斜杠"), "要给可执行的出路（正斜杠）：${e.message}")
    }

    @Test
    @DisplayName("★ 反斜杠路径被转义吃坏 ⇒ 拒绝（\\t 变真制表符）")
    fun `反斜杠路径被转义吃坏时拒绝_制表符`() {
        assertThrows(ConfigException::class.java) {
            load("oecm.plugins.dir=C:\\temp\\x")
        }
    }

    @Test
    @DisplayName("正斜杠路径照常可用（这就是给 Windows 运维的建议，必须真的能走通）")
    fun `正斜杠路径可用`() {
        val c = load("oecm.plugins.dir=C:/oecm/plugins")
        // ⚠️ t76：**Linux 上 `C:/...` 不是绝对路径**（它不是以 `/` 开头）⇒ 会被锚到配置目录下；
        //    Windows 上它是绝对路径 ⇒ 原样。判据是"值本身没被 properties 吃掉"，故按下式断言。
        val windows = Path.of("C:/oecm/plugins")
        assertEquals(if (windows.isAbsolute) windows else tmp.resolve(windows), c.pluginsDir)
    }

    @Test
    @DisplayName("转义后的反斜杠也照常可用（properties 的正当写法，不该被误杀）")
    fun `转义反斜杠可用`() {
        // properties 里写 C:\\oecm\\plugins（双反斜杠）→ 解析出 C:\oecm\plugins
        val c = load("oecm.plugins.dir=C:\\\\oecm\\\\plugins")
        // ⚠️ t76：解析出的值仍是 `C:\oecm\plugins`（properties 没吃掉反斜杠）；
        //    Linux 上它不是绝对路径 ⇒ 被锚到配置目录下。故断言"锚定后仍以该值结尾"。
        assertTrue(
            c.pluginsDir.toString().endsWith("C:\\oecm\\plugins"),
            "值本身必须完好（只是被锚定）：${c.pluginsDir}",
        )
    }
}
