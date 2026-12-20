/*
 * OECM — plugin-checkitem (test)
 * 检查项 6（TKP1OMC 输出光功率，ST1-4）的判定断言
 *
 * ⚠️ 本组承担一件别的组替代不了的事：**把"方向"钉成一对**。
 *    #4 与 #6 读同一个叶（output-power），判据却相反（== -60.0 vs != -60.0）。
 *    若有人把两者的实现或配置抄反，**两份报告会同时全反**：全空的业务口全判 FAIL、
 *    不发光的哨兵口全判 PASS。故这里有一条"同一份快照、两项结论相反"的对照断言。
 */
package com.oecm.checkitem

import com.oecm.southbound.model.CheckStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class SourceOutputPowerCheckTest {
    private fun bySubject(results: List<com.oecm.southbound.model.CheckResult>) = results.associateBy { it.subject }

    /** ST1-4 加若干范围外的口（业务口 / 监控口），用于钉"范围"。 */
    private fun mixedSnapshot(extra: List<OutPortFx> = emptyList()) =
        OutPowerFx.snapshot(
            OutPowerFx.sourcePorts() +
                listOf(
                    OutPowerFx.dark("PORT-1-1-1"),
                    OutPowerFx.lit("PORT-1-1-MONT", -60.0),
                    OutPowerFx.lit("PORT-1-1-MONR", -60.0),
                ) + extra,
        )

    @Nested
    @DisplayName("判定：ST1-4 全部 != -60.0")
    inner class Judging {
        @Test
        @DisplayName("★ 方向：ST1-4 有光（3.5/4.2/5.0/6.1 dBm）→ 4 条 PASS")
        fun `direction not equals dark`() {
            val results = bySubject(runSourceOutputPower(mixedSnapshot(), CfgOutPower.check6()))
            listOf(
                "PORT-1-11-ST1" to "3.5 dBm",
                "PORT-1-11-ST2" to "4.2 dBm",
                "PORT-1-11-ST3" to "5.0 dBm",
                "PORT-1-11-ST4" to "6.1 dBm",
            ).forEach { (port, text) ->
                val r = results.getValue(port)
                assertEquals(CheckStatus.PASS, r.status, "$port 应有光：${r.detail}")
                assertEquals(text, r.actual)
            }
            assertTrue(
                results.getValue("PORT-1-11-ST1").expected!!.contains("!="),
                "expected 要体现「必须有光」：${results.getValue("PORT-1-11-ST1").expected}",
            )
        }

        @Test
        @DisplayName("★ 光源不出光（== -60.0）→ FAIL")
        fun `dark source port fails`() {
            val snapshot =
                OutPowerFx.snapshot(
                    listOf(OutPowerFx.dark("PORT-1-11-ST1")) + OutPowerFx.sourcePorts().drop(1),
                )
            val r = bySubject(runSourceOutputPower(snapshot, CfgOutPower.check6())).getValue("PORT-1-11-ST1")
            assertEquals(CheckStatus.FAIL, r.status, "哨兵光源口的正常态是「有光」，-60.0 说明它没出光")
            assertEquals("-60.0 dBm", r.actual)
        }

        @Test
        @DisplayName("★★ 方向对照：同一份快照（业务口 -30.0），#4 判 FAIL、#6 判 PASS")
        fun `check4 and check6 disagree by design`() {
            val snapshot = OutPowerFx.snapshot(listOf(OutPowerFx.lit("PORT-1-1-1", -30.0)))

            // 为了让两项判同一个口，这里把 #6 的范围临时也设成 BUSINESS——
            // 生产的 #6 范围是 ST1-4（下一组会钉），此处的唯一目的是对照判据方向。
            val asFour =
                bySubject(
                    runOutputPower(snapshot, CfgOutPower.check4(roleRules = OutPowerFx.BUSINESS_ROLE_TABLE)),
                ).getValue("PORT-1-1-1")
            val asSix =
                bySubject(
                    runSourceOutputPower(
                        snapshot,
                        CfgOutPower.check6(scopeRoles = listOf("BUSINESS"), roleRules = OutPowerFx.BUSINESS_ROLE_TABLE),
                    ),
                ).getValue("PORT-1-1-1")

            assertEquals(CheckStatus.FAIL, asFour.status, "检查项 4：业务口有光 = 异常（要 == -60.0）")
            assertEquals(CheckStatus.PASS, asSix.status, "检查项 6：有光 = 正常（要 != -60.0）")
            assertFalse(
                asFour.status == asSix.status,
                "两项读同一个叶但方向相反；若两者结论相同，说明有人把方向抄反了（那会让两份报告同时全反）",
            )
        }

        @Test
        @DisplayName("阈值来自配置：把 value_dbm 改成 -50.0 → -50.0 的口由 PASS 变 FAIL")
        fun `threshold comes from config`() {
            val snapshot = OutPowerFx.snapshot(listOf(OutPowerFx.lit("PORT-1-11-ST1", -50.0)))
            assertEquals(
                CheckStatus.PASS,
                bySubject(runSourceOutputPower(snapshot, CfgOutPower.check6())).getValue("PORT-1-11-ST1").status,
                "-50.0 != -60.0 → PASS",
            )
            assertEquals(
                CheckStatus.FAIL,
                bySubject(runSourceOutputPower(snapshot, CfgOutPower.check6(valueDbm = -50.0)))
                    .getValue("PORT-1-11-ST1")
                    .status,
                "改配置必须改结论（阈值只能来自配置，§15 红线 4）",
            )
        }
    }

    @Nested
    @DisplayName("范围：只有 ST1-4")
    inner class Scope {
        @Test
        @DisplayName("★ 业务口不在 #6 范围（归检查项 4）→ SKIPPED_ROLE，且不得 FAIL")
        fun `business ports are skipped`() {
            val results = bySubject(runSourceOutputPower(mixedSnapshot(), CfgOutPower.check6()))
            val r = results.getValue("PORT-1-1-1")
            assertEquals(CheckStatus.SKIPPED_ROLE, r.status, "业务口-60.0 不得被 #6 判 FAIL（那是 #4 的正常态）")
            assertTrue(r.detail!!.contains("where.port_role"), r.detail!!)
        }

        @Test
        @DisplayName("MONT/MONR（纯接收）→ SKIPPED_ROLE")
        fun `monitor ports are skipped`() {
            val results = bySubject(runSourceOutputPower(mixedSnapshot(), CfgOutPower.check6()))
            assertEquals(CheckStatus.SKIPPED_ROLE, results.getValue("PORT-1-1-MONT").status)
            assertEquals(CheckStatus.SKIPPED_ROLE, results.getValue("PORT-1-1-MONR").status)
        }

        @Test
        @DisplayName("没有角色规则覆盖的口 → SKIPPED_ROLE（代码不得按前缀猜角色）")
        fun `port without role rule is skipped`() {
            val snapshot = OutPowerFx.snapshot(listOf(OutPowerFx.lit("PORT-9-9-9", 1.0)))
            val r = bySubject(runSourceOutputPower(snapshot, CfgOutPower.check6())).getValue("PORT-9-9-9")
            assertEquals(CheckStatus.SKIPPED_ROLE, r.status)
            assertTrue(r.detail!!.contains("红线 5"), r.detail!!)
        }

        @Test
        @DisplayName("★ ST1-4 不与交叉关联：即使 links 里有它，也照判据判（不跳过）")
        fun `source ports ignore cross links`() {
            val snapshot =
                OutPowerFx.snapshot(
                    OutPowerFx.sourcePorts(),
                    links = listOf(Fx.twoWay("PORT-1-11-ST1", "PORT-1-11-ST2")),
                )
            val results = bySubject(runSourceOutputPower(snapshot, CfgOutPower.check6()))
            assertEquals(
                CheckStatus.PASS,
                results.getValue("PORT-1-11-ST1").status,
                "光源口不做交叉感知（§1.3：ST1-4 不参与交叉）；否则一条交叉会把「不出光」的真故障跳过",
            )
        }
    }

    @Nested
    @DisplayName("缺失：不得算 PASS/FAIL（§13.1-2）")
    inner class Missing {
        @Test
        @DisplayName("output-power 叶未返回（记入 missingPaths）→ DATA_MISSING")
        fun `missing leaf is data missing`() {
            val snapshot =
                OutPowerFx.snapshot(
                    listOf(OutPowerFx.noLeaf("PORT-1-11-ST1")),
                    missing = setOf(OutPowerFx.missingOutput("PORT-1-11-ST1")),
                )
            val r = bySubject(runSourceOutputPower(snapshot, CfgOutPower.check6())).getValue("PORT-1-11-ST1")
            assertEquals(CheckStatus.DATA_MISSING, r.status)
            assertTrue(r.detail!!.contains(PortPowerLeaf.OUTPUT.leafPath), r.detail!!)
        }

        @Test
        @DisplayName("无 optical-port 容器 → DATA_MISSING；missing_data_policy=fail → FAIL")
        fun `missing container and policy`() {
            val snapshot = OutPowerFx.snapshot(listOf(OutPowerFx.noContainer("PORT-1-11-ST1")))
            assertEquals(
                CheckStatus.DATA_MISSING,
                bySubject(runSourceOutputPower(snapshot, CfgOutPower.check6())).getValue("PORT-1-11-ST1").status,
            )
            assertEquals(
                CheckStatus.FAIL,
                bySubject(runSourceOutputPower(snapshot, CfgOutPower.check6(missingDataPolicy = "fail")))
                    .getValue("PORT-1-11-ST1")
                    .status,
            )
        }

        @Test
        @DisplayName("★ -60.0 是真实测量值，不是缺失：missing_data_policy=fail 也按判据判 FAIL（不是缺失处置）")
        fun `minus sixty is a measurement`() {
            val snapshot = OutPowerFx.snapshot(listOf(OutPowerFx.dark("PORT-1-11-ST1")))
            val r =
                bySubject(
                    runSourceOutputPower(snapshot, CfgOutPower.check6(missingDataPolicy = "fail")),
                ).getValue("PORT-1-11-ST1")
            assertEquals(CheckStatus.FAIL, r.status)
            assertTrue(r.expected!!.contains("!= -60.0"), "结论应来自判据本身，而不是缺失策略：${r.expected}")
        }
    }

    @Nested
    @DisplayName("配置校验：按项收紧 kind / cross_aware / where")
    inner class ConfigValidation {
        @Test
        @DisplayName("★ kind 只能 not_equals：写 equals_when_idle（检查项 4 的方向）→ 拒绝")
        fun `opposite direction kind is rejected`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runSourceOutputPower(mixedSnapshot(), CfgOutPower.check6(kind = "equals_when_idle"))
                }
            assertTrue(ex.message!!.contains("equals_when_idle"), ex.message!!)
            assertTrue(ex.message!!.contains("检查项 6"), ex.message!!)
        }

        @Test
        @DisplayName("★ cross_aware: true 对 #6 无效 → 拒绝（否则一条交叉会跳过「不出光」的真故障）")
        fun `cross aware is refused for check 6`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runSourceOutputPower(mixedSnapshot(), CfgOutPower.check6(crossAware = true))
                }
            assertTrue(ex.message!!.contains(CheckConfigKeys.CROSS_AWARE), ex.message!!)
            assertTrue(ex.message!!.contains("真故障"), "要说清为什么不能打开：${ex.message}")
        }

        @Test
        @DisplayName("★ where.board_model → 拒绝，并指出是 §13.2 模型缺口")
        fun `board model is refused with the model gap`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runSourceOutputPower(mixedSnapshot(), CfgOutPower.check6(boardModel = "P1OMC"))
                }
            assertTrue(ex.message!!.contains("board_model"), ex.message!!)
            assertTrue(ex.message!!.contains("§13.2"), ex.message!!)
        }

        @Test
        @DisplayName("缺阈值 → 拒绝（判据只能来自配置）")
        fun `missing threshold is rejected`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runSourceOutputPower(mixedSnapshot(), CfgOutPower.check6(valueDbm = null))
                }
            assertTrue(ex.message!!.contains(CheckConfigKeys.VALUE_DBM), ex.message!!)
        }
    }

    @Nested
    @DisplayName("插件身份")
    inner class Spec {
        @Test
        @DisplayName("检查项 id / 能力名与 §2 编号一致；结果只用 §13.4 的枚举")
        fun `identity and statuses`() {
            val item = SourceOutputPowerCheckItem()
            assertEquals("6", item.id)
            assertEquals("check-item.source-output-power", SourceOutputPowerSpec.CAPABILITY_NAME)

            val seen = runSourceOutputPower(mixedSnapshot(), CfgOutPower.check6()).map { it.status }.toSet()
            assertTrue(CheckStatus.entries.containsAll(seen), "出现了 §13.4 之外的状态：$seen")
            assertTrue(seen.none { it == CheckStatus.DISABLED })
        }
    }
}
