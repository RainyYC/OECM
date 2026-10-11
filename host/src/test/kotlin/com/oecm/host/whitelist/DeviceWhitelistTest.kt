package com.nmlite.host.whitelist

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * §9.7 纳管白名单 —— task-5 交接里"零测试"的两块之一（`DeviceWhitelist.kt`，267 行）。
 *
 * 文档依据（goal-V2.2.md）：
 *   §9.7："按 **厂商 + 型号 + IP 段**限定可纳管范围，超出范围拒绝接入。"
 *
 * ⚠️ 本文件要钉的三件事，都不是"调一遍看看返回什么"：
 *
 * 1. **超范围必须拒绝**，而拒绝是**三段的合取**。若实现成 OR，
 *    白名单会退化为一堆彼此独立的松开关——"厂商=华为"这一条就能让任意华为设备
 *    （包括白名单外网段的）通过。故必须有反例断言：单看某一段"该通过"时，
 *    另一段越界仍要拒。
 * 2. **误配必须 fail-closed**。空白名单 = 拒绝一切，而不是允许一切：
 *    一次配置加载失败若表现为"全放行"，白名单实际上在最需要它的时候（配置出错、
 *    无人注意）消失了。这是本类最重要的一条默认值。
 * 3. **非法条目必须被报出来**（[DeviceWhitelist.invalidEntries]），不能静默丢弃：
 *    静默丢弃会让运维以为"配了就生效了"，而真实效果取决于哪一条恰好写错。
 *
 * ⚠️ 型号大小写一处的口径见 [型号维度是精确匹配] 的注释——它是**当前实现口径**，
 *    §9.7 未规定大小写归一，而 §11.2-B4 已把"整机型号字符串缺失"列为待验项。
 */
class DeviceWhitelistTest {

    /** 常用配置：两段 CIDR + 一条裸 IP；两个厂商（其中一个故意写成大写，用于验证归一化）。 */
    private val whitelist = DeviceWhitelist.of(
        allowedSegments = listOf("10.1.0.0/16", "10.2.3.0/24", "192.168.5.7"),
        vendors = mapOf(
            "huawei" to listOf("TKP1OM256", "TKP1OMC", "TKP1CTU"),
            "ZTE" to listOf("ZXR10-M1"),
        ),
    )

    // ========================================================================
    // 维度 1：IP 段
    // ========================================================================

    @Test
    @DisplayName("§9.7 IP 段维度：段内通过、段外拒绝，且拒绝消息带上被允许的段（运维要能自查）")
    fun `IP 段维度`() {
        // 段内
        assertEquals(AdmissionDecision.IpAllowed, whitelist.preCheck("10.1.0.1"))
        assertEquals(AdmissionDecision.IpAllowed, whitelist.preCheck("10.1.255.255"), "/16 的上边界应在段内")
        assertEquals(AdmissionDecision.IpAllowed, whitelist.preCheck("10.2.3.255"), "/24 的上边界应在段内")
        assertEquals(AdmissionDecision.IpAllowed, whitelist.preCheck("192.168.5.7"), "裸 IP 应等价于 /32")

        // 段外 —— 拒绝时必须能说明"允许的是哪些段"
        val outside = whitelist.preCheck("10.3.0.1")
        assertInstanceOf(AdmissionDecision.IpNotAllowed::class.java, outside)
        outside as AdmissionDecision.IpNotAllowed
        assertEquals("10.3.0.1", outside.host)
        assertEquals(
            listOf("10.1.0.0/16", "10.2.3.0/24", "192.168.5.7"),
            outside.allowedSegments,
            "拒绝消息必须列出被允许的段原文，否则运维只能去翻配置",
        )

        // 边界外一格：10.1.255.255 在段内，10.2.0.0 不在（10.2.3.0/24 只管 10.2.3.0..255）
        assertInstanceOf(AdmissionDecision.IpNotAllowed::class.java, whitelist.preCheck("10.2.0.0"))
        assertInstanceOf(AdmissionDecision.IpNotAllowed::class.java, whitelist.preCheck("10.2.4.0"))
        // 裸 IP 只放行它自己
        assertInstanceOf(AdmissionDecision.IpNotAllowed::class.java, whitelist.preCheck("192.168.5.8"))
    }

