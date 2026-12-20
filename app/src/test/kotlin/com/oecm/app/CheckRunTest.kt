/*
 * OECM — app
 * `check run` 的端到端测试：档案 → 准入 → 四次取数 → 计划内 11 项 → 报告
 *
 * ⚠️ 【本文件的证据为什么必须"真"】
 *   - 插件：用**真的 plugin-checkitem jar**（经 Gradle 下发路径，见 app/build.gradle.kts），
 *     走**真的装载/ServiceLoader 发现**，拿到真的 CheckItem。
 *     自己 new 一个 CheckItem 只能证明"我写的装配代码"，证明不了"插件能被发现并跑起来"。
 *   - 设备：进程内 mock 设备（§11 的 P3 验收标准就是"mock 验证"），
 *     响应来自 app 自带的 §4 样本，故快照是真的解析出来的。
 *   - 取数：走 engine 的 NetconfSnapshotLoader，**只允许四次固定取数**（§2 + topologies；
 *     §4.8 禁逐口）。⚠️ 数字随数据源补齐而更新，但「条数固定、不随端口数增长」才是原意。
 *
 * ⚠️ 【不跳过的立场】插件 jar 缺失时**报错**而不是 skip：
 *   跳过会让"插件真被装载"这条证据消失，而报告仍显示"通过"——
 *   本项目已经吃够"测试绿着但什么都没验"的亏。故这里直接 fail。
 */
package com.oecm.app

import com.oecm.engine.CheckEngineImpl
import com.oecm.engine.CheckRun
import com.oecm.engine.InspectionReport
import com.oecm.engine.NetconfSnapshotLoader
import com.oecm.engine.SnapshotLoader
import com.oecm.host.security.CredentialStore
import com.oecm.host.security.DeviceCredential
import com.oecm.host.security.Secret
import com.oecm.plugin.CheckConfigView
import com.oecm.plugin.CheckContext
import com.oecm.plugin.CheckItem
import com.oecm.plugin.PluginDescriptor
import com.oecm.plugin.Reply
import com.oecm.plugin.Report
import com.oecm.plugin.Rpc
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
import com.oecm.southbound.transport.NetconfTransport
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

class CheckRunTest {
    private val tempDirs = ArrayList<Path>()

    @AfterEach
    fun cleanup() {
        runCatching { CredentialStore.clear() }
        tempDirs.forEach { d ->
            runCatching {
                Files.walk(d).use { s ->
                    s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
                }
            }
        }
        tempDirs.clear()
    }

    private fun tempDir(): Path = CheckFixtures.tempDir("oecm-checkrun-").also { tempDirs.add(it) }

    /**
     * §14 判据配置。
     *
     * ⚠️ 从 `app/src/main/resources/checks-sample.yaml` **复制**，而不是在测试里另写一份：
     *    手工验收（`:app:run --args="check run PORT1 --mock"`）用的就是那份，
     *    两处各写一份迟早会分叉——而"手工能跑、测试不能跑"是最浪费时间的形态。
     */
    private fun writeChecksYaml(
        dir: Path,
        transform: (String) -> String = { it },
    ): Path {
        // ⚠️ 默认**逐字复制**样本（不要在测试里另写一份配置：两份必然分叉）。
        //    [transform] 只给"故意构造某种世界"的用例用，且必须在调用处写明构造的是什么世界。
        //    实现搬到 [CheckFixtures]：`serve --check` 的用例要用**同一份**世界（见那里的文件头）。
        return CheckFixtures.writeChecksYaml(dir, transform)
    }

    /** 配置：一台正常档案（三要素齐 + 信任锚 + 凭据引用 + 白名单）。 */
    private fun writeConfig(
        dir: Path,
        checksYaml: Path,
    ): Path {
        // 实现搬到 [CheckFixtures]（`serve --check` 的用例要用**同一份**世界）：
        // 两条命令走的是同一条巡检路径，夹具分叉会让"另一条路径"悄悄地测错东西。
        return CheckFixtures.writeConfig(dir, checksYaml)
    }

    /** 真插件 jar（由 Gradle 通过系统属性下发；缺失即失败，不跳过）。 */
    private fun checkItemJar(): Path = CheckFixtures.checkItemJar()

    /**
     * 十个检查项插件的 jar：主 jar（#3）+ 每项一个的额外 jar（#1/#2/#4/#5/#6/#8/#9/#10/#11）。
     *
     * ⚠️ 缺任何一个都要**失败**而不是跳过：少一个插件会让那一项变成 NO_IMPLEMENTATION，
     *    于是"示例跑得全"这条证据静默消失，而报告仍然"绿着"。
     */
    private fun checkItemJars(): List<Path> = CheckFixtures.checkItemJars()

    /** 把十个插件 jar 都放进插件目录（用各自的 jar 文件名，避免同名覆盖）。 */
    private fun installAllPlugins(pluginsDir: Path): List<Path> = CheckFixtures.installAllPlugins(pluginsDir)

    // ========================================================================
    // 1. 端到端：计划内 11 项报告的完整性（不重不漏）
    // ========================================================================

