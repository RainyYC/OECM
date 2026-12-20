package com.oecm.southbound.parse

import com.oecm.southbound.model.CrossClassifier
import com.oecm.southbound.model.CrossMode
import com.oecm.southbound.model.CrossVerdict
import com.oecm.southbound.model.LinkState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * 交叉三分类断言（§5.5 第 4 类 / §13.3）。
 *
 * ⚠️ 本组测试的是【解析 + 分类】的端到端：XML 样本 -> parseCrossLinks -> CrossClassifier。
 *    CrossClassifier 本身已有单测（在 southbound-model），故这里【不重复】测分类逻辑，
 *    而是测「从真机形态的 XML 解析出来的 CrossLink，喂给分类器能得出正确裁决」——
 *    即钉住【解析层与判据层的接缝】。样本依据 §4.5 真机 read-back。
 *
 * 三种形态（§5.5 明确要求全部覆盖）：
 *    Idle        —— links 容器【为空】 与 links 容器【不存在】，两者均归 Idle
 *    ActiveCross —— TWO_WAY 双端 UP；ONE_WAY（src-dst=UP + 返向 DOWN）
 *    CrossDown   —— 真实应激活方向 DOWN
 *
 * ⚠️ 本组断言需要 A 的实现，未落地时跳过。
 */
class CrossClassificationTest {
    private fun parser(): NetconfXmlParser {
        val p = ParserFactory.parserOrNull()
        assumeTrue(
            p != null,
            "A 的 NetconfXmlParser 实现尚未落地，本组断言跳过。诊断：${ParserFactory.diagnosis()}",
        )
        return p!!
    }

    private fun links(fixture: String) = parser().parseCrossLinks(Fixtures.read(fixture)).value

    // ========================================================================
    // Idle：两种形态
    // ========================================================================

    @Test
    @DisplayName("★ links 容器【为空】-> 空列表，且任意口分类为 Idle（套用无光判据）")
    fun `emptyLinksContainerYieldsIdle`() {
        val parsed = links(Fixtures.CROSS_EMPTY_CONTAINER)
        assertTrue(
            parsed.isEmpty(),
            "links 容器存在但没有 link -> 应得空列表，实际=$parsed",
        )
        assertEquals(
            CrossVerdict.Idle,
            CrossClassifier.classify("PORT-1-1-1", parsed),
            "无任何 link -> 口是空闲的 -> Idle（套用无光判据）",
        )
    }

    @Test
    @DisplayName("★ links 容器【不存在】-> 同样空列表 + Idle —— 与空容器形态结论必须一致")
    fun `absentLinksContainerYieldsIdle`() {
        val parsed = links(Fixtures.CROSS_LINKS_ABSENT)
        assertTrue(
            parsed.isEmpty(),
            "links 容器整个缺席 -> 应得空列表（整条 link 缺席 = 无交叉，§4.5），实际=$parsed",
        )
        assertEquals(
            CrossVerdict.Idle,
            CrossClassifier.classify("PORT-1-1-1", parsed),
            "容器缺席与容器为空【必须】同归 Idle。若这里报 Unknown/异常，" +
                "真实设备在 links=0 时省略容器就会导致误报数据缺失",
        )
    }

    @Test
    @DisplayName("★ 两种 links 形态的裁决必须【完全一致】—— 否则区分它们就没有意义")
    fun `bothLinksShapesAgree`() {
        val empty = links(Fixtures.CROSS_EMPTY_CONTAINER)
        val absent = links(Fixtures.CROSS_LINKS_ABSENT)

        for (port in listOf("PORT-1-1-1", "PORT-1-1-254", "PORT-1-1-255", "PORT-1-1-999")) {
            assertEquals(
                CrossClassifier.classify(port, empty),
                CrossClassifier.classify(port, absent),
                "端口 $port 在「空容器」与「容器缺席」两种形态下的裁决必须相同",
            )
        }
    }

    // ========================================================================
    // ActiveCross：TWO_WAY 双端 UP
    // ========================================================================