    @Test
    @DisplayName("★ 空白名单 fail-closed：拒绝一切（误配必须表现为'连不上'，而不是'全放行'）")
    fun `空白名单必须拒绝一切`() {
        val empty = DeviceWhitelist.of(emptyList(), emptyMap())
        for (host in listOf("10.1.0.1", "127.0.0.1", "0.0.0.0", "192.168.5.7")) {
            assertInstanceOf(
                AdmissionDecision.IpNotAllowed::class.java,
                empty.preCheck(host),
                "空白名单不该放行 $host —— 这是本类最重要的一条默认值",
            )
            assertInstanceOf(
                AdmissionDecision.IpNotAllowed::class.java,
                empty.admit(AdmissionRequest(host, "huawei", "TKP1OM256")),
                "空白名单时即使厂商/型号都对也必须拒绝 $host",
            )
        }

        // denyAll 是"配置尚未加载完成"的安全默认，语义必须与空白名单一致
        assertEquals(emptyList<String>(), DeviceWhitelist.denyAll().invalidEntries)
        assertInstanceOf(AdmissionDecision.IpNotAllowed::class.java, DeviceWhitelist.denyAll().preCheck("10.1.0.1"))
    }

    @Test
    @DisplayName("非字面 IPv4 一律拒绝：域名会被解析劫持，前导零/畸形写法两边解释不同")
    fun `非字面与歧义写法一律拒绝`() {
        val bad = listOf(
            "oxc-1.example.com", // 域名：DNS 可被劫持 → 白名单要的是确定的地址
            "10.1.0.1:22", // 带端口的写法不是白名单该接受的对象
            "010.1.0.1", // 前导零：某些解析器按八进制读（010=8），两边解释不同 = 绕过
            "10.01.0.1", // 同上，落在中间字段上
            "10.1.0", // 少一段
            "10.1.0.1.5", // 多一段
            "10.1.0.256", // 越界
            "10.1.0.-1",
            "10.1.0.a",
            "",
        )
        for (host in bad) {
            assertInstanceOf(
                AdmissionDecision.IpNotAllowed::class.java,
                whitelist.preCheck(host),
                "非字面/歧义写法 $host 必须被拒绝",
            )
        }
        // 前导零不是"不匹配"，而是"非法"：解析层就不认它
        assertNull(IpSegment.parseIpv4("010.1.0.1"), "前导零必须解析失败，而不是解析成另一个地址")
        assertNull(IpSegment.parseIpv4("10.01.0.1"))
        assertNull(IpSegment.parseIpv4("10.1.0.256"))
    }

    @Test
    @DisplayName("IP 段解析：CIDR 归一化到网络地址、裸 IP 按 /32、越界前缀与畸形输入返回 null")
    fun `CIDR 解析与归一化`() {
        val seg = IpSegment.parseOrNull("10.1.2.3/24")
        requireNotNull(seg)
        assertEquals(24, seg.prefixLength)
        assertEquals("10.1.2.3/24", seg.source, "source 保留配置原文，供审计/错误消息使用")
        assertTrue(seg.contains("10.1.2.0"), "网络地址本身应在段内")
        assertTrue(seg.contains("10.1.2.255"))
        assertTrue(!seg.contains("10.1.3.0"), "/24 不该覆盖到下一个 C 段")

        val single = IpSegment.parseOrNull("10.0.0.9")
        requireNotNull(single)
        assertEquals(32, single.prefixLength)
        assertTrue(!single.contains("10.0.0.10"))

        val all = IpSegment.parseOrNull("0.0.0.0/0")
        requireNotNull(all)
        assertTrue(all.contains("203.0.113.9"), "/0 是刻意的全放行（配置者显式表达），不是默认值")

        for (spec in listOf("", "banana", "/24", "10.0.0.0/", "10.0.0.0/abc", "10.0.0.0/33", "10.0.0.0/-1", "10.0.0.256/24")) {
            assertNull(IpSegment.parseOrNull(spec), "非法段规格 '$spec' 应返回 null（由调用方收集并报出）")
        }
    }

