/*
 * OECM — plugin-checkitem (test)
 * 检查项 9（哨兵检测状态）的判据网（§2-9 / §4.7 / §13.1-2）
 *
 * ============================================================================
 * 【这张网要防的四件事（各自对应用例）】
 *
 *  ① **把过渡态判成故障**：§4.7 说建/删交叉后 `sentry-state` 会短暂变 `OXC_EXIST`
 *     （数分钟随巡检回落）。若判 FAIL，任何交叉作业后都会冒出一批假红灯。
 *     ⇒ 含 OXC_EXIST 且被容忍时必须是 PENDING_CONVERGENCE（既不是 PASS 也不是 FAIL）。
 *  ② **把"没读到"判成正常**（或判成故障）：§13.1-2。整块 sentry-config 缺席、
 *     某一方向的条目缺席、取值不在模型词汇表里 —— 三者都落 DATA_MISSING。
 *     ⚠️ 并且**不受 `missing_data_policy` 影响**：那一档能把缺失判成 pass/fail，
 *     对状态类判据等于"没评估就着绿"或"没证据就报故障"。
 *  ③ **容忍集合被写死**：容忍必须来自配置（§14 的 `tolerate_sentry_states`）。
 *     用例既钉"缺省 = [OXC_EXIST]"（§4.7），也钉"显式空集 = 不容忍"、
 *     "显式写 START ⇒ START 被容忍"——后两条只有真读配置才可能成立。
 *  ④ **两项互为代理**：§13.3 明令哨兵状态与交叉活性是两个事实。
 *     用例摆出"有交叉、并且灭灯 property=true"的口，断言本项结论不变。
 *
 * ⚠️ 每个用例都经 `runItem(...)` ⇒ 同时守住两条契约：读到的配置键 ⊆ 声明的、
 *    以及 detail/expected/actual 是**纯文本**（`PlainText`）。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.CrossLink
import com.oecm.southbound.model.LinkState
import com.oecm.southbound.model.SentryState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class SentryStateCheckTest {
    // ========================================================================
    // ① 判据本体：全 NORMAL ⇒ PASS；OXC_EXIST 是过渡态（容忍时既不 FAIL 也不 PASS）
    // ========================================================================

    @Test
    @DisplayName("★ 全 NORMAL（in/out 两条都读到）⇒ PASS，且 expected/actual 说清两个方向")
    fun allNormalPasses() {
        val snapshot =
            SentryFx.snapshot(
                ports = mapOf("PORT-1-1-1" to SentryFx.port("PORT-1-1-1")),
            )
        val results = runSentry(snapshot, CfgSentry.check9())

        val only = results.single()
        assertEquals("9", only.checkId, "结果必须挂 §2 的编号 9")
        assertEquals("PORT-1-1-1", only.subject, "§14.2：本项的 subject 是端口名")
        assertEquals(CheckStatus.PASS, only.status, only.detail)
        assertTrue(only.expected!!.contains(SentryState.NORMAL.name), "expected 要写清判据值：${only.expected}")
        assertTrue(only.actual!!.contains("IN=${SentryState.NORMAL.name}"), "actual 要有 IN 方向：${only.actual}")
        assertTrue(only.actual!!.contains("OUT=${SentryState.NORMAL.name}"), "actual 要有 OUT 方向：${only.actual}")
    }

    @Test
    @DisplayName("★★ 含 OXC_EXIST 且被缺省容忍（不写 tolerate 键）⇒ PENDING_CONVERGENCE（不是 FAIL，也不是 PASS）")
    fun oxcExistIsPendingConvergenceByDefault() {
        val snapshot =
            SentryFx.snapshot(
                ports =
                    mapOf(
                        "PORT-1-1-1" to SentryFx.port("PORT-1-1-1", inState = SentryState.OXC_EXIST),
                        "PORT-1-1-2" to SentryFx.port("PORT-1-1-2", outState = SentryState.OXC_EXIST),
                    ),
            )
        val results = runSentry(snapshot, CfgSentry.check9()).associateBy { it.subject }

        results.forEach { (port, r) ->
            assertEquals(
                CheckStatus.PENDING_CONVERGENCE,
                r.status,
                "$port 处于 §4.7 的过渡态，不得判 FAIL（会误报）也不得判 PASS（此刻确实不在 NORMAL）：\n${r.detail}",
            )
            assertTrue(r.actual!!.contains(SentryState.OXC_EXIST.name), "actual 要照抄后端取值：${r.actual}")
            assertTrue(
                r.detail!!.contains(SentryState.OXC_EXIST.name) && r.detail!!.contains("容忍"),
                "detail 要说明这是被容忍的过渡态（不是通过、也不是故障）：${r.detail}",
            )
        }
    }

    @Test
    @DisplayName("★★ TESTING（测试进行中）⇒ PENDING_CONVERGENCE，**且不吃容忍配置**：配了空容忍集也不许判 FAIL")
    fun testingIsPendingConvergenceRegardlessOfTolerance() {
        val snapshot =
            SentryFx.snapshot(
                ports =
                    mapOf(
                        "PORT-1-1-1" to SentryFx.port("PORT-1-1-1", inState = SentryState.TESTING),
                        "PORT-1-1-2" to SentryFx.port("PORT-1-1-2", outState = SentryState.TESTING),
                    ),
            )

        // ⚠️ 两种情况都要成立：
        //    · 缺省容忍集（只有 OXC_EXIST）——TESTING 不是靠容忍集合才被放过的；
        //    · 显式空容忍集——即便运维"什么都容忍不了"，也不能把"正在测"判成"未通过"。
        //    后者正是本用例的重点：它抓的是"把 TESTING 塞进 FAIL 分支"这类回归。
        listOf<List<String>?>(null, emptyList()).forEach { tolerate ->
            val results = runSentry(snapshot, CfgSentry.check9(tolerate = tolerate)).associateBy { it.subject }
            results.forEach { (port, r) ->
                assertEquals(
                    CheckStatus.PENDING_CONVERGENCE,
                    r.status,
                    "$port 处于 TESTING（产品方确认的瞬时态）⇒ 不许判 FAIL、也不许判 PASS：" +
                        "tolerate=${tolerate ?: "缺省"}，detail=${r.detail}",
                )
                assertTrue(
                    r.actual!!.contains(SentryState.TESTING.name),
                    "actual 要照抄后端取值（TESTING）：${r.actual}",
                )
                assertTrue(
                    r.detail!!.contains("进行中"),
                    "detail 要说清这是'测试进行中'而不是'未通过'：${r.detail}",
                )
            }
        }
    }

    @Test
    @DisplayName("★★ 真机失败态 FAILED / FAULT ⇒ FAIL（结论性失败，不许被当成'读不到'或'过渡态'）")
    fun failureStatesFail() {
        listOf(SentryState.FAILED, SentryState.FAULT).forEach { state ->
            val snapshot =
                SentryFx.snapshot(
                    ports = mapOf("PORT-1-1-1" to SentryFx.port("PORT-1-1-1", outState = state)),
                )
            val only = runSentry(snapshot, CfgSentry.check9()).single()
            assertEquals(
                CheckStatus.FAIL,
                only.status,
                "$state 是设备给出的失败结论，必须判 FAIL（它既不是过渡态也不是缺数据）：${only.detail}",
            )
            assertTrue(only.actual!!.contains(state.name), only.actual)
        }
    }

    @Test
    @DisplayName("★★ 显式 tolerate_sentry_states: [] ⇒ 不容忍任何过渡态，OXC_EXIST 判 FAIL（配置说了算）")
    fun explicitEmptyTolerateMakesOxcExistFail() {
        val snapshot =
            SentryFx.snapshot(
                ports = mapOf("PORT-1-1-1" to SentryFx.port("PORT-1-1-1", inState = SentryState.OXC_EXIST)),
            )
        val only = runSentry(snapshot, CfgSentry.check9(tolerate = emptyList())).single()

        assertEquals(
            CheckStatus.FAIL,
            only.status,
            "运维显式写了空容忍集 ⇒ 交叉作业后应当立刻看到未通过（这不是缺省行为）：${only.detail}",
        )
        assertTrue(only.detail!!.contains("不容忍"), "detail 要说清本轮不容忍任何过渡态：${only.detail}")
    }

    @Test
    @DisplayName("★ 容忍集合来自配置：显式写 START ⇒ START 落 PENDING_CONVERGENCE（不是硬编码只有 OXC_EXIST）")
    fun tolerateSetIsConfigurable() {
        val snapshot =
            SentryFx.snapshot(
                ports = mapOf("PORT-1-1-1" to SentryFx.port("PORT-1-1-1", outState = SentryState.START)),
            )

        // ① 只容忍 OXC_EXIST（缺省）⇒ START 是「不该出现的状态」⇒ FAIL
        val byDefault = runSentry(snapshot, CfgSentry.check9()).single()
        assertEquals(CheckStatus.FAIL, byDefault.status, byDefault.detail)

        // ② 显式容忍 START ⇒ 过渡态 ⇒ PENDING_CONVERGENCE
        val tolerated = runSentry(snapshot, CfgSentry.check9(tolerate = listOf("START"))).single()
        assertEquals(
            CheckStatus.PENDING_CONVERGENCE,
            tolerated.status,
            "容忍集合必须来自配置：写了 START 就该容忍它：${tolerated.detail}",
        )
    }

    @Test
    @DisplayName("★ 判据是「全部 == NORMAL」：一条 NORMAL + 一条不被容忍的取值 ⇒ FAIL（不是只看任一条）")
    fun bothDirectionsMustBeNormal() {
        val snapshot =
            SentryFx.snapshot(
                ports =
                    mapOf(
                        "PORT-1-1-1" to
                            SentryFx.port(
                                "PORT-1-1-1",
                                inState = SentryState.NORMAL,
                                outState = SentryState.START,
                            ),
                    ),
            )
        val only = runSentry(snapshot, CfgSentry.check9()).single()

        assertEquals(CheckStatus.FAIL, only.status, "只有一条是 NORMAL 不够（§2：全部 == NORMAL）：${only.detail}")
        assertTrue(only.actual!!.contains("OUT=${SentryState.START.name}"), "actual 要摆出是哪条不对：${only.actual}")
    }

    // ========================================================================
    // ② 没读到 / 读不懂 ⇒ DATA_MISSING（不判 PASS/FAIL，且不受 missing_data_policy 影响）
    // ========================================================================

    @Test
    @DisplayName("★★ 未登记取值（模型的 UNKNOWN）⇒ DATA_MISSING，且 missing_data_policy=pass/fail 都改不了")
    fun unknownStateIsDataMissingRegardlessOfPolicy() {
        val snapshot =
            SentryFx.snapshot(
                ports = mapOf("PORT-1-1-1" to SentryFx.port("PORT-1-1-1", inState = SentryState.UNKNOWN)),
            )
        // `pass` 已按产品裁决移除（缺失不得视为通过）⇒ 这里只验可用的两档
        listOf(null, "fail").forEach { policy ->
            val only = runSentry(snapshot, CfgSentry.check9(missingDataPolicy = policy)).single()
            assertEquals(
                CheckStatus.DATA_MISSING,
                only.status,
                "取值不在模型词汇表内时不得判通过/未通过（missing_data_policy=$policy 也不例外）：${only.detail}",
            )
            assertTrue(
                only.detail!!.contains(SentryState.UNKNOWN.name) && only.detail!!.contains("不判"),
                "detail 要说明「不猜好坏」：${only.detail}",
            )
        }
    }

    @Test
    @DisplayName("★★ 某一方向的条目没有可用状态 ⇒ DATA_MISSING（并说清是哪个方向；整块缺席另算）")
    fun absentDirectionIsDataMissing() {
        // OUT 读到 NORMAL，IN 那条不在快照里（且解析层记了 SENTRY_STATE 缺失）
        val snapshot =
            SentryFx.snapshot(
                ports = mapOf("PORT-1-1-1" to SentryFx.port("PORT-1-1-1", inState = null)),
                missing = setOf(SentryFx.missingStateLeaf("PORT-1-1-1")),
            )
        val only = runSentry(snapshot, CfgSentry.check9()).single()

        assertEquals(
            CheckStatus.DATA_MISSING,
            only.status,
            "只读到一条不得下结论（§1.3：每口恒有 in/out 两条）：${only.detail}",
        )
        assertTrue(only.detail!!.contains("IN"), "detail 要点名是哪个方向没有值：${only.detail}")
        assertTrue(only.actual!!.contains("OUT=${SentryState.NORMAL.name}"), "actual 仍要如实给出读到的那条：${only.actual}")
    }

    @Test
    @DisplayName("★ 整块 sentry-config 缺席 ⇒ DATA_MISSING（不是 NORMAL；也不受 missing_data_policy 影响）")
    fun wholeSentryConfigMissingIsDataMissing() {
        val snapshot =
            SentryFx.snapshot(
                ports = mapOf("PORT-1-1-1" to SentryFx.port("PORT-1-1-1", inState = null, outState = null)),
                missing = setOf(SentryFx.missingWholeConfig("PORT-1-1-1")),
            )
        // 原用 "pass" 证"整块缺席不得变绿"；`pass` 已被移除，改用 "fail"
        // （该路径下 fail 与 report 都必须是 DATA_MISSING，而不是 PASS）
        val only = runSentry(snapshot, CfgSentry.check9(missingDataPolicy = "fail")).single()

        assertEquals(
            CheckStatus.DATA_MISSING,
            only.status,
            "整块配置缺席时判 pass 就是把「没读到」显示成绿（§13.1-2）：${only.detail}",
        )
        assertTrue(only.detail!!.contains(SentryStateKeys.LEAF_SENTRY_CONFIG), "detail 要点到缺的是哪一块：${only.detail}")
    }

    @Test
    @DisplayName("★ 两个方向都缺 ⇒ 仍是一条 DATA_MISSING（逐方向列出，不丢信息）")
    fun bothDirectionsAbsent() {
        val snapshot =
            SentryFx.snapshot(
                // optical-port 容器在，但 sentry-config 一条都没有（解析层记整块缺失）
                ports = mapOf("PORT-1-1-1" to SentryFx.port("PORT-1-1-1", inState = null, outState = null)),
                missing = setOf(SentryFx.missingWholeConfig("PORT-1-1-1")),
            )
        val only = runSentry(snapshot, CfgSentry.check9()).single()

        assertEquals(CheckStatus.DATA_MISSING, only.status)
        assertTrue(only.detail!!.contains("IN") && only.detail!!.contains("OUT"), only.detail!!)
    }

    // ========================================================================
    // ③ 范围：角色由配置给（§15 红线 5），范围外/判不了都落 SKIPPED_ROLE
    // ========================================================================

    @Test
    @DisplayName("★ 范围：非本项角色 / 判不了角色的口 / not_applicable_ports ⇒ SKIPPED_ROLE（不是 DATA_MISSING）")
    fun outOfScopePortsAreSkippedRole() {
        val snapshot =
            SentryFx.snapshot(
                ports =
                    mapOf(
                        "PORT-1-1-1" to SentryFx.port("PORT-1-1-1"),
                        "PORT-1-1-SR1" to SentryFx.port("PORT-1-1-SR1"), // 角色 SR1，不在 where.port_role
                        "PORT-1-71-NM" to SentryFx.port("PORT-1-71-NM"), // 命中不了任何 role_rules
                        "PORT-1-1-9" to SentryFx.port("PORT-1-1-9"), // 业务口，但显式声明不适用
                    ),
            )
        val results =
            runSentry(
                snapshot,
                CfgSentry.check9(notApplicable = listOf("PORT-1-1-9")),
            ).associateBy { it.subject }

        assertEquals(setOf("PORT-1-1-1", "PORT-1-1-9", "PORT-1-1-SR1", "PORT-1-71-NM"), results.keys, "每个口都要有交代")
        assertEquals(CheckStatus.PASS, results.getValue("PORT-1-1-1").status)
        assertEquals(CheckStatus.SKIPPED_ROLE, results.getValue("PORT-1-1-SR1").status)
        assertEquals(CheckStatus.SKIPPED_ROLE, results.getValue("PORT-1-71-NM").status, "判不了角色不得猜")
        assertEquals(CheckStatus.SKIPPED_ROLE, results.getValue("PORT-1-1-9").status, "配置声明不适用")
        // 范围外不得落 DATA_MISSING：那是"本项该查却没读到"，与事实相反（§15 红线 3）
        results.filterKeys { it != "PORT-1-1-1" }.values.forEach {
            assertFalse(it.status == CheckStatus.DATA_MISSING, "范围外的口不应是 DATA_MISSING：${it.subject} ${it.detail}")
        }
    }

    @Test
    @DisplayName("★ 快照里没有该组件（角色规则精确点名了它）⇒ DATA_MISSING（§13.1：节点不存在 = 未知）")
    fun componentAbsentIsDataMissing() {
        // role_rules 精确点名 PORT-1-1-SR1，但它不在 components 里 ⇒ 它仍要出现在结果里，
        // 且必须落 DATA_MISSING（"本项该查却没读到"），不是 PASS/FAIL、也不是静默消失。
        val snapshot =
            SentryFx.snapshot(
                ports = mapOf("PORT-1-1-2" to SentryFx.port("PORT-1-1-2")),
                components = listOf(SentryFx.component("PORT-1-1-2")),
            )
        val config =
            CfgSentry.check9(
                roleRules =
                    listOf(
                        mapOf("role" to "BUSINESS", "name_regex" to "^PORT-1-1-(B?[0-9]{1,3})$"),
                        mapOf("role" to "SR1", "ports" to listOf("PORT-1-1-SR1")),
                    ),
                scopeRoles = listOf("BUSINESS", "SR1"),
            )
        val results = runSentry(snapshot, config).associateBy { it.subject }

        assertEquals(
            CheckStatus.DATA_MISSING,
            results.getValue("PORT-1-1-SR1").status,
            "被点名的口不在快照里 ⇒ 缺失（不得判 PASS，也不得判 FAIL）：${results.getValue("PORT-1-1-SR1").detail}",
        )
        assertEquals(CheckStatus.PASS, results.getValue("PORT-1-1-2").status)
    }

    // ========================================================================
    // ④ 与交叉/灭灯互不代理（§13.3）
    // ========================================================================

    @Test
    @DisplayName("★★ 本项不读交叉、不读灭灯：有交叉且 rx-port-fault=true 时，结论仍只看 sentry-state")
    fun doesNotProxyCrossOrLed() {
        val cross =
            CrossLink(
                srcPort = "PORT-1-1-1",
                dstPort = "PORT-1-1-2",
                srcDstState = LinkState.LINK_UP,
                dstSrcState = LinkState.LINK_DOWN,
            )
        val snapshot =
            SentryFx.snapshot(
                ports =
                    mapOf(
                        "PORT-1-1-1" to SentryFx.port("PORT-1-1-1"),
                        "PORT-1-1-2" to SentryFx.port("PORT-1-1-2"),
                    ),
                components =
                    listOf(
                        // 灭灯 property 为 true，但哨兵状态是 NORMAL
                        SentryFx.component("PORT-1-1-1", properties = mapOf("rx-port-fault" to "true")),
                        SentryFx.component("PORT-1-1-2", properties = mapOf("tx-port-fault" to "true")),
                    ),
                links = listOf(cross),
            )
        val results = runSentry(snapshot, CfgSentry.check9())

        assertEquals(
            listOf(CheckStatus.PASS, CheckStatus.PASS),
            results.map { it.status },
            "灭灯与交叉都不得改变本项结论（§2 / §13.3：两套独立检测）：${results.map { "${it.subject}=${it.status}" }}",
        )
    }

    // ========================================================================
    // ⑤ 配置校验（§14.4：启动即校验，失败即拒绝运行）
    // ========================================================================

    @Test
    @DisplayName("★★ 配置拒绝：kind 非 equals / value 非 NORMAL / value 拼错 / 容忍拼错 / 容忍含 UNKNOWN / 容忍重复")
    fun configValidation() {
        val snapshot = SentryFx.snapshot(ports = mapOf("PORT-1-1-1" to SentryFx.port("PORT-1-1-1")))

        // kind 不对（抄了别的检查项）
        assertThrows(CheckConfigException::class.java) {
            runSentry(snapshot, CfgSentry.check9(kind = "all_false"))
        }
        // value 缺失
        assertThrows(CheckConfigException::class.java) {
            runSentry(snapshot, CfgSentry.check9(value = null))
        }
        // value 不是模型收录的取值（拼错）
        assertThrows(CheckConfigException::class.java) {
            runSentry(snapshot, CfgSentry.check9(value = "NORMALL"))
        }
        // value 是合法状态但不是 §2-9 的判据值（改期望值会让报告全反）
        assertThrows(CheckConfigException::class.java) {
            runSentry(snapshot, CfgSentry.check9(value = "OXC_EXIST"))
        }
        // 容忍集合拼错（静默失效的典型：配置写了容忍、实际永不命中）
        assertThrows(CheckConfigException::class.java) {
            runSentry(snapshot, CfgSentry.check9(tolerate = listOf("OXC_EXISIT")))
        }
        // 容忍 UNKNOWN（容忍一个"模型不认识的值"＝替设备猜）
        assertThrows(CheckConfigException::class.java) {
            runSentry(snapshot, CfgSentry.check9(tolerate = listOf("UNKNOWN")))
        }
        // 容忍 FAILED / FAULT（把"哨兵检测未通过"判成收敛——报告看着绿而设备明明测失败了）
        listOf("FAILED", "FAULT").forEach { bad ->
            assertThrows(CheckConfigException::class.java) {
                runSentry(snapshot, CfgSentry.check9(tolerate = listOf(bad)))
            }
        }
        // 容忍重复项
        assertThrows(CheckConfigException::class.java) {
            runSentry(snapshot, CfgSentry.check9(tolerate = listOf("OXC_EXIST", "oxc_exist")))
        }
        // 缺 role_rules（§15 红线 5：角色必须由配置给出）
        assertThrows(CheckConfigException::class.java) {
            runSentry(snapshot, CfgSentry.check9(roleRules = null))
        }
    }

    @Test
    @DisplayName("★ 容忍集合大小写/首尾空白不敏感（配置容易手写错，但语义不应因此变）")
    fun tolerateIsCaseInsensitive() {
        val snapshot =
            SentryFx.snapshot(
                ports = mapOf("PORT-1-1-1" to SentryFx.port("PORT-1-1-1", inState = SentryState.OXC_EXIST)),
            )
        val only = runSentry(snapshot, CfgSentry.check9(tolerate = listOf(" oxc_exist "))).single()
        assertEquals(CheckStatus.PENDING_CONVERGENCE, only.status, only.detail)
    }

    // ========================================================================
    // ⑥ 结果契约
    // ========================================================================

    @Test
    @DisplayName("★ 结果状态只用 §13.4 的枚举、不产 DISABLED；细节是纯文本（runItem 已顺带断言）")
    fun resultContract() {
        val snapshot =
            SentryFx.snapshot(
                ports =
                    mapOf(
                        "PORT-1-1-1" to SentryFx.port("PORT-1-1-1"),
                        "PORT-1-1-2" to SentryFx.port("PORT-1-1-2", inState = SentryState.OXC_EXIST),
                        "PORT-1-1-3" to SentryFx.port("PORT-1-1-3", inState = SentryState.UNKNOWN),
                        "PORT-1-1-4" to SentryFx.port("PORT-1-1-4", outState = SentryState.START),
                        "PORT-1-1-5" to SentryFx.port("PORT-1-1-5", outState = SentryState.TESTING),
                    ),
            )
        val results = runSentry(snapshot, CfgSentry.check9())

        assertEquals(5, results.size, "5 个业务口各一条结论：${results.map { it.subject }}")
        results.forEach { r ->
            assertEquals("9", r.checkId)
            assertTrue(CheckStatus.entries.contains(r.status), "出现 §13.4 之外的状态：${r.status}")
            assertFalse(r.status == CheckStatus.DISABLED, "DISABLED 是配置层对 enabled=false 的表达，不由插件产出")
        }
        assertEquals(
            listOf(
                CheckStatus.PASS, // PORT-1-1-1
                CheckStatus.PENDING_CONVERGENCE, // PORT-1-1-2（OXC_EXIST 被缺省容忍）
                CheckStatus.DATA_MISSING, // PORT-1-1-3（UNKNOWN）
                CheckStatus.FAIL, // PORT-1-1-4（START 不被容忍）
                CheckStatus.PENDING_CONVERGENCE, // PORT-1-1-5（TESTING：测试进行中的瞬时态）
            ),
            results.sortedBy { it.subject }.map { it.status },
        )
    }
}
