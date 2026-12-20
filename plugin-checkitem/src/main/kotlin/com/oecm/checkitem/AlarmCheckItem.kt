/*
 * OECM — plugin-checkitem
 * 检查项 7：当前告警（§2 表第 7 行）
 *
 * ============================================================================
 * 【判据（§2 原文）】
 *
 *   数据源：`system` / `alarms/alarm/state/type-id`；判据：**type-id 不在黑名单**。
 *   黑名单 31 项来自规格 §2 表下的公司清单，**逐字**抄在下面 [AlarmKeys.DEFAULT_BLACKLIST]。
 *
 * ============================================================================
 * 【★★ 最重要的那句话：黑名单**从未在真机上核对过**】
 *
 *   规格自己写着「type-id 精确字符串需在设备出现真实告警时核对」（§11 B1）。也就是说：
 *   我们手里这 31 个字符串是**清单**，不是**实测**。这带来两个后果，本项都如实处理：
 *
 *   ① **黑名单必须可配置**（§2 一致性要求：判据/阈值/黑名单禁止硬编码）。
 *      代码里的 31 项只是"配置没写时的缺省"，不是唯一事实来源。
 *   ② **不在黑名单里的告警，一律 PASS**（产品口径，2026-10-26）：
 *      告警类型非常多，其中**大部分可以忽略**；只有清单里的才判 FAIL。
 *      故"有告警但都不在名单里"⇒ PASS，但 actual 里**仍然把未登记的 type-id 列出来**
 *      （那是给人看的附加信息，用来补清单；**它不改变结论**）。
 *
 *   ⚠️ 曾经有一版把"未登记告警"判成 OBSERVED（"看见了但不下结论"）。产品否掉了：
 *      那会给运维一个"中间态"，而口径其实很清楚——清单外的告警不是问题。
 *      列出来是"帮你把清单补全"的便利，不是"我们不敢下结论"。
 *
 * ============================================================================
 * 【结论映射（产品给定，逐字照做）】
 *
 *   | 情形 | 结论 | actual |
 *   |------|------|--------|
 *   | 无告警 | PASS | 无当前告警 |
 *   | 有告警且**含**黑名单 type-id | FAIL | 命中黑名单：`R_LOS`(×2)、`TEMP_OVER`(×1) |
 *   | 有告警但**不含**任何黑名单 type-id | **PASS** | 有 N 条告警且均不在黑名单：`EQPT_OPT_LOS`(×1)… |
 *   | 取不到 `alarms` 数据 | DATA_MISSING | 本次没有读到告警数据（**不等于无告警**） |
 *   | 告警缺 `type-id` | 跳过该条并记缺失；**全部**条目都缺 ⇒ DATA_MISSING | 告警条目缺少 type-id，无法比对 |
 *
 *   ⚠️ 只有 PASS / FAIL 是结论；DATA_MISSING 是"没读到"，既不是通过也不是故障（§13.1-2）。
 *
 * ============================================================================
 * 【本项不读什么（避免与邻项互为代理）】
 *
 *   · 不读 `severity` 判好坏：规格给的判据只有 type-id 在不在黑名单（severity 只进 actual 供参考）。
 *   · 不读交叉/光功率/哨兵：与"当前有哪些告警"无关（§13.3 禁跨集合推导）。
 *   · 不读 history：本项判的是**当前**告警；历史告警是另一件事（内网待导出，见文档 B1）。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.plugin.CheckConfigView
import com.oecm.plugin.CheckContext
import com.oecm.southbound.model.CheckResult
import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.DeviceSnapshot
import com.oecm.southbound.model.MissingPathKey

/** 检查项 7 的插件身份（与本插件 jar 的清单文件逐字一致）。 */
object AlarmSpec {
    const val PLUGIN_ID: String = "plugin-checkitem-alarm"
    const val CHECK_ID: String = "7"
    const val CAPABILITY_NAME: String = "check-item.alarm"

    val PLUGIN: CheckItemPluginSpec = CheckItemPluginSpec(PLUGIN_ID, CHECK_ID, CAPABILITY_NAME)
}