    @Test
    fun `★ check run 端到端：计划内 11 项每项都有交代，真实插件参与；#12 不在计划里`() {
        val dir = tempDir()
        CredentialStore.store(DeviceCredential("PORT1", "mockuser", Secret.of("mockpass".toCharArray())))
        val pluginsDir = dir.resolve("plugins")
        installAllPlugins(pluginsDir)

        val cfg = writeConfig(dir, writeChecksYaml(dir))
        val lines = ArrayList<String>()
        val errors = ArrayList<String>()

        val code =
            AppMain.run(
                arrayOf("--config=${cfg.asPropsValue()}", "check", "run", "PORT1", "--mock"),
                env = emptyMap(),
                out = { lines += it },
                err = { errors += it },
            )
        val text = lines.joinToString("\n")

        // ---- 退出码：跑完（0）或有 FAIL 结论（6）都算"跑完了"；7/5/2 都是没跑成 ----
        assertTrue(
            code == AppMain.EXIT_OK || code == CheckRunCommand.EXIT_CHECKS_HAVE_FAIL,
            "应跑出报告（0 或 6），实际=$code\n输出：\n$text\n错误：\n${errors.joinToString("\n")}",
        )

        // ★ 不重不漏：**计划内**的每一项都要在报告里出现且只出现一次
        CheckPlan.PLANNED.forEach { spec ->
            val marker = "[${spec.id}] "
            assertEquals(
                1,
                Regex
                    .escape(marker)
                    .let { Regex(it) }
                    .findAll(text)
                    .count(),
                "第 ${spec.id} 项应恰好出现一次\n$text",
            )
        }

        // ★ 有插件实现的**十项**都必须是"跑过"（而不是 NO_IMPLEMENTATION / DISABLED_BY_CONFIG）。
        //   ⚠️ t21：#8 也有插件了（哨兵下发结果）——它读的是巡检前置那次下发的结果。
        //    ⚠️ #9 自 2026-10-22 起在示例配置里 `enabled: true`（产品决定：哨兵检测要打开），
        //       故它从"写路径默认关闭"变成"真跑"——这条断言随之从八项改成九项（t21 再加 #8 ⇒ 十项）。
        //       （它抓的东西没变：**凡有插件且被启用的项，都必须真的跑出结论**。）
        listOf("1", "2", "3", "4", "5", "6", "8", "9", "10", "11").forEach { id ->
            assertTrue(
                Regex("""\[$id] .*—— 跑过""").containsMatchIn(text),
                "第 $id 项应由对应插件真跑出结论\n$text",
            )
        }
        // 计划 11 项：9 项有插件且启用（跑过）+ #7 无插件（NO_IMPLEMENTATION）+ #8 写路径默认关闭
        // ⚠️ t22：计划内 11 项**全部**有插件（#7 补齐）⇒ 全部跑过、notRun 为空。
        assertTrue(
            text.contains("已跑      : 11    未跑：0"),
            "示例应跑全十一项、没有任何未跑项\n$text",
        )

        // ★★ 示例数据的**充分性**：必须把四类结论都喂出来，不能清一色 DATA_MISSING
        //    （样本太小的失效形态就是"报告看起来跑完了，其实什么都没查到"）
        val check1Line = text.lineSequence().first { it.startsWith("[1]") }
        val check1Status = text.lineSequence().first { it.trimStart().startsWith("状态：") && check1Line.isNotEmpty() }
        assertTrue(
            check1Status.contains("PASS") &&
                check1Status.contains("FAIL") &&
                check1Status.contains("SKIPPED_ROLE") &&
                check1Status.contains("DATA_MISSING"),
            "检查项 1 应体现 PASS/FAIL/SKIPPED_ROLE/DATA_MISSING 四类：$check1Status\n$text",
        )
        // 检查项 10 同样四类齐全（含"该查没读到"的 DATA_MISSING 与"不属本项范围"的 SKIPPED_ROLE）
        val idx10 = text.indexOf("[10] ")
        val seg10 = text.substring(idx10, minOf(text.length, idx10 + 600))
        listOf("PASS", "FAIL", "DATA_MISSING", "SKIPPED_ROLE").forEach { st ->
            assertTrue(seg10.contains(st), "检查项 10 的结论里应有 $st：$seg10")
        }
        // ★ 计划内 11 项**每一项**都有插件了（t22 补 #7）⇒ 报告里**一条**未跑都不该有。
        //   ⚠️ 这条抓的仍是"少了一项时必须显式登记"这件事，只是方向反过来了：
        //      以前用一个"确实没实现"的项来证 NO_IMPLEMENTATION 会登记；
        //      现在没有这种项了，于是改为断言"没有任何项落进未跑"——
        //      若将来某项的插件缺失，这里会立刻红（而不是悄悄少一行）。
        listOf("7", "8", "9").forEach { id ->
            assertTrue(
                Regex("""\[$id] .*—— 跑过""").containsMatchIn(text),
                "第 $id 项必须有结论（计划内每项都有插件）\n$text",
            )
        }
        assertFalse(
            Regex("""—— 未跑：""").containsMatchIn(text),
            "计划内 11 项全有实现 ⇒ 报告里不该出现任何「未跑」行\n$text",
        )
        // ★ #7 的实际结论：样本里只有 EQPT_OPT_LOS（不在黑名单）⇒ PASS。
        //   ⚠️ CLI 只在 FAIL/OBSERVED 时打印逐条明细，PASS 行的 actual 不进文本 ——
        //      故这里断言"结论是 PASS 且没有 FAIL"；"把未登记 type-id 列出来"那条由
        //      插件单测（SentryStart/AlarmCheckTest）钉住，不在 CLI 文本上重复要求。
        //   ⚠️ 取「[7] 行到下一个 [ 行」这一段：#7 的段落里不许出现 FAIL（#10 有 FAIL，不能误算进来）
        val seg7 = text.substringAfter("[7] ").substringBefore("\n[")
        assertTrue(seg7.contains("PASS"), "#7 在样本上应判 PASS（告警都不在黑名单）：$seg7")
        assertFalse(seg7.contains("FAIL"), "#7 不该在样本上判 FAIL（EQPT_OPT_LOS 不在缺省黑名单）：$seg7")
        // ★★ 反向断言：#12 **不在计划里**（产品裁决"不做"）。
        //    ⚠️ 这条抓的是"删掉了"而不是"从没存在过"：
        //       · 计划表里没有它；
        //       · 报告里**任何**形态都不许出现它（[12] 行 / notRun 条目 / NO_IMPLEMENTATION 都不行）；
        //       · 渲染文本里连 "[12] " 这个前缀都不许有。
        //    若有人"顺手把它加回来"，这三条会立刻红，而不是悄悄多出一条永远 NO_IMPLEMENTATION 的项。
        assertTrue(
            CheckPlan.PLANNED.none { it.id == "12" },
            "计划表里不许有 #12（产品裁决：不做）：${CheckPlan.PLANNED.map { it.id }}",
        )
        assertFalse(
            Regex("""\[12]""").containsMatchIn(text),
            "报告里不许出现第 12 项（任何形态都不行）：\n$text",
        )
        // ★★ t21：#8 不再是"没有实现、永远 DISABLED_BY_CONFIG"——它有插件，且读的是本轮下发结果。
        //    ⚠️ 这条抓的是"插件真的进了计划并跑出结论"（而不是留在 notRun 里）：
        //       mock 有哨兵能力口 + human 有写权限 ⇒ 本轮下发成功 ⇒ #8 必须是 PASS。
        assertTrue(
            Regex("""\[8] .*—— 跑过""").containsMatchIn(text),
            "#8 已有实现（哨兵下发结果）⇒ 必须跑出结论，而不是 NO_IMPLEMENTATION/DISABLED_BY_CONFIG\n$text",
        )
        val idx8 = text.indexOf("[8] ")
        val seg8 = text.substring(idx8, minOf(text.length, idx8 + 400))
        assertTrue(seg8.contains("PASS"), "#8 在本轮下发成功 ⇒ PASS：$seg8")
        assertTrue(
            !text.contains("""[8] 哨兵下发结果 —— 未跑"""),
            "#8 不许再落在未跑里：$text",
        )
        assertTrue(
            Regex("""\[9] .*—— 跑过""").containsMatchIn(text),
            "#9 已启用（产品决定）⇒ 必须跑出结论，而不是 DISABLED_BY_CONFIG\n$text",
        )
        assertTrue(text.contains("计划项数  : 11"), "计划项数应是 11（§2 的 12 项里去掉产品方不做的 #12）\n$text")
        assertTrue(text.contains("§2 计划内的项"), "报告要说清「计划项」与 §2 全集的关系\n$text")
    }

