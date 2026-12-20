package com.oecm.host.security

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * 环境变量命名约定 —— HANDOFF §6-踩坑 3 明确标为"自拟、无文档依据、无测试"的那一条。
 *
 * ⚠️ 本文件钉的不是"某个函数返回什么"，而是**一个约定的可执行形式**：
 *    在此之前，`OECM_DEVICE_<HOST>_USERNAME/_PASSWORD` 只活在注释里，
 *    改掉它不会有任何测试变红（也就没人会发现运维侧配置跟着失效）。
 *    钉住它之后，"改命名"必须显式改测试 —— 这正是**待确认项**应有的状态：
 *    不是不许改，而是不许**无声地**改。
 *
 * 文档依据核查（结论见 [CredentialStore.fromEnvironment] 的 KDoc）：
 *   - `goal-V2.2.md` §9.2 只写"经环境变量或凭据库注入"，未规定命名；
 *     全文检索 `OECM_` 零命中 → **无文档依据**。
 *   - 全仓无调用点 → 该约定目前只有本文件在验证它。
 *
 * ⚠️ [CredentialStore] 是进程级单例，且会把口令登记进 [Redactor]：
 *    每个用例后必须复位，否则污染其它测试类（SecurityTest 用的是同一个对象）。
 */
class CredentialEnvNamingTest {
    @AfterEach
    fun reset() = CredentialStore.resetForTest()

    /** 用一张 map 冒充环境变量表（`System.getenv` 在进程内不可注入）。 */
    private fun envOf(vararg pairs: Pair<String, String>): (String) -> String? {
        val table = pairs.toMap()
        return { name -> table[name] }
    }

    @Test
    @DisplayName("命名约定：OECM_DEVICE_<HOST 归一化>_USERNAME/_PASSWORD，且注入即进凭据存储")
    fun `环境变量命名约定`() {
        val cred =
            CredentialStore.fromEnvironment(
                "10.1.0.1",
                envOf(
                    "OECM_DEVICE_10_1_0_1_USERNAME" to "netops",
                    "OECM_DEVICE_10_1_0_1_PASSWORD" to "s3cret",
                ),
            )
        assertNotNull(cred, "按约定命名的环境变量必须能被读到")
        assertEquals("10.1.0.1", cred!!.host)
        assertEquals("netops", cred.username)
        assertArrayEquals("s3cret".toCharArray(), cred.password.revealForSessionUse())
        // ★ 不只是"返回一个对象"：它必须真的进存储（否则 §9.2 的脱敏登记也没发生）
        assertEquals(cred, CredentialStore.get("10.1.0.1"))
        assertEquals(1, CredentialStore.size)
    }

    @Test
    @DisplayName("host 归一化：大写 + 点/冒号/连字符一律转下划线（主机名与 IP 同一套规则）")
    fun `host 归一化规则`() {
        val cred =
            CredentialStore.fromEnvironment(
                "oxc-1.lab",
                envOf(
                    "OECM_DEVICE_OXC_1_LAB_USERNAME" to "u",
                    "OECM_DEVICE_OXC_1_LAB_PASSWORD" to "p",
                ),
            )
        assertNotNull(cred, "大写 + . / - 转下划线后的名字必须命中原变量")
        assertEquals("oxc-1.lab", cred!!.host, "host 本身保持原样（只有环境变量键被归一化）")

        val colon =
            CredentialStore.fromEnvironment(
                "fd:00",
                envOf(
                    "OECM_DEVICE_FD_00_USERNAME" to "u2",
                    "OECM_DEVICE_FD_00_PASSWORD" to "p2",
                ),
            )
        assertNotNull(colon, "冒号也必须被替换（否则 ':' 不是合法的环境变量名字符）")
    }

    @Test
    @DisplayName("缺变量即返回 null：不得降级为'空口令'，也不得只配一半就放行")
    fun `缺失或半配的环境变量必须返回 null`() {
        assertNull(CredentialStore.fromEnvironment("10.9.9.9", envOf()), "无变量 → null（合法状态，不抛异常）")
        assertNull(
            CredentialStore.fromEnvironment(
                "10.9.9.9",
                envOf("OECM_DEVICE_10_9_9_9_USERNAME" to "u"),
            ),
            "只配了 username → 必须 null（不得用空口令建连）",
        )
        assertNull(
            CredentialStore.fromEnvironment(
                "10.9.9.9",
                envOf("OECM_DEVICE_10_9_9_9_PASSWORD" to "p"),
            ),
            "只配了 password → 必须 null",
        )
        assertEquals(0, CredentialStore.size, "失败的注入不得留下半条凭据")
    }

    @Test
    @DisplayName("记录性断言（已知限制）：命名映射不是单射 —— 撞名会让两台设备读到同一份凭据")
    fun `命名映射撞名是已知限制`() {
        // ⚠️ 这条断言记录的是**缺陷现状**，不是期望行为（见 CredentialStore.fromEnvironment
        //    的"已知限制"）。它存在的价值：一旦命名约定被改成可逆/可区分的形态，
        //    这条断言会失败，从而逼着改动者同步更新文档、配置示例与运维说明。
        val env =
            envOf(
                "OECM_DEVICE_10_1_0_1_USERNAME" to "netops",
                "OECM_DEVICE_10_1_0_1_PASSWORD" to "s3cret",
            )
        val dotted = CredentialStore.fromEnvironment("10.1.0.1", env)
        val dashed = CredentialStore.fromEnvironment("10-1-0-1", env)

        assertNotNull(dashed, "当下 '10-1-0-1' 会命中 '10.1.0.1' 的变量（这就是撞名）")
        assertArrayEquals(
            dotted!!.password.revealForSessionUse(),
            dashed!!.password.revealForSessionUse(),
            "两台不同的设备拿到了同一份口令 —— 这正是'撞名比拒绝更坏'的具体形态",
        )
        assertEquals(2, CredentialStore.size, "撞名不报错，只是静默地把同一份凭据登记到两个 host 下")
    }
}
