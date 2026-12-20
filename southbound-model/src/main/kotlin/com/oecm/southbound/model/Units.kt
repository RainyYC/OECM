/*
 * OECM — southbound-model
 * 单位归属清单（§1.4-6 的代码侧固化）
 *
 * ⚠️ 为什么需要这份清单（由解析器实现者 A 指出、Lead 采纳）：
 *    本项目的单位错误【全部是静默的】——判据往往在两种取值下同解，不报错、只给错结论。
 *    §1.4-6 已给出 dBm 家族的单位归属，但只覆盖了「功率」与「衰减」两类，
 *    没有回答「出现新度量（波长、增益、电流…）时该不该归一化」。
 *    缺了这份约定，每出现一个新量都要重新判断一次，而每次判断错误都无声。
 *
 * 冻结规则（新增度量必须遵守）：
 *    任何进入模型的新度量，必须归入下列三类之一，并【在字段名中标注单位】。
 *    归不进去的，先补清单再建模——不得凭感觉决定是否缩放。
 *
 *    这也是 §13 前言「不得因为某个叶顺手也能读到就加进模型」的另一面：
 *    能读 ≠ 可以加；加必须先定单位。
 */
package com.oecm.southbound.model

/**
 * 单位归类。三类互斥且穷尽已建模的度量。
 */
enum class UnitClass {
    /** a) 设备给出的就是 dBm，直读，【不缩放】。 */
    DBM_DIRECT,

    /**
     * b) YANG 类型为 `Dbm`（type decimal64, units "0.1dBm"），必须 **÷10**，
     *    且必须走 `BigDecimal.movePointLeft(1)`（见下方说明）。
     */
    TENTH_DBM,

    /**
     * c) 非 dBm 家族，**不缩放**。当前仅摄氏度与毫安。
     *    新增此类度量必须在字段名中标注单位（如 `temperatureC` / `laserBiasCurrentMa`）。
     */
    NON_DBM,
}

/**
 * 已建模度量的单位归属表。
 *
 * ⚠️ 本表是「哪个字段该不该缩放」的唯一依据。解析器与检查项都应对照本表，
 *    而不是靠字段名或经验推断。
 */
object UnitRegistry {
    /** a) dBm 直读，不缩放。 */
    val dBmDirect: Set<String> =
        setOf(
            "optical-port/state/input-power",
            "optical-port/state/output-power",
            "optical-port/state/input-power/instant",
            "optical-port/state/output-power/instant",
            "optical-port/state/input-power/min",
            "optical-port/state/output-power/min",
            "optical-port/state/input-power/max",
            "optical-port/state/output-power/max",
        )

    /** b) YANG `Dbm` 类型 = 0.1dBm，必须 ÷10（BigDecimal.movePointLeft(1)）。 */
    val tenthDbm: Set<String> =
        setOf(
            "config/thresholds/high-threshold-val",
            "config/thresholds/low-threshold-val",
            "optical-port/state/infiber-absolute-atten",
            "optical-port/state/infiber-relative-atten",
            "optical-port/state/outfiber-absolute-atten",
            "optical-port/state/outfiber-relative-atten",
            // 交叉衰减叶：§4.5 真机样本值 60.0。若按 dBm 直读即 60 dBm，
            // 比光通信功率量级高约十个数量级、物理上不可能（同 §1.4-6 对 134.0 的论证），
            // 故归 0.1dBm。⚠️ 未经真机比对，但论证与 thresholds 同源且成立。
            "links/link/src-dst-absolute-atten",
            "links/link/src-dst-relative-atten",
            "links/link/dst-src-absolute-atten",
            "links/link/dst-src-relative-atten",
        )

    /**
     * c) 非 dBm、不缩放。
     *
     * ⚠️ 危险点：这类量若被顺手套用 ÷10，错误**在判据下往往同解、无从发现**。
     *    例：`laserBiasCurrentMa` 判据是「> 0 = LASER open」。5.3 mA 误缩为 0.53 仍 > 0，
     *    任何判据都判不出来 —— 只能靠精确值断言钉死（已由 fixtures 覆盖）。
     */
    val nonDbm: Map<String, String> =
        mapOf(
            "state/temperature/instant" to "摄氏度(℃)，字段名 temperatureC",
            "transceiver/state/laser-bias-current" to "毫安(mA)，字段名 laserBiasCurrentMa",
        )

    /**
     * 判断某叶路径是否属于 0.1dBm（需 ÷10）。
     *
     * ⚠️ 对【未登记】的路径返回 false（不缩放）是刻意的保守选择：
     *    对未知量做除法比不做除法更危险 —— 它会静默改变量级且常与判据同解。
     *    但这也意味着「漏登记」不会被报错，故新增度量时必须同时补本表。
     */
    fun requiresTenthDivision(leafPath: String): Boolean = leafPath in tenthDbm
}

/*
 * ⚠️ 浮点实现说明（§1.4-6 / §5.5）
 *
 * 0.1dBm → dBm 必须走 `BigDecimal.movePointLeft(1)`，不要先转 Double 再除。
 *
 * 但请注意：文档原称「134.0 → 13.4 无法用二进制浮点精确表示，直接 isEqualTo(13.4)
 * 在 Double 路径下会失败」——该【理由不成立】（结论对）。实测：
 *     134.0 / 10.0 == 13.4  判 true（两者位模式均为 0x402acccccccccccd）
 * 因为 134.0 是 10 的整数倍，两条路径产出逐位相同的 double，测不出差别。
 *
 * 真正能区分两条路径的是非整数倍样本，例如：
 *     -60.6 → BigDecimal 得 -6.06，Double 路径得 -6.0600000000000005
 *
 * ⚠️ 且不存在简单的十进制规律可判定「哪个值可区分」（曾误以为「非 10 整数倍即可分离」，
 *    实测违反 8316/12001：137.3、60.7、-69.4 都不可分离）。只能逐个实测。
 *    已由 fixtures 的分离器样本把「本样本是否真有区分力」本身写成断言。
 */