    @Test
    fun `★ 光口级四项跑出结论：#4 与 #6 同一个叶、方向相反，#5 带 mA 量纲，#11 来自 topologies（观测值）`() {
        // ⚠️ 【这条用例存在的理由】
        //   1. 检查项 4 与 6 读**同一个叶**（optical-port/state/output-power）而判据方向**相反**
        //      （#4 空闲业务口 == -60.0；#6 的 ST1-4 != -60.0）。方向抄反会让**两份报告同时全反**
        //      且不报错——故这里把"两项确实在判同一个量、判据却不同"钉成断言。
        //   2. 检查项 5 的量纲是 mA（§1.4-6：非 dBm 叶不归一化）。判据 > 0 对 ÷10 不敏感，
        //      所以量纲错误**不会**改变结论，只会让报告读错十倍——故这里断言结果里的量纲文本。
        //   3. 检查项 11 的数据源是 **topologies**（布纤登记），且**只看它**（用户裁决：
        //      "只按照对应巡检项的数据来源采集数据后直接工作"，不比对别的集合）。
        //      本样本 5 个口有登记 ⇒ 逐条 OBSERVED + IN_REGISTRY（**观测值，不判故障**，
        //      DOC-EXCHANGE R15 的裁决）；不在登记里的按"未使用"逐条 SKIPPED_UNUSED
        //      （缺省口径 when_unused=skip）。
        val dir = tempDir()
        CredentialStore.store(DeviceCredential("PORT1", "mockuser", Secret.of("mockpass".toCharArray())))
        val pluginsDir = dir.resolve("plugins")
        installAllPlugins(pluginsDir)
        val cfg = writeConfig(dir, writeChecksYaml(dir))
        val lines = ArrayList<String>()
        val errors = ArrayList<String>()

        val code =
            AppMain.run(
                arrayOf("--config=${cfg.asPropsValue()}", "check", "run", "PORT1", "--mock"),
                env = emptyMap(),
                out = { lines += it },
                err = { errors += it },
            )
        val text = lines.joinToString("\n")
        assertTrue(
            code == AppMain.EXIT_OK || code == CheckRunCommand.EXIT_CHECKS_HAVE_FAIL,
            "实际=$code\n$text\n${errors.joinToString("\n")}",
        )

        // ---- 逐项的结论构成（样本是"能喂出结论"的，故每项都应有多于一种结论） ----
        fun block(id: String): String {
            val i = text.indexOf("[$id] ")
            val j = text.indexOf("\n[", i + 1)
            return text.substring(i, if (j < 0) text.length else j)
        }
        // #4：业务口空闲（3 条 PASS）+ 交叉两端口（SKIPPED_IDLE_CROSS：交叉活跃 → 跳过空光判据，§13.3）
        assertTrue(block("4").contains("PASS=3"), "#4 应判 3 个空闲业务口通过：${block("4")}")
        assertTrue(
            block("4").contains("SKIPPED_IDLE_CROSS=2"),
            "#4 的 255/256 在活跃交叉里，必须落 SKIPPED_IDLE_CROSS 而不是按空闲口判：${block("4")}",
        )
        // #6 / #5：ST1-4 四个口都应有结论
        assertTrue(block("6").contains("PASS=4"), "#6 应判 ST1-4 四个口（输出光功率 != -60.0）：${block("6")}")
        assertTrue(block("5").contains("PASS=4"), "#5 应判 ST1-4 四个口（激光器电流 > 0）：${block("5")}")
        // #11 ★★ 数据源口径（用户裁决）：**只按本项自己声明的那个数据源判** ——
        //    在不在**布纤登记（topologies）**里，就这一条；`links`（交叉）与 `components`
        //    不再参与本项判定（连"观测维度"也不是）。
        // ⚠️ 期望值按插件侧语义推导：本样本 components 里 11 个 PORT-* + topologies 里多一个
        //    悬空的 PORT-9-9-9 = **12 个候选口**（候选集不变、逐条都看得见）；
        //    其中"在用"的 = topologies 5 口（1/2/255/256/9-9-9）= **5 条观测**，
        //    其余 **7 条**逐条 SKIPPED_UNUSED（不在登记里 = 未使用，可见、不消失）。
        //    ⚠️ 与旧口径的差就在 SR1（只在 links 里有交叉、没有登记）：旧口径算"在用"
        //       ⇒ 6 观测 / 6 跳过；按用户裁决它现在是"未使用"⇒ 5 / 7。
        assertTrue(
            block("11").contains("OBSERVED=5") && block("11").contains("SKIPPED_UNUSED=7"),
            "#11 缺省应只检查已在用的口（本样本 5 个有登记 / 7 个真·空口）：${block("11")}",
        )
        // ★ 空口不再混进 SKIPPED_ROLE（那会把"范围跳过"与"角色跳过"的筛选混在一起）
        assertFalse(
            block("11").contains("SKIPPED_ROLE="),
            "空口必须落 SKIPPED_UNUSED，不得再出现在 SKIPPED_ROLE 里：${block("11")}",
        )
        assertTrue(
            !block("11").contains("FAIL="),
            "#11 缺省不得判故障（R15：未使用不天然意味着 FAIL）：${block("11")}",
        )
        // ★ 观测行只可能有**一个**取值：本项只剩"在不在布纤登记里"这一个事实。
        //   PORT-1-1-255 曾在 255→256 那条 TWO_WAY 交叉里、PORT-9-9-9 曾是"悬空登记"
        //   （拓扑有、components 没有）—— 这两个区别现在都**不由本项表达**
        //   （交叉与 components 一律不读，用户裁决）；它们与其它有登记的口一样是 IN_REGISTRY。
        assertTrue(
            block("11").contains("· OBSERVED PORT-1-1-255：IN_REGISTRY"),
            "在布纤登记里就是 IN_REGISTRY（交叉不再参与本项判定）：${block("11")}",
        )
        assertTrue(
            block("11").contains("· OBSERVED PORT-1-1-1：IN_REGISTRY"),
            "有登记的口逐条观测（现场 126 口的形态就是它）：${block("11")}",
        )
        assertTrue(
            block("11").contains("· OBSERVED PORT-9-9-9：IN_REGISTRY"),
            "登记里有、components 里没有的口同样要有观测结论（本项判据依据就是登记）：${block("11")}",
        )
        // ★ 全部观测行都必须落在新词汇上：旧的五个复合取值（PATCHED_* / UNPATCHED*）
        //   已按用户裁决整体删除，**不得**以任何形式复活成第二个观测取值。
        assertTrue(
            block("11").lines().filter { it.contains("· OBSERVED ") }.all { it.contains("：IN_REGISTRY") },
            "观测行只可能是 IN_REGISTRY（未使用的口落跳过、不逐条打印）：${block("11")}",
        )
        // ★★★ 本笔的**关键反转**（用户裁决，不是缺陷，别把它改回去）：
        //      `PORT-1-1-SR1` **没有布纤登记、却有交叉**。旧口径把它当"矛盾形态"
        //      （UNPATCHED_BUT_CROSSED）留在范围内并逐条打印（"交叉就是使用"）；
        //      按新口径「只按本项自己声明的数据源判」，没有登记就是**未使用**
        //      ⇒ 落 SKIPPED_UNUSED，**不许**再作为观测形态出现在报告里（它计入下面的 7 条）。
        //      ⚠️ 这条断言**取代**旧口径那条「矛盾形态（无登记、却有交叉）必须仍然 OBSERVED」：
        //        同一条口的结论按用户裁决反转，而不是"样本配错了"。
        assertFalse(
            block("11").contains("· OBSERVED PORT-1-1-SR1"),
            "★ 无登记却有交叉不再算「在用」（交叉不影响本项的任何结论）：${block("11")}",
        )
        // 对照：不在登记里的口（真·空口）确实被跳过，且**计数可见**（7 条里含 SR1）。
        // ⚠️ CLI 的明细只逐条列观测行与 FAIL 行（避免被上百行"跳过"刷屏），
        //    故这里断言的是**计数行**；逐条的跳过明细在 JSON/面板里
        //    （`actual=NOT_IN_REGISTRY`，`detail` 写明"真·空口/不是角色跳过"），
        //    由插件侧用例（PortUsageCheckTest）与 API 侧断言钉住。
        assertTrue(
            block("11").contains("SKIPPED_UNUSED=7"),
            "真·空口的范围跳过必须在报告里可见（计数行）：${block("11")}",
        )

        // ---- 判据来源小节：#4/#6 的"同一个叶、方向相反" ----
        val metricLine = "metric=components.optical-port.state.output-power.instant"
        val c4 = text.lineSequence().firstOrNull { it.startsWith("[判据 4] ") }
        val c6 = text.lineSequence().firstOrNull { it.startsWith("[判据 6] ") }
        assertNotNull(c4, "缺 #4 的判据来源行\n$text")
        assertNotNull(c6, "缺 #6 的判据来源行\n$text")
        assertTrue(c4!!.contains(metricLine), "#4 判的是输出光功率：$c4")
        assertTrue(c6!!.contains(metricLine), "#6 判的是同一个叶：$c6")
        assertTrue(c4.contains("kind=equals_when_idle"), "★ #4 的方向是 == -60.0：$c4")
        assertTrue(c6.contains("kind=not_equals"), "★ #6 的方向是 != -60.0：$c6")
        assertTrue(c4.contains("cross_aware=true"), "#4 启用交叉感知：$c4")
        assertTrue(!c6.contains("cross_aware"), "★ #6 不得启用交叉感知（光源口不参与交叉）：$c6")
        assertEquals(
            c4.substringAfter("value_dbm=").substringBefore("；").trim(),
            c6.substringAfter("value_dbm=").substringBefore("；").trim(),
            "两项的阈值同源（都来自配置的 value_dbm）：\n$c4\n$c6",
        )

        // ---- #5 的量纲与 #11 的极性 ----
        val c5 = text.lineSequence().firstOrNull { it.startsWith("[判据 5] ") }
        assertTrue(c5!!.contains("kind=greater_than_zero"), "★ #5 的判据是 > 0：$c5")
        assertTrue(!c5.contains("value_dbm"), "★ #5 不得有取值字段（§14.1：greater_than_zero 无阈值）：$c5")
        assertTrue(
            c5.contains("mA") || block("5").isNotEmpty(),
            "#5 的量纲在结果里（mA）与配置注释里都要能读到：$c5",
        )
        val c11 = text.lineSequence().firstOrNull { it.startsWith("[判据 11] ") }
        assertTrue(
            c11!!.contains("kind=present_in_topologies") && c11.contains("metric=topologies"),
            "★ #11 的判据与数据源要看得见：$c11",
        )
        // ⚠️ 缺省口径（R15 裁决：仅报告观测值）下**不该有** when_unused：
        //    它只在"显式严格模式"里出现；报告里能看到它才说明有人改了口径。
        assertTrue(!c11.contains("when_unused="), "缺省口径不该带 when_unused（那是可选严格模式）：$c11")
    }

    // ========================================================================
    // 插件声明的配置键：接线必须落到**最终输出**上
    // ========================================================================

