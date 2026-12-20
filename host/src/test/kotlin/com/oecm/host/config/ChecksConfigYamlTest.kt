package com.oecm.host.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * §14 判据配置链：YAML → `ChecksConfig` → 既有校验器 → `CheckConfigView`。
 *
 * ⚠️ 这组测试盯三件事（都是"链没通"时会静默失效的地方）：
 *  1. **解析出来的内存模型必须真的过既有校验器**（§14.4 的错误要能冒出来，
 *     而不是"解析成功 = 配置合法"）
 *  2. **原始节点必须透传**：插件认识的 `role_rules` / `not_applicable_ports`
 *     不在核心内存模型里，只能在原始树里活着——丢了它们，插件会拒绝运行
 *  3. **`raw()` 的形状必须对得上插件**（嵌套 Map / List / defaults 并入），
 *     因为 `CheckConfigReader.read(raw)` 直接按这些键取
 */
class ChecksConfigYamlTest {
    /** JUnit 的 assertNotNull 返回 void，这里要"断言 + 取值"一步到位。 */
    private fun <T : Any> nn(value: T?): T {
        assertNotNull(value)
        return value!!
    }

    /** 一份"最小但合法"的配置：够校验器通过，且含插件依赖的两个键。 */
    private val minimal =
        """
        version: 1
        defaults:
          power_no_light_dbm: -60.0
          missing_data_policy: report
          convergence_delay_sec: 600

        checks:
          - id: "3"
            name: 输入光功率
            enabled: true
            subject: port
            where: { port_role: [BUSINESS, SR1] }
            metric: optical_port.state.input_power.instant
            rule: { kind: equals_when_idle, value_dbm: -60.0 }
            role_overrides:
              - { port_role: [SR1], rule: { kind: not_equals, value_dbm: -60.0 } }
            cross_aware: true
            role_rules:
              - { role: BUSINESS, name_regex: "^PORT-1-1-(B?[0-9]{1,3})${'$'}" }
              - { role: SR1, ports: [PORT-1-1-SR1] }
            not_applicable_ports: [PORT-1-11-MONT, PORT-1-11-MONR]
        """.trimIndent()

    // ======================================================================
    // 解析
    // ======================================================================

    @Test
    @DisplayName("★ 合法配置：解析 → 既有校验器通过 → ok（versions/defaults/checks 都落位）")
    fun `合法配置解析通过`() {
        val parsed = ChecksConfigYaml.parse(minimal, source = "test.yaml")

        assertTrue(parsed.ok, parsed.describe())
        val config = nn(parsed.config)
        assertEquals(1, config.version)
        assertEquals(-60.0, config.defaults?.powerNoLightDbm)
        assertEquals("report", config.defaults?.missingDataPolicy)
        assertEquals(600, config.defaults?.convergenceDelaySec)
        assertEquals(1, config.checks.size)
        val c = config.checks.single()
        assertEquals("3", c.id, "id 一律取文本（YAML 里写 3 或 \"3\" 都要认）")
        assertEquals("port", c.subject)
        assertEquals(listOf("BUSINESS", "SR1"), c.where?.portRole)
        assertEquals("equals_when_idle", c.rule?.kind)
        assertEquals(-60.0, c.rule?.valueDbm)
        assertEquals(true, c.crossAware)
        assertEquals(listOf("SR1"), c.roleOverrides?.single()?.portRole)
        assertEquals(
            "not_equals",
            c.roleOverrides
                ?.single()
                ?.rule
                ?.kind,
        )
    }

    @Test
    @DisplayName("id 不加引号（`id: 3`）也能解析——文档与 DOC-EXCHANGE 两种写法都出现过")
    fun `id 不加引号`() {
        val parsed =
            ChecksConfigYaml.parse(
                """
                checks:
                  - id: 3
                    subject: port
                    metric: optical_port.state.input_power.instant
                    rule: { kind: equals_when_idle, value_dbm: -60.0 }
                """.trimIndent(),
            )
        assertTrue(parsed.ok, parsed.describe())
        assertEquals(
            "3",
            parsed.config!!
                .checks
                .single()
                .id,
        )
    }

