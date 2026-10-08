/*
 * NMLite — southbound / parse
 * 单位归一化（§1.4-6 / §13.1-1）——本层最容易被写错、且写错不会报错的地方
 *
 * ⚠️ 两条独立规则，对应两类【物理量不同】的叶子，不得合并成同一个函数：
 *
 *  1. 【dBm 直读】：optical-port/state/input-power|output-power 及其 min/max/instant，
 *     以及温度、电流等 —— 设备给的就是目标单位，不需要缩放。
 *  2. 【0.1dBm → dBm】：thresholds/high|low-threshold-val、
 *     infiber|outfiber-absolute|relative-atten —— 必须 ÷10。
 *
 * ⚠️ 为什么必须走 BigDecimal.movePointLeft(1)，而不能 raw.toDouble() / 10.0：
 *    Double 是二进制浮点，对【某些】原始值，÷10 的结果与十进制字面量不是同一个
 *    Double。例如 -60.6 / 10.0 = -6.0600000000000005，而字面量 -6.06 是另一个位模式
 *    → assertThat(x).isEqualTo(-6.06) 失败，且 x 打印出来就是 "-6.06"，
 *    排查成本极高（看起来完全正确）。
 *
 *    ⚠️ 反过来说：【不能】用 134.0 这类样本来验证本函数是否正确。
 *    134.0 是 10 的整数倍，134.0/10.0 == 13.4 判 true（两者位模式均为
 *    0x402acccccccccccd），Double 路径与 BigDecimal 路径逐位相同、测不出差别。
 *    （文档 §1.4-6 / §5.5 曾把这条理由写错，Lead 已复核更正：结论对、理由不成立。）
 *
 *    ⚠️⚠️ 但也【不存在简单的十进制规律】可判定哪些值可区分。
 *    曾误以为「非 10 整数倍即可分离」——该规律实测【违反 8316/12001】。
 *    明确反例：137.3、60.7、-69.4 都不是 10 的整数倍，却同样不可区分。
 *    故只能逐个实测，不要试图总结规律。
 *
 *    已实测可用的分离器样本（§1.4-6 有表，fixtures 已覆盖）：
 *      -60.6 / -69.8 / 134.6 / 60.6 / 300.6
 *    且测试把「本样本是否真有区分力」本身也写成断言——前提若变会立刻红。
 *
 *    BigDecimal 是十进制精确运算，-60.6 → -6.06 精确无误差，
 *    最后 toDouble() 时才做一次正确的舍入。
 *
 * ⚠️ 反例样本（务必记住，§1.4-6）：PORT-1-1-256 的
 *    input-power = -60.0（dBm，【不缩放】）与
 *    infiber-absolute-atten = 60.0（0.1dBm → 6.0 dBm，【要缩放】）
 *    数值恰好相等纯属快照巧合，两者是不同物理量（功率 vs 衰减）。
 *    任何"统一 parseDecimal 后再比较"的实现必然出错。
 */
package com.nmlite.southbound.parse

import java.math.BigDecimal

/**
 * 单位归一化助手。
 *
 * 全部方法对【无法解析的输入】返回 null，不抛异常——
 * 这是契约约束 3 的要求：未知取值不得让新固件击穿引擎。
 * 调用方拿到 null 后应记入 missingPaths，而不是当成 0 或 -60.0。
 */
internal object UnitNormalizer {

    /** 0.1dBm 的缩放位数：÷10 即小数点左移 1 位。 */
    private const val TENTH_DBM_SHIFT = 1

    /**
     * 解析【0.1dBm】类型的叶子（thresholds 的 high/low-threshold-val，以及 4 个 atten 叶），
     * 归一化为 dBm。
     *
     * 实现走 BigDecimal.movePointLeft(1)，【不】先转 Double 再除：
     * 134.0 → 13.4 无法用二进制浮点精确表示，先转 Double 会带误差。
     *
     * @return dBm 值；输入为空白或非十进制数时返回 null。
     */
    fun tenthDbmToDbm(raw: String?): Double? = decimal(raw)?.movePointLeft(TENTH_DBM_SHIFT)?.toDouble()

    /**
     * 解析【已经是 dBm】的叶子（input-power/output-power 的 instant/min/max）。
     *
     * 刻意与 [tenthDbmToDbm] 分开：两者单位不同，共用入口正是 §1.4-6 警告的陷阱。
     */
    fun dbm(raw: String?): Double? = decimal(raw)?.toDouble()

    /**
     * 解析无量纲十进制（温度 instant、相对衰耗以外的普通数值）。
     * 温度是模型里唯一非 dBm 的度量，字段名已标注 C；此处不做任何缩放。
     */
    fun plainDouble(raw: String?): Double? = decimal(raw)?.toDouble()

    /** interval（纳秒）。样本 900000000000 = 900s = 15min。非整数返回 null。 */
    fun nanos(raw: String?): Long? {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty()) return null
        return t.toLongOrNull()
    }

    /**
     * 十进制解析的唯一入口。
     *
     * 用 [BigDecimal] 的【字符串构造器】而非 BigDecimal.valueOf(Double)：
     * 后者要先经过 Double，等于把本类要避免的误差提前引入。
     * 科学计数法（"1.0E2"）由构造器原生支持，不需要额外分支。
     */
    private fun decimal(raw: String?): BigDecimal? {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty()) return null
        return try {
            BigDecimal(t)
        } catch (_: NumberFormatException) {
            // 设备返回了非数值（如空元素、占位符）——不抛异常，交由调用方记缺少
            null
        }
    }
}
