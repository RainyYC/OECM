/*
 * OECM — mock-device (test)
 * 场景：数据**如实**（尤其 `real-field` 的集合关系）
 *
 * ============================================================================
 * 【为什么这些断言值得写】
 *
 * 场景是"用户在 UI 上看到的设备"。数据一旦偏离实测事实，UI 调效果时看到的就不是
 * 真机会呈现的形态，而那正是本任务的目的。尤其 `real-field` 的**核心特征是集合关系**
 * （拓扑 126 口与带光 126 口**完全重合**、links=0），不是几个孤立的数字：
 * 只填几个数就复刻不出"126 条误报被治好"这件事。
 *
 * 故这里断言的是**关系**，不是"能解析出 XML"：
 *   · 272 个业务口里恰好 126 个已布纤且有光，且这 126 个与拓扑登记**逐一相同**；
 *   · 4 个哨兵/监控口常亮且**不在**拓扑登记里（带光 − 拓扑 = 仅它们）；
 *   · links = 0 是**确定事实**（空容器），不是"没取到"（<data/>）；
 *   · ST1-4 有 laser-bias 与 output、**没有** input；
 *   · 296 = 284 口 + 12 组件（§1.4 的总数）。
 * ============================================================================
 */
package com.oecm.mockdevice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.w3c.dom.Element

class ScenariosTest {
    private val realField = MockScenarios.of("real-field")

    /**
     * 组件名。
     *
     * ⚠️ 只能按 `<component>` 的**第一个** `<name>` 取：一个组件里 `<name>` 出现 3 次以上
     *    （component/config/state，外加每个 property 一次），按 `<name>` 直接数会数成 3 倍。
     */
    private fun namesOf(xml: String): List<String> =
        Regex("<component>\\s*<name>([^<]+)</name>")
            .findAll(xml)
            .map { it.groupValues[1] }
            .toList()

    /** 某个组件块里 `<input-power>` 的 instant 值（子串匹配会把 output-power 的 -60.0 也捞进来）。 */
    private fun inputPowerOf(
        components: String,
        port: String,
    ): String? {
        val at = components.indexOf("<component>")
        var start = -1
        var cursor = 0
        while (at >= 0) {
            val end = components.indexOf("</component>", cursor)
            val block = components.substring(cursor.coerceAtLeast(0), if (end < 0) components.length else end)
            if (block.contains("<name>$port</name>")) {
                start = cursor
                break
            }
            cursor = components.indexOf("<component>", cursor + 1)
            if (cursor < 0) break
        }
        if (start < 0) return null
        val end = components.indexOf("</component>", start)
        val block = components.substring(start, if (end < 0) components.length else end)
        return Regex("<input-power>\\s*<instant>([^<]+)</instant>").find(block)?.groupValues?.get(1)
    }

    // ------------------------------------------------------------ 注册表

    @Test
    @DisplayName("六个场景都可取，且每个都带一句「演示什么」与数据来源")
    fun `all scenarios load`() {
        // ⚠️ 这张表**逐字钉死**（不是"至少包含"）：场景是用户可见的数据集，
        //    增删一个都必须是有意识的动作 —— 静默多出一个会让 `--list-scenarios` 与文档分叉。
        assertEquals(
            listOf("healthy", "sample", "real-field", "sentry-converging", "alarms", "alarms-present"),
            MockScenarios.names,
        )
        MockScenarios.names.forEach { n ->
            val s = MockScenarios.of(n)
            assertEquals(n, s.name)
            assertTrue(s.headline.isNotBlank(), "$n 缺 headline")
            assertTrue(s.provenance.isNotBlank(), "$n 缺数据来源说明")
        }
        // 名字不认识时**明确列出可选值**（别让人猜）
        val ex = assertThrows(IllegalArgumentException::class.java) { MockScenarios.of("real_feild") }
        assertTrue(ex.message!!.contains("real-field"), ex.message!!)
        assertTrue(ex.message!!.contains("healthy"), ex.message!!)
    }