    @Test
    @DisplayName("非法段条目：进 invalidEntries 且【不】静默丢弃，合法段照常生效")
    fun `非法配置条目必须被报出来`() {
        val list = DeviceWhitelist.of(
            allowedSegments = listOf("10.1.0.0/16", "10.1.0.0/33", "banana", "10.0.0.0/"),
            vendors = emptyMap(),
        )
        assertEquals(
            listOf("10.1.0.0/33", "banana", "10.0.0.0/"),
            list.invalidEntries,
            "非法条目必须原样报出（顺序保留），静默丢弃会让运维以为配了就生效",
        )
        // 一条写错的段不该让整个白名单失效 —— 合法的那些仍然生效
        assertEquals(AdmissionDecision.IpAllowed, list.preCheck("10.1.9.9"))
        assertEquals(listOf("10.1.0.0/16"), list.allowedSegments, "allowedSegments 只含解析成功的段")
    }

    @Test
    @DisplayName("记录性断言：host 首尾空白被 trim 后接受 —— 调用方必须拿规范化后的 host 去建连")
    fun `host 空白被 trim（记录当前口径）`() {
        // 本断言钉的是**当前实现口径**（parseIpv4 里 trim），不是文档要求：
        // 白名单说"允许"，而建连用的是另一个（未 trim 的）字符串，是一种"两边解释不同"。
        // 之所以风险低：连接层对带空白的 host 会直接解析失败（fail-safe，不是绕过）。
        // 若将来收紧为"拒绝一切非规范写法"，这条断言会失败——那时应当更新它。
        assertEquals(AdmissionDecision.IpAllowed, whitelist.preCheck(" 10.1.0.1 "))
    }

    // ========================================================================
    // 维度 2/3：厂商 + 型号，与"三段合取"
    // ========================================================================

    @Test
    @DisplayName("★ §9.7 超范围拒绝：IP/厂商/型号三者是【合取】，任一段超出即拒绝")
    fun `三段合取任一超出即拒绝`() {
        // 三段全对 → 允许
        assertEquals(
            AdmissionDecision.Admitted,
            whitelist.admit(AdmissionRequest("10.1.0.1", "huawei", "TKP1OM256")),
        )

        // ① IP 越界：即使厂商/型号都在白名单里，也必须拒 —— 这一条正是"白名单不是品牌白名单"
        assertInstanceOf(
            AdmissionDecision.IpNotAllowed::class.java,
            whitelist.admit(AdmissionRequest("172.16.0.1", "huawei", "TKP1OM256")),
            "厂商与型号都对时，IP 越界仍必须拒绝（否则白名单退化为品牌白名单）",
        )

        // ② 厂商不在名单：IP 段内也拒
        val vendorRejected = whitelist.admit(AdmissionRequest("10.1.0.1", "cisco", "TKP1OM256"))
        assertInstanceOf(AdmissionDecision.VendorNotAllowed::class.java, vendorRejected)
        vendorRejected as AdmissionDecision.VendorNotAllowed
        assertEquals(setOf("huawei", "zte"), vendorRejected.allowedVendors, "拒绝消息要给出允许的厂商（and 已归一化为小写）")

        // ③ 型号不在该厂商的名单里：IP、厂商都对也拒，且 allowedModels 必须是**该厂商**的
        val modelRejected = whitelist.admit(AdmissionRequest("10.1.0.1", "huawei", "ZXR10-M1"))
        assertInstanceOf(AdmissionDecision.ModelNotAllowed::class.java, modelRejected)
        modelRejected as AdmissionDecision.ModelNotAllowed
        assertEquals(setOf("TKP1OM256", "TKP1OMC", "TKP1CTU"), modelRejected.allowedModels)
    }