    @Test
    @DisplayName("TWO_WAY 双端 UP（§4.5 真机样本）-> 两端均 ActiveCross")
    fun `twoWayBothUpYieldsActiveCross`() {
        val parsed = links(Fixtures.CROSS_TWO_WAY_BOTH_UP)
        assertEquals(1, parsed.size, "样本含 1 条 link，实际=$parsed")

        val link = parsed.single()
        assertEquals("PORT-1-1-255", link.srcPort)
        assertEquals("PORT-1-1-256", link.dstPort)
        assertEquals(CrossMode.TWO_WAY, link.crossMode, "cross-mode 应如实返回 TWO_WAY（§4.5）")
        assertEquals(LinkState.LINK_UP, link.srcDstState)
        assertEquals(LinkState.LINK_UP, link.dstSrcState)
        assertEquals(6.0, link.srcDstAbsoluteAttenDbm!!, Tolerance.DBM, "交叉衰减同为 0.1dBm -> 6.0 dBm")

        assertEquals(
            CrossVerdict.ActiveCross,
            CrossClassifier.classify("PORT-1-1-255", parsed),
            "TWO_WAY 双端 UP -> 应激活方向均 UP -> 跳过无光判据",
        )
        assertEquals(
            CrossVerdict.ActiveCross,
            CrossClassifier.classify("PORT-1-1-256", parsed),
            "对端同理",
        )
    }

    @Test
    @DisplayName("★ 活跃交叉口即使 input-power=-60.0 也不得上报 —— 交叉与光功率是两套独立检测")
    fun `activeCrossPortIsNotJudgedByOpticalPower`() {
        // 构造：同一个口既是活跃交叉端，光功率又是 -60.0（§4.5 实测的两个事实可以并存）
        val cross = links(Fixtures.CROSS_TWO_WAY_BOTH_UP)
        val components = parser().parseComponents(Fixtures.read(Fixtures.PORT_1_1_256))

        // 光功率确实是"无光"
        assertEquals(
            -60.0,
            components.opticalPorts["PORT-1-1-256"]!!.inputPower!!.instant,
            Tolerance.DBM,
            "该口光功率确为 -60.0",
        )
        // 但交叉裁决是活跃 -> 判据层据此跳过无光判据
        assertEquals(
            CrossVerdict.ActiveCross,
            CrossClassifier.classify("PORT-1-1-256", cross),
            "★ 交叉 state=LINK_UP 与光功率 -60.0 同时成立是【正常】的（§4.5）。" +
                "若实现拿光功率推断交叉状态、或拿交叉状态覆盖光功率，此处会红",
        )
    }

    @Test
    @DisplayName("★ ONE_WAY 返向 DOWN 不得产出 CrossDown（§5.5 点名）")
    fun `oneWayReverseDownIsNotCrossDown`() {
        val parsed = links(Fixtures.CROSS_ONE_WAY_REVERSE_DOWN)
        val link = parsed.single()

        assertEquals(CrossMode.ONE_WAY, link.crossMode)
        assertEquals(LinkState.LINK_UP, link.srcDstState, "正向 UP")
        assertEquals(
            LinkState.LINK_DOWN,
            link.dstSrcState,
            "★ 返向 DOWN 必须被【如实解析】为 LINK_DOWN（不得被吞成 null）——" +
                "因为它是真实回读值，只是【语义上属设计正常态】",
        )

        // src 端：负责正向 = UP -> 活跃
        val srcVerdict = CrossClassifier.classify("PORT-1-1-254", parsed)
        assertEquals(
            CrossVerdict.ActiveCross,
            srcVerdict,
            "★ ONE_WAY 的 src 端，应激活方向 src→dst=UP -> ActiveCross",
        )
        assertFalse(
            srcVerdict is CrossVerdict.CrossDown,
            "★ 返向 DOWN 不得被算进应激活方向 —— 否则 ONE_WAY 业务【全量误报】（§13.3 第 1 条）",
        )

        // dst 端：单向链路终点，无应激活方向 -> 也不得 CrossDown
        val dstVerdict = CrossClassifier.classify("PORT-1-1-255", parsed)
        assertFalse(
            dstVerdict is CrossVerdict.CrossDown,
            "★ ONE_WAY 的 dst 端不得因返向 DOWN 被上报，实际=$dstVerdict",
        )
    }

    // ========================================================================
    // CrossDown：真 DOWN 必须报（防止"永远返回 ActiveCross"的假绿）
    // ========================================================================

