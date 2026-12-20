/*
 * OECM — southbound-model (test)
 * "远端未填"的判定规则（TopologyEntry / RemoteSwitchPort）
 *
 * ============================================================================
 * 【为什么这条规则值得单独一组断言】
 *
 * 现场"远端未填"的表现是**字段存在但值为零/空**（不是字段缺席，也不是没有 switch-port）：
 * `ne-ip = 0:0:0:0:0:0:0:0`、`sn-id` 空、`pod/frame/slot/subcard/port` 全 0。
 * 若照单收下，检查层会拿到一个"指向 0 号框 0 号槽 0 号口"的**看似真实**的远端对象 ——
 * 而"未填"（已布纤未开通，现场正常态）与"真的连到 0 号口"在处置上完全相反。
 * 这类错误不会报错：报告照常出，只是结论建立在一个凭空造出来的对象上。
 *
 * 判定规则（唯一实现见 [RemoteSwitchPort.of]）：
 *   逐字段的"无信息"记号 = 空白（string）/ 全零地址（ne-ip）/ 0（uint，YANG 的 default 0）；
 *   **仅当 7 个字段都无信息** 才是"远端未填" ⇒ 返回 null。
 *   ⚠️ 是**合取**：只要有一项有信息，整条就算已知 —— 哪怕它的 port-id 恰好是 0。
 * ============================================================================
 */
package com.oecm.southbound.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class TopologyRemoteTest {
    /** 现场形态：远端字段全为零值/空。 */
    private fun liveShape() =
        RemoteSwitchPort.of(
            snId = "",
            neIp = "0:0:0:0:0:0:0:0",
            podId = 0,
            frameId = 0,
            slotId = 0,
            subcardId = 0,
            portId = 0,
        )

    @Test
    @DisplayName("★ 现场形态（全零/空）⇒ null，而不是补零对象")
    fun allZeroAndBlankMeansUnknown() {
        assertNull(liveShape(), "全零/空必须落成 null：补零对象会让'未填'伪装成'指向 0 号口'")
    }

    @Test
    @DisplayName("缺席（全部为 null）⇒ null（与'全零'同一个结论，但两条输入路径都要覆盖）")
    fun allAbsentMeansUnknown() {
        assertNull(RemoteSwitchPort.of(null, null, null, null, null, null, null))
    }

    @Test
    @DisplayName("★★ 合取判据：port-id=0 但 ne-ip 真实 ⇒ 仍算已知（挡住'见到 0 就判未填'）")
    fun anyIdentityMeansKnown() {
        val remote =
            RemoteSwitchPort.of(
                snId = null,
                neIp = "10.1.2.3",
                podId = 0,
                frameId = 0,
                slotId = 0,
                subcardId = 0,
                portId = 0,
            )

        assertNotNull(remote, "ne-ip 真实说明远端确实存在，不能因为 port-id=0 就整条判为未填")
        assertEquals("10.1.2.3", remote!!.neIp)
        assertNull(remote.portId, "portId=0 仍表达'该字段无信息'（YANG default 0）")
        assertTrue(remote.hasAnyIdentity)
    }

    @Test
    @DisplayName("只有 sn-id 有值也算已知（远端信息不要求所有字段齐备）")
    fun snIdAloneIsEnough() {
        val remote = RemoteSwitchPort.of("SN-1", "0.0.0.0", 0, 0, 0, 0, 0)

        assertNotNull(remote)
        assertEquals("SN-1", remote!!.snId)
        assertNull(remote.neIp, "全零地址（任意地址）不算远端信息")
    }

    @Test
    @DisplayName("★ 全零地址的各种书写形式都算无信息（新固件换写法不会被漏判）")
    fun allZeroAddressFormsAreBlank() {
        val forms =
            listOf(
                "0:0:0:0:0:0:0:0",
                "::",
                "::0",
                "0000:0000:0000:0000:0000:0000:0000:0000",
                "0.0.0.0",
                " 0:0:0:0:0:0:0:0 ",
            )
        for (form in forms) {
            assertNull(
                RemoteSwitchPort.of(null, form, 0, 0, 0, 0, 0)?.neIp,
                "'$form' 是任意地址（未指定），不是'远端在某个地址'",
            )
        }
    }

    @Test
    @DisplayName("回环/单播等真实地址**必须**保留（不要把所有'看着特殊'的地址都当空）")
    fun realAddressesAreKept() {
        for (addr in listOf("::1", "127.0.0.1", "10.1.2.3", "fe80::1")) {
            assertEquals(
                addr,
                RemoteSwitchPort.of(null, addr, 0, 0, 0, 0, 0)?.neIp,
                "'$addr' 是真实地址，不得被当成'未填'",
            )
        }
    }

    @Test
    @DisplayName("空白串（含纯空格）按'未填'处理，不保留成 sn-id=\" \"")
    fun blankStringsAreBlank() {
        assertNull(RemoteSwitchPort.of("   ", "", 0, 0, 0, 0, 0))
        assertEquals("SN-1", RemoteSwitchPort.of("  SN-1  ", null, 0, 0, 0, 0, 0)?.snId, "去空白后保留")
    }

    @Test
    @DisplayName("TopologyEntry.hasRemote 与 remote != null 一致（检查层读起来直白，但不引入第二套语义）")
    fun hasRemoteMirrorsRemote() {
        assertFalse(TopologyEntry("PORT-1-1-1").hasRemote)
        assertFalse(TopologyEntry("PORT-1-1-1", liveShape()).hasRemote)
        assertTrue(TopologyEntry("PORT-1-1-1", RemoteSwitchPort.of("SN-1", null, 0, 0, 0, 0, 0)).hasRemote)
    }

    @Test
    @DisplayName("oxc-port 原样保留（不透明字符串：不 trim 之外不做任何解析/规范化）")
    fun oxcPortIsOpaque() {
        val entry = TopologyEntry("PORT-1-1-1")
        assertEquals("PORT-1-1-1", entry.oxcPort)
        // ⚠️ 这里刻意**不**断言任何"槽位解析"结果：端口名不得被拆成框/槽/子卡/口
        //    （§6 line 636 / §11 B3：命名规则泛化性未知，需要槽位时用 remote 的结构化字段）。
        val weird = TopologyEntry("Weird-NAME-9")
        assertEquals("Weird-NAME-9", weird.oxcPort, "任何形状的名字都必须被原样带出")
    }
}
