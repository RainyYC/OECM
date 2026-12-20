/*
 * OECM — app (test)
 * ★★ 验收：把**独立假设备**当成真设备接上去（`serve --check=<id>`，**不加 `--mock`**）
 *
 * ============================================================================
 * 【这条通路与 `--mock` 的区别，正是本组用例存在的全部理由】
 *
 * `check run --mock` 在**进程内**起假设备，并且把信任锚换成 `InsecureAcceptAnyHostKey`
 * （因为内存主机密钥每次启动都变，压根没法定指纹）。于是那条路尽管也能跑出报告，
 * 却**证明不了**"档案 → 准入 → 真实信任锚 → 取数 → 报告"这条完整链路——
 * 而用户在外网调 UI 效果时看的正是它。
 *
 * 本组的世界完全不同：假设备是**独立程序形态**（主机密钥落盘、凭据真校验、场景数据），
 * 档案**完全按真机配**（把对端指纹写进**设备表**那台设备的信任锚里，见 [DeviceFixtures.seed]；
 * ⚠️ 早先这里写的是配置键 `devices.MOCK1.hostKey.fingerprints=<指纹>` ——
 *    那条"配置里的设备"路径已被删除，遗留键会**响亮失败**，故注释也一并更新），
 * 命令里**没有 `--mock`**。于是：
 *   · 报告能出来 ⇒ 真实信任锚 + 真实 SSH + 真取数这条路是通的；
 *   · ★ 反过来把指纹写错 ⇒ **连不上、产不出报告** ⇒ 证明那个锚**是真的在校验**，
 *     而不是"恰好谁都能连"。
 * 后一条是前一条的对照：没有它，"能跑出报告"也可能只是"校验被绕过了"。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.mockdevice.MockDeviceHandle
import com.oecm.mockdevice.MockScenarios
import com.oecm.mockdevice.startMockDevice
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.nio.file.Files
import java.nio.file.Path

@DisplayName("★ 独立假设备：serve --check（不加 --mock）→ 真报告 + 真实指纹信任锚")
@Timeout(300)
class StandaloneMockAcceptanceTest {
    private val dir: Path = CheckFixtures.tempDir("oecm-standalone-")
    private var device: MockDeviceHandle? = null

    @AfterEach
    fun tearDown() {
        device?.let { runCatching { it.close() } }
        CheckFixtures.deleteTree(dir)
    }

    /**
     * 起一台"独立程序形态"的假设备：场景 + 落盘主机密钥 + 真凭据。
     *
     * ⚠️ 与命令行 `mock-device --scenario … --host-key …` 起的是**同一个** [startMockDevice]
     *    （进程内起便于断言；独立进程的等价性由 mock-device 自己的端到端用例钉住）。
     */
    private fun startStandalone(
        scenario: String = "real-field",
        keyFile: String = "hostkey.ser",
        port: Int = 0,
        username: String = "mockuser",
        password: String = "mockpass",
    ): MockDeviceHandle {
        val d =
            startMockDevice(
                MockScenarios.of(scenario).config(
                    port = port,
                    username = username,
                    password = password,
                    hostKeyPath = dir.resolve(keyFile),
                ),
            )
        device = d
        return d
    }

    /** 完全按真机配的档案（**信任锚 = 对端指纹**；凭据走环境变量注入，与 README 的配方一致）。 */
    private fun writeDeviceConfig(
        fingerprint: String,
        port: Int,
    ): Path {
        val plugins = dir.resolve("plugins")
        CheckFixtures.installAllPlugins(plugins)
        val checksYaml = CheckFixtures.writeChecksYaml(dir)
        val cfg = dir.resolve("app.properties")
        // ★ t80：设备进**设备表**、凭据进 **0600 凭据库**（`credential.env` 那条形态已删除）。
        //   ⚠️ 这里必须是**文件**：本用例把 serve 当**子进程**跑，内存里的凭据它看不到。
        DeviceFixtures.seed(dir, "MOCK1", host = "127.0.0.1", port = port, fingerprint = fingerprint)
        val credentialsFile = dir.resolve("oecm-credentials.tsv")
        Files.writeString(
            credentialsFile,
            "MOCK1\tmockuser\tmockpass\n",
            java.nio.file.StandardOpenOption.CREATE,
            java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
        )
        Files.setPosixFilePermissions(
            credentialsFile,
            java.nio.file.attribute.PosixFilePermissions
                .fromString("rw-------"),
        )
        val lines =
            listOf(
                "oecm.plugins.dir=" + plugins.asPropsValue(),
                "oecm.checks.config=" + checksYaml.asPropsValue(),
            )
        Files.write(cfg, (lines.joinToString("\n") + "\n").toByteArray())
        return cfg
    }

    private fun credentialsEnv(): Map<String, String> =
        mapOf(
            "OECM_DEVICE_MOCK1_USERNAME" to "mockuser",
            "OECM_DEVICE_MOCK1_PASSWORD" to "mockpass",
        )

    private data class Run(
        val code: Int,
        val out: String,
        val err: String,
    )

    private fun serveCheck(cfg: Path): Run {
        val lines = ArrayList<String>()
        val errors = ArrayList<String>()
        val code =
            AppMain.run(
                // ★ 注意：**没有 --mock**
                arrayOf("--config=${cfg.asPropsValue()}", "serve", "--check=MOCK1", "--wait-millis=0"),
                env = credentialsEnv(),
                out = { lines += it },
                err = { errors += it },
            )
        return Run(code, lines.joinToString("\n"), errors.joinToString("\n"))
    }

    /** 报告里某个检查项那一节（从 `[id]` 行到下一个 `[` 行）。 */
    private fun block(
        text: String,
        id: String,
    ): String = text.substringAfter("[$id] ", "").substringBefore("\n[")

    // ========================================================================

    @Test
    @DisplayName("★★ 验收：serve --check=MOCK1（不加 --mock）拿到真报告，计划内十一项参与、退化为零")
    fun `standalone device produces a real report`() {
        val dev = startStandalone()
        val cfg = writeDeviceConfig(dev.hostKeyFingerprint, dev.port)

        val run = serveCheck(cfg)
        assertEquals(0, run.code, "serve 在有报告时应进入常驻并正常退出：${run.err}")
        assertTrue(run.out.contains("已跑      : 11"), "计划内十一项（含已启用的 #7/#8/#9）都应跑出结论：\n${run.out.takeLast(4000)}")
        assertTrue(run.out.contains("已启动=[plugin-checkitem"), "插件应由真实例装载（不是空转）：${run.out.take(600)}")
        // 计划内 11 项全有实现（t22 补齐 #7）⇒ **没有** notRun 项（不再是"跑失败了"那种形态）。
        // #12 已按产品裁决移出计划，不该再出现在未跑里。
        assertTrue(run.out.contains("未跑：0"), run.out.takeLast(300))
        assertFalse(run.out.contains("[12]"), "#12 已移出计划，报告里不许出现：${run.out.takeLast(400)}")
        // ★ 独立程序的取数走的是**四次固定 RPC**，与真机一致
        assertTrue(run.err.isEmpty(), "不该有错误输出：${run.err}")
    }

    @Test
    @DisplayName("★★ 对照：把指纹写错 ⇒ **产不出报告**（证明信任锚是真的在校验，不是谁都放行）")
    fun `wrong fingerprint is refused`() {
        val dev = startStandalone()
        // 一个"看起来合法但不是对端"的指纹（用另一个临时主机密钥的指纹）
        val wrong = startStandalone(keyFile = "hostkey-other.ser", port = 0).hostKeyFingerprint
        assertNotEquals(dev.hostKeyFingerprint, wrong)
        val cfg = writeDeviceConfig(wrong, dev.port)

        val run = serveCheck(cfg)

        assertFalse(run.out.contains("[3] "), "指纹不匹配时**不该**产出报告：\n${run.out.takeLast(2000)}")
        assertNotEquals(0, run.code, "没能产出报告 ⇒ serve 不该正常退出")
        val all = run.out + run.err
        assertTrue(all.contains("指纹"), "拒绝原因要指向**对端身份**：\n${all.takeLast(2000)}")
        assertTrue(
            all.contains("无法产出结论") || all.contains("未能产出报告"),
            "要说清'没有结论'，而不是给一份半成品报告：\n${all.takeLast(2000)}",
        )
    }

    @Test
    @DisplayName("★★ 场景→报告：real-field 的 #3 **零 FAIL**（126↔126 的集合关系治好了 126 条误报）")
    fun `real field fixes the false alarms`() {
        val dev = startStandalone(scenario = "real-field")
        val run = serveCheck(writeDeviceConfig(dev.hostKeyFingerprint, dev.port))

        val c3 = block(run.out, "3")
        assertTrue(c3.contains("284 条结论"), "#3 的候选集是 284 个光口：$c3")
        assertTrue(
            c3.contains("PASS=276 SKIPPED_ROLE=8"),
            "现场形态下 #3 应当**没有一条 FAIL**（126 个已布纤口全 PASS）：$c3",
        )
        assertFalse(c3.contains("✗ FAIL"), "#3 不该有 FAIL 结论（这正是本场景要演示的）：$c3")
        // 判据形态与理由要看得见
        assertTrue(run.out.contains("[判据 3] 判据 kind=power_by_fiber_presence"), run.out.takeLast(2000))
    }

    @Test
    @DisplayName("★★ 场景→报告：#11 范围收窄的算术（现场 topologies=126 ⇒ 126 在用 + 158 跳过 = 284）")
    fun `real field shows usage observations`() {
        val dev = startStandalone(scenario = "real-field")
        val run = serveCheck(writeDeviceConfig(dev.hostKeyFingerprint, dev.port))

        val c11 = block(run.out, "11")
        // ★★ 范围口径（用户裁决）：只检查已在用的口，而"已在用" = **在布纤登记（topologies）中**
        //    （本项只读这一个数据源；`links`/`components` 不参与判定）。
        //    现场 126 口有布纤登记、links=0 ⇒ **126 条观测 + 158 条跳过 = 284 个候选口**
        //    （收窄的算术必须成立，否则有口"消失"了）。
        assertTrue(c11.contains("OBSERVED=126"), "#11 只检查已在用的口（现场 126 口有登记）：$c11")
        assertTrue(c11.contains("SKIPPED_UNUSED=158"), "其余 158 个真·空口要**可见地**跳过：$c11")
        assertFalse(
            c11.contains("SKIPPED_ROLE="),
            "★ 空口不得再混进 SKIPPED_ROLE（否则运维按角色筛选时会连空口一起捞出来）：$c11",
        )
        assertFalse(c11.contains("✗ FAIL"), "#11 缺省不判故障：$c11")
        assertTrue(
            c11.contains("· OBSERVED PORT-1-1-1：IN_REGISTRY"),
            "在布纤登记中（现场 126 口的形态）要看得见：$c11",
        )
        // ⚠️ 观测行只可能是 IN_REGISTRY（本项只有一个事实）：
        //    "已布纤且已有交叉 / 已布纤但无交叉"这组区分随五个复合取值一起删除（用户裁决）。
        assertTrue(
            c11.lines().filter { it.contains("· OBSERVED ") }.all { it.contains("：IN_REGISTRY") },
            "观测行只可能是 IN_REGISTRY：$c11",
        )
        // ⚠️ 旧词汇**不得复活**（PATCHED_* / UNPATCHED* 五个复合取值已整体删除）。
        //    这是"不该出现的东西没出现"的对照：报告里只剩下登记这一个事实的读法。
        assertFalse(
            c11.contains("PATCHED_") || c11.contains("UNPATCHED"),
            "旧的复合观测词汇已删除，不得复活：$c11",
        )
        assertTrue(
            c11.contains("284 条结论"),
            "候选集仍覆盖全部 284 个光口（跳过的也在报告里，只是不逐条列）：$c11",
        )
        assertTrue(run.out.contains("[判据 11] 判据 kind=present_in_topologies"), run.out.takeLast(2000))
    }

    @Test
    @DisplayName("★ 主机密钥持久化：同一路径重启后**身份不变**，档案里的指纹一行都不用改")
    fun `identity survives a restart`() {
        // ⚠️ 用**固定端口**重启：`port=0` 每次会分到不同的端口，那样"档案没变"就被端口变化掩盖了
        //    （第一版就是这么错的：第二次连的是旧端口，报"连接被拒绝"）。
        val port = freePort()
        val first = startStandalone(keyFile = "persist.ser", port = port)
        val fingerprint = first.hostKeyFingerprint
        val cfg = writeDeviceConfig(fingerprint, port)
        val firstRun = serveCheck(cfg)
        assertEquals(0, firstRun.code, "第一次应当能跑：${firstRun.err}")
        first.close()

        // 重启：同一密钥路径 + 同一端口 + **同一份档案**（指纹没变，故档案不用改）
        val second = startStandalone(keyFile = "persist.ser", port = port)
        try {
            assertEquals(fingerprint, second.hostKeyFingerprint)
            val run = serveCheck(cfg)
            assertEquals(0, run.code, "重启后仍然应当能跑（这也是「不用每次改信任锚」的证据）：${run.err}")
            assertTrue(run.out.contains("[3] "), run.out.takeLast(1500))
        } finally {
            second.close()
        }
    }

    /**
     * #11 的**两种形态**都要看得见：有登记（逐条 `OBSERVED` + `IN_REGISTRY`）与
     * 没登记（逐条 `SKIPPED_UNUSED` + `NOT_IN_REGISTRY`；CLI 只给计数，逐条明细在
     * JSON/面板里）。
     *
     * ⚠️ 本用例曾是"五种形态都看得见 + 矛盾形态 UNPATCHED_BUT_CROSSED"的关键验收；
     *    用户裁决后那五种形态整体删除，故它改钉**两种**，并把那次反转本身钉住
     *    （"无登记却有交叉"现在归入未使用）。
     */
    @Test
    @DisplayName("★★★ sample 场景：#11 的两种形态都看得见，且「无登记却有交叉」已按用户裁决归入未使用")
    fun `observation categories are both visible with a small scenario`() {
        val dev = startStandalone(scenario = "sample")
        val run = serveCheck(writeDeviceConfig(dev.hostKeyFingerprint, dev.port))

        val c11 = block(run.out, "11")
        // ① 有布纤登记（sample 的 topologies 有 5 条）⇒ 逐条观测，取值只可能是 IN_REGISTRY
        assertTrue(c11.contains("OBSERVED=5"), "有登记的 5 个口应逐条观测：$c11")
        assertTrue(c11.contains("· OBSERVED PORT-1-1-1：IN_REGISTRY"), "观测形态要看得见：$c11")
        assertTrue(
            c11.lines().filter { it.contains("· OBSERVED ") }.all { it.contains("：IN_REGISTRY") },
            "观测行只可能是 IN_REGISTRY：$c11",
        )
        // ② 不在登记里 ⇒ 范围跳过，且**计数可见**（CLI 不逐条列跳过，避免刷屏）：
        //    sample 的 12 个候选口里有 7 个不在登记里；它们逐条的 `actual=NOT_IN_REGISTRY`
        //    在 JSON/面板与插件侧结果里（由 PortUsageCheckTest 钉住）。
        assertTrue(c11.contains("SKIPPED_UNUSED=7"), "没登记的 7 个口要**可见地**跳过：$c11")
        // ★★★ 本笔的**关键反转**（用户裁决，不是缺陷）：sample 里 `PORT-1-1-SR1`
        //      **没有布纤登记、却有交叉**。旧口径把它当"矛盾形态"（UNPATCHED_BUT_CROSSED）
        //      留在范围内、逐条打印并要求带"矛盾形态"字样；按新口径
        //      「只按本项自己声明的数据源判」，没有登记就是**未使用** ⇒ SKIPPED_UNUSED
        //      （它就在上面那 7 条里，不再作为观测形态出现）。
        //      ⚠️ 这条断言**取代**旧口径那条「矛盾形态必须仍在报告里」：同一条口的结论
        //        按用户裁决反转，而不是场景配错了。
        assertFalse(
            c11.contains("· OBSERVED PORT-1-1-SR1"),
            "★ 无登记却有交叉不再算「在用」（交叉不影响本项的任何结论）：$c11",
        )
        // ③ 旧词汇不得复活：五个复合取值（PATCHED_* / UNPATCHED*）已整体删除
        assertFalse(
            c11.contains("PATCHED_") || c11.contains("UNPATCHED"),
            "旧的复合观测词汇已删除，不得复活：$c11",
        )
    }

    /** 找一个当前空闲的端口（重启要复用同一个端口，不能用 0）。 */
    private fun freePort(): Int = java.net.ServerSocket(0).use { it.localPort }

    @Test
    @DisplayName("★ 场景可换：healthy 场景下 #1 的那条 FAIL 消失（同一份配置、只换设备侧数据）")
    fun `healthy scenario clears the config mismatch`() {
        val dev = startStandalone(scenario = "healthy")
        val run = serveCheck(writeDeviceConfig(dev.hostKeyFingerprint, dev.port))

        val c1 = block(run.out, "1")
        assertFalse(c1.contains("✗ FAIL"), "healthy 场景下 #1 不该有 FAIL（板型码已与台账一致）：$c1")
        assertTrue(c1.contains("PASS="), c1)
    }
}