/** 检查项 7 的配置键。 */
object AlarmKeys {
    const val WHERE = CheckConfigKeys.WHERE

    /** §14.1 的 kind：`blacklist_absent`（判"没有落在黑名单里的对象"）。 */
    const val KIND_BLACKLIST_ABSENT: String = "blacklist_absent"

    /**
     * 黑名单（**本项唯一的判据集合**）。
     *
     * ⚠️ 缺省 = [DEFAULT_BLACKLIST]（规格 §2 的 31 项）。显式写 `[]` = 黑名单为空
     *    （任何告警都不判 FAIL）——那是运维的**显式**选择，与"没写这个键"不同，
     *    故 detail 里必须把这件事写出来。
     */
    const val BLACKLIST: String = "alarm_blacklist"

    /**
     * 规格 §2 表下的公司清单，**逐字**（顺序也照原文）。
     *
     * ⚠️ 这 31 个字符串**从未在真机上核对过**（§11 B1）。它们是"缺省"而不是"事实"：
     *    真机上出现的精确 type-id 以设备的实际返回为准，内网导一次历史告警即可校正。
     */
    val DEFAULT_BLACKLIST: List<String> =
        listOf(
            "BD_LEDTEST",
            "BD_STATUS",
            "NO_BD_PARA",
            "NO_ELABEL",
            "TEMP_OVER",
            "NO_BD_POWER",
            "PATCH_INIT_FAIL",
            "HARD_BAD",
            "HARD_ERR",
            "SWDL_BD_MATCH_FAIL",
            "SWDL_BD_NOT_MATCH",
            "IN_PWR_HIGH",
            "IN_PWR_LOW",
            "MODULE_ADJUST_FAIL",
            "NEBD_OXC_DIF",
            "FIBER_INSERT_LOSS_HIGH",
            "OXC_PATH_ERR",
            "OXC_PORT_ERR",
            "BACKUP_PORTS_EXHAUST",
            "FIBER_MISCONNECT",
            "COMMUN_FAIL",
            "PORT_MODULE_OFFLINE",
            "OUT_PWR_HIGH",
            "OUT_PWR_LOW",
            "TF",
            "TD",
            "LSR_WILL_DIE",
            "LASER_MODULE_MISMATCH",
            "MOD_COM_FAIL",
            "STORAGE_FAIL",
            "R_LOS",
        )

    /** 缺 type-id 的告警条目数（进 detail：让人知道"还有几条没比过"）。 */
    const val MISSING_TYPE_ID_PATH: String = "system/alarms/alarm/state/type-id"
}

/** 检查项 7 的配置（已校验）。 */
data class AlarmConfig(
    /**
     * 黑名单（缺省 = 规格 31 项；空集就是空集）。
     *
     * 空集不需要任何特判：没有任何 type-id 会命中，于是所有告警自然走 PASS 分支——
     * 那是"列表里没有匹配项"的平凡情形，不是一条特殊规则。
     */
    val blacklist: Set<String>,
)

/** 检查项 7 的配置读取与校验（§14.4「启动即校验，失败即拒绝启动」）。 */
object AlarmReader {
    fun read(view: CheckConfigView): AlarmConfig = read(view.raw())

