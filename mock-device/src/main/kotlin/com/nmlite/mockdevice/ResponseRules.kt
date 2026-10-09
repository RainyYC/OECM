/*
 * NMLite — mock-device / 响应脚本
 * 把 `MockDeviceConfig.responses` 的 key 解释成**匹配规则**，value 解释成**回复**。
 *
 * 为什么需要脚本化响应（而不是只实现协议）：
 *   传输层要做的是"异常路径"——rpc-error、confirmed-commit 被拒、message-id 不匹配、
 *   报文被截断……这些在真机上要靠"故意写错"来触发，成本高且不可重复。
 *   响应脚本把"设备侧怎么答"变成配置项，客户端就可以对这些路径写确定性断言。
 *
 * 规则语法（key）——按 `responses` 的迭代顺序取**第一条命中**：
 *
 *   tag:<name>        第一条操作元素的 localName 等于 <name>（如 `tag:get`）
 *   filter:<text>     仅当 `<filter>` 子树里含 <text>（如 `filter:<components/>`；
 *                     匹配前会去掉 xmlns 声明，所以写 `<components/>` 就够了）
 *   contains:<text>   整条 RPC 原文含 <text>（等价于裸 key）
 *   <text>            裸 key：整条 RPC 原文含 <text>（如 `<edit-config`、`confirmed`）
 *   exact:<xml>       RPC 原文（去首尾空白后）与之完全相等
 *   raw:<text>        同上匹配，但**回复原样发出**：不改写 message-id、不包装
 *
 * ⚠️ `raw:` 的存在理由：其它规则都会把 message-id 回显成设备端收到的那个（真机行为）。
 *    要测"客户端是否校验 message-id"，就必须有一个能故意回错 id 的口子。
 *
 * 回复（value）的两种形态：
 *   ① 完整回复：根元素是 `<rpc-reply>`（或带 XML 声明）→ 原样发出，只回显 message-id；
 *   ② data 片段：其它情况 → 视为设备数据，包成
 *      `<rpc-reply message-id="…"><data>…</data></rpc-reply>`；
 *      若请求是 `<get>`/`<get-config>` 且带子树 filter，**filter 会真实生效**。
 */
package com.nmlite.mockdevice

internal class ResponseRules(private val responses: Map<String, String>) {

    /** 命中的规则。 */
    data class Match(
        /** 命中的 key（诊断用）。 */
        val rule: String,
        /** 配的回复原文。 */
        val value: String,
        /** true = 原样发出（不改 message-id、不包装）。 */
        val verbatim: Boolean,
    )

    private enum class Kind { RAW, EXACT, TAG, FILTER, CONTAINS }

    /**
     * @param rpcXml 收到的 RPC 原文（trim 后）
     * @param operation `<rpc>` 下第一个元素的 localName（解析失败时为 null）
     * @param filterXml `<filter>` 的子节点原文（无 filter 时为 null）
     */
    fun match(rpcXml: String, operation: String?, filterXml: String?): Match? {
        for ((key, value) in responses) {
            val (kind, text) = parse(key)
            val hit = when (kind) {
                Kind.RAW, Kind.CONTAINS -> rpcXml.contains(text)
                Kind.EXACT -> rpcXml.trim() == text.trim()
                Kind.TAG -> operation != null && operation == text.trim()
                Kind.FILTER -> filterXml != null && normalizeFilter(filterXml).contains(text)
            }
            if (hit) return Match(key, value, kind == Kind.RAW)
        }
        return null
    }

    private fun parse(key: String): Pair<Kind, String> {
        val prefixes = listOf(
            "raw:" to Kind.RAW,
            "exact:" to Kind.EXACT,
            "tag:" to Kind.TAG,
            "filter:" to Kind.FILTER,
            "contains:" to Kind.CONTAINS,
        )
        for ((prefix, kind) in prefixes) {
            if (key.startsWith(prefix)) return kind to key.removePrefix(prefix)
        }
        return Kind.CONTAINS to key
    }

    /**
     * `filter:` 匹配前先去掉 xmlns 声明。
     *
     * 为什么需要：`<filter>` 的子元素是从 RPC 里解析出来的 DOM 节点，序列化时会**显式**
     * 补上它继承的命名空间（如 `<components xmlns="urn:ietf:params:xml:ns:netconf:base:1.0"/>`），
     * 于是配置里写 `filter:<components/>` 会匹配不上——而这恰恰是最自然的写法。
     * 这里只做匹配用的文本归一化，不改变报文本身。
     */
    private fun normalizeFilter(xml: String): String =
        xml.replace(Regex("""\s+xmlns(:\w+)?="[^"]*""""), "")

    companion object {
        /** 判定一个回复值是否为"完整回复"（而不是 data 片段）。 */
        fun isFullReply(value: String): Boolean {
            val stripped = value.trim().replace(Regex("^<\\?xml[^>]*\\?>\\s*"), "")
            return stripped.startsWith("<rpc-reply")
        }
    }
}