    @Test
    @DisplayName("每个场景的四个数据根都在，且能拼出一份可解析的数据存储")
    fun `data store is assembled from all four roots`() {
        MockScenarios.names.forEach { n ->
            val s = MockScenarios.of(n)
            DataRoot.entries.forEach { assertTrue(s.reply(it).contains("<data"), "$n/${it.wire} 缺 <data>") }
            val store = s.dataXml
            assertTrue(store.isNotBlank(), "$n 的数据存储为空")
            // 四个根都进了数据存储（真机式取数就是靠它被子树过滤裁剪出来的）
            assertTrue(store.contains("<components"), "$n 缺 components")
            assertTrue(store.contains("<topologies"), "$n 缺 topologies")
            assertTrue(store.contains("<links"), "$n 缺 links")
            // ⚠️ 告警根**可以**是空的：§4.3 的实测形态就是"设备没有告警"（返回 <data/>）。
            //    那种情况下数据存储里没有 <system> 容器 —— 这是正常态，不是数据不全。
        }
    }

    // ------------------------------------------------------------ real-field

    @Test
    @DisplayName("★ real-field：284 个 PORT-*（272 业务 + 4 哨兵/监控 + 4 光源 + 2 网管 + 2 个 1-11 监控）")
    fun `real field port census`() {
        val components = realField.reply(DataRoot.COMPONENTS)
        val ports = namesOf(components).filter { it.startsWith("PORT-") }
        assertEquals(284, ports.size, "§1.3：光口 284 个")

        val business = RealFieldData.businessPorts()
        assertEquals(272, business.size, "§1.3：业务口 272 = 1..256 + B1..B16")
        assertTrue(business.all { it in ports }, "业务口必须在设备上")
        assertEquals(296, namesOf(components).size, "§1.4：组件总数 296 = 284 口 + 12 组件")
    }

    @Test
    @DisplayName("★★ real-field 的核心特征：126 个业务口带光，且与拓扑登记**逐一重合**")
    fun `real field set coincidence`() {
        val components = realField.reply(DataRoot.COMPONENTS)
        val topologies = realField.reply(DataRoot.TOPOLOGIES)

        // 带光（≠ -60.0）的业务口
        val litBusiness = RealFieldData.businessPorts().filter { RealFieldData.inputPowerOf(it) != "-60.0" }
        assertEquals(126, litBusiness.size, "内网核查：126 个业务口带光")

        // 拓扑登记的口
        val registered =
            Regex("<oxc-port>([^<]+)</oxc-port>")
                .findAll(topologies)
                .map { it.groupValues[1] }
                .toList()
        assertEquals(126, registered.size, "内网核查：topologies = 126 条")

        // ★ 重合：两个集合完全相同（这是"治 126 条误报"的全部依据）
        assertEquals(litBusiness.toSet(), registered.toSet(), "拓扑 126 口与带光 126 口必须完全重合")

        // 光功率落在实测区间内（5.4~7.9 dBm）
        val values = litBusiness.map { RealFieldData.inputPowerOf(it).toDouble() }
        assertTrue(values.all { it >= 5.4 && it <= 7.9 }, "带光值越界：${values.min()}~${values.max()}")
        assertEquals(5.4, values.min(), 1e-9)
        assertEquals(7.9, values.max(), 1e-9)
        // 未布纤的业务口是真实的"无光实测值"，不是缺失
        assertTrue(components.contains("<instant>-60.0</instant>"), "无光口要给出 -60.0（真实测量值）")
    }

    @Test
    @DisplayName("★ real-field：4 个哨兵/监控口常亮且**不在**拓扑登记里（带光 − 拓扑 = 仅这 4 个）")
    fun `sentinels are lit but not registered`() {
        val components = realField.reply(DataRoot.COMPONENTS)
        val topologies = realField.reply(DataRoot.TOPOLOGIES)
        assertEquals(4, RealFieldData.ALWAYS_LIT.size)
        RealFieldData.ALWAYS_LIT.forEach { (port, dbm) ->
            assertTrue(components.contains("<name>$port</name>"), "设备上应有 $port")
            assertTrue(components.contains("<instant>$dbm</instant>"), "$port 应常亮 $dbm dBm")
            assertFalse(topologies.contains("<oxc-port>$port</oxc-port>"), "$port **不该**在拓扑登记里")
        }
        // 于是"带光 130 = 126 业务 + 4 哨兵"成立
        val litCount =
            RealFieldData.businessPorts().count { RealFieldData.inputPowerOf(it) != "-60.0" } +
                RealFieldData.ALWAYS_LIT.size
        assertEquals(130, litCount, "内网核查：带光口 130 = 126 业务 + 4 哨兵/监控")
    }