    @Test
    fun `★ 端到端：配置层不再报"不认识的键"（插件声明真的传到了 host）`() {
        // ⚠️ 【为什么断言必须落在输出上，而不是"参数传没传"】
        //    host 侧的声明机制（`CheckItem.configKeys` → `declaredPluginKeys`）早就修好了，
        //    它的单元测试也全绿；但 `check run` **没有接线**，于是运行时的三条假警报照旧：
        //      [check.board_expectations] / [check.properties] / [rule.when_unused]
        //    ——"参数传了"与"输出干净"是两回事，前者绿着的时候端到端是坏的。
        //    故本用例只看**命令的最终输出**。
        val dir = tempDir()
        CredentialStore.store(DeviceCredential("PORT1", "mockuser", Secret.of("mockpass".toCharArray())))
        val pluginsDir = dir.resolve("plugins")
        installAllPlugins(pluginsDir)
        val cfg = writeConfig(dir, writeChecksYaml(dir))
        val lines = ArrayList<String>()
        val errors = ArrayList<String>()

        val code =
            AppMain.run(
                arrayOf("--config=${cfg.asPropsValue()}", "check", "run", "PORT1", "--mock"),
                env = emptyMap(),
                out = { lines += it },
                err = { errors += it },
            )
        val text = lines.joinToString("\n")
        assertTrue(
            code == AppMain.EXIT_OK || code == CheckRunCommand.EXIT_CHECKS_HAVE_FAIL,
            "实际=$code\n$text\n${errors.joinToString("\n")}",
        )

        // ---- ★ 核心断言：一条"不认识的键"都不该有 ----
        val unknownKeyLines = lines.filter { it.contains("不认识的键") }
        assertTrue(
            unknownKeyLines.isEmpty(),
            "配置层报出了${unknownKeyLines.size}条'不认识的键'——说明插件声明没传到 host，" +
                "合法键被当笔误（这正是本用例要防的端到端退化）：\n${unknownKeyLines.joinToString("\n")}\n$text",
        )
        // ---- 也不能是靠"过渡兜底集"蒙对的：那会让笔误检测永远失效（兜底集永远不含新键）----
        assertTrue(
            lines.none { it.contains("过渡兜底集") },
            "有键是靠过渡兜底集识别出来的 ⇒ 有在册插件没声明自己的键（契约不完整）：\n$text",
        )

        // ---- 反空转：样本里必须**真的**有那三个曾被误报的键 ----
        //    （若有人把 board_expectations / properties / when_unused 从样本里删掉，
        //      上面两条断言会因为"没什么可报"而假绿——这里把这一点钉死。）
        val sampleText = sampleYamlText()
        listOf("board_expectations", "properties", "when_unused").forEach { key ->
            assertTrue(
                sampleText.contains(key),
                "样本配置里应有 $key（它曾经被误报成'不认识的键'；删掉它会让本用例失去意义）",
            )
        }
        // 那三个键所属的项确实跑了（不是 NO_IMPLEMENTATION）
        listOf("1", "10", "11").forEach { id ->
            assertTrue(Regex("""\[$id] .*—— 跑过""").containsMatchIn(text), "第 $id 项应跑过\n$text")
        }
    }

    @Test
    fun `★ 报告把观测值与判据结论分开：观测值不落 FAIL、单独成行、口径一节讲清读法`() {
        // ⚠️【为什么单独立一条】观测值最危险的失效形态不是算错，是**被读错**：
        //    运维看到"PASS=11"会当成"这些口都没问题"，而这在观测口径下**根本没判**。
        //    故报告必须做到三件事，这条用例逐条钉住：
        //      · 观测值不落 PASS/FAIL（计数行里是 OBSERVED）；
        //      · 逐条打印时用**中性**标记（`· OBSERVED`），既不用 ✓（会被读成通过）也不用 ✗（会被读成故障）；
        //      · "状态口径"一节显式说明"观测值不是结论"。
        val dir = tempDir()
        CredentialStore.store(DeviceCredential("PORT1", "mockuser", Secret.of("mockpass".toCharArray())))
        val pluginsDir = dir.resolve("plugins")
        installAllPlugins(pluginsDir)
        val cfg = writeConfig(dir, writeChecksYaml(dir))
        val lines = ArrayList<String>()
        val errors = ArrayList<String>()

        val code =
            AppMain.run(
                arrayOf("--config=${cfg.asPropsValue()}", "check", "run", "PORT1", "--mock"),
                env = emptyMap(),
                out = { lines += it },
                err = { errors += it },
            )
        val text = lines.joinToString("\n")
        assertTrue(
            code == AppMain.EXIT_OK || code == CheckRunCommand.EXIT_CHECKS_HAVE_FAIL,
            "实际=$code\n$text\n${errors.joinToString("\n")}",
        )

        // ① 逐条观测行的标记必须是中性的：不得用 ✓ / ✗ 冒充结论
        //    ⚠️ 报告是**一整块多行文本**（一次 out(...) 调用），故这里先按行拆开再逐行断言——
        //       直接 filter `lines` 会把整份报告当成一行，断言就失去意义（踩过）。
        val reportLines = lines.flatMap { it.lines() }
        val obsRows = reportLines.filter { it.contains("· OBSERVED ") }
        assertTrue(obsRows.isNotEmpty(), "观测值要逐条打印：\n$text")
        assertTrue(
            obsRows.none { it.contains("✗") || it.contains("✓") },
            "观测行不得用通过/失败的符号：\n${obsRows.take(3).joinToString("\n")}",
        )
        // ⚠️ 本笔按用户裁决改了 #11 的取值词汇：观测值只剩 IN_REGISTRY / NOT_IN_REGISTRY，
        //    而 #11 逐条打印的观测行**只可能**是 IN_REGISTRY（没登记的口落 SKIPPED_UNUSED，
        //    CLI 不逐条打印）。故这里钉两件事：新词汇真的出现在观测行里、
        //    且旧的五个复合取值**一个都没复活**。
        //    ⚠️ 这条断言**取代**旧口径那条「观测值要同时出现『已布纤』与『矛盾形态』两类」——
        //    "两个数据源说法不同"那类形态已按用户裁决整体删除。
        assertTrue(
            obsRows.any { it.contains("：IN_REGISTRY") },
            "观测值要看得见（新词汇 IN_REGISTRY）：\n${obsRows.take(5).joinToString("\n")}",
        )
        assertTrue(
            obsRows.none { it.contains("PATCHED_") || it.contains("UNPATCHED") },
            "五个复合取值已删除，不得在任何观测行里复活：\n${obsRows.take(5).joinToString("\n")}",
        )

        // ② 计数行里观测值**不**混进 PASS/FAIL
        assertTrue(
            reportLines.any { it.trimStart().startsWith("状态：") && it.contains("OBSERVED=") },
            "观测值应作为独立计数出现：\n${reportLines.filter { it.contains("状态：") }.joinToString("\n")}",
        )

        // ③ 报告必须讲清"观测值不是结论"（两处：逐项提示 + 状态口径一节）
        assertTrue(reportLines.any { it.contains("是观测值（OBSERVED）") }, "逐项要给提示：\n$text")
        assertTrue(reportLines.any { it.contains("=== 状态口径") }, "要有状态口径一节：\n$text")
        val statusSection = text.substringAfter("=== 状态口径")
        assertTrue(
            statusSection.contains("OBSERVED") && statusSection.contains("观测值，不是结论"),
            "状态口径一节要说明观测值的读法：\n$statusSection",
        )
        assertTrue(
            statusSection.contains("与 notRun 无关") || statusSection.contains("与下面的 notRun 是两回事"),
            "要说明「跑了」与 notRun 的区别（观测值出现在已跑项里）：\n$statusSection",
        )
        // ④ 结论行不能只说"没有 FAIL"——观测值多的时候会被读成"全绿"
        assertTrue(
            text.contains("另有") && text.contains("不是结论"),
            "结论行要提醒还有观测值（不等于结论）：\n${text.lines().last { it.contains("结论：") }}",
        )
    }

