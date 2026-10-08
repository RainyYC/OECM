/*
 * NMLite — southbound / parse
 * missingPaths 收集器
 *
 * ⚠️ 为什么单独一个类，而不是到处 mutableSetOf + 手写拼串：
 *    README-P1 §2 明确规定键的唯一构造入口是 MissingPathKey.of()，理由是
 *    "双方各自拼串就等于解耦点失效，且 of() 会拒绝空值与含分隔符的输入"。
 *    把记录动作收进本类后，解析代码里不存在任何字符串拼接构造键的机会——
 *    拼串被物理上排除，而不是靠自觉。
 *
 * ⚠️ 语义边界（§13.1-2，本阶段最危险的失效模式）：
 *    本类只接收【节点不存在】或【取值无法表达】两种情形。
 *    【绝对不得】因为"值看起来像哨兵值"（-60.0）而调用它——
 *    -60.0 是真实测量值"无光"，记成缺失会让检查项 3 永远判不出异常。
 *    因此本类没有任何"值是否可疑"的判断逻辑：它不接收值，只接收路径。
 */
package com.nmlite.southbound.parse

import com.nmlite.southbound.model.MissingPathKey
import com.nmlite.southbound.model.MissingPaths

/**
 * 一次解析过程中的缺失路径累积器。
 *
 * 非线程安全——按次使用（每次 parseXxx 新建一个），不跨调用共享（契约约束 2：无状态）。
 */
internal class MissingTracker {

    private val keys = LinkedHashSet<MissingPathKey>()

    /**
     * 记录一次缺失。
     *
     * @param componentName 组件名 / 端口名；对交叉 link 取 list key(src-port)，
     *                      对告警取 resource。不得为空白（of() 会拒绝）。
     * @param leafPath 叶路径常量（见 [LeafPaths]），【不含 /instant】。
     *
     * ⚠️ 空白组件名不记缺失也不抛异常：
     *    解析器不得因为设备少返一个 name 就让 652KB 响应整体作废（契约约束 3）。
     *    这类"连主体都定位不到"的缺失无法表达为合法键，只能放弃记录；
     *    如实放弃好过用假键污染集合（假键会让检查项的 DATA_MISSING 定位到不存在的对象）。
     */
    fun record(componentName: String?, leafPath: String) {
        val comp = componentName?.trim().orEmpty()
        if (comp.isEmpty()) return
        if (leafPath.isBlank()) return
        // 拼串只发生在这里（经由 MissingPathKey.of 的唯一入口），其余代码只传常量。
        keys += MissingPathKey.of(comp, leafPath)
    }

    fun toSet(): MissingPaths = keys.toSet() // 防御性拷贝：调用方拿到后不可再改
}