    @Test
    @DisplayName("★ real-field：links = 0 是**确定事实**（空容器），不是 <data/>（那会被读成「没取到」）")
    fun `links is an empty container not missing data`() {
        val links = realField.reply(DataRoot.CROSS_LINKS)
        assertTrue(links.contains("<links"), "现场 links=0：应回一个**空的 links 容器**：$links")
        assertFalse(links.contains("<data/>"), "'设备说没有交叉'与'设备没有该数据'是两回事")
    }

    @Test
    @DisplayName("★ real-field：ST1-4 有 laser-bias 与 output、**无 input**（§4.2 的实测形态）")
    fun `source ports have laser and output but no input`() {
        val components = realField.reply(DataRoot.COMPONENTS)
        RealFieldData.SOURCE_PORTS.forEach { (port, mA, out) ->
            val at = components.indexOf("<name>$port</name>")
            assertTrue(at > 0, "设备上应有 $port")
            val block = components.substring(at, components.indexOf("</component>", at))
            assertTrue(block.contains("<laser-bias-current>"), "$port 应有 laser-bias-current")
            assertTrue(block.contains("<instant>$mA</instant>"), "$port 的偏置电流应为 $mA mA")
            assertTrue(block.contains("<instant>$out</instant>"), "$port 的输出应为 $out dBm")
            assertFalse(block.contains("<input-power>"), "$port **不该**有 input-power（§4.2）")
        }
    }

    @Test
    @DisplayName("★ real-field：网管口没有 rx/tx-port-fault；1-11 板 MONT/MONR 没有光数据")
    fun `mgmt and 1-11 monitor ports lack what they should lack`() {
        val components = realField.reply(DataRoot.COMPONENTS)
        RealFieldData.MGMT_PORTS.forEach { port ->
            val at = components.indexOf("<name>$port</name>")
            val block = components.substring(at, components.indexOf("</component>", at))
            assertFalse(block.contains("port-fault"), "$port 不该有 rx/tx-port-fault（§1.3）")
        }
        RealFieldData.NO_LIGHT_DATA_PORTS.forEach { port ->
            val at = components.indexOf("<name>$port</name>")
            val block = components.substring(at, components.indexOf("</component>", at))
            assertFalse(block.contains("power"), "$port 无光数据（§1.3）")
        }
    }

    // ------------------------------------------------------------ sample / healthy

    @Test
    @DisplayName("sample：与 app 配套的那份数据（22 组件、含一条 TWO_WAY 交叉与一条真实悬空登记）")
    fun `sample keeps its demo shape`() {
        val s = MockScenarios.of("sample")
        assertEquals(22, namesOf(s.reply(DataRoot.COMPONENTS)).size)
        assertTrue(s.reply(DataRoot.CROSS_LINKS).contains("<links"), "sample 里有一条交叉")
        assertTrue(s.reply(DataRoot.TOPOLOGIES).contains("PORT-9-9-9"), "sample 里有一条悬空登记")
    }

    @Test
    @DisplayName("★★ healthy：sample 里那些**故意埋的差异**逐条修平（否则「全绿」是假结论）")
    fun `healthy fixes every planted difference`() {
        val healthy = MockScenarios.of("healthy").reply(DataRoot.COMPONENTS)
        // ① FAN-1-96 的板型码按台账（checks-sample.yaml）修平
        assertTrue(healthy.contains("<name>FAN-1-96</name>"))
        val fan =
            healthy
                .substring(healthy.indexOf("<name>FAN-1-96</name>"))
                .substringBefore("</component>")
        assertTrue(fan.contains("<description>P1FAN</description>"), "应修成台账登记值：$fan")
        // ② 灭灯故障修平
        assertFalse(healthy.contains("<value>true</value>"), "healthy 里不该还有 property=true 的故障")
        // ③ 1-1-3 的 property 补上
        val p3 =
            healthy
                .substring(healthy.indexOf("<name>PORT-1-1-3</name>"))
                .substringBefore("</component>")
        assertTrue(p3.contains("rx-port-fault") && p3.contains("tx-port-fault"), "1-1-3 应补齐 property")
        // ⑤ 台账点名却未返回的组件补上
        assertTrue(healthy.contains("<name>PSU-1-115</name>"), "应补上台账点名的 PSU-1-115")
    }