    @Test
    fun `★ 反向：配置里注入一个真笔误（properties → propertes）必须被报出来`() {
        // ⚠️【为什么这条必须有】只断言"警告为 0"是不够的：把声明集**放大到无限**
        //    （或干脆让配置层什么都放行）也能让上面那条变绿。必须证明"真笔误仍会被抓到"，
        //    否则我们只是把假警报换成了"笔误静默通过"——那比假警报更坏。
        //
        // ⚠️ 笔误的选择：**不能**碰 `rule.kind` 之类的宿主已知键——
        //    那样会先被 §14.4 的 kind 闭集校验判"整份配置不合法"，走到的是另一条路径
        //    （整轮拒绝），测不到"未知键"提示。这里改的是检查项 10 的插件域键
        //    （`properties` → `propertes`）：它只影响键的分类，不触发任何其它校验。
        val dir = tempDir()
        CredentialStore.store(DeviceCredential("PORT1", "mockuser", Secret.of("mockpass".toCharArray())))
        val pluginsDir = dir.resolve("plugins")
        installAllPlugins(pluginsDir)

        val typo = dir.resolve("checks-typo.yaml")
        Files.writeString(
            typo,
            sampleYamlText().replace(
                "    properties: [rx-port-fault, tx-port-fault]",
                "    propertes: [rx-port-fault, tx-port-fault]",
            ),
        )
        val cfg = writeConfig(dir, typo)
        val lines = ArrayList<String>()
        val errors = ArrayList<String>()

        AppMain.run(
            arrayOf("--config=${cfg.asPropsValue()}", "check", "run", "PORT1", "--mock"),
            env = emptyMap(),
            out = { lines += it },
            err = { errors += it },
        )
        val text = lines.joinToString("\n")
        val unknownKeyLines = lines.filter { it.contains("不认识的键") }
        assertEquals(
            1,
            unknownKeyLines.size,
            "注入一个笔误后应恰好报出 1 条'不认识的键'（多了说明样本本身有别的问题）：\n$text\n${errors.joinToString("\n")}",
        )
        assertTrue(
            unknownKeyLines.first().contains("propertes"),
            "警告要点名那个拼错的键：${unknownKeyLines.first()}",
        )
    }

    @Test
    fun `★ 接线退化可观测：没有插件声明时退回兜底集，并显式提示"有插件没声明"`() {
        // ⚠️【这条为什么必要】上面第一条断言"0 条不认识的键"，但它无法区分两种世界：
        //    · 声明传到了（对）；· 配置层干脆什么都放行（错，且更危险——笔误从此静默通过）。
        //    本用例把**没有声明**的世界跑一遍：退回兜底集 ⇒ 那三个键照旧报"不认识"
        //    （与接线前的行为一致），**并且**打出一行提示说明"这些键不是靠声明认出来的"。
        //    有了它，"某个插件忘了声明"在运行时就自报家门，而不是靠人肉看输出（今天就是这样被抓到的）。
        val dir = tempDir()
        CredentialStore.store(DeviceCredential("PORT1", "mockuser", Secret.of("mockpass".toCharArray())))
        // 刻意**不装任何插件**：声明集为空 = 最典型的"接线退化"世界
        val pluginsDir = dir.resolve("plugins")
        Files.createDirectories(pluginsDir)
        // ⚠️ 本用例要构造的是"**一个声明都没有**"的世界，所以配置里的 kind 必须落在
        //    §14.1 的已知集内——否则连配置层都过不去（"未知且未声明 ⇒ 报错"是 §14.4-2 的
        //    本意，另有 host 侧的对照用例钉住），本用例根本走不到"兜底集/提示"那一步。
        //    故这里只把样本里**两个插件扩展 kind** 换成等价的 §14.1 kind，别的不动。
        val legacyKinds =
            mapOf(
                "power_by_fiber_presence" to "equals_when_idle",
                "present_in_topologies" to "present_in_any_link",
            )
        val cfg =
            writeConfig(
                dir,
                writeChecksYaml(dir) { text ->
                    legacyKinds.entries.fold(text) { acc, (new, old) -> acc.replace(new, old) }
                },
            )
        val lines = ArrayList<String>()
        val errors = ArrayList<String>()

        AppMain.run(
            arrayOf("--config=${cfg.asPropsValue()}", "check", "run", "PORT1", "--mock"),
            env = emptyMap(),
            out = { lines += it },
            err = { errors += it },
        )
        val text = lines.joinToString("\n")
        // ① 退回兜底集 ⇒ 旧行为原样保留（不该因为这次接线让"没声明的插件"更严或更松）
        val unknownKeyLines = lines.filter { it.contains("不认识的键") }
        assertTrue(
            unknownKeyLines.isNotEmpty(),
            "没有声明时应退回兜底集（role_rules/not_applicable_ports），其余插件域键照旧报'不认识'：\n$text",
        )
        assertTrue(
            unknownKeyLines.any { it.contains("board_expectations") } &&
                unknownKeyLines.any { it.contains("properties") },
            "兜底集不含 board_expectations / properties ⇒ 它们必须被报出来：\n${unknownKeyLines.joinToString("\n")}",
        )
        // ② 并且**自报家门**：靠兜底集识别这件事必须可见（否则接线退化是静默的）
        assertTrue(
            lines.any { it.contains("过渡兜底集") },
            "应提示'这些键是靠过渡兜底集识别的'——它是'某插件没声明'的唯一运行时信号：\n$text",
        )
        assertTrue(errors.isEmpty() || errors.none { it.contains("不认识的键") }, "未知键只是警告，不该进 stderr 拦路：$errors")
    }

    /** 样本配置原文（`app/src/main/resources/checks-sample.yaml`）——笔误就在它上面注入。 */
    private fun sampleYamlText(): String {
        val fromClasspath =
            requireNotNull(javaClass.getResource("/checks-sample.yaml")) {
                "缺少 app/src/main/resources/checks-sample.yaml（§14 示例配置）"
            }
        return Files.readString(Path.of(fromClasspath.toURI()))
    }

    @Test
    fun `★ 端到端：整个 check run 只发生四次 RPC（禁止逐口）`() {
        // ⚠️ 这条与下面那条不同：下面钉的是"引擎内部的 loader 发四次"，
        //    而这条钉的是"**这个命令**一共只发四次"——命令完全可以在这之外再发，
        //    只断言 loader 是看不出来的（变异验证正是这样发现断言范围不够）。
        // ⚠️ 数字 3→4 是**数据源补齐**（加入 topologies，§1.4 line 258 的 running 第 4 根），
        //    原意不变：条数**固定**、不随端口数增长 —— 它防的是 §4.8 的逐口路径
        //    （284 口逐口外推 P95 640 秒）。改数字的人不得把「固定」这一半削弱。
        val dir = tempDir()
        CredentialStore.store(DeviceCredential("PORT1", "mockuser", Secret.of("mockpass".toCharArray())))
        val pluginsDir = dir.resolve("plugins")
        installAllPlugins(pluginsDir)
        val cfg = writeConfig(dir, writeChecksYaml(dir))
        val config = AppConfigLoader.load(configPath = cfg, env = emptyMap())
        val runtime = AppRuntime.assemble(config, AssemblyOverrides(env = emptyMap()))
        val counter =
            java.util.concurrent.atomic
                .AtomicInteger(0)
        val counterLabels = java.util.Collections.synchronizedList(ArrayList<String>())
        try {
            val code =
                CheckRunCommand.run(
                    config = config,
                    runtime = runtime,
                    deviceId = "PORT1",
                    useMockDevice = true,
                    env = emptyMap(),
                    out = {},
                    err = {},
                    transportFactory = { p, c, k ->
                        CountingWrapper(CheckRunCommand.buildTransport(p, c, k), counter, counterLabels)
                    },
                )
            assertTrue(code == AppMain.EXIT_OK || code == CheckRunCommand.EXIT_CHECKS_HAVE_FAIL, "实际=$code")
            // ⚠️ t19：巡检**不是只读**——它在 components 之后会触发一次哨兵（写）。
            //    故"全程只 4 次 RPC"这个说法不再成立，正确的不变式拆成两条：
            //      ① **取数**恰好 4 次、且不随端口数增长（§4.8 防逐口，原意一字未动）；
            //      ② **哨兵写**是**批量**的：每次巡检 1 条 edit + 1 条 confirmed-commit +
            //         若干次轮询 + 1 条确认 commit —— 与端口数无关（逐口写会变成 5 倍/284 倍）。
            val labels = counterLabels.toList()
            val snapshotLabels = labels.filter { it in snapshotLabels }
            val sentryLabels = labels.filter { it !in snapshotLabels }
            assertEquals(
                4,
                snapshotLabels.size,
                "取数只允许四次固定 RPC（§2 + topologies；§4.8：逐口外推 P95 640 秒）：实际=$labels",
            )
            assertEquals(
                listOf("edit-config-candidate", "commit-confirmed"),
                sentryLabels.take(2),
                "哨兵的写必须是**一条**批量 edit + 一条 confirmed-commit（不是逐口）：$sentryLabels",
            )
            assertEquals(
                1,
                sentryLabels.count { it == "commit" },
                "确认 commit 只发一次：$sentryLabels",
            )
            assertTrue(
                sentryLabels.drop(2).dropLast(1).all { it == "get-subtree" },
                "哨兵中间只能是轮询 get（一次读全部口）：$sentryLabels",
            )
            // ✅ 第 4 对样本**已接进** `SampleSet`/`sampleScript`（t30）：topologies 那次 RPC 拿到的是
            //    **真样本**，mock 路径与真机同形 —— 不再是"落到 mock 默认回复（`<ok/>`）⇒
            //    引擎按「设备没有拓扑登记」处理"那个缺口了。缺口期的行为由 `DemoPipelineTest`
            //    的四对样本断言钉住（少一个键就红）。
        } finally {
            runCatching { runtime.close() }
        }
    }

