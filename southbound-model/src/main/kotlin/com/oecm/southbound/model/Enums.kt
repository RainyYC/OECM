/*
 * OECM — southbound-model
 * §13 南向数据模型（冻结版 v1）的枚举与常量
 *
 * ⚠️ 本模块是 §13「字段叫什么、单位是什么、缺失怎么表示」的【唯一权威】的代码化载体。
 *    冻结范围：字段名、类型、单位、存在性语义。
 *    新增字段须走变更；不得因为某叶"顺手也能读到"就加进模型（反例见 crossMode 的教训，§4.5）。
 */
package com.oecm.southbound.model

// ============================================================================
// 组件类型（§13.2 ComponentType）
// 取值见 §1.2 板卡表；OTHER 为未识别值兜底（§11 B2：全集未知）。
// ============================================================================
enum class ComponentType {
    OCS, // OCS-1-1 / OCS-1-11
    CONTROLLER_CARD, // MCU-1-71 / MCU-1-72
    FAN, // FAN-1-94..97
    POWER_SUPPLY, // PSU-1-110 / PSU-1-113
    PORT, // PORT-1-1-* 等 284 个光口
    CHASSIS, // CHASSIS-1
    SOFTWARE_MANAGER,
    OTHER, // 未识别 → 不得崩溃；全集未知（§11 B2）
    ;

    companion object {
        /** 从 YANG 值解析，容忍 `oc-platform-types:XXX` 前缀。未识别返回 null。 */
        fun fromYang(raw: String?): ComponentType? {
            if (raw.isNullOrBlank()) return null
            val v = raw.substringAfterLast(':').trim().uppercase()
            return entries.firstOrNull { it.name == v }
        }
    }
}

// ============================================================================
// 板卡工作状态（§13.2 OperStatus）
// ⚠️ §11 B2：仅见 ACTIVE，其余为推断。检查项 2 应判 `== ACTIVE`，
//    但全集未知 → 解析器必须容忍未识别值（返回 null 而非崩溃）。
// ============================================================================
enum class OperStatus {
    ACTIVE,
    STANDBY,
    DISABLED,
    FAILED,
    UNKNOWN,
    ;

    companion object {
        fun fromYang(raw: String?): OperStatus? {
            if (raw.isNullOrBlank()) return null
            val v = raw.substringAfterLast(':').trim().uppercase()
            return entries.firstOrNull { it.name == v }
        }
    }
}

// ============================================================================
// 管理状态（§13.2 Component.adminState）
// ============================================================================
enum class AdminState {
    ENABLED,
    DISABLED,
    ;

    companion object {
        fun fromYang(raw: String?): AdminState? {
            if (raw.isNullOrBlank()) return null
            return entries.firstOrNull { it.name == raw.trim().uppercase() }
        }
    }
}

// ============================================================================
// 哨兵配置方向（§13.2 SentryDirection）
//
// ⚠️ 命名：故意不叫 Direction —— 交叉的 src-dst / dst-src 也是"方向"但语义不同
//    （链路方向 vs 配置入参），共用一个类型会在 P4 产生歧义。
//
// 对应 YANG 的 `direction-no-both { in, out }`（§3）。
// ⚠️ 另有 `direction { both, in, out }`（§13.2 的 thresholds/dir 用），
//    本类型【只】用于 sentry-config，不含 both。
// ============================================================================
enum class SentryDirection {
    IN,
    OUT,
    ;

    companion object {
        fun fromYang(raw: String?): SentryDirection? {
            if (raw.isNullOrBlank()) return null
            return entries.firstOrNull { it.name == raw.trim().uppercase() }
        }
    }
}