    fun read(raw: Map<String, Any?>): AlarmConfig {
        // ---- where：本项是**设备粒度**（subject=device），不接受端口筛选 ----
        ConfigCommon.rejectUnsupportedWhereKeys(
            raw[AlarmKeys.WHERE].asMapOrNull(),
            supported = emptySet(),
            itemScopeText = "检查项 7 是设备粒度（§2-7 判的是整台设备的当前告警），不支持 where。",
        )

        // ---- rule：本项只实现 blacklist_absent（判据集合来自配置，§15 红线 4）----
        val ruleNode =
            raw[CheckConfigKeys.RULE].asMapOrNull()
                ?: throw CheckConfigException(
                    "缺少 ${CheckConfigKeys.RULE}：判据必须由配置给出（§15 红线 4）。" +
                        "检查项 7 的形态是 {kind: ${AlarmKeys.KIND_BLACKLIST_ABSENT}}。",
                )
        val kindRaw = ruleNode[CheckConfigKeys.KIND].asStringOrNull()?.trim().orEmpty()
        if (kindRaw != AlarmKeys.KIND_BLACKLIST_ABSENT) {
            throw CheckConfigException(
                "${CheckConfigKeys.RULE}.${CheckConfigKeys.KIND}='$kindRaw' 不是检查项 7 的判据形态" +
                    "（本项只实现 ${AlarmKeys.KIND_BLACKLIST_ABSENT}：告警 type-id 不在黑名单）。" +
                    "§14.1 词汇表全集=${Section14_1Kinds.ALL}——出现 equals / all_false 等，" +
                    "通常是把别的检查项的配置抄错了行。",
            )
        }

        // ---- alarm_blacklist：缺省用规格 31 项；显式 [] 就是空 ----
        val node = raw[AlarmKeys.BLACKLIST]
        val list: List<String> =
            when {
                node == null -> AlarmKeys.DEFAULT_BLACKLIST
                else -> {
                    val arr =
                        node.asListOrNull() ?: throw CheckConfigException(
                            "${AlarmKeys.BLACKLIST} 必须是字符串列表（如 [R_LOS, TEMP_OVER]）。" +
                                "⚠️ 想表达'空黑名单'请写 [] 而不是留空。",
                        )
                    arr.mapIndexed { i, v ->
                        val s = v.asStringOrNull()?.trim().orEmpty()
                        if (s.isEmpty()) {
                            throw CheckConfigException(
                                "${AlarmKeys.BLACKLIST}[$i] 是空串：告警 type-id 不可能为空，" +
                                    "写空串只会让这条配置永远匹配不上（§14.4-4 的静默失效）。",
                            )
                        }
                        s
                    }
                }
            }
        return AlarmConfig(blacklist = list.toSet())
    }
}

/**
 * 检查项 7 插件：当前告警。
 *
 * 只实现 [evaluate]（纯判定：输入来自 [CheckContext]）；生命周期由 [BaseCheckItemPlugin] 统一保证。
 */
class AlarmCheckItem : BaseCheckItemPlugin() {
    /** 本项实现的 `rule.kind`（宿主据此放行 §14.4-2 的词汇表校验）。 */
    override val ruleKinds: Set<String> = setOf(AlarmKeys.KIND_BLACKLIST_ABSENT)

    /**
     * 本项读取的、宿主不解释的键。
     *
     * ⚠️ `rule` / `where` 是宿主已知键（由宿主校验），故不在此列；`alarm_blacklist` 是本项自己的。
     */
    override val configKeys: Set<String> = setOf(AlarmKeys.BLACKLIST)

    override val spec: CheckItemPluginSpec get() = AlarmSpec.PLUGIN

    override fun evaluate(ctx: CheckContext): List<CheckResult> =
        listOf(AlarmJudge.run(ctx.snapshot, AlarmReader.read(ctx.config)))
}

/**
 * 检查项 7 的判据本体（**纯函数**：只读快照，不发 IO）。
 *
 * ⚠️ 结果主体 = **设备**（一次判定覆盖整台设备的当前告警，不是每个告警一条）。
 *    这样报告里 #7 只有一行，计数与命中项都在 actual/detail 里——与 #8 同一个形态。
 */
object AlarmJudge {
    const val CHECK_ID: String = AlarmSpec.CHECK_ID

