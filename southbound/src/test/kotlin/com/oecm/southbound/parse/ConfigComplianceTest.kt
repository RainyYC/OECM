package com.oecm.southbound.parse

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlScalar
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * §14 判据配置的**文档自合规**测试。
 *
 * ## 为什么需要这组测试（由文档维护侧提出，§14.4 的校验规则因此可执行）
 *
 * 维护侧的原话：*"这轮抓到的两处错误都是我『新加的规则否掉了同节的示例』——
 * 靠人读会反复漏，靠断言一次就够。"*
 *
 * 事实确实如此：V2.2 的 §14.4 新加了「port_role 闭集校验」与「scope 一致性校验」，
 * 而同节的 §14.3 示例 **两处都违反**（`where: [BUSINESS, SR, MON]` 里 `SR`/`MON`
 * 不在闭集内；override `[SR, MONT, MONR]` 未被外层覆盖）。这属于
 * 「文档的规则否掉了文档自己的示例」，靠人眼审阅会反复漏掉。
 *
 * ## 关键设计：读文档，而不是重写配置
 *
 * 本测试**直接解析 `goal-V2.2.md` 里 §14.3 的 YAML 代码块**，不在测试里复制一份配置。
 * 若在测试里重写，测的就成了"我抄得对不对"，而真正要防的是"文档自身前后不一致"——
 * 那是这次两处错误的实际形态。
 *
 * ## 边界（诚实声明）
 *
 * - §14.4-6「`subject` 粒度校验」：测试校验 `subject` 取值属 {board, port, alarm, link}，
 *   并**额外校验组件实例数可由 §1.2 推导为 10**（见第九节）。
 *   ⚠️ 但"运行时设备实际返回的板卡数 != 10 应报错"仍需真实设备快照，本阶段无法验证。
 * - §14.4-3「未知 metric 报错」需 metric 闭集，文档尚未给出完整词汇表，故只做非空校验。
 * - §14.4-4 的"零命中"半句需要端口角色全集，本阶段以「角色名 ∈ §15 闭集」近似。
 */
class ConfigComplianceTest {
    // ========================================================================
    // 基准：闭集定义（逐字取自文档，不是我自己列的）
    // ========================================================================

    /** §14.1 `rule.kind` 词汇表 */
    private val validKinds =
        setOf(
            "equals",
            "not_equals",
            "equals_when_idle",
            "blacklist_absent",
            "all_false",
            "present_in_any_link",
            "greater_than_zero",
        )

    /** §15 端口角色闭集（V2.2 已删除 MGMT） */
    private val validRoles =
        setOf(
            "BUSINESS",
            "SR1",
            "SR2",
            "MONT",
            "MONR",
            "ST1",
            "ST2",
            "ST3",
            "ST4",
        )

    /**
     * §14.2 `subject` 取值
     *
     * ⚠️ `device` 是 t21 新增的一格：检查项 8（哨兵下发结果）是设备级判据。
     *    与 host 的 `ChecksConfigValidator.validSubjects` 必须保持一致（两处各写一份是既有的分叉点）。
     */
    private val validSubjects = setOf("board", "port", "alarm", "link", "device")

    /** 需要 `value_dbm`（dBm 量纲）的 kind */
    private val dbmKinds = setOf("not_equals", "equals_when_idle")

    // ========================================================================
    // 文档定位与 YAML 提取
    // ========================================================================

    /** 定位仓库根下的 goal-V2.2.md。 */
    private fun locateDoc(): Path {
        // 首选：由 build.gradle.kts 注入的绝对路径。
        // ⚠️ 不靠"向上查找"作为首选——Gradle 执行测试时工作目录是模块目录，
        //    向上找可能撞到仓库之外的同名文件，静默校验了错误的对象。
        System.getProperty("oecm.specDoc")?.let { p ->
            val f = Paths.get(p)
            if (Files.isRegularFile(f)) return f
            error("系统属性 oecm.specDoc 指向的文件不存在：$p")
        }
        // 兜底（IDE 单跑测试时无系统属性）：自当前目录向上查找。
        var dir: Path? = Paths.get("").toAbsolutePath()
        while (dir != null) {
            val f = dir.resolve("goal-V2.2.md")
            if (Files.isRegularFile(f)) return f
            dir = dir.parent
        }
        error("找不到 goal-V2.2.md（自 ${Paths.get("").toAbsolutePath()} 向上查找）")
    }

