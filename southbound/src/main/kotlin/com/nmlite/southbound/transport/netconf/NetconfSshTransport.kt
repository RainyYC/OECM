/*
 * NMLite — southbound / transport / netconf
 * NETCONF over SSH 传输实现（§8）
 *
 * §8 指定的技术栈：Apache MINA SSHD + RFC6242 chunked framing + hello/message-id。
 * 协议面窄：hello/capabilities 交换、subtree get、edit-config、candidate + confirmed-commit。
 *
 * ⚠️ 本文件当前是**接缝（seam）**：签名已冻结，实现由传输层成员填充。
 *    冻结签名的原因是 app 启动层需要立刻能引用它——否则两条工作线互相阻塞。
 */
package com.nmlite.southbound.transport.netconf

import com.nmlite.southbound.transport.NetconfTransport
import com.nmlite.southbound.transport.Reply
import com.nmlite.southbound.transport.Rpc

/**
 * 基于 Apache MINA SSHD 的 NETCONF 传输。
 *
 * ⚠️ 实现要点（详见 §8 与 §1.4，均为实测事实，不是推测）：
 *  - **RFC6242 chunked framing**：`\n#<len>\n<chunk>`，以 `\n##\n` 结束
 *  - **hello/capabilities 交换**：客户端先发 hello，读设备 hello 与 session-id
 *  - **message-id 管理**：每个 RPC 递增；**审计需要它**（§9.1 的 who 三要素之一）
 *  - **成功 `<get>` 回复无 `<ok/>`**（`<ok/>` 是 edit-config 的回复）；
 *    无 `rpc-error` 即成功——据 `<ok/>` 判成功会永远判失败
 *  - **只支持 subtree 过滤**；不支持 XPath；**不支持叶子值过滤**
 *  - **写路径**：candidate + confirmed-commit，报文必须是**空** `<confirmed/>`；
 *    写 `<confirmed>true</confirmed>` 会报 `Invalid empty value length 4`（§4.6 实测）
 *  - 自动重连、交叉增删查、端口查询
 *
 * ⚠️ 不用它做逐口 RPC：§4.8 实测 284 口逐口过滤外推 P95 640s（10.7 分钟）。
 *    检查路径只允许一次全量 get。
 *
 * @param config 连接参数（含凭据，核心内部类型，见 [NetconfConnectConfig] 的说明）
 */
class NetconfSshTransport(
    private val config: NetconfConnectConfig,
) : NetconfTransport {

    override val protocol: String get() = PROTOCOL

    override suspend fun rpc(request: Rpc): Reply {
        TODO("传输层实现：MINA SSHD + RFC6242 framing + hello/message-id")
    }

    override fun close() {
        TODO("传输层实现：关闭 SSH 会话与客户端")
    }

    companion object {
        const val PROTOCOL = "netconf-ssh"
    }
}
