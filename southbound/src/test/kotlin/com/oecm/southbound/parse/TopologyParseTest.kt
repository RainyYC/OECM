/*
 * OECM — southbound / parse (test)
 * topologies 解析（第 4 个数据源）—— 现场「已布纤、未开通」的唯一证据源
 *
 * ============================================================================
 * 【这组断言防的是一种"没有任何报错"的错误】
 *
 * 现场：`links` = 0 而 `topologies` = 126，且带光口与拓扑口**完全重合**（内网只读核查）。
 * 即"已布纤、未开通"是真实状态，而它只能由 topologies 分辨出来。
 * 若解析层把这份数据取错（取到别的子树 / 把零值当远端 / 客户端猜槽位），
 * 检查项会得到**看起来是事实**的错误输入 —— 那正是检查项 3 产生 126 条误报的机理：
 * 报告照常出，只是结论整体错了。
 *
 * 故本组断言钉四件事：
 *   1. ★ 命名空间隔离：同 local name 在别的命名空间下**必须**取不到（按名字匹配会误取）；
 *   2. ★ "远端未填"的判定：字段**存在但全零/空** ⇒ `remote == null`，
 *      而 `port-id=0` 配上真实 `ne-ip` ⇒ **仍算已知**（判定是合取，不是"看某个字段是不是 0"）；
 *   3. `oxc-port` 当**不透明字符串**（不 parse 槽位语义），引用不存在的组件只如实记录；
 *   4. 结构与"缺席"的区分：容器不存在 / 空容器 ⇒ 空表；全部条目缺 list key ⇒ 抛。
 * ============================================================================
 */