    /**
     * 提取 §14.3 的 YAML 配置块。
     *
     * ⚠️ 刻意按【章节锚点】定位而不是"第一个 yaml 块"：
     *    文档里还有别的 yaml 块，按序号取会随文档增删而错位，
     *    那会让本测试在某次无关编辑后静默测错对象。
     */
    private fun extractConfigYaml(): String {
        val doc = locateDoc()
        val lines = Files.readAllLines(doc, Charsets.UTF_8)

        val startMarker = lines.indexOfFirst { it.trim() == "### 14.3 完整配置" }
        assumeTrue(startMarker >= 0, "文档中找不到 §14.3 完整配置 锚点")

        val fence =
            lines
                .withIndex()
                .firstOrNull { (i, l) -> i > startMarker && l.trim() == "```yaml" }
                ?: error("§14.3 之后找不到 ```yaml 代码块")

        val end =
            lines
                .withIndex()
                .firstOrNull { (i, l) -> i > fence.index && l.trim() == "```" }
                ?: error("§14.3 的 yaml 代码块没有闭合的 ```")

        return lines.subList(fence.index + 1, end.index).joinToString("\n")
    }

    private fun parseConfig(): YamlMap {
        val node = Yaml.default.parseToYamlNode(extractConfigYaml())
        assertTrue(node is YamlMap, "§14.3 的 YAML 顶层应为映射，实际=${node::class.simpleName}")
        return node as YamlMap
    }

    // ---- YAML 树的小工具（kaml 的键是 YamlScalar，需要按 content 匹配）----

    private fun YamlNode.mapAt(key: String): YamlMap? =
        (this as? YamlMap)
            ?.entries
            ?.entries
            ?.firstOrNull { it.key.content == key }
            ?.value as? YamlMap

    private fun YamlNode.nodeAt(key: String): YamlNode? =
        (this as? YamlMap)
            ?.entries
            ?.entries
            ?.firstOrNull { it.key.content == key }
            ?.value

    private fun YamlNode.scalarAt(key: String): String? = (nodeAt(key) as? YamlScalar)?.content

    private fun YamlNode.stringListAt(key: String): List<String>? =
        (nodeAt(key) as? YamlList)?.items?.mapNotNull { (it as? YamlScalar)?.content }

    /** 取 checks 列表。 */
    private fun checks(config: YamlMap): List<YamlMap> {
        val list =
            config.nodeAt("checks") as? YamlList
                ?: error("§14.3 配置缺少 checks 列表")
        return list.items.map {
            it as? YamlMap ?: error("checks 的每一项应为映射，实际=${it::class.simpleName}")
        }
    }

    private fun checkId(c: YamlMap): String = c.scalarAt("id") ?: "(无 id)"

    // ========================================================================
    // §1.2 板卡表的提取（供 D3 的实例计数）

    /** §1.2 表的一行：板型码、槽位列表、state/type。 */
    private data class BoardRow(
        val mmlModel: String,
        val slots: List<String>,
        val yangType: String,
    ) {
        /** 该行的组件实例数 = 槽位个数（"71,72" → 2 个实例）。 */
        val instanceCount: Int get() = slots.size
    }

    /**
     * 解析 §1.2 板卡表。
     *
     * ⚠️ 按【章节锚点】定位，与 §14.3 的 YAML 提取同理：
     *    文档里有多个表格，按序号取会随增删错位。
     */
    private fun boardRows(): List<BoardRow> {
        val lines = Files.readAllLines(locateDoc(), Charsets.UTF_8)
        val start = lines.indexOfFirst { it.trim().startsWith("### 1.2") }
        assumeTrue(start >= 0, "文档中找不到 §1.2 板卡表")

        val out = mutableListOf<BoardRow>()
        for (i in (start + 1) until lines.size) {
            val l = lines[i].trim()
            if (l.startsWith("### ")) break // 下一节即停
            if (!l.startsWith("|")) continue
            val cells = l.trim('|').split('|').map { it.trim() }
            if (cells.size < 6) continue
            if (cells[0] == "MML 型号" || cells[0].all { it == '-' }) continue // 表头/分隔行
            out +=
                BoardRow(
                    mmlModel = cells[0],
                    slots = cells[1].split(',').map { it.trim() }.filter { it.isNotEmpty() },
                    yangType = cells[4].substringAfterLast(':'),
                )
        }
        return out
    }

    // ========================================================================
    // 一、§14.4-2：rule.kind 闭集校验
    // ========================================================================

