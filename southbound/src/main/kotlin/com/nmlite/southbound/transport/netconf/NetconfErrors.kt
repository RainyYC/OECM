/*
 * NMLite — southbound / transport / netconf
 * 传输层的异常分类
 *
 * ⚠️ 【为什么要分成四类，而不是一个 `NetconfException`】
 *    上层（会话仲裁、检查引擎）对它们的处置**完全不同**：
 *
 *    | 异常 | 含义 | 上层的正确动作 |
 *    |---|---|---|
 *    | [NetconfConnectException] | 连不上（网络/凭据/subsystem 未注册） | 该设备降级，不要重试到天荒地老 |
 *    | [NetconfTransportException] | 连上了但连接坏了（断开/写失败） | 重连；**写路径不得自动重放** |
 *    | [NetconfTimeoutException] | 在等回复，但超时 | 可能是设备慢，也可能是假死；写路径要按"结果未知"处理 |
 *    | [NetconfRpcErrorException] | 设备**明确拒绝**了这次 RPC | 不该重试——重复发同一个被拒的报文只是重复被拒 |
 *
 *    合并成一种的代价是：上层只能靠解析 message 字符串来区分，而那是错的源头。
 *
 * ⚠️ 特别注意 [NetconfRpcErrorException] 与其余三类的**本质**区别：
 *    前者是"设备好好地回答了我，答案是不行"（协议成功、语义失败）；
 *    后三者是"我没能完成这次对话"。§9.1 的审计里，前者要记设备给的 error-tag，
 *    后者要记"结果未知"——尤其写路径：超时后设备可能已经执行了。
 */
package com.nmlite.southbound.transport.netconf

/** 建连失败：TCP/SSH 握手、认证、subsystem 打开任一环节失败。 */
class NetconfConnectException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** 连接层故障：已建连但读写失败、或设备关闭了会话。 */
class NetconfTransportException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** 等待设备回复超时（**结果未知**：设备可能已经执行了这条 RPC）。 */
class NetconfTimeoutException(message: String) : Exception(message)