    @Test
    @DisplayName("★ 对照样本：TWO_WAY 正向真 DOWN -> 必须上报 CrossDown（证明判据是活的）")
    fun `genuineDownIsReported`() {
        val parsed = links(Fixtures.CROSS_TWO_WAY_SRC_DST_DOWN)

        val srcVerdict = CrossClassifier.classify("PORT-1-1-255", parsed)
        assertTrue(
            srcVerdict is CrossVerdict.CrossDown,
            "★ 真 DOWN 必须上报。若无此样本，一个「永远返回 ActiveCross」的实现" +
                "能通过上面所有 ONE_WAY 断言，却漏掉全部真实故障，实际=$srcVerdict",
        )
        assertTrue(
            (srcVerdict as CrossVerdict.CrossDown).reasons.any { it.contains("PORT-1-1-255") },
            "上报理由应指明方向，实际=${srcVerdict.reasons}",
        )
    }

    @Test
    @DisplayName("★ TWO_WAY 两端都判：src-dst DOWN 时【两端】都报 CrossDown（契约已修正）")
    fun `twoWayDownIsReportedByBothEnds`() {
        val parsed = links(Fixtures.CROSS_TWO_WAY_SRC_DST_DOWN)

        // ⚠️ 语义变更记录：本断言最初写的是"对端 ActiveCross（DOWN 不扩散）"，
        //    依据的是当时契约里"按端口在 link 中的角色裁剪应激活方向"的那一版实现。
        //    该版已被回退（Classifer 注释与 audit 核对都记录了原因）：
        //      TWO_WAY 的定义就是【两端都应激活】，故两端各自对自身方向负责。
        //    分类层问的是"这个口好不好"，让 dst 端因 src 端方向而免责，
        //    等于让 dst 对故障免疫。reasons 的冗余属展示层去重问题。
        assertTrue(
            CrossClassifier.classify("PORT-1-1-255", parsed) is CrossVerdict.CrossDown,
            "src 端负责 src→dst = DOWN -> 上报",
        )
        assertTrue(
            CrossClassifier.classify("PORT-1-1-256", parsed) is CrossVerdict.CrossDown,
            "★ TWO_WAY 下 dst 端也判、也应上报。TWO_WAY 语义是两端都应激活，" +
                "若此处返回 ActiveCross，则该口对故障免疫，A 侧未上报时故障被静默吞掉",
        )
    }

    // ========================================================================
    // absent ≠ DOWN
    // ========================================================================

    @Test
    @DisplayName("★ state 叶读不到 -> Unknown，绝不当成 DOWN（§4.5）")
    fun `absentStateYieldsUnknownNotDown`() {
        val parsed = links(Fixtures.CROSS_TWO_WAY_SRC_DST_ABSENT)
        val link = parsed.single()

        assertNull(
            link.srcDstState,
            "★ 样本里 src-dst-state 叶缺席，必须解析为 null（未知），" +
                "【禁止】兜底成 LINK_DOWN 或 LINK_UP",
        )
        val verdict = CrossClassifier.classify("PORT-1-1-255", parsed)
        assertTrue(
            verdict is CrossVerdict.Unknown,
            "★ 「读不到」应归 Unknown（报数据缺失），而非 DOWN。" +
                "把 null 当 DOWN 会把每次固件行为变化变成满屏交叉故障，实际=$verdict",
        )
        assertFalse(verdict is CrossVerdict.CrossDown, "禁止把「读不到」解析成 DOWN（§4.5）")

        // ⚠️ TWO_WAY 下两端都判：dst 端虽自身方向 UP，但该 link 的前向读不到，
        //    故两端同为 Unknown —— 与上面 TWO_WAY DOWN 的两端同报是同一条语义。
        assertTrue(
            CrossClassifier.classify("PORT-1-1-256", parsed) is CrossVerdict.Unknown,
            "TWO_WAY 两端都判：前向读不到 -> dst 端同样是 Unknown（而非 ActiveCross）",
        )
    }

    @Test
    @DisplayName("cross-mode 叶缺失 -> 解析为 null，【不】在解析层兜底")
    fun `absentCrossModeIsNullAtParseLayer`() {
        val parsed = links(Fixtures.CROSS_MODE_ABSENT)
        val link = parsed.single()

        assertNull(
            link.crossMode,
            "★ 解析层必须如实表达「设备没返回 cross-mode」。" +
                "兜底成 TWO_WAY 属【判据层】的语义决策（§3 YANG default），" +
                "若在解析层兜底，「真缺失」与「确实是 TWO_WAY」在模型里就不可区分了",
        )
        // 两个 state 叶齐全，故仍可判定
        assertEquals(LinkState.LINK_UP, link.srcDstState, "state 叶不得因 cross-mode 缺失而被跳过")
        assertEquals(LinkState.LINK_UP, link.dstSrcState)
        assertEquals(
            CrossVerdict.ActiveCross,
            CrossClassifier.classify("PORT-1-1-254", parsed),
            "cross-mode 缺失时判据层按 TWO_WAY 兜底（YANG default），两方向均 UP -> ActiveCross",
        )
    }

