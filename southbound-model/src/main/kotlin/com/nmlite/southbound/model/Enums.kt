/*
 * NMLite — southbound-model
 * §13 南向数据模型（冻结版 v1）的枚举与常量
 *
 * ⚠️ 本模块是 §13「字段叫什么、单位是什么、缺失怎么表示」的【唯一权威】的代码化载体。
 *    冻结范围：字段名、类型、单位、存在性语义。
 *    新增字段须走变更；不得因为某叶"顺手也能读到"就加进模型（反例见 crossMode 的教训，§4.5）。
 */
package com.nmlite.southbound.model

// ============================================================================
// 组件类型（§13.2 ComponentType）
// 取值见 §1.2 板卡表；OTHER 为未识别值兜底（§11 B2：全集未知）。
// ============================================================================
enum class ComponentType {
    OCS,                // OCS-1-1 / OCS-1-11
    CONTROLLER_CARD,    // MCU-1-71 / MCU-1-72
    FAN,                // FAN-1-94..97
    POWER_SUPPLY,       // PSU-1-110 / PSU-1-113
    PORT,               // PORT-1-1-* 等 284 个光口
    CHASSIS,            // CHASSIS-1
    SOFTWARE_MANAGER,
    OTHER,              // 未识别 → 不得崩溃；全集未知（§11 B2）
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
    ACTIVE, STANDBY, DISABLED, FAILED, UNKNOWN;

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
    ENABLED, DISABLED;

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
    IN, OUT;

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
// ⚠️ 本枚举按 §13.2 冻结，只含 4 个值——YANG（§3）另定义 TESTING / FAILED / FAULT，
//    未纳入。模型不擅自扩表：它们若出现在设备上，应走 UNKNOWN + missingPaths 记录，
//    由检查项按"未识别状态"处理，而不是静默映射成一个它并非的状态。
//
//    OXC_EXIST：交叉作业后过渡态，持续数分钟随巡检回落（§4.7）。
//               §2-10 判据必须容忍之，否则任何交叉作业后都会误报。
// ============================================================================
enum class SentryState {
    NORMAL,
    START,
    OXC_EXIST,
    UNKNOWN;

    companion object {
        fun fromYang(raw: String?): SentryState? {
            if (raw.isNullOrBlank()) return null
            val v = raw.trim().uppercase()
            // YANG 存在但模型未收录的值 → 归 UNKNOWN，由上层决定是上报还是容忍
            if (v == "TESTING" || v == "FAILED" || v == "FAULT") return UNKNOWN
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
    LINK_UP, LINK_DOWN;

    companion object {
        fun fromYang(raw: String?): PortLinkState? =
            if (raw.isNullOrBlank()) null
            else entries.firstOrNull { it.name == raw.trim().uppercase() }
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
    ONE_WAY, TWO_WAY;

    companion object {
        fun fromYang(raw: String?): CrossMode? =
            if (raw.isNullOrBlank()) null
            else entries.firstOrNull { it.name == raw.trim().uppercase() }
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
    LINK_UP, LINK_DOWN;

    companion object {
        fun fromYang(raw: String?): LinkState? =
            if (raw.isNullOrBlank()) null
            else entries.firstOrNull { it.name == raw.trim().uppercase() }
    }
}
