/*
 * OECM — southbound-model
 * §13.2 / §15：missingPaths 键格式契约
 *
 * ⚠️ 这是【模型的一部分，不是实现细节】。
 *    纯叶路径无法区分"哪个组件缺字段"，纯组件名无法区分"缺哪个字段"。
 *
 *    它同时是 A（解析器）与 B（fixtures + 断言）的解耦点：
 *    两人对键格式的理解必须完全一致，否则测试会互相摩擦。
 *    故把格式固化为【唯一构造函数】，双方都只能通过它生成 / 比对键，
 *    而不是各自手写字符串拼接。
 */
package com.oecm.southbound.model

/**
 * missingPaths 的键：`"componentName|leafPath"`。
 *
 * 例：`"PORT-1-1-SR1|optical-port/state/input-power"`
 *
 * 语义边界（必须分清）：
 *  - 命中 missingPaths  ⟺ 该叶【本次未返回】（节点不存在）
 *  - 未命中但值为 -60.0 ⟺ 叶【存在且返回了真实测量值】"无光"，不是缺失
 *
 * ⚠️ 这是本阶段最危险的失效模式：两种错法都不会抛异常，只会静默给出相反结论。
 */
@JvmInline
value class MissingPathKey private constructor(
    val value: String,
) {
    override fun toString(): String = value

    companion object {
        /** 键分隔符。选 `|` 是因为它不出现在组件名与叶路径中。 */
        const val SEPARATOR: Char = '|'

        /** 唯一合法的构造入口。 */
        fun of(
            componentName: String,
            leafPath: String,
        ): MissingPathKey {
            require(componentName.isNotBlank()) { "componentName 不得为空" }
            require(leafPath.isNotBlank()) { "leafPath 不得为空" }
            require(!componentName.contains(SEPARATOR)) {
                "componentName 不得含分隔符 '$SEPARATOR'：$componentName"
            }
            require(!leafPath.contains(SEPARATOR)) {
                "leafPath 不得含分隔符 '$SEPARATOR'：$leafPath"
            }
            return MissingPathKey("$componentName$SEPARATOR$leafPath")
        }

        /**
         * 从已有字符串解析。仅用于测试断言与外部数据校验；
         * 生产路径应当用 [of] 构造，避免手写拼串。
         * 格式非法返回 null（不抛异常——避免解析外部数据时崩溃）。
         */
        fun parseOrNull(raw: String): MissingPathKey? {
            val i = raw.indexOf(SEPARATOR)
            if (i <= 0 || i >= raw.length - 1) return null
            return MissingPathKey(raw)
        }
    }
}

/** missingPaths 集合的语法糖。 */
typealias MissingPaths = Set<MissingPathKey>