    @Test
    @DisplayName("★ §14.4 语义错由**既有校验器**报出（解析器不重复实现规则）：kind 不在闭集")
    fun `语义错误走既有校验器`() {
        val parsed =
            ChecksConfigYaml.parse(
                """
                checks:
                  - id: "3"
                    subject: port
                    metric: optical_port.state.input_power.instant
                    rule: { kind: 我编的kind, value_dbm: -60.0 }
                """.trimIndent(),
            )

        assertFalse(parsed.ok, parsed.describe())
        assertNull(parsed.config, "有错时不得给出半成品配置")
        val err = parsed.errors.single()
        assertEquals("3", err.checkId)
        assertEquals("rule.kind", err.field)
        assertTrue(err.message.contains("我编的kind"), err.message)
    }

    @Test
    @DisplayName("★ §14.4-4：port_role 闭集外的角色名（SR / MON）必须报错，不得静默通过")
    fun `角色闭集校验接通`() {
        val parsed =
            ChecksConfigYaml.parse(
                """
                checks:
                  - id: "3"
                    subject: port
                    where: { port_role: [SR, MON] }
                    metric: optical_port.state.input_power.instant
                    rule: { kind: equals_when_idle, value_dbm: -60.0 }
                """.trimIndent(),
            )
        assertFalse(parsed.ok)
        assertTrue(parsed.errors.any { it.field.contains("port_role") }, parsed.describe())
    }

    @Test
    @DisplayName("YAML 语法错 ⇒ 机读错误 (yaml)/syntax（不是抛异常、也不是返回空配置）")
    fun `YAML 语法错`() {
        val parsed = ChecksConfigYaml.parse("checks: [ { id: \"1\" \n  bad", source = "broken.yaml")

        assertFalse(parsed.ok)
        assertNull(parsed.config)
        assertEquals("(yaml)", parsed.errors.single().checkId)
        assertEquals("syntax", parsed.errors.single().field)
        assertTrue(
            parsed.errors
                .single()
                .message
                .contains("broken.yaml"),
            parsed.errors.single().message,
        )
    }

    @Test
    @DisplayName("顶层不是映射 / checks 不是列表 / 缺 checks ⇒ 各自给可机读错误")
    fun `结构错误`() {
        val notMap = ChecksConfigYaml.parse("- a\n- b\n")
        assertFalse(notMap.ok)
        assertEquals("root", notMap.errors.single().field)

        val missing = ChecksConfigYaml.parse("version: 1\n")
        assertFalse(missing.ok)
        assertEquals("checks", missing.errors.single().field)

        val notList = ChecksConfigYaml.parse("checks: {id: \"1\"}\n")
        assertFalse(notList.ok)
        assertEquals("checks", notList.errors.single().field)
        assertTrue(
            notList.errors
                .single()
                .message
                .contains("列表"),
            notList.errors.single().message,
        )
    }

    @Test
    @DisplayName("类型错（value_dbm 写成字符串）⇒ 报在 rule.value_dbm 上，并点明 dBm 量纲（§14.4-1）")
    fun `类型错误`() {
        val parsed =
            ChecksConfigYaml.parse(
                """
                checks:
                  - id: "3"
                    subject: port
                    metric: optical_port.state.input_power.instant
                    rule: { kind: equals_when_idle, value_dbm: "-60 dBm" }
                """.trimIndent(),
            )
        assertFalse(parsed.ok)
        val err = parsed.errors.single()
        assertEquals("rule.value_dbm", err.field)
        assertTrue(err.message.contains("dBm"), err.message)
    }

