/*
 * OECM — plugin-checkitem (test)
 * 检查项 8（哨兵下发结果）的判据网（产品判据表，2026-10-26）
 *
 * ============================================================================
 * 【这张网要防的是什么】
 *
 *  ① **把"没下发"或"没权限"说成成功**：那是"没评估却着绿"（全项目红线）。
 *     故 `skipped` 的四种原因各自落到一个**非绿**的状态，且互不混淆。
 *  ② **把"下发失败"埋起来**：设备拒绝 / 会话变了必须是 FAIL（有结论的失败），
 *     不能因为"哨兵不是巡检主体"就降级成跳过。
 *  ③ **没有记录时不猜**：`sentry == null`（旧报告 / 单独跑某项）⇒ DATA_MISSING，
 *     既不判通过也不判失败。
 *  ④ **本项自己又发一次命令**：那会把一次巡检变成两次写。本项只读
 *     `CheckContext.sentry`——类型上它就没有发 RPC 的能力（§15 红线 1）。
 *
 * ⚠️ 每个用例都经 `runItem(...)` ⇒ 同时守住 configKeys 声明与"展示文本必须纯文本"两条契约。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.plugin.SentryObservation
import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Instant

class SentryStartCheckTest {
    /** 只有一台设备的空快照：本项**不读快照**（判据只看本轮下发结果）。 */
    private fun deviceSnapshot(): DeviceSnapshot =
        DeviceSnapshot(
            deviceRef = DeviceRef("DEV-1"),
            takenAt = Instant.parse("2026-10-26T09:00:00Z"),
            components = emptyList(),
            opticalPorts = emptyMap(),
            crossLinks = emptyList(),
            alarms = emptyList(),
        )

    /** 用**记录视图**跑一次（同时守 configKeys 与纯文本两条契约）。 */
    private fun judge(observed: SentryObservation?): com.oecm.southbound.model.CheckResult =
        runItem(
            item = SentryStartCheckItem(),
            snapshot = deviceSnapshot(),
            config = emptyMap(),
            sentry = observed,
        ).single()

    // ========================================================================
    // ① ran ⇒ PASS（唯一绿的一格）
    // ========================================================================

    @Test
    @DisplayName("★ ran ⇒ PASS：actual 写清「下发成功：N 个口 · 终态 X · 轮询 p 次 · t ms」")
    fun ranPasses() {
        val r =
            judge(
                SentryObservation(
                    state = SentryObservation.STATE_RAN,
                    ports = 272,
                    statesByPort = mapOf("PORT-1-1-1" to "NORMAL", "PORT-1-1-2" to "NORMAL"),
                    polls = 4,
                    elapsedMs = 1644,
                ),
            )
        assertEquals(CheckStatus.PASS, r.status, r.toString())
        assertEquals("8", r.checkId)
        assertTrue(r.actual!!.contains("下发成功"), r.actual)
        assertTrue(r.actual!!.contains("272 个口"), "口数必须说清：${r.actual}")
        assertTrue(r.actual!!.contains("NORMAL"), "终态必须说清：${r.actual}")
        assertTrue(r.actual!!.contains("轮询 4 次"), "轮询次数必须说清：${r.actual}")
        assertTrue(r.actual!!.contains("1644 ms"), "耗时必须说清：${r.actual}")
        // 来源：本轮真的下发过 ⇒ post_trigger（与 #9 的闭集一致，不新造词）
        assertEquals("post_trigger", r.source)
        // 本项判"下发"，不判设备检测好坏 —— detail 必须把这条边界写在脸上
        assertTrue(r.detail!!.contains("检查项 9"), "要说清'设备检测好坏是 #9 的事'：${r.detail}")
    }

    @Test
    @DisplayName("★ ran 但轮询超时（终态未落定）⇒ 仍是 PASS，但必须写明未落定")
    fun ranTimedOutStillPassesWithWarning() {
        val r =
            judge(
                SentryObservation(
                    state = SentryObservation.STATE_RAN,
                    ports = 3,
                    statesByPort = emptyMap(),
                    polls = 12,
                    elapsedMs = 30000,
                    // ⚠️ t24：timedOut → stalled（语义变了：不是"预算到点"，而是"心跳超时、放弃等待"）
                    stalled = true,
                ),
            )
        assertEquals(CheckStatus.PASS, r.status, "下发本身成功了 ⇒ PASS（超时是收敛问题，不是失败）")
        assertTrue(r.detail!!.contains("判卡死"), "卡死必须写在 detail 里（不是含糊的'超时'）：${r.detail}")
        assertTrue(r.actual!!.contains("未落定"), "actual 也要能看出没落定：${r.actual}")
    }

    // ========================================================================
    // ② failed ⇒ FAIL（有结论的失败）
    // ========================================================================

    @Test
    @DisplayName("★★ failed ⇒ FAIL：原因原样进 detail（不降级成跳过）")
    fun failedIsFail() {
        val r = judge(SentryObservation(state = SentryObservation.STATE_FAILED, reason = "device_rejected"))
        assertEquals(CheckStatus.FAIL, r.status, "下发失败是有结论的失败，不能降级成跳过：$r")
        assertTrue(r.actual!!.contains("下发失败"), r.actual)
        assertTrue(r.actual!!.contains("device_rejected"), "失败原因必须原样呈现：${r.actual}")
        assertTrue(r.detail!!.contains("处置"), "要给出处置方向：${r.detail}")
        assertEquals("post_trigger", r.source, "真的试过下发 ⇒ 来源仍是本轮")
    }

    // ========================================================================
    // ③ skipped 的四种原因：各落一格，**没有一格是绿**
    // ========================================================================

    @Test
    @DisplayName("★ skipped/in_use ⇒ PENDING_CONVERGENCE（上一轮还在跑，本轮没重复下发）")
    fun inUseIsPendingConvergence() {
        val r = judge(SentryObservation(state = SentryObservation.STATE_SKIPPED, reason = "in_use"))
        assertEquals(CheckStatus.PENDING_CONVERGENCE, r.status, r.toString())
        assertTrue(r.detail!!.contains("上一轮检测仍在进行"), r.detail)
        assertTrue(r.detail!!.contains("未重复下发"), r.detail)
        assertNull(r.source, "没下发 ⇒ 不标来源（不能拿快照值冒充下发结果）")
    }

    @Test
    @DisplayName("★ skipped/disabled ⇒ DISABLED（配置关闭是运维的显式选择，不是缺陷）")
    fun disabledIsDisabled() {
        val r = judge(SentryObservation(state = SentryObservation.STATE_SKIPPED, reason = "disabled"))
        assertEquals(CheckStatus.DISABLED, r.status, r.toString())
        assertTrue(r.detail!!.contains("oecm.sentry.startOnInspection=false"), r.detail)
        assertTrue(r.detail!!.contains("显式选择"), "必须说清这不是缺陷：${r.detail}")
        assertNull(r.source)
    }

    @Test
    @DisplayName("★ skipped/no_capability ⇒ SKIPPED_ROLE（没写权限：不替审批去写）")
    fun noCapabilityIsSkippedRole() {
        val r = judge(SentryObservation(state = SentryObservation.STATE_SKIPPED, reason = "no_capability"))
        assertEquals(CheckStatus.SKIPPED_ROLE, r.status, r.toString())
        assertTrue(r.detail!!.contains("device.manage"), r.detail)
        assertNull(r.source)
    }

    @Test
    @DisplayName("★ skipped/no_sentry_ports ⇒ SKIPPED_ROLE（这台设备没有能力口，不等于下发失败）")
    fun noSentryPortsIsSkippedRole() {
        val r = judge(SentryObservation(state = SentryObservation.STATE_SKIPPED, reason = "no_sentry_ports"))
        assertEquals(CheckStatus.SKIPPED_ROLE, r.status, r.toString())
        assertTrue(r.detail!!.contains("没有任何带哨兵配置的口"), r.detail)
        // ⚠️ 只断言"结论不是失败"：detail 里出现"不等于下发失败"这句话是对的，
        //    故不能拿 contains("下发失败") 去判（那会把正确的解释句判成违规）。
        assertTrue(
            !r.detail!!.startsWith("下发失败"),
            "没有能力口不是下发失败（本项判的是下发，不是设备能力）：${r.detail}",
        )
        assertNull(r.source)
    }

    @Test
    @DisplayName("★ 未登记的跳过原因 ⇒ DATA_MISSING（不猜好坏，不给假结论）")
    fun unknownSkipReasonIsDataMissing() {
        val r = judge(SentryObservation(state = SentryObservation.STATE_SKIPPED, reason = "some_new_reason"))
        assertEquals(CheckStatus.DATA_MISSING, r.status, r.toString())
        assertTrue(r.detail!!.contains("不在本项认识的闭集"), r.detail)
    }

    // ========================================================================
    // ④ 没有记录 ⇒ DATA_MISSING
    // ========================================================================

    @Test
    @DisplayName("★★ 本轮没有哨兵结果（sentry == null）⇒ DATA_MISSING：没有记录不等于成功")
    fun nullObservationIsDataMissing() {
        val r = judge(null)
        assertEquals(CheckStatus.DATA_MISSING, r.status, "没有记录就无从判断：$r")
        assertTrue(r.detail!!.contains("没有哨兵下发记录"), r.detail)
        assertTrue(r.detail!!.contains("不等于"), "要说清'不等于没下发、也不等于成功'：${r.detail}")
        assertNull(r.source)
    }

    @Test
    @DisplayName("★ 未登记的 state ⇒ DATA_MISSING（闭集之外不猜）")
    fun unknownStateIsDataMissing() {
        val r = judge(SentryObservation(state = "weird"))
        assertEquals(CheckStatus.DATA_MISSING, r.status, r.toString())
        assertTrue(r.detail!!.contains("不在闭集"), r.detail)
    }

    // ========================================================================
    // ⑤ 身份与契约
    // ========================================================================

    @Test
    @DisplayName("★ 插件身份：id=8 / pluginId=plugin-checkitem-sentry-start / 不声明任何 rule kind 与配置键")
    fun identityAndDeclarations() {
        val item = SentryStartCheckItem()
        assertEquals("8", item.id)
        assertEquals("plugin-checkitem-sentry-start", item.descriptor.id)
        assertEquals(listOf("check-item.sentry-start"), item.descriptor.provides.map { it.name })
        assertTrue(item.ruleKinds.isEmpty(), "判据表由产品给定，不声明任何 rule kind（声明了就等于说'这个旋钮有用'）")
        assertTrue(item.configKeys.isEmpty(), "本项一个配置键都不读")
    }
}
