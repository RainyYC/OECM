/*
 * OECM — session
 * NETCONF **原始报文**的旁路钩子（往返报文 = DEBUG 级别）
 *
 * ============================================================================
 * 【为什么钩子必须在 session 内部，而不是 app/host】
 *
 *   `session` 模块**不依赖** host（只依赖 plugin-api / southbound-model / southbound）。
 *   而"一次 RPC 一次往返"这件事的**唯一收口点**是
 *   [TransportNetconfSession.rpc]（它包着 `transport.rpc(request)`）。
 *   ⇒ 钩子只能在这里；同时也正好是唯一不会漏的地方：
 *      任何绕开它去调传输层的代码，等于绕开整个会话生命周期（本仓没有那种路径）。
 *
 * ============================================================================
 * 【零开销：没开 DEBUG 时只多一次 volatile 读】
 *
 *   [sink] 为 null（缺省）时，[TransportNetconfSession.rpc] **不做任何**额外工作：
 *   不取 `request.xml`、不计时、不拼字符串。这是刻意的——
 *   上报一次 652KB 的报文拼接，即便随后被级别过滤掉，代价也已经付了。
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
 *   message-id 只用一条正则从根元素属性里抠（`message-id="..."` 或 `message-id='...'`）。
 *   这里的定位是**旁路观测**，解析整棵树既慢又会在报文畸形时抛出新的异常——
 *   一条调试日志把生产请求搞挂，是本仓最不能接受的那类事故。
 * ============================================================================
 */
package com.oecm.session

import java.time.Instant

/** 原始报文旁路（见文件头的三条约束）。 */
object RpcTrace {

    /** 报文方向：OUT = 我们发出去的；IN = 设备回来的。 */
    enum class Direction { OUT, IN }

    /**
     * 一次报文事件。
     *
     * @param xml 原始报文（**不做任何改写**：要能拿去和抓包对）
     * @param bytes `xml` 的 UTF-8 字节数（不是字符数：现场比对抓包时按字节）
     * @param elapsedMs 仅 [Direction.IN] 有值（从发出到收回的墙钟）
     * @param error 仅"发出后失败"的 [Direction.OUT] 可能非空：`<异常类名>: <message>`。
     *   ⚠️ 这种情况下**不会**有对应的 IN 事件（没有回复就是没有回复）。
     */
    data class Event(
        val direction: Direction,
        val deviceId: String,
        val sessionId: String,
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
     * ⚠️ `@Volatile`：由启动线程装、由各设备 I/O 线程读。用锁或 AtomicReference
     *    在这里没有任何收益（读多写一次），而 volatile 读的代价可以忽略。
     */
    @Volatile
    var sink: ((Event) -> Unit)? = null

    /**
     * 从报文里抠 message-id（只认根元素的属性；抠不到就是 null，**不抛异常**）。
     *
     * ⚠️ 手写扫描而不是正则：正则字面量里 `["'](` 这种形状会被"面板没有 markdown 渲染器"的
     *    结构测试当成 markdown 链接（本仓既有约定，见 MarkerWhitelistScanTest）；
     *    而这里本来就只需要"找键 → 跳等号 → 取同引号之间的内容"三步，正则并没有更清楚。
     * ⚠️ 不去解析整棵树（旁路观测不许有把生产请求搞挂的机会）。
     */
    fun messageIdOf(xml: String): String? {
        val at = xml.indexOf(KEY)
        if (at < 0) return null
        var i = at + KEY.length
        // 跳过空白与等号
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