    @Test
    @DisplayName("★ §14.4-2：所有 rule.kind 必须在 §14.1 词汇表内")
    fun `all rule kinds are in closed vocabulary`() {
        val bad = mutableListOf<String>()
        for (c in checks(parseConfig())) {
            val enabled = c.scalarAt("enabled")?.toBoolean() ?: true
            if (!enabled) continue // disabled 项允许暂无 rule（如哨兵 8/9）
            val kind = c.mapAt("rule")?.scalarAt("kind")
            if (kind == null) {
                bad += "检查项 ${checkId(c)}：enabled 但缺少 rule.kind"
                continue
            }
            if (kind !in validKinds) bad += "检查项 ${checkId(c)}：kind=$kind 不在 §14.1 词汇表内"
        }
        assertTrue(
            bad.isEmpty(),
            "存在闭集外的 rule.kind（§14.4-2 要求启动即报错）：\n" + bad.joinToString("\n"),
        )
    }

    // ========================================================================
    // 二、§14.4-4：port_role 闭集校验（V2.2 新增，本轮抓到的真问题）
    // ========================================================================

    @Test
    @DisplayName("★ §14.4-4：where / role_overrides 的角色名必须在 §15 闭集内")
    fun `all port roles are in closed set`() {
        val bad = mutableListOf<String>()
        for (c in checks(parseConfig())) {
            val id = checkId(c)
            c.mapAt("where")?.stringListAt("port_role")?.forEach { r ->
                if (r !in validRoles) bad += "检查项 $id 的 where.port_role 含闭集外角色：$r"
            }
            (c.nodeAt("role_overrides") as? YamlList)?.items?.forEach { item ->
                (item as? YamlMap)?.stringListAt("port_role")?.forEach { r ->
                    if (r !in validRoles) bad += "检查项 $id 的 role_overrides.port_role 含闭集外角色：$r"
                }
            }
        }
        assertTrue(
            bad.isEmpty(),
            "存在 §15 闭集外的角色名（§14.4-4 要求报配置错误）。\n" +
                "⚠️ 注意是 SR1/SR2 而不是 SR，是 MONT/MONR 而不是 MON。\n" +
                bad.joinToString("\n"),
        )
    }

    // ========================================================================
    // 三、§14.4-5：scope 一致性（override ⊆ 外层 where）
    // ========================================================================

    @Test
    @DisplayName("★ §14.4-5：每条 role_override 的角色集必须被外层 where 覆盖")
    fun `overrides are covered by outer where`() {
        val bad = mutableListOf<String>()
        for (c in checks(parseConfig())) {
            val id = checkId(c)
            val overrides = (c.nodeAt("role_overrides") as? YamlList)?.items ?: continue
            val outer = c.mapAt("where")?.stringListAt("port_role")?.toSet()
            if (outer == null) {
                bad += "检查项 $id 有 role_overrides 但外层 where 未限定 port_role —— override 永不触发"
                continue
            }
            overrides.forEach { item ->
                val ov = (item as? YamlMap)?.stringListAt("port_role").orEmpty().toSet()
                val uncovered = ov - outer
                if (uncovered.isNotEmpty()) {
                    bad += "检查项 $id：override $ov 中的 $uncovered 未被外层 $outer 覆盖 → 死配置"
                }
            }
        }
        assertTrue(
            bad.isEmpty(),
            "存在 scope 不一致的 role_override（§14.4-5 要求报配置错误）：\n" + bad.joinToString("\n"),
        )
    }

    // ========================================================================
    // 四、§14.4-1：量纲校验（dBm 类 kind 必须有 value_dbm，非 dBm 类不得有）
    // ========================================================================

    @Test
    @DisplayName("★ §14.4-1：value_dbm 只用于 dBm 类 kind；非 dBm 量不得塞进 value_dbm")
    fun `value_dbm only used by dBm kinds`() {
        val bad = mutableListOf<String>()
        for (c in checks(parseConfig())) {
            val id = checkId(c)
            val rule = c.mapAt("rule") ?: continue
            val kind = rule.scalarAt("kind") ?: continue
            val hasDbm = rule.scalarAt("value_dbm") != null

            if (kind in dbmKinds && !hasDbm) {
                // equals_when_idle 允许从 defaults.power_no_light_dbm 取默认值，故仅提示
                if (kind == "not_equals") bad += "检查项 $id：kind=$kind 属 dBm 类但缺 value_dbm"
            }
            if (kind !in dbmKinds && hasDbm) {
                bad += "检查项 $id：kind=$kind 非 dBm 类，却写了 value_dbm（§14.4-1 禁止）"
            }
        }
        assertTrue(bad.isEmpty(), "量纲校验失败：\n" + bad.joinToString("\n"))
    }

