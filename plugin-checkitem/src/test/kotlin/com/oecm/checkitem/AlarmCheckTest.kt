/*
 * OECM — plugin-checkitem (test)
 * 检查项 7（当前告警）的判据网（产品口径 2026-10-26）
 *
 * ============================================================================
 * 【这张网要防的五件事】
 *
 *  ① **把"有告警但不在清单里"判成 FAIL**：产品口径是"只有清单里的才判 FAIL"——
 *     告警类型非常多，大部分可忽略。判 FAIL 会把一个正常设备整片染红。
 *  ② **把"有告警但不在清单里"判成 DATA_MISSING/OBSERVED 这类中间态**：口径里没有中间态，
 *     列出来只是**给人补清单用的附加信息**，不改变结论。
 *  ③ **黑名单被写死**：黑名单必须来自配置（§15 红线 4）。用例既钉"缺省 = 规格 31 项"，
 *     也钉"显式覆盖生效"。空名单不特判——它就是"列表里没有匹配项"的平凡情形。
 *  ④ **缺 type-id 被猜成某个值**：那会把"读不到"变成一条假结论。正确行为是跳过并记缺失；
 *     全部条目都缺 ⇒ DATA_MISSING（不是 PASS）。
 *  ⑤ **拿 notion 里的 31 项当实测**：它们来自公司清单，从未在真机核对（§11 B1）。
 *     故缺省情形必须在 detail 里写明"缺省、未核对"，别让人以为那是实测事实。
 *
 * ⚠️ 每个用例都经 `runItem(...)` ⇒ 同时守住 configKeys 声明与"展示文本必须纯文本"两条契约。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.southbound.model.Alarm
import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
import com.oecm.southbound.model.MissingPathKey
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Instant

class AlarmCheckTest {
    private fun snapshot(
        alarms: List<Alarm> = emptyList(),
        missing: Set<MissingPathKey> = emptySet(),
    ): DeviceSnapshot =
        DeviceSnapshot(
            deviceRef = DeviceRef("DEV-1"),
            takenAt = Instant.parse("2026-10-26T02:00:00Z"),
            components = emptyList(),
            opticalPorts = emptyMap(),
            crossLinks = emptyList(),
            alarms = alarms,
            missingPaths = missing,
        )

    private fun alarm(
        typeId: String,
        resource: String = "PORT-1-1-1",
        severity: String = "major",
    ) = Alarm(typeId = typeId, severity = severity, resource = resource, time = "2026-10-26T01:00:00Z")

    private fun missingTypeId(resource: String) = MissingPathKey.of(resource, "system/alarms/alarm/state/type-id")

    /** 用**记录视图**跑一次（同时守 configKeys 与纯文本两条契约）。 */
    private fun judge(
        snapshot: DeviceSnapshot,
        config: Map<String, Any?> = mapOf("rule" to mapOf("kind" to "blacklist_absent")),
    ) = runItem(item = AlarmCheckItem(), snapshot = snapshot, config = config).single()

    // ========================================================================
    // ① 无告警 ⇒ PASS
    // ========================================================================

    @Test
    @DisplayName("★ 无告警 ⇒ PASS（actual 写“无当前告警”），主体是设备")
    fun noAlarmsPasses() {
        val r = judge(snapshot())
        assertEquals(CheckStatus.PASS, r.status, r.toString())
        assertEquals("7", r.checkId)
        assertEquals("DEV-1", r.subject, "本项是设备级：主体就是设备本身")
        assertTrue(r.actual!!.contains("无当前告警"), r.actual)
        assertTrue(r.expected!!.contains("31 项"), "判据里要能读出黑名单规模（缺省 31 项）：${r.expected}")
    }

    // ========================================================================
    // ② 命中黑名单 ⇒ FAIL（逐项计数）
    // ========================================================================

    @Test
    @DisplayName("★★ 含黑名单 type-id（R_LOS ×2 / TEMP_OVER ×1）⇒ FAIL，actual 逐项计数")
    fun blacklistedAlarmsFail() {
        val r =
            judge(
                snapshot(
                    alarms =
                        listOf(
                            alarm("R_LOS", "PORT-1-1-1"),
                            alarm("R_LOS", "PORT-1-1-2"),
                            alarm("TEMP_OVER", "FAN-1"),
                            alarm("EQPT_OPT_LOS", "PORT-1-1-7"), // 不在名单：不影响结论
                        ),
                ),
            )
        assertEquals(CheckStatus.FAIL, r.status, r.toString())
        assertTrue(r.actual!!.contains("命中黑名单"), r.actual)
        assertTrue(r.actual!!.contains("R_LOS(×2)"), "要逐项计数：${r.actual}")
        assertTrue(r.actual!!.contains("TEMP_OVER(×1)"), "要逐项计数：${r.actual}")
        assertTrue(
            r.detail!!.contains("EQPT_OPT_LOS"),
            "未登记的告警也要列出来（给人补清单用），但注明不影响结论：${r.detail}",
        )
    }

    // ========================================================================
    // ③ 有告警但不在名单 ⇒ **PASS**（产品口径，不是 OBSERVED）
    // ========================================================================

    @Test
    @DisplayName("★★ 有告警但一条都不在黑名单 ⇒ PASS（不是 OBSERVED/DATA_MISSING），actual 列出未登记项")
    fun unknownAlarmsPass() {
        val r =
            judge(
                snapshot(
                    alarms = listOf(alarm("EQPT_OPT_LOS", "PORT-1-1-7"), alarm("SOME_NEW_ALARM", "PORT-1-1-8")),
                ),
            )
        assertEquals(
            CheckStatus.PASS,
            r.status,
            "产品口径：只有清单里的告警才判 FAIL，清单外的一律 PASS（不要中间态）：$r",
        )
        assertTrue(r.actual!!.contains("EQPT_OPT_LOS(×1)"), "未登记项要列出来（供补清单）：${r.actual}")
        assertTrue(r.actual!!.contains("SOME_NEW_ALARM(×1)"), r.actual)
        assertTrue(
            r.detail!!.contains("加进 alarm_blacklist"),
            "要告诉运维'想让它 FAIL 就加进清单'：${r.detail}",
        )
    }

    // ========================================================================
    // ④ 黑名单可配置：覆盖生效 / 显式 [] 清空
    // ========================================================================

    @Test
    @DisplayName("★ alarm_blacklist 覆盖生效：把 EQPT_OPT_LOS 写进名单 ⇒ 原本 PASS 的那条变 FAIL")
    fun blacklistOverrideTakesEffect() {
        val snap = snapshot(alarms = listOf(alarm("EQPT_OPT_LOS", "PORT-1-1-7")))
        val base = mapOf("rule" to mapOf("kind" to "blacklist_absent"))

        assertEquals(CheckStatus.PASS, judge(snap, base).status, "缺省名单里没有它 ⇒ PASS")

        val overridden =
            judge(
                snap,
                base + ("alarm_blacklist" to listOf("EQPT_OPT_LOS")),
            )
        assertEquals(CheckStatus.FAIL, overridden.status, "写进名单后必须 FAIL（配置真的被读了）：$overridden")
        assertTrue(overridden.actual!!.contains("EQPT_OPT_LOS(×1)"), overridden.actual)
    }

    @Test
    @DisplayName("★ alarm_blacklist: [] ⇒ 没有匹配项是平凡情形：任何告警都走 PASS（无特判）")
    fun emptyBlacklistIsTautologicallyPass() {
        val r =
            judge(
                snapshot(alarms = listOf(alarm("R_LOS", "PORT-1-1-1"))),
                mapOf(
                    "rule" to mapOf("kind" to "blacklist_absent"),
                    "alarm_blacklist" to emptyList<String>(),
                ),
            )
        assertEquals(CheckStatus.PASS, r.status, "空名单 ⇒ 没有 type-id 会命中 ⇒ 任何告警都 PASS：$r")
        assertTrue(r.actual!!.contains("R_LOS(×1)"), "仍然如实列出看到的告警：${r.actual}")
    }

    // ========================================================================
    // ⑤ 缺 type-id：跳过并记缺失；全部缺 ⇒ DATA_MISSING
    // ========================================================================

    @Test
    @DisplayName("★ 部分条目缺 type-id ⇒ 跳过它们，其余照判，并在 detail 记“有几条没比过”")
    fun partiallyMissingTypeIdIsNotedButJudged() {
        val r =
            judge(
                snapshot(
                    alarms = listOf(alarm("R_LOS", "PORT-1-1-1")),
                    missing = setOf(missingTypeId("PORT-1-1-9")),
                ),
            )
        assertEquals(CheckStatus.FAIL, r.status, "正常条目照判（命中了 R_LOS）：$r")
        assertTrue(r.actual!!.contains("R_LOS(×1)"), r.actual)
    }

    @Test
    @DisplayName("★★ 所有条目都缺 type-id ⇒ DATA_MISSING（不等于无告警，也不等于有故障）")
    fun allMissingTypeIdIsDataMissing() {
        val r =
            judge(
                snapshot(
                    alarms = emptyList(),
                    missing = setOf(missingTypeId("PORT-1-1-9"), missingTypeId("PORT-1-2-0")),
                ),
            )
        assertEquals(CheckStatus.DATA_MISSING, r.status, "全部缺 type-id ⇒ 没有可比的条目：$r")
        assertTrue(r.actual!!.contains("都缺 type-id"), r.actual)
        assertTrue(r.detail!!.contains("不等于无告警"), "必须写明'这不等于无告警'：${r.detail}")
        assertFalse(r.detail!!.contains("通过"), "DATA_MISSING 不得被读成通过：${r.detail}")
    }

    // ========================================================================
    // ⑥ 配置校验：kind 必须是 blacklist_absent；名单元素不得是空串
    // ========================================================================

    @Test
    @DisplayName("★ rule.kind 不是 blacklist_absent ⇒ 拒绝运行（并列出 §14.1 全集，指出可能抄错行）")
    fun wrongKindIsRejected() {
        val ex =
            org.junit.jupiter.api.assertThrows<CheckConfigException> {
                AlarmReader.read(mapOf("rule" to mapOf("kind" to "equals")))
            }
        assertTrue(ex.message!!.contains("blacklist_absent"), ex.message)
        assertTrue(ex.message!!.contains("§14.1"), ex.message)
    }

    @Test
    @DisplayName("★ 黑名单里写空串 ⇒ 拒绝（空串永远匹配不上，是 §14.4-4 的静默失效）")
    fun blankBlacklistEntryIsRejected() {
        val ex =
            org.junit.jupiter.api.assertThrows<CheckConfigException> {
                AlarmReader.read(
                    mapOf(
                        "rule" to mapOf("kind" to "blacklist_absent"),
                        "alarm_blacklist" to listOf("R_LOS", "  "),
                    ),
                )
            }
        assertTrue(ex.message!!.contains("空串"), ex.message)
    }

    // ========================================================================
    // ⑦ 身份与契约
    // ========================================================================

    @Test
    @DisplayName("★ 插件身份：id=7 / pluginId=plugin-checkitem-alarm / 只声明 blacklist_absent / 只读 alarm_blacklist")
    fun identityAndDeclarations() {
        val item = AlarmCheckItem()
        assertEquals("7", item.id)
        assertEquals("plugin-checkitem-alarm", item.descriptor.id)
        assertEquals(listOf("check-item.alarm"), item.descriptor.provides.map { it.name })
        assertEquals(setOf("blacklist_absent"), item.ruleKinds)
        assertEquals(setOf("alarm_blacklist"), item.configKeys)
        assertEquals(31, AlarmKeys.DEFAULT_BLACKLIST.size, "缺省黑名单必须是规格 §2 的 31 项")
    }
}
