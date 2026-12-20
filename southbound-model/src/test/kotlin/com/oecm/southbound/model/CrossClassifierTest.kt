package com.oecm.southbound.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * §13.3 交叉三分类测试。
 *
 * ⚠️ 这是"巡检判据能否在线运行"的核心。若分类错，上线即大面积误报（§2）。
 *    样本依据 §4.5 真机 read-back（非手写推测）。
 */
class CrossClassifierTest {
    // ---- §4.5 TWO_WAY 真机样本：PORT-1-1-255 → PORT-1-1-256，双端 LINK_UP ----
    private val twoWay =
        CrossLink(
            srcPort = "PORT-1-1-255",
            dstPort = "PORT-1-1-256",
            crossMode = CrossMode.TWO_WAY,
            srcDstState = LinkState.LINK_UP,
            dstSrcState = LinkState.LINK_UP,
        )

    // ---- §4.5 ONE_WAY 真机样本：PORT-1-1-254 → PORT-1-1-255 ----
    //      src-dst=UP、返向 dst-src=LINK_DOWN —— 返向 DOWN 属【设计正常态】
    private val oneWay =
        CrossLink(
            srcPort = "PORT-1-1-254",
            dstPort = "PORT-1-1-255",
            crossMode = CrossMode.ONE_WAY,
            srcDstState = LinkState.LINK_UP,
            dstSrcState = LinkState.LINK_DOWN,
        )

    // ========================================================================
    // 空闲口
    // ========================================================================

    @Test
    @DisplayName("不在任何 link 中的口 → Idle（套用无光判据）")
    fun `port absent from all links is idle`() {
        assertEquals(CrossVerdict.Idle, CrossClassifier.classify("PORT-1-1-1", emptyList()))
        assertEquals(CrossVerdict.Idle, CrossClassifier.classify("PORT-1-1-1", listOf(twoWay, oneWay)))
    }

    // ========================================================================
    // ⚠️ 最关键：ONE_WAY 方向感知
    // ========================================================================

    @Test
    @DisplayName("★ ONE_WAY 的返向 LINK_DOWN 不得在【前向 UP】时产生 CrossDown（否则 ONE_WAY 业务全量误报）")
    fun `one_way reverse DOWN is normal when forward is up`() {
        val verdict = CrossClassifier.classify("PORT-1-1-254", listOf(oneWay))
        assertEquals(
            CrossVerdict.ActiveCross,
            verdict,
            "ONE_WAY 的返向 DOWN 是设计正常态；前向 UP 时应为活跃，不得上报",
        )
    }

    @Test
    @DisplayName("★ ONE_WAY 的 dst 端在前向 UP 时也应为活跃")
    fun `one_way dst end is active when forward is up`() {
        assertEquals(
            CrossVerdict.ActiveCross,
            CrossClassifier.classify("PORT-1-1-255", listOf(oneWay)),
            "前向 UP，收端正常",
        )
    }

    @Test
    @DisplayName("★★ ONE_WAY 前向 DOWN 时，【收端 dst 必须上报】——它正是唯一受损方，不得对故障免疫")
    fun `one_way dst end must report when forward is down`() {
        val down = oneWay.copy(srcDstState = LinkState.LINK_DOWN)
        val verdict = CrossClassifier.classify("PORT-1-1-255", listOf(down))
        assertTrue(
            verdict is CrossVerdict.CrossDown,
            "ONE_WAY A->B 前向断开时，B 是该链路收端、唯一受损方；" +
                "若此处返回 ActiveCross，则 A 侧未上报时该故障被静默吞掉。实际=$verdict",
        )
        assertEquals(
            listOf("PORT-1-1-254->PORT-1-1-255"),
            (verdict as CrossVerdict.CrossDown).reasons,
            "label 应标明真实方向（前向 src->dst）",
        )
    }