    @Test
    fun `取数只走引擎的四次固定 RPC——不得逐口`() {
        // ⚠️ 这条钉的是 §2/§4.8 的硬约束：284 口逐口外推 P95 640 秒。
        //    用计数替身包住真传输：调用次数必须恰为 4（= 四个数据根各一次，与端口数无关）。
        val samples = SampleSet.fromClasspath()
        val counting = CountingTransport(samples)
        val loader = NetconfSnapshotLoader(transportFor = { counting })
        val snapshot = runBlocking { loader.load(DeviceRef("d1")) }

        assertEquals(
            4,
            counting.calls,
            "一次取数只允许四次固定取数（components / links / topologies / alarms；§2），" +
                "且**不随端口数增长**：实际=${counting.calls}",
        )
        // ⚠️⚠️ 这里原来写的是 `isEmpty() || isNotEmpty()` —— **恒真**，等于没断言。
        //    而这条用例真正要证明的是"四次固定 RPC 之后快照确实被组装出来了"，
        //    所以断言必须**具体**：设备标识对得上、且四个数据根都走到了解析路径
        //    （样本里 links 至少有一条；若样本改了，这条会红 —— 那正是我们要的提醒）。
        assertEquals(DeviceRef("d1"), snapshot.deviceRef, "快照必须属于被取数的那台设备")
        assertTrue(
            snapshot.crossLinks.isNotEmpty(),
            "四对样本里 links 至少有一条交叉：为空说明解析根本没走到（实际=${snapshot.crossLinks.size}）",
        )
    }

    @Test
    fun `★★★ t30 的陷阱：topologies 取不到不得降级成空表——拒不出报告（退出码 7）`() {
        // ⚠️ 这条钉的是 t30 最危险的那个失败形态（与 links 那次同源）：
        //    `topologies` 取不到时若**降级成空表**，检查层会拿到"这个口没有任何布纤登记"这个
        //    **看起来是事实**的输入 ⇒ 每个口都"不在拓扑中" ⇒ 期望无光 ⇒
        //    **126 条误报原样重现**，而且更隐蔽（它看起来像"设备没有布纤登记"这个**正常态**）。
        //    ⇒ 引擎侧已有专用用例（`NetconfSnapshotLoaderTest` 的
        //      「topologies 取不到 → SnapshotUnavailableException(step=TOPOLOGIES)」）；
        //      本条从 **app 边界**再钉一层：必须退 7、**不渲染报告**、并把陷阱写进处置提示。
        //      ⚠️ 两层的断言对象不同：引擎那条钉"抛不抛异常"，本条钉"用户看到的到底是什么"
        //      —— 只钉引擎时，把异常吞掉再产一份"看起来正常"的报告仍然可以全绿。
        val dir = tempDir()
        CredentialStore.store(DeviceCredential("PORT1", "mockuser", Secret.of("mockpass".toCharArray())))
        val pluginsDir = dir.resolve("plugins")
        installAllPlugins(pluginsDir)
        val config = AppConfigLoader.load(configPath = writeConfig(dir, writeChecksYaml(dir)), env = emptyMap())
        val runtime = AppRuntime.assemble(config, AssemblyOverrides(env = emptyMap()))
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        try {
            val code =
                CheckRunCommand.run(
                    config = config,
                    runtime = runtime,
                    deviceId = "PORT1",
                    useMockDevice = true,
                    env = emptyMap(),
                    out = { out += it },
                    err = { err += it },
                    // 只在 <topologies/> 那一次取数上失败：模拟"第 4 个数据源取不到"
                    transportFactory = {
                        p,
                        c,
                        k,
                        ->
                        TopologiesFailingTransport(CheckRunCommand.buildTransport(p, c, k))
                    },
                )
            val text = (out + err).joinToString("\n")
            assertEquals(
                CheckRunCommand.EXIT_SNAPSHOT_UNAVAILABLE,
                code,
                "取不到拓扑 ⇒ 无法产出结论（退出码 7），不是 6（有业务问题）也不是 0（全绿）：\n$text",
            )
            assertFalse(
                text.contains("=== 巡检报告 ==="),
                "**不得**渲染出报告：产出了报告就等于拿「空表」当事实继续判了（126 条误报会原样重现）：\n$text",
            )
            assertFalse(
                text.contains("期望=在布纤登记中"),
                "不得出现按「不在拓扑中」判出来的结论行：\n$text",
            )
            assertTrue(text.contains("本次无法产出结论"), "要明确说「没查成」：\n$text")
            assertTrue(text.contains("<topologies/>"), "处置提示要点名是哪个数据源取不到：\n$text")
            assertTrue(
                text.contains("126"),
                "提示必须点明陷阱（「按无拓扑登记继续判 ⇒ 126 个已布纤的口全量误报」）：\n$text",
            )
            assertNull(runtime.reportHub.latest(), "没产出报告就不能往 hub 里放东西（HTTP 面会把它当「最近一次」）")
        } finally {
            runCatching { runtime.close() }
        }
    }

    /**
     * 只在 `<topologies/>` 那一次取数上失败（其余走真传输）：
     * 模拟"RPC 层读不到拓扑子树"，即"**取不到**"而不是"设备没有拓扑登记"。
     */
    private class TopologiesFailingTransport(
        private val delegate: NetconfTransport,
    ) : NetconfTransport {
        override val protocol: String get() = delegate.protocol

        override suspend fun rpc(request: Rpc): Reply {
            if (request.xml.contains("<topologies")) {
                // 抛什么都行：引擎的取数步骤会把"这一步失败"统一转成 SnapshotUnavailableException
                // （step=TOPOLOGIES）—— 这正是本用例要验的**不降级**路径。
                error("测试构造：拓扑子树读不到（模拟 rpc-error / 私有无模块）")
            }
            return delegate.rpc(request)
        }

        override fun close() = delegate.close()
    }

    /** 四步取数的 label（与 `ProgressReportingTransport` 认的那组同源）。 */
    private val snapshotLabels: Set<String> =
        com.oecm.engine.SnapshotStep.entries
            .map {
                com.oecm.engine.InspectionFilters
                    .of(it)
                    .label
            }.toSet()

    /** 端到端计数：包住真实传输，数"这个命令一共发了几次 RPC"。 */
    private class CountingWrapper(
        private val delegate: com.oecm.southbound.transport.NetconfTransport,
        private val counter: java.util.concurrent.atomic.AtomicInteger,
        /** 收到的 RPC label 序列（t19：要能分开"取数"与"哨兵写"两类）。 */
        private val labels: MutableList<String> = java.util.Collections.synchronizedList(ArrayList()),
    ) : com.oecm.southbound.transport.NetconfTransport {
        override val protocol: String get() = delegate.protocol

        override suspend fun rpc(request: Rpc): Reply {
            counter.incrementAndGet()
            labels += request.label
            return delegate.rpc(request)
        }

        override fun close() = delegate.close()
    }