package com.oecm.southbound.parse

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class TopologyParseTest {
    private fun parser(): NetconfXmlParser {
        val p = ParserFactory.parserOrNull()
        assumeTrue(
            p != null,
            "A 的 NetconfXmlParser 实现尚未落地，本组断言跳过。诊断：${ParserFactory.diagnosis()}",
        )
        return p!!
    }

    private fun parse(fixture: String) = parser().parseTopologies(Fixtures.read(fixture))

    // ========================================================================
    // 一、现场形态：远端全零/空
    // ========================================================================

    @Test
    @DisplayName("★ 现场形态（远端字段存在但全零/空）⇒ 每条 remote 都是 null，而不是补零对象")
    fun liveShapeHasUnknownRemotes() {
        val outcome = parse(Fixtures.TOPOLOGY_LIVE_SHAPE)

        assertEquals(
            listOf("PORT-1-1-1", "PORT-1-1-2", "PORT-9-9-9"),
            outcome.value.map { it.oxcPort },
            "list key = oxc-port，顺序与响应一致",
        )
        for (entry in outcome.value) {
            assertNull(
                entry.remote,
                "现场远端是【字段存在但全零/空】，必须是 null：补零成对象会让'未填'" +
                    "伪装成'指向 0 号框 0 号槽 0 号口'（两者处置完全相反）。实际=${entry.remote}",
            )
            assertFalse(entry.hasRemote, "hasRemote 与 remote != null 必须一致")
        }
    }

    @Test
    @DisplayName("★ oxc-port 当不透明字符串：原样保留，且引用不存在的组件**不抛不判**")
    fun oxcPortIsOpaqueAndDanglingReferenceIsTolerated() {
        // ⚠️ "PORT-9-9-9" 在快照里不存在（拓扑引用悬空）。解析层的职责是**如实记录**：
        //    是否有问题由检查层按 §14 配置判定 —— 解析层判异常会让
        //    "设备少返一个组件/保留已下电板的登记"升级成整份响应作废。
        val outcome = parse(Fixtures.TOPOLOGY_LIVE_SHAPE)

        val dangling = outcome.value.single { it.oxcPort == "PORT-9-9-9" }
        assertEquals("PORT-9-9-9", dangling.oxcPort, "名字必须逐字保留（不透明字符串）")
        assertTrue(
            outcome.value.all { it.oxcPort == it.oxcPort.trim() && it.oxcPort.isNotEmpty() },
            "只做去空白与空值过滤，不做任何解析/重写",
        )
    }

    @Test
    @DisplayName("远端全零时缺叶集合为空（值存在但为零**不是**'未返回'）")
    fun zeroValuesAreNotRecordedAsMissing() {
        val outcome = parse(Fixtures.TOPOLOGY_LIVE_SHAPE)

        assertEquals(
            emptySet<String>(),
            outcome.missingPaths.map { it.value }.toSet(),
            "7 个叶都返回了（只是值为零/空）⇒ 不得记 missingPaths：" +
                "missingPaths 的唯一语义是『该叶本次未返回』",
        )
    }

    // ========================================================================
    // 二、"远端未知"判定的两个方向（本任务最容易做错的地方）
    // ========================================================================

    @Test
    @DisplayName("远端字段全是真实值 ⇒ remote 非空，且各字段如实带出")
    fun filledRemoteIsKnown() {
        val remote = parse(Fixtures.TOPOLOGY_REMOTE_FILLED).value.single().remote

        assertNotNull(remote, "全部字段都是真实值，必须判为'远端已知'")
        assertEquals("SN-ABCD1234", remote!!.snId)
        assertEquals("10.1.2.3", remote.neIp)
        assertEquals(1, remote.podId)
        assertEquals(2, remote.frameId)
        assertEquals(3, remote.slotId)
        assertEquals(4, remote.subcardId)
        assertEquals(5, remote.portId)
        assertTrue(remote.hasAnyIdentity)
    }

    @Test
    @DisplayName("★★ port-id=0 但 ne-ip 真实 ⇒ **仍算远端已知**（判定是合取，不是'见到 0 就算未填'）")
    fun portIdZeroWithRealNeIpIsStillKnown() {
        // 两个方向的误判都要挡住：
        //  · 只看"有没有 0" ⇒ 会把"真的连到 0 号口"误判成"未填"（丢信息）；
        //  · 只看一个字段 ⇒ 现场全零形态会被误判成"已知"（补零对象混进判据）。
        val remote = parse(Fixtures.TOPOLOGY_REMOTE_PORT_ID_ZERO_BUT_KNOWN).value.single().remote

        assertNotNull(
            remote,
            "port-id=0 只是该字段的无信息记号；ne-ip 真实说明远端确实存在 ⇒ 不能整条判为未填",
        )
        assertEquals("10.1.2.3", remote!!.neIp)
        assertNull(remote.portId, "portId=0 本身仍表达'该字段无信息'（按 YANG 的 default 0）")
        assertTrue(remote.hasAnyIdentity, "只要有一项有信息，整条就算已知")
    }

    @Test
    @DisplayName("★ switch-port 容器缺席 ⇒ remote 为 null，并记入 missingPaths（与'存在但全零'可分辨）")
    fun absentSwitchPortContainerIsRecordedAsMissing() {
        val outcome = parse(Fixtures.TOPOLOGY_SWITCH_PORT_ABSENT)
        val entry = outcome.value.single()

        assertNull(entry.remote, "容器缺席同样是'远端未填'")
        val keys = outcome.missingPaths.map { it.value }.toSet()
        assertTrue(
            "PORT-1-1-1|topologies/topology/switch-port" in keys,
            "容器缺席必须记缺失，才能与'容器存在但全零'区分（后者不记）：$keys",
        )
        assertTrue(
            keys.any { it.endsWith("switch-port/ne-ip") },
            "容器缺席时其下被建模的叶一并记缺失：$keys",
        )
    }

    @Test
    @DisplayName("uint16 叶返回不可识别值 ⇒ 记缺失但**不抛**（契约约束 3），远端仍为已知")
    fun unrecognizedUintIsRecordedNotThrown() {
        val outcome = parse(Fixtures.TOPOLOGY_UNRECOGNIZED_UINT)
        val entry = outcome.value.single()

        assertNotNull(entry.remote, "一个叶不可识别不得让整条远端信息作废")
        assertNull(entry.remote!!.portId, "不可识别的 port-id 无法表达 ⇒ null")
        assertTrue(
            outcome.missingPaths.any { it.value.endsWith("switch-port/port-id") },
            "设备枚举全集未知：未识别值走 missingPaths，而不是抛异常击穿引擎",
        )
    }

    // ========================================================================
    // 三、命名空间隔离（★ 按 local name 匹配会误取）
    // ========================================================================

    @Test
    @DisplayName("★ 同名 topologies 元素在**别的命名空间**下 ⇒ 取不到（按 local name 匹配会误取）")
    fun topologiesInForeignNamespaceIsNotPicked() {
        val outcome = parse(Fixtures.TOPOLOGY_WRONG_NAMESPACE)

        assertEquals(
            emptyList<String>(),
            outcome.value.map { it.oxcPort },
            "topologies/topology/oxc-port 这些 local name 在其它模型下也可能出现，" +
                "必须按 oxc-topology 命名空间定位 —— 误取其它根不会报错，" +
                "但会让判据建立在别的东西上",
        )
    }

    // ========================================================================
    // 四、缺席与结构异常
    // ========================================================================

    @Test
    @DisplayName("容器不存在 / 容器为空 ⇒ 空表且不抛（'取不到'由取数层处置，不是解析层抛）")
    fun absentOrEmptyContainerYieldsEmptyList() {
        val absent = parse(Fixtures.TOPOLOGY_ABSENT)
        val empty = parse(Fixtures.TOPOLOGY_CONTAINER_EMPTY)

        assertEquals(emptyList<String>(), absent.value.map { it.oxcPort })
        assertEquals(emptyList<String>(), empty.value.map { it.oxcPort })
        assertEquals(emptySet<String>(), absent.missingPaths.map { it.value }.toSet())
    }

    @Test
    @DisplayName("全部条目缺 list key（oxc-port）⇒ 结构性错误抛 ParseException（部分缺失则容忍）")
    fun allKeylessThrowsButPartialIsTolerated() {
        assertThrows(ParseException::class.java) {
            parse(Fixtures.TOPOLOGY_ALL_KEYLESS)
        }

        val partial = parse(Fixtures.TOPOLOGY_PARTIAL_KEYLESS)
        assertEquals(
            listOf("PORT-1-1-1"),
            partial.value.map { it.oxcPort },
            "无 list key 的条目无法被任何检查项定位（也记不了缺失：键拒绝空白组件名），" +
                "故跳过并保留可定位的那条 —— 一条畸形条目不该让整份响应作废",
        )
    }

    // ========================================================================
    // 五、解析器的其它入口不受影响（本笔只加数据源，不改既有语义）
    // ========================================================================

    @Test
    @DisplayName("同一份响应喂给四个解析入口互不串台（topologies 不会混进 links/components）")
    fun topologiesDoesNotLeakIntoOtherParsers() {
        val xml = Fixtures.read(Fixtures.TOPOLOGY_LIVE_SHAPE)
        val p = parser()

        assertEquals(
            emptyList<String>(),
            p.parseCrossLinks(xml).value.map { it.srcPort },
            "links 入口不得把 topology 条目当成交叉 link —— 两者正好是两个独立事实，" +
                "混起来就是 126 条误报的机理",
        )
        assertTrue(p.parseAlarms(xml).value.isEmpty(), "topologies 根不是 alarms")
        assertEquals(3, p.parseTopologies(xml).value.size, "topologies 走自己的入口")
    }
}