    @Test
    @DisplayName("ONE_WAY 正向真 DOWN → 必须上报")
    fun `one_way forward DOWN is reported`() {
        val down = oneWay.copy(srcDstState = LinkState.LINK_DOWN)
        val verdict = CrossClassifier.classify("PORT-1-1-254", listOf(down))
        assertTrue(verdict is CrossVerdict.CrossDown, "应激活方向 DOWN 必须上报，实际=$verdict")
        assertEquals(listOf("PORT-1-1-254->PORT-1-1-255"), (verdict as CrossVerdict.CrossDown).reasons)
    }

    // ========================================================================
    // TWO_WAY：两端都判定
    // ========================================================================

    @Test
    @DisplayName("TWO_WAY 双端 UP → 两端均 ActiveCross")
    fun `two_way both up`() {
        assertEquals(CrossVerdict.ActiveCross, CrossClassifier.classify("PORT-1-1-255", listOf(twoWay)))
        assertEquals(CrossVerdict.ActiveCross, CrossClassifier.classify("PORT-1-1-256", listOf(twoWay)))
    }

    @Test
    @DisplayName("TWO_WAY 返向 DOWN → dst 端必须上报（与 ONE_WAY 相反！）")
    fun `two_way reverse DOWN is a fault`() {
        val down = twoWay.copy(dstSrcState = LinkState.LINK_DOWN)
        val verdict = CrossClassifier.classify("PORT-1-1-256", listOf(down))
        assertTrue(verdict is CrossVerdict.CrossDown, "TWO_WAY 两端都判，dst 端返向 DOWN 应上报，实际=$verdict")
    }

    @Test
    @DisplayName("TWO_WAY 正向 DOWN → src 端上报")
    fun `two_way forward DOWN reported for src`() {
        val down = twoWay.copy(srcDstState = LinkState.LINK_DOWN)
        assertTrue(CrossClassifier.classify("PORT-1-1-255", listOf(down)) is CrossVerdict.CrossDown)
    }

    // ========================================================================
    // 缺失语义：absent ≠ DOWN
    // ========================================================================

    @Test
    @DisplayName("★ 读不到 state 叶 → Unknown，绝不当成 DOWN")
    fun `absent state yields Unknown not DOWN`() {
        val absent = oneWay.copy(srcDstState = null)
        val verdict = CrossClassifier.classify("PORT-1-1-254", listOf(absent))
        assertTrue(verdict is CrossVerdict.Unknown, "读不到应是 Unknown，实际=$verdict")
        assertFalse(verdict is CrossVerdict.CrossDown, "禁止把'读不到'解析成 DOWN（§4.5）")
    }

    @Test
    @DisplayName("cross-mode 缺失时按 TWO_WAY 兜底（YANG default），不得崩溃")
    fun `missing cross mode falls back to two way`() {
        val noMode =
            CrossLink(
                srcPort = "PORT-1-1-1",
                dstPort = "PORT-1-1-2",
                crossMode = null,
                srcDstState = LinkState.LINK_UP,
                dstSrcState = LinkState.LINK_UP,
            )
        assertEquals(CrossVerdict.ActiveCross, CrossClassifier.classify("PORT-1-1-1", listOf(noMode)))
        assertEquals(CrossVerdict.ActiveCross, CrossClassifier.classify("PORT-1-1-2", listOf(noMode)))
    }

    // ========================================================================
    // 多结果取最严重
    // ========================================================================

    @Test
    @DisplayName("一口在多条 link 中：任一应激活方向 DOWN 即上报")
    fun `most severe wins across multiple links`() {
        val up = CrossLink("PORT-1-1-1", "PORT-1-1-9", CrossMode.TWO_WAY, LinkState.LINK_UP, LinkState.LINK_UP)
        val down = CrossLink("PORT-1-1-1", "PORT-1-1-8", CrossMode.TWO_WAY, LinkState.LINK_DOWN, LinkState.LINK_UP)

        val verdict = CrossClassifier.classify("PORT-1-1-1", listOf(up, down))
        assertTrue(verdict is CrossVerdict.CrossDown)
        assertEquals(listOf("PORT-1-1-1->PORT-1-1-8"), (verdict as CrossVerdict.CrossDown).reasons)
    }

