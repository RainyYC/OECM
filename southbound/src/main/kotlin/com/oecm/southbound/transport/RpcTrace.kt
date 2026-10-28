/*
 * OECM — southbound
 * NETCONF **原始报文**的旁路钩子（往返报文 = DEBUG 级别）
 *
 * ============================================================================
 * 【★ 为什么钩子在这一层（而不是会话层）—— 这是一次真实的缺陷修正】
 *
 *   第一版把它挂在 `session` 的 `TransportNetconfSession.rpc`，部署到真机后
 *   **一条报文都没打出来**。根因：那条路径只服务**会话**（写通道、哨兵），
 *   而**读路径**（`NetconfSnapshotLoader.step()`、交叉连接的 `loadCrossLinks`）
 *   拿到的是 `NetconfTransport`，直接调 `transport.rpc(...)`，从不经过会话对象。
 *
 *   ⇒ 真正的唯一收口点是**物理往返**那一处：
 *       `NetconfSshTransport.rpcLocked` → `NetconfSessionProtocol.rpc(xml, idleTimeout)`
 *   读写两条路都要经过它；而"只读重试的每一次"也都在这里（见 [Event] 的说明）。
 *
 *   ⚠️ 只测会话路径的用例**永远抓不到**这类缺陷——所以本模块的回归网必须走
 *      `NetconfSnapshotLoader` 的读路径（见 `RpcTraceReadPathTest`）。
 *
 * ============================================================================
 * 【零开销：没开 DEBUG 时只多一次 volatile 读】
 *
 *   [sink] 为 null（缺省）时，传输层**不做任何**额外工作：
 *   不取 `request.xml`、不计时、不拼字符串。上报一次 652KB 报文的拼接，
 *   即便随后被级别过滤掉，代价也已经付了。
 *
 * ============================================================================
 * 【字段：为什么没有 sessionId】
 *
 *   southbound **不知道**会话 id（那是 session 模块的概念）；要在同一行里带上它
 *   得跨协程/跨层传递，代价大于收益。§9.1 的对账真正需要的是
 *   **message-id + 对端（peer）**，两者都在 [Event] 里。
 *
 * ============================================================================
 * 【失败也必须留痕】
 *
 *   设备没回 / 传输报错时，"报文层面"什么都没有 —— 而那正是最需要看原始报文的时候。
 *   ⇒ 抛异常前先发一条 [Direction.OUT] 且带 [Event.error] 的事件
 *     （**没有** IN 事件：没有回复就是没有回复，不编一个空回复）。
 *   ⚠️ 本钩子**不改变** `rpc(...)` 的异常语义与返回值：它只观察，不干预。
 *
 * ============================================================================
 * 【不做解析】
 *
 *   message-id 用手写扫描从报文里抠（不用正则：正则字面量里 `["'](` 这类形状会被
 *   本仓"面板没有 markdown 渲染器"的结构测试判成 markdown 链接）。
 *   这里的定位是**旁路观测**：解析整棵树既慢，又会在报文畸形时抛出新异常——
 *   一条调试日志把生产请求搞挂，是本仓最不能接受的那类事故。
 * ============================================================================
 */
package com.oecm.southbound.transport

import java.time.Instant

/** 原始报文旁路（见文件头的三条约束）。 */
object RpcTrace {

    /** 报文方向：OUT = 我们发出去的；IN = 设备回来的。 */
    enum class Direction { OUT, IN }

    /**
     * 一次**物理往返**的报文事件。
     *
     * @param peer 对端 `host:port`（southbound 眼里"是谁"）—— 不含 sessionId，见文件头
     * @param xml 原始报文（**不做任何改写**：要能拿去和抓包对）
     * @param bytes `xml` 的 UTF-8 字节数（不是字符数：现场比对抓包时按字节）
     * @param elapsedMs 仅 [Direction.IN] 有值（从发出到收回的墙钟）
     * @param error 仅"发出后失败"的 [Direction.OUT] 可能非空：`<异常类名>: <message>`。
     *   ⚠️ 这种情况下**不会**有对应的 IN 事件（没有回复就是没有回复）。
     */
    data class Event(
        val direction: Direction,
        val peer: String,
        val messageId: String?,
        val xml: String,
        val bytes: Int,
        val elapsedMs: Long?,
        val at: Instant,
        val error: String? = null,
    )

    /**
     * 回调出口：`null` = 未启用（缺省）。
     *
     * ⚠️ `@Volatile`：由启动线程装、由各设备 I/O 线程读（一次写、多次读）。
     */
    @Volatile
    var sink: ((Event) -> Unit)? = null

    /**
     * 从报文里抠 message-id（抠不到就是 null，**不抛异常**）。
     *
     * ⚠️ 手写扫描而不是正则（见文件头最后一段）。
     * ⚠️ 不去解析整棵树（旁路观测不许有把生产请求搞挂的机会）。
     */
    fun messageIdOf(xml: String): String? {
        val at = xml.indexOf(KEY)
        if (at < 0) return null
        var i = at + KEY.length
        while (i < xml.length && (xml[i].isWhitespace() || xml[i] == '=')) i++
        if (i >= xml.length) return null
        val quote = xml[i]
        if (quote != '"' && quote != '\'') return null
        val end = xml.indexOf(quote, i + 1)
        if (end <= i + 1) return null
        return xml.substring(i + 1, end)
    }

    private const val KEY: String = "message-id"
}