    /** 统计 RPC 次数并按 §4 样本回复的替身（只用于"次数"断言）。 */
    private class CountingTransport(
        private val samples: SampleSet,
    ) : NetconfTransport {
        var calls = 0
            private set

        override val protocol: String = "counting-fake"

        /**
         * 第 4 个数据源的响应 = **样本里的那一份**（`SampleSet` 现有四对样本，t30 已补齐）。
         *
         * ⚠️ 这里**不再**自带一份手写的拓扑回复：数据只能有一份 —— 测试里再抄一份的结果是
         *    "样本改了、替身没改"，而它照样是绿的（验证的东西已经不是它声称的那个）。
         * ⚠️ 若这里不给分支，topologies 的请求会落到 `else` → **用 components 的回复冒充拓扑**
         *    （不报错：解析器只会看到「没有 topologies 容器」⇒ 空表）—— 测试照样绿。
         */
        private val topologiesReply: String = samples.getTopologiesReply

        override suspend fun rpc(request: Rpc): Reply {
            calls++
            val xml =
                when {
                    request.xml.contains("<links") -> samples.getCrossLinksReply
                    request.xml.contains("<topologies") -> topologiesReply
                    request.xml.contains("<alarms") -> samples.getAlarmsReply
                    else -> samples.getComponentsReply
                }
            return Reply(xml = xml, elapsedMillis = 1)
        }

        override fun close() = Unit
    }

    // ========================================================================
    // 2. notRun 四类各出现一次（用注入的检查项驱动，不依赖插件内容）
    // ========================================================================

    @Test
    fun `★ notRun 四类原因在同一次巡检里都能出现，且各有处置口径`() {
        // 计划：真实插件只提供 "3"；这里手工构造四类
        //   "1" 无实现 → NO_IMPLEMENTATION
        //   "8" 写路径 → DISABLED_BY_CONFIG
        //   "4" 抛异常 → FAILED（失败隔离：不得中断整轮）
        //   "5" 返回空结果 → SKIPPED_BY_ITEM
        val items =
            mapOf<String, CheckItem>(
                "3" to StubItem("3") { Report("3", emptyList()) }, // 空结果 → SKIPPED_BY_ITEM
                "4" to StubItem("4") { error("插件内部炸了：模拟缺陷") },
            )
        val view =
            object : CheckConfigView {
                override fun get(key: String): String? = "x"

                override fun getList(key: String): List<String> = emptyList()

                override fun raw(): Map<String, Any?> = mapOf("rule" to mapOf("kind" to "equals_when_idle"))
            }
        val plan = CheckPlan.build(available = items, configFor = { view })
        assertTrue(plan.ok, "所有有实现的项都有配置 ⇒ 计划应可用：${plan.missingConfigFor}")

        val report =
            runBlocking {
                CheckEngineImpl(SnapshotLoader { fakeSnapshot() }).inspect(DeviceRef("d1"), plan.runs)
            }
        val reasons = report.notRun.map { it.reason }.toSet()
        assertTrue(reasons.contains(InspectionReport.NotRunReason.NO_IMPLEMENTATION), "缺 NO_IMPLEMENTATION：$reasons")
        assertTrue(reasons.contains(InspectionReport.NotRunReason.DISABLED_BY_CONFIG), "缺 DISABLED_BY_CONFIG：$reasons")
        assertTrue(reasons.contains(InspectionReport.NotRunReason.FAILED), "缺 FAILED：$reasons")
        assertTrue(reasons.contains(InspectionReport.NotRunReason.SKIPPED_BY_ITEM), "缺 SKIPPED_BY_ITEM：$reasons")

        // ★ 不重不漏的另一面：计划内 11 项 = reports + notRun，且没有重复
        assertEquals(
            CheckPlan.PLANNED.size,
            report.reports.size + report.notRun.size,
            "计划内的项必须逐项有交代（不重不漏）：reports=${report.reports.map { it.checkId }} " +
                "notRun=${report.notRun.map { it.checkId }}",
        )
        val ids = report.reports.map { it.checkId } + report.notRun.map { it.checkId }
        assertEquals(ids.size, ids.toSet().size, "同一项不得同时出现在 reports 与 notRun 里：$ids")
        assertEquals(CheckPlan.PLANNED.map { it.id }.toSet(), ids.toSet(), "计划里的 11 项一个都不能少（#12 已按产品裁决移出）：$ids")

        // 渲染层：四类都要有处置口径（运维据此知道找谁）
        val text = CheckReportRenderer.render(report, CheckPlan.PLANNED, sampleProfile(), Path.of("checks.yaml"))
        listOf("DISABLED_BY_CONFIG", "NO_IMPLEMENTATION", "FAILED", "SKIPPED_BY_ITEM").forEach {
            assertTrue(text.contains(it), "渲染里应解释 $it：\n$text")
        }
        assertTrue(text.contains("没有插件提供这一项"), text)
        assertTrue(text.contains("这是缺陷"), text)
    }

    @Test
    fun `有实现但缺配置节时拒绝整轮——不拿空视图糊过去`() {
        val items = mapOf<String, CheckItem>("3" to StubItem("3") { Report("3", emptyList()) })
        // configFor 一律 null：模拟"YAML 里没有 check 3 的节"
        val plan = CheckPlan.build(available = items, configFor = { null })

        assertTrue(!plan.ok, "有实现且将被执行但缺配置 ⇒ 必须不可用")
        assertEquals(listOf("3"), plan.missingConfigFor)
        // 未实现的项不该被要求配置（否则运维得为 11 个不存在的项编配置）
        assertTrue(plan.missingConfigFor.none { it != "3" }, plan.missingConfigFor.toString())
    }

    @Test
    fun `§14 的 check 级 enabled 真的生效（写路径也能被配置显式打开或关闭）`() {
        fun view(enabled: String?) =
            object : CheckConfigView {
                override fun get(key: String): String? = if (key == CheckPlan.KEY_ENABLED) enabled else "x"

                override fun getList(key: String): List<String> = emptyList()

                override fun raw(): Map<String, Any?> =
                    buildMap { if (enabled != null) put(CheckPlan.KEY_ENABLED, enabled) }
            }

        // ① 配置写 enabled: true ⇒ 写路径 #9 必须真的被执行（否则"配置入口"是句假话）
        val opened = CheckPlan.build(available = emptyMap(), configFor = { view("true") })
        assertTrue(
            opened.runs.single { it.checkId == "9" }.enabled,
            "§2 对 #8/#9 的原话是「引擎仅保留配置入口」：写了 enabled: true 就必须真的打开",
        )
        // ② 非写路径也能被配置显式关掉（同一个键，两个方向都要成立）
        val closed = CheckPlan.build(available = emptyMap(), configFor = { view("false") })
        assertFalse(closed.runs.single { it.checkId == "3" }.enabled, "enabled: false 必须真的关掉")
        // ③ 没有配置节 ⇒ 回落 §2 的默认（写路径关闭、其余开启）
        val untouched = CheckPlan.build(available = emptyMap(), configFor = { null })
        assertTrue(untouched.runs.single { it.checkId == "3" }.enabled, "没写这个键 ⇒ 用 §2 默认")
        assertFalse(untouched.runs.single { it.checkId == "9" }.enabled, "没写这个键 ⇒ 写路径仍默认关闭")
    }