    @Test
    @DisplayName("已知 DOWN 优先于 Unknown——不得因另一条 link 读不到而降级漏报")
    fun `known DOWN outranks Unknown`() {
        val down = CrossLink("PORT-1-1-1", "PORT-1-1-8", CrossMode.TWO_WAY, LinkState.LINK_DOWN, LinkState.LINK_UP)
        val unknown = CrossLink("PORT-1-1-1", "PORT-1-1-7", CrossMode.TWO_WAY, null, LinkState.LINK_UP)

        val verdict = CrossClassifier.classify("PORT-1-1-1", listOf(unknown, down))
        assertTrue(verdict is CrossVerdict.CrossDown, "确知故障不得因另一条读不到而降级，实际=$verdict")
    }

    @Test
    @DisplayName("全部应激活方向都读不到 → Unknown（报数据缺失，不得判通过）")
    fun `all directions absent yields Unknown`() {
        val unknown = CrossLink("PORT-1-1-1", "PORT-1-1-7", CrossMode.TWO_WAY, null, null)
        assertTrue(CrossClassifier.classify("PORT-1-1-1", listOf(unknown)) is CrossVerdict.Unknown)
    }

    // ========================================================================
    // 检查项 11：端口使用判定（双向索引）
    // ========================================================================

    @Test
    @DisplayName("src 与 dst 两侧都算已使用")
    fun `isPortUsed covers both sides`() {
        val links = listOf(twoWay, oneWay)
        assertTrue(CrossClassifier.isPortUsed("PORT-1-1-255", links), "口作 src 算已使用")
        assertTrue(CrossClassifier.isPortUsed("PORT-1-1-256", links), "口作 dst 也算已使用")
        assertTrue(CrossClassifier.isPortUsed("PORT-1-1-254", links))
        assertFalse(CrossClassifier.isPortUsed("PORT-1-1-1", links))
    }

    @Test
    @DisplayName("★ 双向索引必须收录【仅作 dst 出现】的口——只按 list key(src) 索引会漏")
    fun `index includes dst-only ports`() {
        val links = listOf(twoWay)
        val index = CrossClassifier.buildPortIndex(links)

        assertTrue("PORT-1-1-255" in index, "src 端应在索引中")
        assertTrue("PORT-1-1-256" in index, "仅作 dst 出现的口也必须在索引中，否则检查项 11 会漏判")

        assertEquals(CrossVerdict.ActiveCross, CrossClassifier.classifyWithIndex("PORT-1-1-256", index))
        assertEquals(CrossVerdict.Idle, CrossClassifier.classifyWithIndex("PORT-1-1-999", index))
    }

    @Test
    @DisplayName("自环（src == dst）不得重复计入索引")
    fun `self loop indexed once`() {
        val loop = CrossLink("PORT-1-1-1", "PORT-1-1-1", CrossMode.TWO_WAY, LinkState.LINK_UP, LinkState.LINK_UP)
        val index = CrossClassifier.buildPortIndex(listOf(loop))
        assertEquals(1, index["PORT-1-1-1"]?.size, "自环不应在索引里出现两次")
    }

    @Test
    @DisplayName("classifyWithIndex 与 classify 结果一致")
    fun `indexed and direct classification agree`() {
        val links = listOf(twoWay, oneWay)
        val index = CrossClassifier.buildPortIndex(links)
        for (p in listOf("PORT-1-1-254", "PORT-1-1-255", "PORT-1-1-256", "PORT-1-1-1")) {
            assertEquals(
                CrossClassifier.classify(p, links),
                CrossClassifier.classifyWithIndex(p, index),
                "端口 $p 的两种分类结果必须一致",
            )
        }
    }
}