    // ========================================================================
    // 五、§14.4-6：subject 取值闭集
    // ========================================================================

    @Test
    @DisplayName("§14.4-6：enabled 项的 subject 必须属 {board, port, alarm, link}")
    fun `subject values are valid`() {
        val bad = mutableListOf<String>()
        for (c in checks(parseConfig())) {
            val id = checkId(c)
            val enabled = c.scalarAt("enabled")?.toBoolean() ?: true

            // ⚠️ 只校验 enabled 项：§14.2 的 subject 表覆盖检查项 1–7、9–11；
            //    8（哨兵写路径，本次不实现）与 12（不映射，仅告警兜底）都 enabled:false，
            //    它们没有 subject 是合理的，不是文档缺陷。
            if (!enabled) continue

            val s = c.scalarAt("subject")
            if (s == null) {
                bad += "检查项 $id 已启用但缺少 subject"
                continue
            }
            if (s !in validSubjects) bad += "检查项 $id：subject=$s 不是 §14.2 允许的取值"
        }
        assertTrue(bad.isEmpty(), "subject 校验失败：\n" + bad.joinToString("\n"))
    }

    // ========================================================================
    // 六、结构完整性：能解析出来、id 唯一、必备字段存在
    // ========================================================================

    @Test
    @DisplayName("★ §14.3 配置块可被 YAML 解析，且 id 唯一、关键字段齐备")
    fun `config parses and has unique ids`() {
        val config = parseConfig()
        val cs = checks(config)
        assertTrue(cs.isNotEmpty(), "checks 不得为空")

        val ids = cs.map { checkId(it) }
        val dup =
            ids
                .groupingBy { it }
                .eachCount()
                .filterValues { it > 1 }
                .keys
        assertTrue(dup.isEmpty(), "check id 重复：$dup")

        for (c in cs) {
            val id = checkId(c)
            assertTrue(c.scalarAt("name") != null, "检查项 $id 缺少 name")
            assertTrue(c.scalarAt("enabled") != null, "检查项 $id 缺少 enabled")
        }
        println("§14.3 配置解析成功：${cs.size} 条检查项，id=${ids.joinToString(",")}")
    }

    // ========================================================================
    // 七、默认值单位校验（§14.4-1 的量纲一致性）
    // ========================================================================

    @Test
    @DisplayName("★ defaults 的阈值必须为 dBm 量级（拒绝把 0.1dBm 原值直接写进配置）")
    fun `defaults thresholds are in dBm magnitude`() {
        val d =
            parseConfig().mapAt("defaults")
                ?: error("§14.3 配置缺少 defaults")
        val noLight =
            d.scalarAt("power_no_light_dbm")
                ?: error("defaults 缺少 power_no_light_dbm")
        val v =
            noLight.toDoubleOrNull()
                ?: error("power_no_light_dbm 不是数字：$noLight")

        // 语义断言：-60.0 dBm 是"无光"基准。若有人把它写成 0.1dBm 原值（-600.0），
        // 或者把 dBm 当成 0.1dBm 再除一次（-6.0），这里都会红。
        assertEquals(
            -60.0,
            v,
            1e-9,
            "power_no_light_dbm 应为 -60.0 dBm（§1.4-6：功率是 dBm 直读，不是 0.1dBm）。" +
                "若得到 -600.0，是把配置写成了 0.1dBm 原值；若得到 -6.0，是把 dBm 又除了一次",
        )

        // 量级守卫：阈值必须落在光通信合理量级。134 dBm 这类误读会被拦下（§1.4-6 的物理论证）。
        val conv = d.scalarAt("convergence_delay_sec")?.toIntOrNull()
        assumeTrue(conv != null, "defaults 未提供 convergence_delay_sec")
        assertTrue(conv!! > 0, "convergence_delay_sec 必须为正，实际=$conv")
    }

    // ========================================================================
    // 八、防回归：曾出现的具体错误必须被规则拦住
    // ========================================================================

