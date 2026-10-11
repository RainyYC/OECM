/*
 * NMLite — plugin-checkitem (test)
 * 检查项 2（单板工作状态）的夹具：配置构造与运行入口
 *
 * ⚠️ 板卡快照的构造复用 FixturesBoards.kt 的 [BoardFx]（同一份 §1.2 事实表），
 *    本文件只补检查项 2 特有的**判据形态**（`equals` 单值 / `in_whitelist` 白名单，
 *    见 §11.2-B2 的待裁决问题）。
 */
package com.nmlite.checkitem

import com.nmlite.southbound.model.CheckResult
import com.nmlite.southbound.model.DeviceSnapshot

/** 检查项 2 的配置构造（判据形态可变：`equals` 单值 / `in_whitelist` 白名单）。 */
internal object CfgStatus {

    /** 板卡类检查项共用的 where（§14.3 给检查项 1/2 的都是这四类）。 */
    fun boardWhere(types: List<String>? = BoardFx.SCOPE_TYPES): Map<String, Any?>? =
        types?.let { mapOf(CheckConfigKeys.WHERE to mapOf(BoardStatusKeys.COMPONENT_TYPE to it)) }

    /** 检查项 2 的配置（判据形态可变：`equals` 单值 / `in_whitelist` 白名单）。 */
    fun check2(
        kind: String? = "equals",
        value: String? = "oc-platform-types:ACTIVE",
        values: List<String>? = null,
        scopeTypes: List<String>? = BoardFx.SCOPE_TYPES,
        components: List<String>? = null,
        expectedCount: Int? = null,
        missingDataPolicy: String? = null,
        includeRule: Boolean = true,
    ): Map<String, Any?> {
        val rule = linkedMapOf<String, Any?>()
        if (kind != null) rule[CheckConfigKeys.KIND] = kind
        if (value != null) rule[CheckConfigKeys.VALUE] = value
        if (values != null) rule[BoardStatusKeys.VALUES] = values

        val out = linkedMapOf<String, Any?>()
        if (includeRule) out[CheckConfigKeys.RULE] = rule
        boardWhere(scopeTypes)?.forEach { (k, v) -> out[k] = v }
        if (components != null) out[BoardStatusKeys.COMPONENTS] = components
        if (expectedCount != null) out[BoardStatusKeys.EXPECTED_COUNT] = expectedCount
        if (missingDataPolicy != null) out[CheckConfigKeys.MISSING_DATA_POLICY] = missingDataPolicy
        return out
    }
}

internal fun runBoardStatus(snapshot: DeviceSnapshot, config: Map<String, Any?>): List<CheckResult> =
    runItem(BoardStatusCheckItem(), snapshot, config)
