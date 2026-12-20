/*
 * OECM — plugin-checkitem (test)
 * 展示文本契约：**detail / expected / actual 是纯文本**（不含 markdown 记号）
 *
 * ============================================================================
 * 【这一组在守什么】
 *
 * 用户在面板与 CLI 里看到过字面的 `**`（那些记号本该是"强调"，结果成了噪音）。
 * engine 的 `DisplayText` 写清了契约与"要强调怎么办"，本模块是**最大的产出方**
 * （八个检查项的 detail 都在这里写），故守卫分两层：
 *
 *  ① **既有用例即守卫**：`runItem` / `Fx.runCheck` / `runPortUsage` 的收尾都会调
 *     [PlainText.assertPlain] ⇒ 200+ 个用例同时守着这条契约（新写的 detail 一带记号就红）；
 *  ② 本文件补两块①覆盖不到的：
 *     · **配置校验消息**：它们不经过"结果"这条路，但**同样打在运维的终端上**
 *       （配置不合法 ⇒ 用户看到的第一段文字就是它）；
 *     · **检查器自身的有效性**：一个永远为真的检查等于没有检查，
 *       故用"造一批带记号的结果"来证明 [PlainText] 真的会红。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.southbound.model.CheckResult
import com.oecm.southbound.model.CheckStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class DisplayTextContractTest {
    // ========================================================================
    // 一、检查器自身有效（"检查工具也要被验证"）
    // ========================================================================

    @Test
    @DisplayName("★ 检查器有牙：带记号的展示文本必须被点名（含 `**` 与反引号）")
    fun `チェッカー catches markers`() {
        val dirty =
            listOf(
                CheckResult("3", "PORT-1-1-1", CheckStatus.PASS, detail = "本次**没有执行**"),
                CheckResult("11", "PORT-1-1-2", CheckStatus.OBSERVED, actual = "值", detail = "先执行 `check run`"),
            )
        val bad = PlainText.violationsOf(dirty)
        // ⚠️ 一个 `**` 会被匹配成两处（开、闭各一次），故这里按**字段**去重后计数：
        //    要断言的是"这两条结果的展示字段各自被点名"，不是"记号出现了几次"。
        val flagged = bad.map { it.substringBefore(":") }.distinct()
        assertEquals(2, flagged.size, "两条结果的展示字段都要被点名：$bad")
        assertTrue(flagged.any { it.endsWith("PORT-1-1-1") }, "$bad")
        assertTrue(flagged.any { it.endsWith("PORT-1-1-2") }, "$bad")
    }

    @Test
    @DisplayName("★ 检查器不误报**领域记号**：SKIPPED_* / PORT-* / #8 / 列表项 / 下划线都不是记号")
    fun `checker allows domain notation`() {
        // ⚠️ 这份样例表与 engine 的 `DisplayTextTest` **逐条一致**：两份副本的定义
        //    若悄悄分叉，这里会红（本模块不能依赖 engine，故用同一张表来对齐）。
        val allowed =
            listOf(
                "不得读成跳过（不是 SKIPPED_*——本项评估了）",
                "候选集是全部的 PORT-* 口",
                "§2 的 #8/#9 默认如此",
                "  - 列表项（CLI 就是这么缩进的）",
                "判据 kind=equals_when_idle",
                "设备      : PORT1（列对齐用的连续空格）",
                "hostKey.fingerprints=SHA256:abc",
                "文本里一个 * 星号单独出现",
            )
        allowed.forEach {
            assertTrue(PlainText.violations(it).isEmpty(), "不该被判成记号：$it ⇒ ${PlainText.violations(it)}")
        }
        // 另一方面：成对强调、标题、链接要抓
        listOf("看 *这个*", "# 标题", "[文档](http://x)").forEach {
            assertFalse(PlainText.violations(it).isEmpty(), "应被抓：$it")
        }
    }

    // ========================================================================
    // 二、配置校验消息（不走"结果"，但同样打在运维终端上）
    // ========================================================================

    /** 逐项喂一份**故意写坏**的配置，返回它抛出的消息（必须抛：这些配置都是不合法的）。 */
    private fun configErrorMessage(
        what: String,
        block: () -> Unit,
    ): String {
        val e = assertThrows(CheckConfigException::class.java, block, "$what：应拒绝但不合法配置")
        return e.message ?: ""
    }

    @Test
    @DisplayName("★ 八项的配置校验消息都不含记号（配置不合法时，用户看到的第一段文字就是它）")
    fun `config errors are plain text`() {
        val messages =
            buildList {
                // #1 / #2 / #5 / #10：kind 写错 → 消息里带"通常是抄错了行"那段说明
                add(
                    configErrorMessage(
                        "#1 kind 写错",
                    ) { BoardConfigReader.read(mapOf("rule" to mapOf("kind" to "not_equals"))) },
                )
                add(
                    configErrorMessage(
                        "#2 kind 写错",
                    ) { BoardStatusReader.read(mapOf("rule" to mapOf("kind" to "all_false"))) },
                )
                add(
                    configErrorMessage("#5 kind 写错") {
                        LaserBiasReader.read(mapOf("rule" to mapOf("kind" to "not_equals", "value_dbm" to -60.0)))
                    },
                )
                add(
                    configErrorMessage("#10 kind 写错") {
                        PortFaultLedReader.read(
                            mapOf(
                                "rule" to mapOf("kind" to "equals_when_idle", "value_dbm" to -60.0),
                            ),
                        )
                    },
                )
                // #3 / #4 / #6 / #11：profile 限定的 kind（最多说明文字的那几条）
                add(
                    configErrorMessage(
                        "#3 基础判据写错",
                    ) { Fx.runCheck(Fx.snapshot(), Cfg.check3(kind = "equals_when_idle")) },
                )
                add(
                    configErrorMessage("#4 kind 写错") {
                        runOutputPower(
                            OutPowerFx.snapshot(OutPowerFx.businessPorts()),
                            CfgOutPower.check4(kind = "not_equals"),
                        )
                    },
                )
                add(
                    configErrorMessage("#6 kind 写错") {
                        runSourceOutputPower(
                            OutPowerFx.snapshot(OutPowerFx.sourcePorts()),
                            CfgOutPower.check6(kind = "equals_when_idle"),
                        )
                    },
                )
                add(
                    configErrorMessage("#11 旧 kind") {
                        runPortUsage(
                            UsageFx.snapshot(listOf(UsageFx.port("PORT-1-1-1"))),
                            CfgUsage.check11(kind = "present_in_any_link"),
                        )
                    },
                )
                // 缺 role_rules（红线 5 的指名拒绝）与 where 的模型侧缺口（board_model）
                add(configErrorMessage("#3 缺 role_rules") { Fx.runCheck(Fx.snapshot(), Cfg.check3(roleRules = null)) })
                add(
                    configErrorMessage("#11 board_model") {
                        runPortUsage(
                            UsageFx.snapshot(listOf(UsageFx.port("PORT-1-1-1"))),
                            CfgUsage.check11(boardModel = "P1OMC"),
                        )
                    },
                )
            }

        assertTrue(messages.size >= 10, "应当收集到多条消息：${messages.size}")
        messages.forEachIndexed { i, m -> PlainText.assertPlainText(m, "配置校验消息 #${i + 1}") }
    }

    @Test
    @DisplayName("★ 八项全跑的展示字段都不含记号（含 FAIL / DATA_MISSING / SKIPPED 各档）")
    fun `all eight items produce plain text`() {
        val components = BoardFx.healthyComponents()
        val results =
            buildList {
                addAll(runBoardConfig(BoardFx.snapshot(components), CfgBoards.check1()))
                addAll(runBoardStatus(BoardFx.snapshot(components), CfgStatus.check2()))
                addAll(Fx.runCheck(Fx.snapshot(ports = listOf(Fx.lit("PORT-1-1-1", 6.0))), Cfg.check3()))
                addAll(
                    runOutputPower(
                        OutPowerFx.snapshot(OutPowerFx.businessPorts()),
                        CfgOutPower.check4(roleRules = OutPowerFx.BUSINESS_ROLE_TABLE),
                    ),
                )
                addAll(
                    runLaserBias(
                        LaserFx.snapshot(LaserFx.sourcePorts()),
                        CfgLaser.check5(roleRules = LaserFx.ST_ROLE_TABLE),
                    ),
                )
                addAll(
                    runSourceOutputPower(
                        OutPowerFx.snapshot(OutPowerFx.sourcePorts()),
                        CfgOutPower.check6(roleRules = LaserFx.ST_ROLE_TABLE),
                    ),
                )
                addAll(
                    runFaultLed(
                        PortLedFx.snapshot(
                            listOf(PortLedFx.dark("PORT-1-1-1"), PortLedFx.port("PORT-1-1-2", rxFault = "true")),
                        ),
                        CfgLed.check10(roleRules = CfgLed.BUSINESS_ROLE_ONLY),
                    ),
                )
                addAll(runPortUsage(UsageFx.snapshot(listOf(UsageFx.port("PORT-1-1-1"))), CfgUsage.check11()))
            }
        assertTrue(results.size >= 8, "八项都应有结果：${results.size}")
        // 明细要够多：全都是"一条 PASS"就守不住 FAIL/DATA_MISSING 那些更长的文案
        assertTrue(
            results.any { it.status == com.oecm.southbound.model.CheckStatus.FAIL } ||
                results.any { it.status == com.oecm.southbound.model.CheckStatus.DATA_MISSING },
            "这批结果里应当有 FAIL 或 DATA_MISSING（否则守不住长文案）",
        )
        PlainText.assertPlain(results, "八项全跑")
    }
}