    @Test
    @DisplayName("★ 防回归：闭集校验必须能拦住历史上真实出现过的 SR / MON / MGMT")
    fun `closed set rejects historically observed mistakes`() {
        // 这三个都是真实写进过文档的错值，任何一个若被当作合法角色，本条即失败。
        for (bad in listOf("SR", "MON", "MGMT")) {
            assertTrue(
                bad !in validRoles,
                "$bad 不得出现在 §15 闭集里。" +
                    (
                        if (bad == "MON") {
                            " §1.3 只有 MONT/MONR，写 MON 会导致零命中、整组端口不被检查而报告无 FAIL。"
                        } else if (bad == "SR") {
                            " 闭集里是 SR1/SR2。"
                        } else {
                            " 网管口不进光口角色闭集；加一个现实中零命中的合法值会制造它要堵的静默失效。"
                        }
                    ),
            )
        }
        // 且这些值确实不在文档的 where/role_overrides 里
        val bad = mutableListOf<String>()
        for (c in checks(parseConfig())) {
            c.mapAt("where")?.stringListAt("port_role")?.forEach { r ->
                if (r in setOf("SR", "MON", "MGMT")) bad += "检查项 ${checkId(c)}.where: $r"
            }
            (c.nodeAt("role_overrides") as? YamlList)?.items?.forEach { item ->
                (item as? YamlMap)?.stringListAt("port_role")?.forEach { r ->
                    if (r in setOf("SR", "MON", "MGMT")) bad += "检查项 ${checkId(c)}.role_overrides: $r"
                }
            }
        }
        assertTrue(bad.isEmpty(), "文档配置里又出现了历史错值：$bad")
    }

    // ========================================================================
    // 九、D3（V2.2 补）：检查项 1/2 的组件实例数必须【由 §1.2 推导】而非硬编码
    // ========================================================================

    @Test
    @DisplayName("★ D3：§1.2 推导出的实例数必须等于 §14.4-6 声称的 10（且不得按表行数取 6）")
    fun `board instance count is derived not hardcoded`() {
        val rows = boardRows()
        assertTrue(rows.isNotEmpty(), "§1.2 表未解析出任何行")

        // §14.3 检查项 1/2 的 where 选定的组件类型
        val rows1and2 = checks(parseConfig()).filter { checkId(it) == "1" || checkId(it) == "2" }
        assertEquals(2, rows1and2.size, "应能取到检查项 1 与 2")
        val selectedTypes =
            rows1and2.first().mapAt("where")?.stringListAt("component_type")
                ?: error("检查项 1 的 where 缺少 component_type")

        // 按 where 选出的类型过滤 §1.2 的行 —— 这就是"按实例计数"的正确做法
        val selected = rows.filter { it.yangType in selectedTypes }
        val instanceCount = selected.sumOf { it.instanceCount }
        val rowCount = selected.size

        println(
            "§1.2 推导：板型行数=$rowCount，组件实例数=$instanceCount；" +
                "where 选定类型=$selectedTypes；各行=" +
                selected.joinToString(", ") { "${it.mmlModel}(${it.instanceCount})" },
        )

        // ⚠️ 核心断言：实例数是 10，而【表行数是 6】。
        //    §14.4-6 明确要求"校验应比对选出的组件实例数，不要按表行数校验"。
        //    若有人按行数（6）校验，或漏查 CTU/FAN/PAH 的第二块，这里都会红。
        assertEquals(
            10,
            instanceCount,
            "按 §1.2 推导的组件实例数应为 10（1+1+2+2+2+2）。" +
                "若得到 6，是把表行数（板型数）当成了实例数——§14.4-6 明确禁止",
        )
        assertEquals(
            6,
            rowCount,
            "§1.2 应为 6 个板型行（6 板型 / 10 实例是这道校验的关键区别）",
        )
    }

    @Test
    @DisplayName("★ D3：10 这个数字必须能从文档推导，不得作为常量散落在实现里")
    fun `ten is reproducible from the document`() {
        val rows =
            boardRows().filter {
                it.yangType in setOf("OCS", "CONTROLLER_CARD", "FAN", "POWER_SUPPLY")
            }
        // 逐行展示推导过程，失败时可直接看出哪一行被漏算
        val detail = rows.joinToString(" + ") { "${it.mmlModel}x${it.instanceCount}" }
        val total = rows.sumOf { it.instanceCount }
        println("推导：$detail = $total")
        assertEquals(10, total, "推导式 $detail 应等于 10")

        // 每一行都必须真的是多实例或单实例，且槽位解析正确
        for (r in rows) {
            assertTrue(
                r.slots.isNotEmpty(),
                "板型 ${r.mmlModel} 的槽位解析为空 —— 表格式可能已变，本测试需同步更新",
            )
        }
    }
}
