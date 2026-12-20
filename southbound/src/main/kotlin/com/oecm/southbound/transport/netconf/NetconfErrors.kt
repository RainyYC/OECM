/*
 * OECM — southbound / transport / netconf
 * 传输层的异常分类
 *
 * ⚠️ 【为什么要分成五类，而不是一个 `NetconfException`】
 *    上层（会话仲裁、检查引擎）对它们的处置**完全不同**：
 *
 *    | 异常 | 含义 | 上层的正确动作 |
 *    |---|---|---|
 *    | [NetconfHostKeyException] | 对端身份可疑（未知主机/密钥变更/指纹不符） | **停下核对**（按中间人处置），不要重试 |
 *    | [NetconfAuthException] | 对端身份**已核对**，但拒绝了这个用户名/口令 | **让用户改凭据**——地址、网络、账号三件事里只有一件错了 |
 *    | [NetconfConnectException] | 连不上（网络/端口/subsystem 未注册） | 该设备降级，不要重试到天荒地老 |
 *    | [NetconfTransportException] | 连上了但连接坏了（断开/写失败） | 重连；**写路径不得自动重放** |
 *    | [NetconfTimeoutException] | 在等回复，但超时 | 可能是设备慢，也可能是假死；写路径要按"结果未知"处理 |
 *    | [NetconfRpcErrorException] | 设备**明确拒绝**了这次 RPC | 不该重试——重复发同一个被拒的报文只是重复被拒 |
 *
 *    ⚠️ [NetconfAuthException] 与 [NetconfConnectException] **必须**分开（§9.7 的"输入用户名/口令"
 *    这条用户路径直接依赖它）：两者在界面上要说**不同的话**——"口令被拒"要人去改口令，
 *    "连不上"要人去查网络。混成一条的代价是**把一个必然可修的问题说成环境问题**，
 *    于是用户会去重试、去查防火墙，而真相只是他少打了一个字符。
 *
 *    合并成一种的代价是：上层只能靠解析 message 字符串来区分，而那是错的源头。
 *    最容易出事的一处是"主机密钥不匹配"与"连不上"混在一起：前者要停下来查是不是被劫持，
 *    后者要重试——**把前者当后者重试，等于反复把口令递给可疑的对端**。
 *
 * ⚠️ 特别注意 [NetconfRpcErrorException] 与其它的**本质**区别：
 *    它是"设备好好地回答了我，答案是不行"（协议成功、语义失败）；
 *    其余是"我没能完成这次对话"。§9.1 的审计里，前者要记设备给的 error-tag，
 *    后者要记"结果未知"——尤其写路径：超时后设备可能已经执行了。
 */
package com.oecm.southbound.transport.netconf

import java.nio.file.Path

/** 建连失败：TCP/SSH 握手、认证、subsystem 打开任一环节失败。 */
class NetconfConnectException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * ⚠️⚠️ 对端主机密钥**已经核对通过**，但它拒绝了这个用户名/口令。
 *
 * 为什么不并进 [NetconfConnectException]（那里原先就是这么写的）：
 * 那个异常的信息是"我没能完成这次对话"，调用方只能靠**解析异常类名或 message 字符串**
 * 才能猜出是不是口令问题 —— 而"靠字符串区分"正是本文件开头几行点名批评的做法
 * （把"身份可疑"当"连不上"重试，等于反复把口令递给可疑的对端；同理，把"口令错了"
 * 当"连不上"，等于让用户去查一个完全没坏的网络）。
 *
 * ★ 与 [NetconfHostKeyException] 的**顺序**很关键：本异常只在**主机密钥校验之后**才可能抛出。
 *   即：收到本异常，可以确定"口令递给的**就是**那台已核对的设备"，
 *   因此这条路径**不涉及中间人**，只是账号/口令不对。
 *
 * ⚠️ 本异常**不**继承 [NetconfConnectException]：传输层不会为它自动重连
 *   （同一个口令重试一次还是被拒，只会把账号推向锁定策略）。
 *
 * ⚠️ 消息里**不得**出现口令（也不得出现口令的散列）：它会被写进审计与界面。
 */