    // ========================================================================
    // 多 link 裁决与双向索引
    // ========================================================================

    @Test
    @DisplayName("★ 同一口在多条 link 中角色不同 -> 取最严重（§13.3 第 4 条）")
    fun `mostSevereWinsAcrossLinks`() {
        val parsed = links(Fixtures.CROSS_MULTI_LINK_SAME_PORT)
        assertEquals(2, parsed.size, "样本含 2 条 link")

        // PORT-1-1-100：link#1 里是 dst(TWO_WAY,UP)，link#2 里是 src(ONE_WAY,DOWN)
        val verdict = CrossClassifier.classify("PORT-1-1-100", parsed)
        assertTrue(
            verdict is CrossVerdict.CrossDown,
            "★ 存在应激活方向 DOWN（link#2 的 src→dst）-> 取最严重 -> CrossDown，实际=$verdict",
        )
        assertTrue(
            (verdict as CrossVerdict.CrossDown).reasons.any { it.contains("PORT-1-1-201") },
            "★ 应指出是 PORT-1-1-100->PORT-1-1-201 这个方向，实际=${verdict.reasons}。" +
                "只按第一条 link 判定或只按 src 索引，都会漏掉它",
        )

        // ONE_WAY 的收端 201：该 link 的应激活方向（src→dst）即 DOWN，故同样上报。
        assertTrue(
            CrossClassifier.classify("PORT-1-1-201", parsed) is CrossVerdict.CrossDown,
            "★ ONE_WAY 收端在其前向 DOWN 时必须上报（唯一受损方，不得免疫）",
        )
        // 而 200 自身无故障
        assertEquals(
            CrossVerdict.ActiveCross,
            CrossClassifier.classify("PORT-1-1-200", parsed),
            "link#1 前向 UP，200 自身无故障",
        )
    }

    @Test
    @DisplayName("★ 双向索引：仅作 dst 出现的口也必须被检出（检查项 11）")
    fun `destinationOnlyPortIsDetected`() {
        val parsed = links(Fixtures.CROSS_TWO_WAY_BOTH_UP)

        assertTrue(
            CrossClassifier.isPortUsed("PORT-1-1-256", parsed),
            "★ PORT-1-1-256 仅作 dst 出现，也必须算「已使用」。" +
                "list key 是 src-port，只按 key 索引会漏掉它（§13.2）",
        )
        assertTrue(CrossClassifier.isPortUsed("PORT-1-1-255", parsed), "src 端算已使用")
        assertFalse(
            CrossClassifier.isPortUsed("PORT-1-1-1", parsed),
            "未出现在任何 link 的口不算已使用",
        )

        val index = CrossClassifier.buildPortIndex(parsed)
        assertTrue("PORT-1-1-256" in index, "双向索引必须收录仅作 dst 的口")
        assertEquals(
            CrossClassifier.classify("PORT-1-1-256", parsed),
            CrossClassifier.classifyWithIndex("PORT-1-1-256", index),
            "索引版与全量版裁决必须一致",
        )
    }

    @Test
    @DisplayName("解析出的 CrossLink 衰减叶也必须归一化（0.1dBm -> dBm）")
    fun `crossLinkAttenIsNormalized`() {
        val link = links(Fixtures.CROSS_TWO_WAY_BOTH_UP).single()
        assertEquals(6.0, link.srcDstAbsoluteAttenDbm!!, Tolerance.DBM, "60.0(0.1dBm) -> 6.0 dBm")
        assertEquals(6.0, link.srcDstRelativeAttenDbm!!, Tolerance.DBM)
        assertEquals(6.0, link.dstSrcAbsoluteAttenDbm!!, Tolerance.DBM)
        assertEquals(6.0, link.dstSrcRelativeAttenDbm!!, Tolerance.DBM)
    }
}
