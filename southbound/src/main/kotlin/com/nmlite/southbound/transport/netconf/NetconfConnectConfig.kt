/*
 * NMLite — southbound / transport / netconf
 * NETCONF over SSH 的连接参数
 *
 * ⚠️⚠️ 【本类型含凭据，是核心内部类型】
 *    §6.2 要求"插件结构上不得持有连接与凭据"。故：
 *      - 本类型**不得**出现在 plugin-api 的任何签名里；
 *      - 插件只能拿到不透明的 DeviceRef，凭据由核心（host 的凭据库 + session）解析；
 *      - 本类型经 NetconfSshTransport 构造器传入，用完即由会话持有，不外泄。
 *
 * ⚠️ 再次强调边界：这是"不递刀"，不是安全边界。同进程代码无法被阻止访问内存
 *    （SecurityManager 自 Java 17 弃用、18 起默认禁用）。真正的凭据防线在进程外：
 *    §9.2 最小权限账号 / §9.7 纳管白名单 / §9.8 读写分级。
 */
package com.nmlite.southbound.transport.netconf

/**
 * @param host 设备地址（来自纳管白名单内的设备档案，不写死在代码里）
 * @param port NETCONF over SSH 端口。§1.2 实测为 830（SSH 22 是另一个口）
 * @param username 设备账号。§9.2 建议为管理面单独申请最小权限账号，不要用 root
 * @param password 口令。经环境变量/凭据库注入，**不落文档、不落配置文件**
 * @param connectTimeoutMillis 建连超时
 * @param idleTimeoutMillis 空闲超时
 *   ⚠️ **[待验] §11 C1**：真机的空闲踢出时间未探明，此处为保守默认值。
 *      未探明前不得当成实测事实引用；会话层应把它做成可配置项。
 */
data class NetconfConnectConfig(
    val host: String,
    val port: Int = DEFAULT_PORT,
    val username: String,
    val password: String,
    val connectTimeoutMillis: Long = 10_000,
    val idleTimeoutMillis: Long = 300_000,
) {
    init {
        require(host.isNotBlank()) { "host 不得为空" }
        require(port in 1..65535) { "port 非法：$port" }
        require(username.isNotBlank()) { "username 不得为空" }
    }

    /**
     * ⚠️ 刻意覆写 toString 以**遮蔽口令**：否则一条 println/日志就会泄漏凭据，
     *    而 §9.2 要求"日志脱敏在日志框架层实现"——这里做的是最后一道兜底，
     *    不能替代日志层的脱敏（调用点漏一处即泄漏，故两道都要有）。
     */
    override fun toString(): String =
        "NetconfConnectConfig(host=$host, port=$port, username=$username, password=***)"

    companion object {
        /** §1.2 实测：NETCONF over SSH 用 830（不是 SSH 的 22）。 */
        const val DEFAULT_PORT = 830
    }
}