class NetconfAuthException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * ⚠️⚠️ 对端主机密钥未通过校验——**与"连不上/超时/认证失败"是不同的事件**。
 *
 * 独立成一个异常类型（而不是塞进 [NetconfConnectException] 的一句话）的理由：
 * 这三者的运维处置**完全不同**，而 MINA 会把它们都包成一条笼统的握手失败：
 *
 * | 现象 | 含义 | 处置 |
 * |---|---|---|
 * | 本异常 | 对端身份可疑（未知主机 / 密钥变更 / 指纹不符） | **按中间人处置**：核对带外指纹、查设备是否被换 |
 * | [NetconfConnectException] | 网络/端口/subsystem/口令 | 查网络与账号 |
 * | [NetconfTimeoutException] | 设备慢或假死 | 稍后重试、查设备负载 |
 *
 * ⚠️ 本异常**不**继承 [NetconfConnectException]：传输层不会为它自动重连/重试
 *    （重试一个身份可疑的对端没有意义，只会反复把口令递过去）。
 */
class NetconfHostKeyException(
    /** 目标主机与端口。 */
    val host: String,
    val port: Int,
    /** 对端实际出示的指纹（OpenSSH 风格，可与 `ssh-keygen -lf` 对照）。 */
    val fingerprint: String,
    /** 拒绝原因（未知主机 / 密钥变更 / 指纹不在白名单 / 信任库不可读）。 */
    val reason: String,
    /** 可直接粘进 known_hosts 的一行（已按 `[host]:port` 约定拼好）。 */
    val knownHostsLine: String,
    /** 该策略的信任载体（如 known_hosts 路径）。 */
    val trustStore: Path?,
    val policyDescription: String,
    cause: Throwable? = null,
) : Exception(
        hostKeyMessage(host, port, reason, fingerprint, knownHostsLine, trustStore, policyDescription),
        cause,
    )

/**
 * 构造 [NetconfHostKeyException] 的可读信息。
 *
 * ⚠️ 刻意是**顶层私有函数**而不是伴生对象里的方法：信息要在父类构造器调用里生成，
 *    而那里能用顶层函数（伴生成员在超类构造器里可见性有歧义）。
 *
 * ⚠️ 内容不只是"失败了"：它还给出**下一步怎么做**——运维在设备连不上时最缺的是这一句。
 *    包里带上对端指纹与一行可直接粘贴的 known_hosts 条目，把"配错格式"这一常见二次故障消掉。
 */
private fun hostKeyMessage(
    host: String,
    port: Int,
    reason: String,
    fingerprint: String,
    knownHostsLine: String,
    trustStore: Path?,
    policyDescription: String,
): String =
    buildString {
        append("⚠️ 对端主机密钥校验失败（不是超时，也不是认证失败）：$host:$port\n")
        append("  原因：$reason\n")
        append("  对端出示的指纹：$fingerprint\n")
        append("  策略：$policyDescription\n")
        append("  处置（任选其一）：\n")
        append("    1) 先与设备控制台/交付单核对指纹；确认无误后把下面这一行追加到 ")
        append(trustStore ?: "known_hosts")
        append("：\n       $knownHostsLine\n")
        append("    2) 或改用 HostKeyPolicy.Fingerprints(setOf(\"$fingerprint\"))\n")
        append("    3) 或改用 HostKeyPolicy.TrustOnFirstUse(<路径>)\n")
        append("  ⚠️ 若指纹与预期不符：不要写进信任库——先按中间人袭击处置（查路由/网关/设备）。\n")
        append("  仅开发/测试：HostKeyPolicy.InsecureAcceptAnyHostKey（不校验对端身份，会打 WARN）")
    }

/** 连接层故障：已建连但读写失败、或设备关闭了会话。 */
class NetconfTransportException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** 等待设备回复超时（**结果未知**：设备可能已经执行了这条 RPC）。 */
class NetconfTimeoutException(
    message: String,
) : Exception(message)
