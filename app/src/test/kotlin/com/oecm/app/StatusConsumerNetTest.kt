/*
 * OECM — app (test)
 * ★★ "新增 CheckStatus 值必须惊动所有消费方"的网
 *
 * ============================================================================
 * 【为什么要有这张网（t54 的真实故障，不是假设）】
 *
 * t52 加了 `SKIPPED_UNUSED` 之后，面板（`tools/dsh-spike-plugin`）的"跳过"合计仍然只算
 * `SKIPPED_ROLE + SKIPPED_IDLE_CROSS` ⇒ **只含范围跳过的项会被说成「跳过 0 条」**，
 * 而灰档 aria 又一律说"全部不适用"。**给枚举加一个值，静默打断了一个消费方。**
 *
 * ⇒ 本文件把"**枚举/聚合** CheckStatus 的消费方"逐个用**遍历 `entries`** 的用例兜住。
 *    注意两种红法**不一样**，别混为一谈：
 *      · 消费方是**数据驱动**的（`groupBy` / `entries.forEach`）⇒ 加值它自动跟上，
 *        本网**不该**红——它红的时候说明有人把它**改回手写列表**了（t55 的变异演的就是这个）；
 *      · 消费方是**手写**的（`mapOf`、逐个相加的合计、字符串里的名字）⇒ 加值**必红**
 *        （N2/N3），逼人补上；
 *      · 最强的一档在**编译期**：`when (status)` 穷尽且无 `else` 的地方，加值直接编译失败
 *        （`CheckRun.explainStatus` 就是这一档）。
 *
 * 【覆盖面：t55 逐处扫出来的清单（同一份也写进了 `CheckStatus` 的 KDoc）】
 *  ① CLI 报告的**计数行**与**状态口径一节**（N1）—— 数据驱动 + **算术自洽**
 *  ② 只读 HTTP 面的 JSON（N4）—— 状态名必须**原样**出现，不得被别名/映射吞掉
 *  ③ 面板 `STATUS_STYLE` 的**覆盖**（N2，跨语言：只能扫 JS 源码）
 *  ④ 面板"跳过族"合计（N3，★ t54 踩的就是这个形状：**逐个相加的合计**）
 *  ⑤ 模型自身的按集合辅助 `isVerdict`（在 `CheckStatusTest` 里按 `entries` 断言）
 *  ⑥ **引擎不消费状态**（N5）：`engine/src/main` 里一个 `CheckStatus` 都没有 ——
 *    它只搬运 `CheckResult`，新值自动流过
 *  ⑦ **消费者清单是钉死的**（N6）：`main` 源里引用 `CheckStatus` 的**模块/文件**必须与
 *    登记表逐条一致 ⇒ 新增一个文件（尤其新模块）会红，逼人先分类"它是枚举还是生产"
 *    ⚠️ 这里的"`main` 源" = **本仓库 git 跟踪的**文件（`TrackedSources`，t56）。
 *       原来用的是 `Files.walk(repoRoot)`，它会走进 `.worktrees/<别的分支>` ⇒
 *       本网在**主工作区**红（多出一个叫 `.worktrees` 的"模块"）、在 **CI** 上绿。
 *
 * ⚠️ 纪律：本文件只查"**汇总口径**"，**不碰判据**（t55 的范围）。
 * ⚠️ 面板目录（`tools/`）在 t55 写范围外 ⇒ 这里只**读**它、只报缺口，不改它。
 *
 * ★★ 【改本网读的 JS 时：必须 `--rerun-tasks` —— 除非 inputs 已声明】（t59）
 *   本网（N2/N3）读的是 `tools/dsh-spike-plugin/src/client.js`，而它**不是 Kotlin**：
 *   Gradle 默认不知道它是 `:app:test` 的输入 ⇒ 只改 JS 时该任务会 **UP-TO-DATE / FROM-CACHE**
 *   ⇒ **网没跑，却报 BUILD SUCCESSFUL**（实测过：把 `SKIPPED_UNUSED` 这个键改名，
 *   不带 `--rerun-tasks` 是绿的、带上才红）。CI 上更隐蔽：构建缓存会直接复用上一次的 PASS。
 *   ⇒ 已把"跟踪清单 + 面板 JS + 插件 jar"声明成输入（见 `app/build.gradle.kts` 同名大段注释），
 *     于是**只改 JS 会让本任务真的重跑**；`TestInputsNetTest` 钉住这条声明。
 *   ⚠️ 若那份声明被删掉/写错，本任务会重新静默 UP-TO-DATE —— 那种情况下请手动加 `--rerun-tasks`，
 *     而 `TestInputsNetTest` 会红着提醒你（它存在的理由就是"网不能只在被记得的时候才有牙"）。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.engine.InspectionReport
import com.oecm.plugin.Report
import com.oecm.southbound.model.CheckResult
import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.DeviceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

class StatusConsumerNetTest {
    // ========================================================================
    // 夹具
    // ========================================================================

    /** 每个状态各 2 条：一条太少，"计数=1"容易被巧合掩盖（例如正好等于行数）。 */
    private val perStatus = 2

    private fun reportWithEveryStatus(): Pair<InspectionReport, Map<String, Int>> {
        val results =
            CheckStatus.entries.flatMapIndexed { i, st ->
                (0 until perStatus).map { n ->
                    CheckResult(
                        checkId = "3",
                        subject = "PORT-1-1-$i-$n",
                        status = st,
                        expected = "期望",
                        actual = "实际",
                        detail = "状态 ${st.name} 的样本",
                    )
                }
            }
        val report =
            InspectionReport(
                device = DeviceRef("PORT1"),
                startedAt = Instant.parse("2024-06-01T00:00:00Z"),
                reports = listOf(Report(checkId = "3", results = results)),
                notRun = emptyList(),
            )
        return report to CheckStatus.entries.associate { it.name to perStatus }
    }

    private fun render(report: InspectionReport): String =
        CheckReportRenderer.render(
            report,
            CheckPlan.PLANNED,
            com.oecm.host.device.DeviceProfile(
                id = "PORT1",
                host = "127.0.0.1",
                credential =
                    com.oecm.host.device.CredentialRef
                        .Store("port1"),
                hostKey =
                    com.oecm.southbound.transport.netconf.HostKeyPolicy.KnownHosts(
                        Path.of("/etc/oecm/known_hosts"),
                    ),
            ),
            Path.of("checks.yaml"),
        )

    /** 从"状态：A=1 B=2"那一行解析出 `名字 → 计数`：**消费方给出的数字**才是断言对象。 */
    private fun parseCountsLine(text: String): Map<String, Int> {
        val line =
            text.lines().firstOrNull { it.trimStart().startsWith("状态：") }
                ?: error("报告里没有计数行：\n$text")
        return Regex("""([A-Z_]+)=(\d+)""")
            .findAll(line)
            .associate { it.groupValues[1] to it.groupValues[2].toInt() }
    }

    private fun repoRoot(): Path {
        var p: Path? = Path.of("").toAbsolutePath()
        while (p != null) {
            if (Files.isRegularFile(p.resolve("settings.gradle.kts"))) return p
            p = p.parent
        }
        error("从 ${Path.of("").toAbsolutePath()} 上溯找不到仓库根（settings.gradle.kts）")
    }

    // ========================================================================
    // N1 CLI 报告：计数行与状态口径一节
    // ========================================================================

    @Test
    @DisplayName("★★ 计数行覆盖每一个状态，且**算术自洽**（t54 型「跳过 0 条」在这里就红了）")
    fun `report counts line covers every status and adds up`() {
        val (report, expected) = reportWithEveryStatus()
        val text = render(report)
        val counts = parseCountsLine(text)

        CheckStatus.entries.forEach { st ->
            assertEquals(
                expected[st.name],
                counts[st.name],
                "计数行必须给出 ${st.name} 的真实条数（它没出现或算错，运维就会信一个假数）：$counts",
            )
        }
        // ★ 算术自洽：所有计数之和 == 报告里的结果总数。
        //   这一条抓的是"手写状态名列表"：漏掉任何一类，和就对不上（哪怕它照样打印了一行）。
        assertEquals(
            report.reports.sumOf { it.results.size },
            counts.values.sum(),
            "计数行的各状态之和必须等于结果总数（少算/漏算会让运维信一个假数）：$counts",
        )
        // 状态口径一节必须是 `entries` 驱动（加值会由**编译期**的穷尽 when 兜住）
        CheckStatus.entries.forEach { st ->
            assertTrue(
                text.contains("  ${st.name}："),
                "状态口径一节必须解释 ${st.name}（新状态不得只以名字出现而无人解释）：\n$text",
            )
        }
    }

    // ========================================================================
    // N2/N3 面板（跨语言：只扫 JS 源码，不改它）
    // ========================================================================

    private fun panelSource(): String {
        val js = repoRoot().resolve("tools/dsh-spike-plugin/src/client.js")
        assertTrue(Files.isRegularFile(js), "找不到面板源（消费者清单里登记了它）：$js")
        return Files.readString(js)
    }

    /**
     * 从 `const STATUS_STYLE = { … };` 里取出**已登记的状态名**。
     *
     * ⚠️ 解析得糙没关系，但**必须对"少一个键"敏感**：只认 `名字: {` 这种条目形态，
     *    解析结果随后与 `entries` 逐条比对（见用例）。
     */
    private fun panelStatusStyleKeys(js: String): Set<String> {
        val block =
            Regex("""const\s+STATUS_STYLE\s*=\s*\{(.*?)\n\};""", RegexOption.DOT_MATCHES_ALL)
                .find(js)
                ?.groupValues
                ?.get(1) ?: error("面板里找不到 STATUS_STYLE 映射块")
        return Regex("""(?m)^\s*([A-Z][A-Z_]+)\s*:""").findAll(block).map { it.groupValues[1] }.toSet()
    }

    /**
     * ★ 从面板的**"跳过族"合计**表达式里取出它算到的状态名。
     *
     * 只看 `const skippedXxxCount = …;` 这类**合计赋值**（逐状态的 `STATUS_STYLE` 不算）——
     * t54 的故障正是"合计少算了一族"，而当时逐状态的展示条目**是齐的**。
     */
    private fun panelSkipAggregateNames(js: String): Set<String> =
        Regex("""const\s+skipped\w*Count\s*=[^;]*;""")
            .findAll(js)
            .flatMap { stmt -> Regex("""SKIPPED_[A-Z_]+""").findAll(stmt.value).map { it.groupValues[0] } }
            .toSet()

    @Test
    @DisplayName("★★★ 面板的「跳过族」合计必须算上**每一个** SKIPPED_* 状态（t54 的原始故障）")
    fun `panel skip aggregates cover every skipped status`() {
        val js = panelSource()
        val expected =
            CheckStatus.entries
                .map { it.name }
                .filter { it.startsWith("SKIPPED_") }
                .toSet()
        val actual = panelSkipAggregateNames(js)

        assertTrue(expected.isNotEmpty(), "判据自检：SKIPPED_* 一族不该为空（否则本网恒绿）")
        assertEquals(
            expected,
            actual,
            "面板的「跳过」合计漏了这些状态：${expected - actual}\n" +
                "（t54 就是漏了 SKIPPED_UNUSED ⇒ 只含范围跳过的项被说成「跳过 0 条」；" +
                "⚠️ tools/ 不在本笔写范围 ⇒ 漏了请报 Lead，不要自己改）",
        )

        // ★★ 网必须**真的会红**：拿一份"修复前"的面板片段（缺 SKIPPED_UNUSED）跑同一个判据，
        //    它必须报出缺的那个名字 —— 这样"网的有效性"就不依赖"去改 tools/ 做变异"了。
        // ⚠️ 这份片段要**真的**是 t54 修复前的形态：只有"角色 + 交叉"那一项合计，
        //    **没有** SKIPPED_UNUSED 那一行（第一次我把它也抄进来了 ⇒ 自检恒绿，等于没自检）。
        val preT54 =
            """
            const skippedRoleCount = (counts.SKIPPED_ROLE ?? 0) + (counts.SKIPPED_IDLE_CROSS ?? 0);
            """.trimIndent()
        val teeth = expected - panelSkipAggregateNames(preT54)
        assertEquals(
            setOf("SKIPPED_UNUSED"),
            teeth,
            "判据自检失败：这份片段（缺 SKIPPED_UNUSED）本该被判据报出来：实际漏报=$teeth",
        )
    }

    @Test
    @DisplayName("★★ 面板 STATUS_STYLE 覆盖每个状态（覆盖不了的**逐条登记理由**，条目数钉死）")
    fun `panel status style covers every status or is explicitly excused`() {
        val js = panelSource()
        val covered = panelStatusStyleKeys(js)
        val names = CheckStatus.entries.map { it.name }
        val missing = names.filterNot { it in covered }.toSet()

        // ⚠️ 未覆盖 = 面板会显示"未登记的状态"（它**不猜好坏** ⇒ 不是"算错"，是"漏算"）。
        //    ⚠️ **t58 已补齐** `PENDING_CONVERGENCE` / `DISABLED`；**t60 又治了灰档的根因**
        //    （文案改成"按实际出现的状态组句"，连面板不认识的状态名也会现形）
        //    ⇒ 这份待办清单**归零**。
        //    （"条目不许躺着"：这是待办，不是免检牌——已覆盖的条目留在里面，下面照样会红。）
        val excused: Map<String, String> = emptyMap()
        val unexpectedlyMissing = missing.filterNot { it in excused.keys }.toSet()
        assertTrue(
            unexpectedlyMissing.isEmpty(),
            "新增状态必须同时补面板 STATUS_STYLE（面板不在本笔写范围 ⇒ 请报 Lead）：$unexpectedlyMissing",
        )
        // ★★ 网必须**真的会红**：拿一份"少登记了一个状态"的面板片段跑同一个判据，
        //    它必须报出缺的那个名字（与 N3 的自检同形：不依赖"去改 tools/ 做变异"）。
        val fewer =
            """
            const STATUS_STYLE = {
              PASS: { tone: "success", suffix: "通过" },
              FAIL: { tone: "danger", suffix: "不满足" },
            };
            """.trimIndent()
        val detected = names.filterNot { it in panelStatusStyleKeys(fewer) }.filterNot { it in excused.keys }.toSet()
        // 该片段只登记 PASS/FAIL ⇒ **除了两条已登记的待办**，其余状态全都该被判据报成"未覆盖"
        assertEquals(
            (names.toSet() - setOf("PASS", "FAIL")) - excused.keys,
            detected,
            "判据自检失败：这份只登记两个状态的片段，本该把其余状态全部报成未覆盖（实际=$detected）",
        )
        assertTrue("SKIPPED_UNUSED" in detected, "自检必须覆盖到 t52 新加的那个值：$detected")

        // 钉死条目数 + 逐条必须"真的还没覆盖"（躺着的条目会红，逼人把待办做掉）
        assertEquals(0, excused.size, "未覆盖清单的条目数是钉死的（t58 归零：两个状态已补齐）")
        excused.forEach { (name, why) ->
            assertTrue(name in names, "清单里的 $name 已经不在枚举里了：$why")
            assertTrue(name in missing, "清单里的 $name 已经被面板覆盖了 ⇒ 请把它从待办清单删掉：$why")
            assertTrue(why.length >= 20, "每条待办都要写明理由（含为什么现在还不动它）：$name")
        }
    }

    /**
     * ★ 把 `STATUS_STYLE` 解析成 **(名字, tone) 列表**（保留重复项 ⇒ 能查重复键）。
     *
     * ⚠️ 与 [panelStatusStyleKeys] 的区别：那个返回 `Set`（重复键会被**静默吞掉**），
     *    这个保序保重复 —— t61 的第二个坑正是"解冲突时插出了重复键"。
     */
    private fun panelStatusStyleEntries(js: String): List<Pair<String, String>> {
        val block =
            Regex("""const\s+STATUS_STYLE\s*=\s*\{(.*?)\n\};""", RegexOption.DOT_MATCHES_ALL)
                .find(js)
                ?.groupValues
                ?.get(1) ?: error("面板里找不到 STATUS_STYLE 映射块")
        return Regex("""(?m)^\s*([A-Z][A-Z_]+)\s*:\s*\{\s*tone:\s*"([a-z]+)"""")
            .findAll(block)
            .map { it.groupValues[1] to it.groupValues[2] }
            .toList()
    }

    @Test
    @DisplayName("★★★ 面板的 tone 纪律：**只有判据结论**才许着绿/着红（依据：CheckStatus.isVerdict）")
    fun `panel tones never colour a non-verdict as pass or fail`() {
        val js = panelSource()
        val tone: Map<String, String> = panelStatusStyleEntries(js).toMap()
        val verdictTones = setOf("success", "danger")

        // ① ★ 主判据（**由后端语义推出，不照抄注释**）：
        //    `CheckStatus.isVerdict` 说"只有 PASS / FAIL 是判据结论" ⇒ 绿/红是**结论色**
        //    ⇒ 任何非结论状态都不许用它们。这一条同时覆盖"跳过族不得着绿"与"不得着红"。
        CheckStatus.entries.filterNot { it.isVerdict }.forEach { st ->
            val t = tone[st.name]
            assertTrue(t != null, "面板没登记 ${st.name}（覆盖由 N2 管，这里先要能拿到 tone）")
            assertTrue(
                t !in verdictTones,
                "★ ${st.name} 不是判据结论（isVerdict=false）⇒ 不得着绿/着红，现在是 tone=$t。" +
                    "红了绿了就是把「没评估/不是结论」读成了「通过/不通过」（§13.4 + §15 红线 3）",
            )
        }
        // ② 反向：判据结论**必须**用结论色（否则"一眼扫出哪项要看"失效）
        assertEquals("success", tone["PASS"], "PASS 是判据满足 ⇒ 必须是 success（绿）")
        assertEquals("danger", tone["FAIL"], "FAIL 是判据未满足 ⇒ 必须是 danger（红）")
        // ③ "不同的事实要给不同的信号"（t42）：没读到 ≠ 没评估，观测 ≠ 通过
        assertEquals("warning", tone["DATA_MISSING"], "取数缺叶是「没检查完整」，要能一眼区别于跳过族")
        assertEquals("info", tone["OBSERVED"], "观测值是「评估了但不判」，既不绿也不灰（实测过蓝：t48/t54/t60）")
        assertTrue(tone["DATA_MISSING"] != tone["SKIPPED_ROLE"], "缺叶与跳过不得同色（t42 的教训）")
        assertTrue(tone["OBSERVED"] != tone["PASS"] && tone["OBSERVED"] != tone["FAIL"], "观测值不得与结论同色")
        // ④ 跳过族 + 配置关闭：都是"没有结论可看" ⇒ 同族中性色
        CheckStatus.entries
            .filter { it.name.startsWith("SKIPPED_") || it.name == "DISABLED" }
            .forEach { assertEquals("neutral", tone[it.name], "${it.name} 属于「没有结论可看」一族 ⇒ neutral") }
        // ⑤ 设备侧的过渡态与运维的配置选择**不同族** ⇒ 颜色刻意不同（见面板注释）
        assertEquals("info", tone["PENDING_CONVERGENCE"], "收敛过渡态属「事实·不是结论」那一档")
        assertTrue(tone["PENDING_CONVERGENCE"] != tone["DISABLED"], "过渡态与配置关闭不得同色")
    }

    @Test
    @DisplayName("★★ 面板构建守卫仍在：bundle.mjs 两侧验语法 + STATUS_STYLE 没有重复键")
    fun `panel build guards stay in place`() {
        val root = repoRoot()
        val bundle = Files.readString(root.resolve("tools/dsh-spike-plugin/scripts/bundle.mjs"))
        // ⚠️ 这条只证明"守卫还在"，**不证明它有效**（有效性由插件自己的 node 用例证明：
        //    `node --test tools/dsh-spike-plugin/test/bundle-syntax.test.mjs`，4 条）。
        //    为什么还要它：`--check` 的"逐字复现"**挡不住语法错误**（t61 的洞），
        //    而 Gradle 的 `:app:test` 是这批守卫里唯一"每次都会跑"的那一道 ——
        //    它至少要能发现「有人把语法校验删了」。
        assertTrue(
            bundle.contains("function syntaxCheck("),
            "bundle.mjs 里的 JS 语法校验被删了：`--check` 只证明「产物没被手工改过」，不证明「能跑」（t61）",
        )
        // ⚠️ 断言**调用点**（不是"文件里出现过 `syntaxCheck(`"）：t61 的第一次版本只数了出现次数，
        //    把"src 那侧被注释掉"判成了绿（变异 M3 存活）—— 教训：断言要盯**真的会失效的那个东西**。
        //    这里要求**行首未注释**的调用，且参数里点名了**两侧各自的路径**。
        listOf(
            "src/client.js" to Regex("""(?m)^\s*syntaxCheck\([^)]*"src/client\.js""""),
            "lib/client.js" to Regex("""(?m)^\s*syntaxCheck\([^)]*lib/client\.js"""),
        ).forEach { (label, call) ->
            assertTrue(
                call.containsMatchIn(bundle),
                "语法校验要**两侧都验**（作者态源码 + 产物），$label 那一侧的行首调用不见了：${call.pattern}",
            )
        }
        assertTrue(bundle.contains("--check"), "bundle.mjs 该有 --check 路径")

        // ★ 第二个坑：解冲突时插出**重复键**（后一个静默覆盖前一个 ⇒ 一个条目的语义凭空消失）
        val entries = panelStatusStyleEntries(panelSource())
        val names = entries.map { it.first }
        val dup =
            names
                .groupingBy { it }
                .eachCount()
                .filterValues { it > 1 }
                .keys
        assertTrue(dup.isEmpty(), "STATUS_STYLE 里有重复键（后一个会静默覆盖前一个）：$dup")
        assertEquals(names.size, names.toSet().size, "STATUS_STYLE 的键必须唯一：$names")
    }

    /**
     * 取出面板源码里**真正的字符串字面量**（跳过注释、跳过模板串的转义）—— `(行号, 内容)`。
     *
     * ⚠️ 为什么不能拿正则直接扫全文：注释里**允许**记历史（"那句曾写成 `全部不适用…`"），
     *    而正则分不清"注释里的引号"与"代码里的引号" ⇒ 会把注释也当成文案判红
     *    （本笔第一次就是这么红的：条款项是对的，判据太粗）。
     * ⚠️ 与 `bundle.mjs` 的 `renderedStrings` 同一思路；这里是 Kotlin 侧的够用版。
     */
    private fun panelStringLiterals(js: String): List<Pair<Int, String>> {
        val out = mutableListOf<Pair<Int, String>>()
        var i = 0
        var line = 1
        var mode = "code" // code | line | block | string
        var quote = ' '
        var start = 0
        while (i < js.length) {
            val c = js[i]
            val n = if (i + 1 < js.length) js[i + 1] else '\u0000'
            if (c == '\n') line += 1
            when (mode) {
                "code" ->
                    when {
                        c == '/' && n == '*' -> {
                            mode = "block"
                            i += 2
                            continue
                        }
                        c == '/' && n == '/' -> {
                            mode = "line"
                            i += 2
                            continue
                        }
                        c == '"' || c == '\'' || c == '`' -> {
                            mode = "string"
                            quote = c
                            start = i + 1
                            i += 1
                            continue
                        }
                        else -> i += 1
                    }
                "line" ->
                    when {
                        c == '\n' -> {
                            mode = "code"
                            i += 1
                        }
                        else -> i += 1
                    }
                "block" ->
                    when {
                        c == '*' && n == '/' -> {
                            mode = "code"
                            i += 2
                        }
                        else -> i += 1
                    }
                else ->
                    when {
                        c == '\\' -> i += 2
                        c == quote -> {
                            out.add(line to js.substring(start, i))
                            mode = "code"
                            i += 1
                        }
                        else -> i += 1
                    }
            }
        }
        return out
    }

    @Test
    @DisplayName("★★ 灰档那句不概括成「全部不适用」：按族说（t61 的裁决，防它被合并回去）")
    fun `gray sentence names each skip family instead of calling everything inapplicable`() {
        val js = panelSource()

        // ⚠️ 这条只盯**措辞不许被合并回去**（语义的正确性由实机证据与两个族的计数共同保证：
        //    见 evidence/dom-assertions-t61.txt —— 项 4/7/20 三种形状的 aria 逐字留档）。
        // 为什么要它：这句"全部不适用"在 t48 → t54 → t60 三笔里**反复**被指为失真
        // （t60 治了范围跳过与 DISABLED，t61 才治到 `SKIPPED_IDLE_CROSS`）⇒ 值得一道闸门。
        val literals = panelStringLiterals(js)
        val inapplicable = literals.filter { it.second.contains("全部不适用") }
        assertTrue(
            inapplicable.isEmpty(),
            "灰档那句话又变回「全部不适用」了（注释里允许记历史，但**文案**里不许）—— " +
                "后端对 `SKIPPED_IDLE_CROSS` 只说「跳过『无光』判据」，没说「不适用」；" +
                "t61 的裁决是按族说：`按角色跳过 A 条 · 交叉活跃跳过 B 条`。命中：$inapplicable",
        )
        // 两族都要**各自**出现在那句里（合成一句 or 只留一族都不行）
        listOf("按角色跳过 ", "交叉活跃跳过 ").forEach { family ->
            assertTrue(
                literals.any { it.second.contains(family) },
                "灰档的句子必须逐族点名，缺了：$family",
            )
        }
        // 且两族各自用的是**自己的**计数（不是 role+idle 的合计）——
        // 合计在"只有跳过族"的场合会把两族混成一个数，正是失真来源。
        assertTrue(
            js.contains("String(roleOnlyCount)") && js.contains("String(idleCrossCount)"),
            "两族必须用各自的计数（不能用 `skippedRoleCount` 那种 role+idle 合计）",
        )
    }

    // ========================================================================
    // N4 只读 HTTP 面的 JSON
    // ========================================================================

    @Test
    @DisplayName("★★ API 的 JSON 原样给出每个状态名（不得别名/映射——消费端按名字筛选用）")
    fun `api json carries every status name verbatim`() {
        val (report, _) = reportWithEveryStatus()
        val json =
            WebApiRoutes.renderReportJson(
                ReportHub.Stored(report, Instant.parse("2024-06-01T00:00:01Z")),
            )

        CheckStatus.entries.forEach { st ->
            assertTrue(
                json.contains("\"status\":\"${st.name}\""),
                "API 必须原样给出 ${st.name}（被别名/映射吞掉，第三方就筛不出来了）：$json",
            )
        }
        assertTrue(!json.contains("\"status\":\"OTHER\""), "API 不得发明兜底状态名：$json")
    }

    // ========================================================================
    // N5/N6 消费者清单（引擎 + 主源清单）
    // ========================================================================

    @Test
    @DisplayName("★ 引擎的 main 源**不引用** CheckStatus（只搬运结果 ⇒ 新值自动流过）")
    fun `engine does not consume check status`() {
        val root = repoRoot()
        val offenders =
            Files.walk(root.resolve("engine/src/main")).use { s ->
                s
                    .filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }
                    .filter { Files.readString(it).contains("CheckStatus") }
                    .map { root.relativize(it).toString() }
                    .toList()
            }
        assertTrue(
            offenders.isEmpty(),
            "引擎开始消费 CheckStatus 了 ⇒ 请把它登记进消费者清单（并想清楚新值落进哪个分支）：$offenders",
        )
    }

    @Test
    @DisplayName("★★ main 源里的 CheckStatus 消费者清单是钉死的（新增文件/模块必须分类并登记）")
    fun `main source consumers are pinned`() {
        val root = repoRoot()
        // ⚠️ 这张表是 t55 逐处扫出来的**分类结果**（同一份写进了 CheckStatus 的 KDoc）：
        //    "⌾ 枚举/聚合" = 会被新增值影响，必须有 entries 驱动的用例；
        //    "· 生产" = 只**赋值**状态（`status = CheckStatus.X`）或做策略映射，不受新增值影响。
        val pinned =
            mapOf(
                "app" to
                    mapOf(
                        "app/src/main/kotlin/com/oecm/app/CheckRun.kt" to "⌾ 计数行（数据驱动）+ 穷尽 when 的口径解释",
                        "app/src/main/kotlin/com/oecm/app/WebApiRoutes.kt" to "⌾ fail 计数（具名常量比较）",
                        // ⚠️ InspectionRunner.kt 曾在 t64 登记，但其 CheckStatus 只是未使用的 import；
                        //    ktlint 清理未用 import 后它不再命中「含 CheckStatus 的 main 源」扫描。
                        // 结论视图：PASS/FAIL 计数（具名常量比较），与 WebApiRoutes 同一口径
                        "app/src/main/kotlin/com/oecm/app/InspectionConclusion.kt" to "⌾ 结论计数（具名常量比较 PASS/FAIL）",
                        // t64 新增：触发服务只对报告做**聚合计数**（FAIL 条数），不分支状态语义。
                        "app/src/main/kotlin/com/oecm/app/InspectionTrigger.kt" to "⌾ FAIL 计数聚合（具名常量比较，不分支状态语义）",
                        // 设备总览路由：JSON 键由 entries 推导、每个状态各计一条数 ——
                        // 新增取值会自动多一个键（消费方是面板的计数行），故归 ⌾ 并配 entries 驱动的用例。
                        "app/src/main/kotlin/com/oecm/app/DeviceOverviewRoutes.kt" to
                            "⌾ 逐状态计数 + 键由 entries 推导（DeviceOverviewTest 有 entries 驱动用例）",
                        // t28 新增：分步巡检的 conclude 步只对报告做**聚合计数**（FAIL 条数），
                        // 与 InspectionTrigger 同一口径：不分支状态语义，故归 "· 生产"。
                    ),
                "southbound-model" to
                    mapOf(
                        "southbound-model/src/main/kotlin/com/oecm/southbound/model/CheckResult.kt" to "⌾ isVerdict",
                    ),
                // 插件侧全是**生产者**（按名赋值/策略映射）⇒ 不逐文件登记（否则每加一个检查项都要动这张表）
                "plugin-checkitem" to emptyMap(),
            )

        // ⚠️ 范围：**本仓库跟踪的** main 源（t56）。这里原来也是 `Files.walk(root)` ——
        //    它不看 gitignore，于是走进了 `.worktrees/<别的分支>`（别的分支的副本），
        //    让本网变成"本地红、CI 绿"：结论取决于这台机器上恰好有哪些目录。
        //    主工作区实测红：
        //      expected: <[app, southbound-model, plugin-checkitem]>
        //      but was: <[app, southbound-model, .worktrees, plugin-checkitem]>
        //    ——多出来的那个 "模块" 叫 `.worktrees`，即**别的分支的工作区副本**。
        val found =
            TrackedSources
                .trackedKtSources(root, "/src/main/")
                .map { root.relativize(it).toString().replace('\\', '/') }
                .filter { Files.readString(root.resolve(it)).contains("CheckStatus") }
        // ★ 牙：登记表里的路径必须真实存在于跟踪清单里（否则扫描源不可信 ⇒ 本网可能在假绿）
        TrackedSources.assertAllTracked(root, pinned.values.flatMap { it.keys }, "CheckStatus 消费者登记表")
        val foundModules = found.map { it.substringBefore('/') }.toSet()
        assertEquals(
            pinned.keys,
            foundModules,
            "引用 CheckStatus 的**模块**变了：新增模块必须分类（枚举还是生产）并登记进 pinned：$found",
        )
        listOf("app", "southbound-model").forEach { module ->
            val moduleFiles = found.filter { it.startsWith("$module/") }.toSet()
            val pinnedFiles = pinned.getValue(module).keys
            assertEquals(
                pinnedFiles,
                moduleFiles,
                "$module 的 CheckStatus 消费者清单变了：新增文件必须分类（枚举还是生产）并登记：" +
                    "多出来=${moduleFiles - pinnedFiles}，登记了但不存在=${pinnedFiles - moduleFiles}",
            )
            pinned.getValue(module).forEach { (f, why) ->
                assertTrue(why.length >= 8, "每条登记都要写明它是什么形状：$f")
            }
        }
        assertTrue(found.size >= 5, "扫到的消费者太少（${found.size}）——扫描逻辑失效会让本网恒绿")
    }
}