    fun run(
        snapshot: DeviceSnapshot,
        config: AlarmConfig,
    ): CheckResult {
        val subject = snapshot.deviceRef.opaqueId
        val alarms = snapshot.alarms

        // ---- ① 缺 type-id 的条目：解析层已跳过并记缺失；这里数一下 ----
        // 缺失键是 value class（`组件名|叶路径` 的扁平串）：按叶路径后缀数一遍。
        val missingTypeId =
            snapshot.missingPaths.count {
                it.value.endsWith(MissingPathKey.SEPARATOR + AlarmKeys.MISSING_TYPE_ID_PATH)
            }

        // ---- ② 一条可用告警都没有：分清"设备说没有"与"读不到/都没法比" ----
        if (alarms.isEmpty()) {
            return if (missingTypeId > 0) {
                dataMissing(
                    subject = subject,
                    actual = "有 $missingTypeId 条告警条目但都缺 type-id，无法比对",
                    detail =
                        "告警条目缺少 type-id，无法比对：本次读到的 $missingTypeId 条告警全部没有 " +
                            "type-id（解析层已跳过并记入缺失）。⚠️ 这不等于无告警（§13.1-2：读不到 ≠ 正常），" +
                            "也不等于有故障——就是没法判。处置：确认设备侧告警模型是否与本仓模型一致（§11 B1）。",
                )
            } else {
                CheckResult(
                    checkId = CHECK_ID,
                    subject = subject,
                    status = CheckStatus.PASS,
                    expected = expectedText(config),
                    actual = "无当前告警",
                    detail = "设备当前没有告警：条数=0。判据=告警 type-id 不在黑名单（本项只在命中黑名单时判 FAIL）。",
                    source = "snapshot",
                )
            }
        }

        // ---- ③ 按 type-id 分组计数 ----
        val byType: Map<String, Int> = alarms.groupingBy { it.typeId }.eachCount()
        val hits: Map<String, Int> = byType.filterKeys { it in config.blacklist }
        val unknown: Map<String, Int> = byType.filterKeys { it !in config.blacklist }

        // ---- ④ 命中黑名单 ⇒ FAIL（actual 逐项列出 type-id 与条数）----
        if (hits.isNotEmpty()) {
            return CheckResult(
                checkId = CHECK_ID,
                subject = subject,
                status = CheckStatus.FAIL,
                expected = expectedText(config),
                actual = "命中黑名单：" + renderCounts(hits),
                detail =
                    "设备当前有 ${alarms.size} 条告警，其中落在黑名单里的：" + renderCounts(hits) + "。" +
                        "这些 type-id 来自公司清单（§2 表下），按判据判未通过。" +
                        (if (unknown.isNotEmpty()) "另有未登记告警（不影响结论）：" + renderCounts(unknown) + "。" else ""),
                source = "snapshot",
            )
        }

        // ---- ⑤ 有告警但一条都不在黑名单 ⇒ PASS（产品口径）----
        return CheckResult(
            checkId = CHECK_ID,
            subject = subject,
            status = CheckStatus.PASS,
            expected = expectedText(config),
            actual = "有 ${alarms.size} 条告警且均不在黑名单：" + renderCounts(unknown),
            detail =
                "设备当前有 ${alarms.size} 条告警，没有一条落在黑名单里 ⇒ 按判据判通过。" +
                    "⚠️ 依据（产品口径）：告警类型非常多，其中大部分可以忽略，只有清单里的才判 FAIL。" +
                    "下面的未登记 type-id 只是给你补清单用的，它不改变结论：" + renderCounts(unknown) + "。" +
                    "要让它（们）以后导致失败，把它们加进 ${AlarmKeys.BLACKLIST} 即可。" +
                    (if (missingTypeId > 0) "另有 $missingTypeId 条告警缺 type-id（已跳过，未参与比对）。" else ""),
            source = "snapshot",
        )
    }

    /** 逐项计数文本：`R_LOS(×2), TEMP_OVER(×1)`（按名字排序，输出稳定）。 */
    fun renderCounts(counts: Map<String, Int>): String =
        counts.entries.sortedBy { it.key }.joinToString(", ") { "${it.key}(×${it.value})" }

    private fun expectedText(config: AlarmConfig): String = "告警 type-id 不在黑名单（黑名单 ${config.blacklist.size} 项）"

    /**
     * DATA_MISSING 的唯一出口。
     *
     * ⚠️ 缺失**不得**判 PASS（那会把"没读到"说成"没问题"），也不得判 FAIL（那是假故障）。
     */
    private fun dataMissing(
        subject: String,
        actual: String,
        detail: String,
    ): CheckResult =
        CheckResult(
            checkId = CHECK_ID,
            subject = subject,
            status = CheckStatus.DATA_MISSING,
            expected = "设备当前告警的 type-id 可读",
            actual = actual,
            detail = detail,
            source = "snapshot",
        )
}