    @Test
    @DisplayName("★★ healthy：**零 LOS 事实**——所有拓扑登记的口都有光（否则 #3 会红）")
    fun `healthy has no loss of signal facts`() {
        val healthy = MockScenarios.of("healthy")
        val components = healthy.reply(DataRoot.COMPONENTS)
        val registered =
            Regex("<oxc-port>([^<]+)</oxc-port>")
                .findAll(healthy.reply(DataRoot.TOPOLOGIES))
                .map { it.groupValues[1] }
                .toList()
        assertTrue(registered.isNotEmpty())
        // ⚠️ 跳过**悬空登记**（拓扑登记了、设备上却没有这个组件）：sample 里的 `PORT-9-9-9`
        //    就是这种故意留的形态，它没有光叶是应该的（它连组件都不是）。
        val onboard = registered.filter { components.contains("<name>$it</name>") }
        assertEquals(registered.size - 1, onboard.size, "本样本的 5 条登记里恰有 1 条悬空（PORT-9-9-9）")
        onboard.forEach { port ->
            val input = inputPowerOf(components, port)
            assertTrue(input != null, "$port 登记了布纤却没有 input-power 叶：$components".take(200))
            assertFalse(
                input == "-60.0",
                "$port 登记了布纤却无光 ⇒ #3 会判 LOS/断纤，healthy 不该有这个形态",
            )
        }
    }

    @Test
    @DisplayName("alarms：1 条**构造**的告警，且数据来源里如实标注了它是构造的")
    fun `alarms scenario is honest about being synthetic`() {
        val s = MockScenarios.of("alarms")
        assertEquals(1, Regex("<alarm>").findAll(s.reply(DataRoot.ALARMS)).count())
        assertTrue(s.provenance.contains("构造"), "必须在数据来源里点明它是构造的：${s.provenance}")
        // 其余三根与 sample 一致（只有告警那一根被改了）
        assertEquals(
            MockScenarios.of("sample").reply(DataRoot.COMPONENTS),
            s.reply(DataRoot.COMPONENTS),
        )
    }

    // ------------------------------------------------------------ 哨兵（sentry）

    /**
     * `sample` 建模的业务口（缩小规模：§1.3 的 272 个里取了这 5 个）。
     *
     * ⚠️ 这是一个**显式清单**，不是"从数据里推导出来的"：判据要的正是"业务口每口恒两条"，
     *    而"哪些口算业务口"若也从同一份数据推，断言就变成同义反复（数据少写一个口也照样绿）。
     */
    private val sampleBusinessPorts =
        listOf(
            "PORT-1-1-1",
            "PORT-1-1-2",
            "PORT-1-1-3",
            "PORT-1-1-255",
            "PORT-1-1-256",
        )

    @Test
    @DisplayName("★★ sample / healthy：业务口每口 in/out 两条 sentry-config，取值全 NORMAL")
    fun `sample business ports carry in out sentry entries`() {
        listOf("sample", "healthy").forEach { name ->
            val xml = MockScenarios.of(name).reply(DataRoot.COMPONENTS)
            SentryShape.assertBusinessSentryShape(name, xml, sampleBusinessPorts)
            val states =
                SentryShape
                    .componentsByName(
                        xml,
                    ).values
                    .flatMap { SentryShape.sentriesOf(it) }
                    .map { it.state }
                    .toSet()
            assertEquals(setOf("NORMAL"), states, "$name 的 sentry-state 应全为 NORMAL（sample 不演示过渡态）")
        }
    }

