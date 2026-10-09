/*
 * NMLite — mock-device
 * 模拟 NETCONF 设备的对端（开发/测试用）
 *
 * 签名已冻结：southbound 的传输测试与 app 的演示模式立刻能引用它。
 * 实现分布在同包下的几个文件里：
 *   - Framing.kt             RFC6242 的两种 framing（纯函数编解码 + 增量解码器）
 *   - NetconfXml.kt          mock 内部的 DOM 读写（解析/序列化/message-id 回显）
 *   - SubtreeFilter.kt       RFC6241 §6.4.1 子集过滤（按真实设备的能力边界裁剪）
 *   - ResponseRules.kt       `responses` 的匹配规则（脚本化错误分支）
 *   - EditMerge.kt           edit-config 的 merge/replace/create/delete/remove
 *   - MockDeviceProtocol.kt  协议侧状态机（hello / get / edit-config / confirmed-commit）
 *   - MinaMockDevice.kt      MINA SSHD 服务端 + `netconf` subsystem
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
     *
     * ⚠️ 实现定义的规则（详见 [ResponseRules] 说明）——按 Map 迭代顺序取第一条命中：
     *   - `tag:<name>`      按 `<rpc>` 下第一条操作元素的 localName 匹配（如 `tag:get`）
     *   - `filter:<text>`   只在 `<filter>` 子树里匹配（如 `filter:<components/>`）
     *   - `exact:<xml>`     RPC 原文完全相等
     *   - `raw:<text>`      同裸 key，但回复**原样发出**（不改 message-id，用于测客户端校验）
     *   - 其它 / 裸 key     整条 RPC 原文包含该子串（如 `confirmed`、`<edit-config`）
     *
     * 值的两种形态：根元素是 `<rpc-reply>` 的按完整回复发出（只回显 message-id）；
     * 其它值视为 data 片段，包成 `<rpc-reply><data>…</data></rpc-reply>`，
     * 且当请求是 `<get>`/`<get-config>` 时**子树 filter 会真实生效**。
     */
    val responses: Map<String, String> = emptyMap(),
    /** 默认回复（无匹配时用；也用于未实现的操作）。 */
    val defaultResponse: String = DEFAULT_OK,
    /**
     * 初始数据存储（`<data>` 的子节点 XML，如 `<components>…</components>`）。
     *
     * ⚠️ 这是对冻结签名的**追加**（在末尾、带默认值，既有字段的顺序与类型不变）：
     *    `<get>` 要能回读、`edit-config`+`commit` 要能改到东西、§4.6 的
     *    "confirmed-commit 超时回滚"要有可观测对象，就必须有一份可变的数据存储。
     *    没有它，写路径只能验证"设备回了 ok"，验证不了"设备状态真的变了/真回滚了"。
     */
    val dataXml: String? = null,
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

    /**
     * 迄今收到的客户端 hello 原文（按到达顺序）。
     *
     * ⚠️ 追加项（带默认实现，不改变上面已冻结的成员）：客户端是否通告 `base:1.1`
     *    决定了后续用分块 framing 还是 `]]>]]>` —— 这是最容易"两边各自以为自己
     *    协商好了"的地方，必须能从设备侧断言。
     */
    val receivedHellos: List<String> get() = emptyList()
}

/**
 * 启动一个模拟 NETCONF 设备。
 *
 * 实现要点（细节见各文件头部注释）：
 *  - MINA SSHD 的**服务端**（SshServer），注册 `netconf` **subsystem**
 *    （NETCONF over SSH 走 subsystem，不是 shell —— RFC6242 §3）
 *  - RFC6242 分块 framing 的解码与编码（**回复也分块**），hello 阶段用 `]]>]]>`
 *  - hello/capabilities 交换（含 session-id；双方都通告 base:1.1 才切分块）
 *  - `<get>`/`<get-config>` 子树过滤、`<edit-config>` candidate + confirmed-commit
 *  - 记录每个收到的 RPC 原文供断言（见 [MockDeviceHandle.receivedRpcs]）
 *  - `port = 0` 时返回系统分配的实际端口（并发测试需要，避免端口冲突）
 *
 * ⚠️ 用完必须 [MockDeviceHandle.close]（关闭监听 socket 与定时器）。
 *    测试里建议 `startMockDevice(...).use { dev -> ... }`。
 */
fun startMockDevice(config: MockDeviceConfig = MockDeviceConfig()): MockDeviceHandle =
    MinaMockDevice(config).also { it.start() }