    @Test
    @DisplayName("★ 厂商/型号未知（null）必须拒绝：'未知就放行'会把'解析失败'变成绕过白名单的路径")
    fun `厂商或型号未知必须拒绝`() {
        assertInstanceOf(
            AdmissionDecision.VendorNotAllowed::class.java,
            whitelist.admit(AdmissionRequest("10.1.0.1", vendor = null, model = "TKP1OM256")),
        )
        assertInstanceOf(
            AdmissionDecision.ModelNotAllowed::class.java,
            whitelist.admit(AdmissionRequest("10.1.0.1", vendor = "huawei", model = null)),
        )
        // 两者都未知也不能"因为不知道就放行"
        assertInstanceOf(
            AdmissionDecision.VendorNotAllowed::class.java,
            whitelist.admit(AdmissionRequest("10.1.0.1")),
        )
    }

    @Test
    @DisplayName("厂商名大小写归一（HUAWEI → huawei），且 allowedVendors/allowedModelsFor 一并归一")
    fun `厂商标识大小写归一`() {
        assertEquals(setOf("huawei", "zte"), whitelist.allowedVendors)
        assertEquals(setOf("TKP1OM256", "TKP1OMC", "TKP1CTU"), whitelist.allowedModelsFor("HUAWEI"))
        assertEquals(emptySet<String>(), whitelist.allowedModelsFor("cisco"), "未配置的厂商没有任何允许型号")
        assertEquals(
            AdmissionDecision.Admitted,
            whitelist.admit(AdmissionRequest("10.2.3.9", "HUAWEI", "TKP1CTU")),
            "设备回复里的厂商大小写不应影响判定",
        )
    }

    @Test
    @DisplayName("型号维度是精确匹配（大小写敏感）—— 当前实现口径，与 §11.2-B4 待验项相关")
    fun `型号维度是精确匹配`() {
        // ⚠️ 本断言钉的是**当前实现口径**，不是文档要求：
        //    §9.7 只说"按厂商+型号限定"，未规定大小写归一；
        //    而 §11.2-B4 明确"整机型号字符串缺失（现仅有板卡型号）"仍是待验项。
        //    因此这里**不**替文档决定"型号该不该归一化"，只把口径钉住：
        //    若将来改为大小写不敏感，这条断言会失败，提示必须同步更新文档与配置示例。
        assertInstanceOf(
            AdmissionDecision.ModelNotAllowed::class.java,
            whitelist.admit(AdmissionRequest("10.1.0.1", "huawei", "tkp1om256")),
            "当前口径下型号大小写不匹配即拒绝",
        )
        assertEquals(
            AdmissionDecision.Admitted,
            whitelist.admit(AdmissionRequest("10.1.0.1", "huawei", "TKP1OM256")),
        )
    }

    @Test
    @DisplayName("预检与终检分工：IP 越界在建连前就可判（最强的拒绝），厂商/型号只能在建连后终检")
    fun `预检与终检的分工`() {
        // 文件头指出的"常见误配陷阱"：厂商/型号来自设备回复，只有连上才知道 →
        // 故接入流程**必须**先 preCheck，否则白名单的第一道价值（不建连就拒）就没了。
        assertEquals(AdmissionDecision.IpAllowed, whitelist.preCheck("10.1.0.1"))
        // preCheck 不做厂商/型号判定（未知/缺失时不得越权替终检下结论）
        assertEquals(AdmissionDecision.IpAllowed, whitelist.preCheck("10.1.0.1"))
        // 而 admit 对越界 IP 直接返回 IpNotAllowed，且**优先于**厂商/型号判定
        assertInstanceOf(
            AdmissionDecision.IpNotAllowed::class.java,
            whitelist.admit(AdmissionRequest("203.0.113.5", "cisco", null)),
            "IP 越界时应报 IpNotAllowed（最强的拒绝），而不是先报厂商",
        )
    }
}
