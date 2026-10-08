/*
 * NMLite — southbound
 * NETCONF 传输抽象（§5.1 / §8）
 *
 * ⚠️ 这是「无设备开发」的关键抽象（§5.1）：
 *    把 NETCONF 传输抽象为接口后，解析器/检查项/判据逻辑的单测可注入 fake transport，
 *    返回 §4 样本或按 §3 模型手写的响应 → 【无需设备即可完成全部解析与判据开发】。
 *
 * ⚠️ 生产路径只走 SSH（§5.2）。mock 仅是测试替身。
 */
package com.nmlite.southbound.transport

/**
 * NETCONF 单次 RPC 的请求。
 *
 * ⚠️ filter 策略分工（§2，三种用法不得混用）：
 *  1. 枚举端口 = 一次全量 subtree get（<components/>），客户端按 name 前缀过滤
 *  2. 执行检查 = 在同一份全量响应上由客户端评估【全部】检查项，【禁止逐口 RPC】
 *  3. 按 key(name) 精确过滤 = 仅用于单对象操作
 *
 * ⚠️ 硬约束（§4.8 实测）：检查路径【只允许一次全量 get】。
 *    284 口逐口 RPC 外推中位 ~100s、P95 ~640s（10.7 分钟），会压满设备 RPC 队列。
 */
data class Rpc(
    /** 完整 RPC 报文体（XML 字符串）。 */
    val xml: String,
    /** 逻辑名称，供日志与测试断言使用（如 "get-components-full"）。 */
    val label: String = "",
)

/**
 * RPC 回复。
 *
 * ⚠️ 设备行为边界（§1.4，全部实测）：
 *  - 成功 <get> 回复【无 <ok/>】（<ok/> 是 edit-config 的回复）；无 rpc-error 即成功
 *  - 只支持 subtree 过滤；不支持 XPath
 *  - 不支持叶子值过滤（列端口只能拉全量 + 客户端过滤）
 */
data class Reply(
    /** 完整回复 XML。 */
    val xml: String,
    /** 客户端侧耗时。 */
    val elapsedMillis: Long = 0,
) {
    /** 回复字节数——§4.8 实测全量响应约 652KB。 */
    val sizeBytes: Int get() = xml.toByteArray(Charsets.UTF_8).size
}

/**
 * 传输层接口。实现方：真实 SSH（生产）/ fake（单测）。
 */
interface NetconfTransport : AutoCloseable {
    /** 发起一次 RPC 并等待回复。 */
    suspend fun rpc(request: Rpc): Reply

    /** 传输协议标识（如 "netconf-ssh" / "fake"）。 */
    val protocol: String
}