    @Test
    @DisplayName("parseFile：读不到文件 ⇒ 机读错误（而不是抛 IOException 穿透到启动层）")
    fun `读不到文件`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) {
        val parsed = ChecksConfigYaml.parseFile(tmp.resolve("nope.yaml"))
        assertFalse(parsed.ok)
        assertEquals("(file)", parsed.errors.single().checkId)
        assertEquals("read", parsed.errors.single().field)

        val file = tmp.resolve("checks.yaml")
        // ⚠️ 控制字符防线：路径写正斜杠（Windows 上反斜杠会落进转义序列）
        Files.writeString(file, minimal)
        assertTrue(ChecksConfigYaml.parseFile(file).ok)
    }

    // ======================================================================
    // 原始节点透传（插件侧的两个键）
    // ======================================================================

    @Test
    @DisplayName("★ §14 schema 缺口（R11）：role_rules / not_applicable_ports 是**登记的透传键**，原样透传且不报警")
    fun `插件补充键透传`() {
        val parsed = ChecksConfigYaml.parse(minimal)
        assertTrue(parsed.ok, parsed.describe())

        // ⚠️ 行为已按 t23 修正：它们是**透传键**（本层认识、只是不解释），
        //    不再产生"本层不认识"的警告——那句话对它们是误导（app 侧实跑时被它告了一状）。
        //    结构性证据在 ChecksConfigPassThroughKeysTest，这里保留 raw() 的读回断言。
        assertTrue(
            parsed.warnings.none { it.contains("role_rules") || it.contains("not_applicable_ports") },
            "透传键不该进未知键警告：${parsed.warnings}",
        )

        val view = nn(parsed.document?.viewFor("3"))
        val raw = view.raw()
        // ★ 透传：插件侧按这些键读（丢了它 = 插件拒绝运行）
        val roleRules = assertInstanceOf(List::class.java, raw["role_rules"]) as List<*>
        assertEquals(2, roleRules.size)
        val first = assertInstanceOf(Map::class.java, roleRules[0]) as Map<*, *>
        assertEquals("BUSINESS", first["role"])
        assertEquals(listOf("PORT-1-11-MONT", "PORT-1-11-MONR"), raw["not_applicable_ports"])
    }

    @Test
    @DisplayName("★ 未知键既不丢弃也不拦路：值原样保留（改配置笔误不会静默消失）")
    fun `未知键有声音但不拦路`() {
        val parsed =
            ChecksConfigYaml.parse(
                """
                checks:
                  - id: "3"
                    subject: port
                    metric: optical_port.state.input_power.instant
                    rule: { kind: equals_when_idle, value_dbm: -60.0 }
                    拼错的键: 1
                """.trimIndent(),
            )
        assertTrue(parsed.ok, "未知键不该让启动失败（schema 还在演进）")
        assertTrue(parsed.warnings.any { it.contains("拼错的键") }, parsed.warnings.toString())
        assertEquals("1", parsed.document!!.viewFor("3")!!.raw()["拼错的键"])
    }

    // ======================================================================
    // CheckConfigView（raw 的形状 + 键状态区分）
    // ======================================================================

    @Test
    @DisplayName("★ raw() 的形状对得上插件：嵌套 Map / List<Map> / defaults 并入")
    fun `raw 的形状`() {
        val parsed = ChecksConfigYaml.parse(minimal)
        val raw = parsed.document!!.viewFor("3")!!.raw()

        // 插件按 raw["rule"] 取（必须是 Map，不是字符串化的东西）
        val rule = assertInstanceOf(Map::class.java, raw["rule"]) as Map<*, *>
        assertEquals("equals_when_idle", rule["kind"])
        assertEquals("-60.0", rule["value_dbm"])
        // raw["where"].port_role 是列表
        val where = assertInstanceOf(Map::class.java, raw["where"]) as Map<*, *>
        assertEquals(listOf("BUSINESS", "SR1"), where["port_role"])
        // raw["role_overrides"] 是 List<Map>
        val overrides = assertInstanceOf(List::class.java, raw["role_overrides"]) as List<*>
        val ov = assertInstanceOf(Map::class.java, overrides[0]) as Map<*, *>
        assertEquals(listOf("SR1"), ov["port_role"])
        // ★ defaults 并入（插件按 raw["defaults"].power_no_light_dbm 取缺省阈值）
        val defaults = assertInstanceOf(Map::class.java, raw["defaults"]) as Map<*, *>
        assertEquals("-60.0", defaults["power_no_light_dbm"])
        assertEquals("report", defaults["missing_data_policy"])
    }

    @Test
    @DisplayName("★ defaults 的合并语义：check 自己的同名键优先（局部配置不被全局覆盖）")
    fun `defaults 合并优先级`() {
        val parsed =
            ChecksConfigYaml.parse(
                """
                defaults:
                  power_no_light_dbm: -60.0
                checks:
                  - id: "3"
                    subject: port
                    metric: m
                    rule: { kind: equals_when_idle, value_dbm: -55.0 }
                    defaults: { power_no_light_dbm: -55.0 }
                """.trimIndent(),
            )
        assertTrue(parsed.ok, parsed.describe())
        val raw = parsed.document!!.viewFor("3")!!.raw()
        val defaults = assertInstanceOf(Map::class.java, raw["defaults"]) as Map<*, *>
        assertEquals("-55.0", defaults["power_no_light_dbm"], "check 自己的 defaults 必须压过顶层")
    }

    @Test
    @DisplayName("★ 键状态四态可区分：Absent（没配）与 ExplicitNull（刻意留空，如 §14.3 的 value: null）")
    fun `键状态可区分`() {
        val parsed =
            ChecksConfigYaml.parse(
                """
                checks:
                  - id: "3"
                    subject: port
                    where: { port_role: [BUSINESS] }
                    metric: optical_port.state.input_power.instant
                    rule: { kind: equals_when_idle, value_dbm: -60.0 }
                    role_rules:
                    not_applicable_ports: [PORT-1-11-MONT]
                """.trimIndent(),
            )
        assertTrue(parsed.ok, parsed.describe())
        val view = parsed.document!!.viewFor("3")!!

        // 键在、值显式为 null（YAML 里写了 `role_rules:` 但还没填内容）
        assertEquals(ConfigValue.ExplicitNull, view.slot("role_rules"))
        // 键不在这一节里（连键都没有）
        assertEquals(ConfigValue.Absent, view.slot("role_overrides"))
        assertEquals(ConfigValue.Absent, view.slot("拼错的键"))
        assertTrue(view.slot("rule.kind") is ConfigValue.Scalar)
        assertTrue(view.slot("not_applicable_ports") is ConfigValue.Sequence)

        // 接口层的两个入口仍然是既有语义（null / 空表），不改变插件看到的行为
        assertNull(view.get("role_rules"))
        assertNull(view.get("role_overrides"))
        assertEquals(listOf("PORT-1-11-MONT"), view.getList("not_applicable_ports"))
        assertFalse(view.has("role_overrides"))
        assertTrue(view.has("role_rules"), "键存在（值为 null）时 has 必须为真——这正是要区分的情形")
    }

    @Test
    @DisplayName("★ get/getList 支持路径形式（rule.kind / where.port_role / defaults.power_no_light_dbm）")
    fun `路径形式的读取`() {
        val parsed = ChecksConfigYaml.parse(minimal)
        val view = parsed.document!!.viewFor("3")!!

        assertEquals("equals_when_idle", view.get("rule.kind"))
        assertEquals("-60.0", view.get("rule.value_dbm"))
        assertEquals(listOf("BUSINESS", "SR1"), view.getList("where.port_role"))
        // ⚠️ 路径只覆盖"嵌套键"（a.b.c），**不支持**列表下标（a[0].b）：
        //    插件侧读 raw() 自己遍历列表，get/getList 是给"标量节"用的。
        // defaults 并入后也能按路径取到
        assertEquals("report", view.get("defaults.missing_data_policy"))
        // 顶层键名仍然可用（插件用 raw()，但 get 也要自洽）
        assertTrue(view.get("rule")!!.contains("value_dbm"))
    }

    @Test
    @DisplayName("★ 访问记录：阈值只来自配置这条红线（§15 红线 4）可被测试检查")
    fun `访问记录`() {
        val parsed = ChecksConfigYaml.parse(minimal)
        val view = parsed.document!!.viewFor("3")!!

        assertEquals(emptySet<String>(), view.accessedKeys)
        view.get("rule.value_dbm")
        view.getList("where.port_role")
        assertEquals(setOf("rule.value_dbm", "where.port_role"), view.accessedKeys)
        // declaredKeys 是"有什么"（与"问了什么"相对）
        assertTrue(view.declaredKeys().containsAll(listOf("rule", "where", "role_rules", "defaults")))
        assertTrue(view.toString().contains("3"))
    }

    @Test
    @DisplayName("viewFor 对不存在的 checkId 返回 null；defaultsKind 保留顶层 defaults 原始形态")
    fun `不存在的 check`() {
        val parsed = ChecksConfigYaml.parse(minimal)
        assertNull(parsed.document!!.viewFor("99"))
        assertEquals(listOf("3"), parsed.document.checkIds)
        assertEquals("-60.0", parsed.document.defaultsRaw()["power_no_light_dbm"])
    }

    @Test
    @DisplayName("名与型都对：describe() 在通过/拒绝两种情况下都要有可读摘要")
    fun `摘要可读`() {
        val ok = ChecksConfigYaml.parse(minimal)
        assertTrue(ok.describe().contains("通过"), ok.describe())

        // ⚠️ `checks: []` 是**合法**的（空配置），不能拿它当"拒绝"的例子
        assertTrue(ChecksConfigYaml.parse("checks: []\n").ok, "空 checks 应当通过（没有检查项不是错误）")

        val bad =
            ChecksConfigYaml.parse(
                """
                checks:
                  - id: "3"
                    subject: port
                    metric: m
                    rule: { kind: 不存在的kind }
                """.trimIndent(),
            )
        assertFalse(bad.ok)
        assertTrue(bad.describe().contains("拒绝"), bad.describe())
    }
    // ======================================================================
    // 端到端：文档里的真实样例
    // ======================================================================

    @Test
    @DisplayName("★ 端到端：goal-V2.2.md §14.3 的**真实配置样例** → 解析 → 过既有校验器 → 每项都能建视图")
    fun `文档里的真实样例走通整条链`() {
        val text = extractSection143Yaml()
        val parsed = ChecksConfigYaml.parse(text, source = "goal-V2.2.md §14.3")

        // ⚠️ 这一条红了通常不是本层坏了，而是**样例与校验器/文档不一致**——那正是要看见的信号
        assertTrue(parsed.ok, parsed.describe())
        assertEquals(12, parsed.config!!.checks.size, "§14.3 定义 12 项检查")

        // 12 项都能建视图；id 是文本形态（文档里写 "1".."12"）
        val ids = parsed.document!!.checkIds
        assertEquals((1..12).map { it.toString() }, ids.sortedBy { it.toInt() })
        for (id in ids) {
            val view = nn(parsed.document!!.viewFor(id))
            assertNotNull(view.raw()["rule"] ?: view.raw()["enabled"], "检查项 $id 的节点应当至少含 rule 或 enabled")
        }

        // ★ 默认值节真的被并入（插件按 raw["defaults"] 取缺省阈值）
        val defaults =
            assertInstanceOf(
                Map::class.java,
                parsed.document!!.viewFor("3")!!.raw()["defaults"],
            ) as Map<*, *>
        assertEquals("-60.0", defaults["power_no_light_dbm"])
        assertEquals("600", defaults["convergence_delay_sec"])

        // ★ 检查项 7 的黑名单（31 项告警）原样落位：这是"配置驱动"的最直观证据
        val blacklist = parsed.document!!.viewFor("7")!!.getList("rule.blacklist")
        assertTrue(blacklist.size >= 30, "检查项 7 的黑名单应当原样读出来，实际 ${blacklist.size} 项")
        assertTrue(blacklist.contains("R_LOS"), blacklist.toString())
        println(
            "§14.3 真实样例：${parsed.config!!.checks.size} 项检查、黑名单 ${blacklist.size} 项、" +
                "警告 ${parsed.warnings.size} 条",
        )
    }

    /** 从 goal-V2.2.md 抽出 §14.3 的第一个 `version:` 开头的 yaml 代码块。 */
    private fun extractSection143Yaml(): String {
        val doc = Path.of("../goal-V2.2.md")
        assertTrue(Files.isRegularFile(doc), "找不到 goal-V2.2.md（测试工作目录应为本模块目录）：${doc.toAbsolutePath()}")
        val text = Files.readString(doc)
        val blocks =
            Regex("`{3}yaml\n(.*?)`{3}", RegexOption.DOT_MATCHES_ALL)
                .findAll(text)
                .map { it.groupValues[1] }
                .filter { it.trimStart().startsWith("version:") }
                .toList()
        assertTrue(blocks.isNotEmpty(), "goal-V2.2.md 里应当有 §14.3 的 yaml 样例")
        return blocks.first()
    }
}