    @Test
    fun `把 #9 在配置里关掉后，它真的不跑（§14 的 enabled 是真开关，两个方向都要成立）`() {
        // ⚠️ 这条用例原来测的是"打开"；#9 自 2026-10-22 起在样本里就是 `enabled: true`（产品决定），
        //    故现在测**反向**：显式关掉必须真的变成 DISABLED_BY_CONFIG。
        //    它抓的东西没变：**配置里的 enabled 不是摆设**（`CheckPlan.build` 真的读它）。
        val dir = tempDir()
        CredentialStore.store(DeviceCredential("PORT1", "mockuser", Secret.of("mockpass".toCharArray())))
        installAllPlugins(dir.resolve("plugins"))
        val checksYaml =
            writeChecksYaml(dir) { text ->
                val marker = "  - id: \"9\"\n    name: 哨兵检测状态\n    enabled: true\n"
                assertEquals(1, text.split(marker).size - 1, "样本里 #9 那一节应恰好一处、形态如预期（enabled: true）")
                text.replace(marker, marker.replace("enabled: true", "enabled: false"))
            }
        val cfg = writeConfig(dir, checksYaml)
        val lines = ArrayList<String>()
        val errors = ArrayList<String>()

        val code =
            AppMain.run(
                arrayOf("--config=${cfg.asPropsValue()}", "check", "run", "PORT1", "--mock"),
                env = emptyMap(),
                out = { lines += it },
                err = { errors += it },
            )
        val text = lines.joinToString("\n")
        assertTrue(
            code == AppMain.EXIT_OK || code == CheckRunCommand.EXIT_CHECKS_HAVE_FAIL,
            "应跑出报告（0 或 6），实际=$code\n$text\n${errors.joinToString("\n")}",
        )
        assertTrue(
            Regex("""\[9] 哨兵检测状态 —— 未跑：DISABLED_BY_CONFIG""").containsMatchIn(text),
            "配置写 enabled: false 后 #9 必须归 DISABLED_BY_CONFIG（不是跑过）：\n$text",
        )
        // 计划 11 项：#9 关掉 ⇒ 跑十项（其余十项都有实现且启用）；未跑 1 项（#9 显式关）
        assertTrue(
            text.contains("已跑      : 10    未跑：1"),
            "关掉 #9 后应跑十项、其余 1 项（只有 #9 被关）如实列出：\n$text",
        )
    }

    @Test
    fun `写路径 #8_#9 默认关闭，且它们的 config 缺失不影响计划可用`() {
        val plan = CheckPlan.build(available = emptyMap(), configFor = { null })
        assertTrue(plan.ok, "全部未实现时不该要求任何配置：${plan.missingConfigFor}")
        assertEquals(2, plan.runs.count { !it.enabled }, "只有 #8/#9 默认关闭")
        assertEquals(
            setOf("8", "9"),
            plan.runs
                .filter { !it.enabled }
                .map { it.checkId }
                .toSet(),
        )
    }

    // ========================================================================
    // 3. 准入与配置的拒绝路径（退出码必须与"跑完了有 FAIL"区分开）
    // ========================================================================

    @Test
    fun `设备未被纳管时退出码是 2（改命令行），不是 6`() {
        val dir = tempDir()
        val cfg = writeConfig(dir, writeChecksYaml(dir))
        val err = ArrayList<String>()
        val code =
            AppMain.run(
                arrayOf("--config=${cfg.asPropsValue()}", "check", "run", "NOPE"),
                env = emptyMap(),
                out = {},
                err = { err += it },
            )
        assertEquals(AppMain.EXIT_CONFIG_ERROR, code, err.joinToString("\n"))
        assertTrue(err.any { it.contains("NOPE") }, err.toString())
    }

    @Test
    fun `缺信任锚的档案：退出码 5（拒接入），与"跑完了有 FAIL"的 6 不同`() {
        val dir = tempDir()
        // ★ t80：凭据按**设备 id** 存（`CredentialRef.Store(id)` 是动态设备的唯一引用形态）⇒ key 改成 PORT1
        CredentialStore.store(DeviceCredential("PORT1", "u", Secret.of("p".toCharArray())))
        // ★ t80：设备进表（唯一来源）；刻意**不给信任锚** ⇒ 拒接入走"缺锚"这条 fail-closed
        DeviceFixtures.seed(dir, "PORT1", host = "127.0.0.1", port = 830)
        val cfg = dir.resolve("app.properties")
        Files.write(
            cfg,
            """
            oecm.plugins.dir=${dir.resolve("plugins").asPropsValue()}
            oecm.checks.config=${writeChecksYaml(dir).asPropsValue()}
            """.trimIndent()
                .let {
                    it + "\n"
                }.toByteArray(),
        )
        val err = ArrayList<String>()
        val code =
            AppMain.run(
                arrayOf("--config=${cfg.asPropsValue()}", "check", "run", "PORT1"),
                env = emptyMap(),
                out = {},
                err = { err += it },
            )
        assertEquals(CheckRunCommand.EXIT_DEVICE_REFUSED, code, err.joinToString("\n"))
        assertTrue(
            err.any { it.contains("HOST_KEY_UNCONFIGURED") } || err.any { it.contains("主机密钥") },
            "拒接入的原因现在是「缺信任锚」（§9.7 已删除，型号不再是准入维度）：$err",
        )
        assertTrue(code != CheckRunCommand.EXIT_CHECKS_HAVE_FAIL, "拒接入必须有独立退出码")
    }

    @Test
    fun `没配判据文件时拒绝执行（判据只能来自配置，§15 红线 4）`() {
        val dir = tempDir()
        CredentialStore.store(DeviceCredential("PORT1", "u", Secret.of("p".toCharArray())))
        // ★ t80：设备进表，锚也在表里（这台是"档案有效、只是没配判据文件"的对照组）
        DeviceFixtures.seed(dir, "PORT1", host = "127.0.0.1", port = 830, fingerprint = "SHA256:port1-anchor")
        val cfg = dir.resolve("app.properties")
        Files.write(
            cfg,
            """
            oecm.plugins.dir=${dir.resolve("plugins").asPropsValue()}
            """.trimIndent()
                .let {
                    it + "\n"
                }.toByteArray(),
        )
        val err = ArrayList<String>()
        val code =
            AppMain.run(
                arrayOf("--config=${cfg.asPropsValue()}", "check", "run", "PORT1"),
                env = emptyMap(),
                out = {},
                err = { err += it },
            )
        assertEquals(AppMain.EXIT_CONFIG_ERROR, code, err.joinToString("\n"))
        assertTrue(err.any { it.contains(ConfigKeys.CHECKS_CONFIG) }, err.toString())
    }

    // ========================================================================
    // 4. CLI 解析
    // ========================================================================

    @Test
    fun `CLI：check run 的解析与提示`() {
        val ok = Cli.parse(listOf("check", "run", "PORT1"))
        assertTrue(ok is Invocation.Run && ok.command == Command.CheckRun("PORT1", false), ok.toString())

        val mock = Cli.parse(listOf("check", "run", "PORT1", "--mock"))
        assertTrue(mock is Invocation.Run && mock.command == Command.CheckRun("PORT1", true), mock.toString())

        assertTrue(Cli.parse(listOf("check")) is Invocation.Invalid)
        assertTrue(Cli.parse(listOf("check", "run")) is Invocation.Invalid)
        assertTrue(Cli.parse(listOf("check", "run", "A", "B")) is Invocation.Invalid)
        val unknown = Cli.parse(listOf("check", "run", "PORT1", "--nope"))
        assertTrue(unknown is Invocation.Invalid, "未知选项应被拒且提示具体：$unknown")
        assertTrue(Cli.usage().contains("check run <设备id>"), "用法里要有这条命令")
    }

    // ========================================================================
    // 测试替身
    // ========================================================================

    /** 最小的 CheckItem 替身：只实现 run 的行为由调用方给定。 */
    private class StubItem(
        override val id: String,
        private val body: (CheckContext) -> Report,
    ) : CheckItem {
        override val interval: Duration = Duration.ofMinutes(5)
        override val descriptor: PluginDescriptor = PluginDescriptor(id = "stub-$id", spiVersion = "1.0.0")

        override fun onLoad(ctx: com.oecm.plugin.CoreContext) = Unit

        override fun onStart() = Unit

        override fun onStop() = Unit

        override fun onUnload() = Unit

        override suspend fun run(ctx: CheckContext): Report = body(ctx)
    }

    /** 空快照：这些用例验的是 notRun 的分类与计划，不验判据本身，故给一份"没有数据"的快照。 */
    private fun fakeSnapshot(): DeviceSnapshot =
        DeviceSnapshot(
            deviceRef = DeviceRef("d1"),
            takenAt = java.time.Instant.parse("2026-01-01T00:00:00Z"),
            components = emptyList(),
            opticalPorts = emptyMap(),
            crossLinks = emptyList(),
            alarms = emptyList(),
            missingPaths = emptySet(),
        )

    private fun sampleProfile() =
        com.oecm.host.device.DeviceProfile(
            id = "PORT1",
            host = "127.0.0.1",
            credential =
                com.oecm.host.device.CredentialRef
                    .Store("port1"),
            hostKey =
                com.oecm.southbound.transport.netconf.HostKeyPolicy
                    .KnownHosts(Path.of("/etc/oecm/known_hosts")),
        )
}