    @Test
    @DisplayName("★★ real-field：272 个业务口每口 in/out 两条、全 NORMAL，且别的口没有 sentry")
    fun `real field business ports carry in out sentry entries`() {
        val xml = realField.reply(DataRoot.COMPONENTS)
        SentryShape.assertBusinessSentryShape("real-field", xml, RealFieldData.businessPorts())
        val states =
            SentryShape
                .componentsByName(
                    xml,
                ).values
                .flatMap { SentryShape.sentriesOf(it) }
                .map { it.state }
                .toSet()
        assertEquals(setOf("NORMAL"), states, "real-field 的 sentry-state 应全为 NORMAL")
    }

    @Test
    @DisplayName("★★ sentry-converging：取值域 = {NORMAL, OXC_EXIST}，OXC_EXIST 只出现在交叉两端")
    fun `sentry converging reproduces oxc exist on cross endpoints`() {
        val s = MockScenarios.of("sentry-converging")
        val xml = s.reply(DataRoot.COMPONENTS)
        SentryShape.assertBusinessSentryShape("sentry-converging", xml, sampleBusinessPorts)

        val comps = SentryShape.componentsByName(xml)
        val oxc = comps.filterValues { c -> SentryShape.sentriesOf(c).any { it.state == "OXC_EXIST" } }.keys
        assertEquals(
            setOf("PORT-1-1-255", "PORT-1-1-256"),
            oxc,
            "OXC_EXIST 只该出现在 sample 那条 TWO_WAY 交叉的两端（§4.7：被交叉波及的口）",
        )
        // 状态是"每口"的事实：一个口的 in/out 两条必须同为 OXC_EXIST，不能只改一条
        oxc.forEach { port ->
            assertEquals(
                listOf("OXC_EXIST", "OXC_EXIST"),
                SentryShape.sentriesOf(comps.getValue(port)).map { it.state },
                "$port 的 in/out 两条都应是 OXC_EXIST",
            )
        }
        val states =
            comps.values
                .flatMap { SentryShape.sentriesOf(it) }
                .map { it.state }
                .toSet()
        assertEquals(setOf("NORMAL", "OXC_EXIST"), states, "取值域应恰是 §八 假定 3 的两种")

        // ★ 与 sample 的差异**只有**那 4 处状态（不是另造一份数据 ⇒ 两份不会分叉）
        val sample = MockScenarios.of("sample")
        assertEquals(
            sample.reply(DataRoot.COMPONENTS),
            xml.replace("<sentry-state>OXC_EXIST</sentry-state>", "<sentry-state>NORMAL</sentry-state>"),
            "sentry-converging 除交叉两端的状态外应与 sample 逐字相同",
        )
        DataRoot.entries.filter { it != DataRoot.COMPONENTS }.forEach { root ->
            assertEquals(sample.reply(root), s.reply(root), "$root 应与 sample 一致（只有 components 的哨兵状态变了）")
        }
        // ★ 诚实标注：这是构造数据，真机形态待 §八 回填
        assertTrue(s.provenance.contains("构造"), "provenance 必须点明 OXC_EXIST 是构造的：${s.provenance}")
        assertTrue(
            s.provenance.contains("内网验证清单"),
            "provenance 必须指向真机形态的回填出处（docs/内网验证清单.md §八）：${s.provenance}",
        )
    }

    // ------------------------------------------------------------ 组装

    @Test
    @DisplayName("场景能组装成 mock 配置：默认走**数据存储**（真机式子树过滤），不带响应脚本")
    fun `scenario builds a data-store config`() {
        val c = realField.config(port = 0)
        assertTrue(c.responses.isEmpty(), "独立程序不该依赖响应脚本：真机不认识我们的脚本键")
        assertTrue(c.dataXml!!.contains("<components"))
        assertEquals(MockScenarios.DEFAULT_USERNAME, c.username)
        assertEquals(0, c.port)
        // 进程内演示那条路仍然可以用脚本（行为与从前一致）
        val scripted = realField.config(port = 0, dataStoreOnly = false)
        assertTrue(scripted.responses.isNotEmpty())
        assertTrue(scripted.responses.containsKey("components"))
        assertTrue(scripted.dataXml == null)
    }

    /** 供将来手工排查用：把某个根的 DOM 打出来（当前无用例依赖，仅避免"看不见数据"）。 */
    @Suppress("unused")
    private fun rootElementsOf(xml: String): List<Element> = NetconfXml.parseFragment(xml)
}