// ============================================================================
// 哨兵状态（§13.2 SentryState）
//
// ⚠️ §13.2 原本只冻结了 4 个值（NORMAL / START / OXC_EXIST / UNKNOWN），把 YANG（§3）
//    另定义的 TESTING / FAILED / FAULT 归入 UNKNOWN。**本笔按真机事实扩了三个值**
//    （2026-10-22 R2 实测 + 产品方确认）：
//      · TESTING：**瞬时状态**。写 START 触发后设备先给 TESTING（~0.4s 可观测），
//        跑完才切 NORMAL / FAILED / FAULT。若不建这个值，检查项会把"测试进行中"
//        当成"未识别取值"（落 DATA_MISSING），而它明明是**已知**且**可判定**的状态。
//      · FAILED / FAULT：检测失败 / 硬件故障。它们是**结论性的失败态**（不是过渡态），
//        检查项必须能判 FAIL；启哨兵的那条路由也要能在响应里如实说出终态。
//    ⇒ 仍然保留 UNKNOWN：**真正未识别**的取值继续走 UNKNOWN（解析层同时记 missingPaths），
//      不因为扩表就把"谁也没见过"的字符串悄悄映射成某个已知状态。
//
//    OXC_EXIST：交叉作业后过渡态，持续数分钟随巡检回落（§4.7）。
//               §2-9 判据必须容忍之，否则任何交叉作业后都会误报。
// ============================================================================
enum class SentryState {
    NORMAL,
    START,

    /** 哨兵测试**进行中**（瞬时态；触发后 ~0.4s 可读到，跑完落到 NORMAL/FAILED/FAULT）。 */
    TESTING,

    /** 交叉作业后的过渡态（§4.7）：持续数分钟后随巡检回落，不得判未通过。 */
    OXC_EXIST,

    /** 检测失败（设备给出的失败态）。 */
    FAILED,

    /** 硬件故障（设备给出的失败态）。 */
    FAULT,

    /** 取值不在本枚举内（解析层同时把它记进 missingPaths，供上层按"未识别"处置）。 */
    UNKNOWN,

    ;

    companion object {
        fun fromYang(raw: String?): SentryState? {
            if (raw.isNullOrBlank()) return null
            val v = raw.trim().uppercase()
            // 模型已收录的值按名字直取（含 TESTING / FAILED / FAULT——见上面的扩表说明）。
            // 未收录的字符串 → null（调用方记 missingPaths 并不构造该条），不猜成任何已知状态。
            return entries.firstOrNull { it.name == v }
        }
    }
}

// ============================================================================
// 端口自身链路状态（§13.2 PortLinkState）
//
// ⚠️⚠️ 与交叉 state 是【两套独立概念】，禁止混用（§4.5 实测）：
//    交叉 state=LINK_UP 时，该口 link-state 仍可为 LINK_DOWN、光功率 -60.0。
//    本枚举【不参与】任何 UP/DOWN 交叉判定。
// ============================================================================
enum class PortLinkState {
    LINK_UP,
    LINK_DOWN,
    ;

    companion object {
        fun fromYang(raw: String?): PortLinkState? =
            if (raw.isNullOrBlank()) {
                null
            } else {
                entries.firstOrNull { it.name == raw.trim().uppercase() }
            }
    }
}

// ============================================================================
// 交叉模式（§13.2 CrossMode）
//
// ⚠️ 回读受 ≤1s 传播延迟影响（§4.5）：commit 后 src/dst/state 叶即时出现，
//    而 cross-mode 与衰减类 config 叶在 ~1s 内陆续出现（首读可能缺失）。
//    → 数据模型中 crossMode 为可空；标注"以台账为准"。
// ============================================================================
enum class CrossMode {
    ONE_WAY,
    TWO_WAY,
    ;

    companion object {
        fun fromYang(raw: String?): CrossMode? =
            if (raw.isNullOrBlank()) {
                null
            } else {
                entries.firstOrNull { it.name == raw.trim().uppercase() }
            }
    }
}

// ============================================================================
// 交叉链路状态（§13.2 LinkState）
//
// ⚠️ absent ≠ LINK_DOWN（§4.5，已实测闭合）：
//    - 整条 link 缺席          = 无交叉
//    - link 存在时两个 state 叶恒在，值 ∈ {LINK_UP, LINK_DOWN}
//    - "读不到" = 未知，【禁止】解析成 DOWN 或 UP
// ============================================================================
enum class LinkState {
    LINK_UP,
    LINK_DOWN,
    ;

    companion object {
        fun fromYang(raw: String?): LinkState? =
            if (raw.isNullOrBlank()) {
                null
            } else {
                entries.firstOrNull { it.name == raw.trim().uppercase() }
            }
    }
}
