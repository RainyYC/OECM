/*
 * NMLite — mock-device
 * 模拟 NETCONF 设备的对端（开发/测试用）
 *
 * ⚠️ 本文件当前是**接缝（seam）**：签名已冻结，实现由 mock-device 成员填充。
 *    冻结签名的原因是 southbound 的传输测试与 app 的演示模式需要立刻能引用它——
 *    否则三条工作线互相阻塞。
 */
package com.nmlite.mockdevice

/** mock 设备的行为配置。 */
data class MockDeviceConfig(
    /** 监听端口。0 = 由系统分配随机端口（测试用，避免端口冲突）。 */
    val port: Int = 0,
    /** 账号。 */
    val username: String = "mockuser",
    /** 口令。 */
    val password: String = "mockpass",
    /**
     * 响应脚本：RPC 标签或 filter 片段 → 回复 XML。
     * 具体匹配规则由实现决定，但必须支持"按 RPC 内容选择响应"，
     * 否则无法脚本化错误分支（如 rpc-error、confirmed-commit 拒绝）。
     */
    val responses: Map<String, String> = emptyMap(),
    /** 默认回复（无匹配时用）。 */
    val defaultResponse: String = DEFAULT_OK,
) {
    companion object {
        /** 最小合法 `<ok/>` 回复。 */
        const val DEFAULT_OK: String =
            """<?xml version="1.0" encoding="UTF-8"?>
<rpc-reply xmlns="urn:ietf:params:xml:ns:netconf:base:1.0" message-id="1">
  <ok/>
</rpc-reply>"""
    }
}

/**
 * 已启动的 mock 设备句柄。
 *
 * ⚠️ [receivedRpcs] 是测试断言的关键：它让测试能验证**客户端发出的报文形态**，
 *    而不只是"客户端收到了什么"。§4.6 的实测约束（confirmed-commit 必须是
 *    **空** `<confirmed/>`）只有靠它才能验证——服务端看到的是客户端真实发出的字节。
 */
interface MockDeviceHandle : AutoCloseable {
    val host: String
    val port: Int
    val username: String
    val password: String

    /** 迄今收到的 RPC 原文（按到达顺序）。 */
    val receivedRpcs: List<String>

    /** 清空接收记录（便于分阶段断言）。 */
    fun clearReceived()
}

/**
 * 启动一个模拟 NETCONF 设备。
 *
 * ⚠️ 实现要点：
 *  - 用 MINA SSHD 的**服务端**（SshServer），注册 `netconf` subsystem
 *  - 按 RFC6242 实现 chunked framing 的**解码**（`\n#<len>\n<chunk>`，`\n##\n` 结束）
 *    与**编码**（回复也要分块）
 *  - 实现 hello/capabilities 交换（含 session-id）
 *  - 支持 `<get>` subtree、`<edit-config>`（candidate + confirmed-commit）
 *  - 记录每个收到的 RPC 原文供断言（见 [MockDeviceHandle.receivedRpcs]）
 *  - `port = 0` 时必须能拿到系统分配的实际端口（并发测试需要）
 */
fun startMockDevice(config: MockDeviceConfig = MockDeviceConfig()): MockDeviceHandle =
    TODO("mock-device 实现：MINA SSHD 服务端 + RFC6242 framing + NETCONF 协议侧行为")
