/*
 * NMLite — host
 * 凭据存储 —— §9.2 的"不落文档、不落配置文件、内存中保存"
 *
 * ============================================================================
 * 【为什么凭据不能落在配置文件里】
 *
 * §9.2 原文："凭据不落文档、不落配置文件。经环境变量或凭据库注入，内存中加密保存，
 *           只用于建立会话。"
 *
 * 配置文件是**版本控制的对象**——它会进 git、进备份、进镜像快照。
 * 一旦凭据落配置，它就在这些地方各留一份副本，且每一份副本的生命周期都
 * **长于**这次部署。轮换一次凭据要追着所有副本改，而漏改一个 = 永久泄漏。
 * 这是"凭据管理"作为一门独立工程（Vault、AWS Secrets Manager 等）存在的根本原因，
 * 不是洁癖。
 *
 * 故本模块的凭据来源只有两类：
 *   1. **环境变量**（[fromEnvironment]）：进程启动时由部署系统注入，
 *      进程退出后即消失。适合开发与小规模部署。
 *   2. **凭据库回调**（[fromProvider]）：由核心在启动时调用一个
 *      `() -> Credential` 的回调，回调内部对接 Vault / 文件 secret / KMS 等，
 *      **本模块不关心**回调怎么实现——它只接收结果。适合生产。
 *
 * ============================================================================
 * ⚠️⚠️ 【再次声明：这是"不递刀"，不是安全边界】
 *
 * 同进程代码无法被阻止访问本对象持有的 [Secret]（见 Redactor.kt 的文件头注释）。
 * "内存中加密保存"（§9.2 原文）也无法改变这一点——密钥就在同一进程里。
 * 本模块的真正价值是：
 *   - 让凭据**不出现在配置文件 / 日志 / 审计 detail** 里（这些才是会留档的地方）
 *   - 让凭据的**生命周期与进程绑定**（进程退出，环境变量与内存一起消失）
 *
 * 真正的防线在进程外：§9.2 最小权限账号 / §9.7 白名单 / §9.8 读写分级。
 * ============================================================================
 */
package com.nmlite.host.security

import com.nmlite.host.security.Secret

/**
 * 一台设备的凭据（§9.1 接入信息：SSH 账号 + 密码）。
 *
 * ⚠️ 字段类型是 [Secret] 而非 String：
 *    - String 会自然出现在日志、堆栈、toString 里
 *    - Secret 的 toString 返回 [REDACTED]，且必须经 [Secret.revealForSessionUse] 取明文
 *
 * @param username 账号名。**不是**敏感到需要 Secret 包装的程度
 *                 （账号出现在审计 who 里是正常的，密码不是），
 *                 但仍建议调用方不要把它打进 debug 日志。
 * @param password 密码。**必须**是 Secret。
 * @param host     设备 IP / 主机名。非敏感（白名单校验需要它，见 AdmissionWhitelist）。
 */
data class DeviceCredential(
    val host: String,
    val username: String,
    val password: Secret,
) {
    init {
        require(host.isNotBlank()) { "凭据的 host 不得为空" }
        require(username.isNotBlank()) { "凭据的 username 不得为空" }
    }

    /** ⚠️ toString 必须覆盖：默认 data class 的 toString 会把 password 的... 其实不会， */
    /**    因为 Secret.toString 已是 [REDACTED]。但 username/host 仍会显示——这是有意的。 */
    override fun toString(): String = "DeviceCredential(host=$host, user=$username, password=$password)"
}

/**
 * 凭据存储 —— 进程级单例。
 *
 * ⚠️ 单例的原因：凭据必须有一个**唯一收口点**，让 [Redactor] 能在启动时
 *    把所有密码登记进来（机制 1：按值抹除）。若允许各模块各持一份，
 *    就等于回到"调用点脱敏"。
 *
 * ⚠️ 这个对象**不持久化**：进程重启即清空，凭据要重新注入。
 *    这正是 §9.2 想要的性质——凭据的生命周期不该超过进程。
 */
object CredentialStore {

    private val lock = Any()
    private val byHost = LinkedHashMap<String, DeviceCredential>()

    /**
     * 从环境变量注入一台设备的凭据。
     *
     * 约定环境变量名：
     *   `NMLITE_DEVICE_<HOST>_USERNAME` / `NMLITE_DEVICE_<HOST>_PASSWORD`
     * 其中 `<HOST>` 是 host 字符串中的 `.` 与 `:` 替换为 `_`、转大写。
     *
     * ⚠️ 为什么用拼名约定而不是一个 JSON：
     *    - JSON 凭据文件 = 又一份落盘的配置，违背 §9.2 的"不落配置文件"
     *    - 拼名约定让"凭据在环境里"这件事在 `env | grep` 上一目了然
     *    - 缺点：host 含特殊字符时命名会撞，本模块用简单替换 + 调用方自行确保唯一
     *
     * @return 注入成功则返回该凭据；环境变量缺失则返回 null（不报错——
     *         "该设备没配凭据"是合法状态，白名单与发现流程会处理）。
     */
    fun fromEnvironment(host: String): DeviceCredential? {
        val key = envKey(host)
        val user = env(key + "_USERNAME") ?: return null
        val pass = env(key + "_PASSWORD") ?: return null
        return store(DeviceCredential(host, user, Secret.of(pass)))
    }

    /**
     * 由凭据库回调注入。
     *
     * @param provider 返回该设备的凭据；返回 null 表示凭据库无此设备。
     *                 **provider 内部如何取凭据不是本模块的事**——
     *                 它可以读 Vault、读 KMS、读文件 secret，本模块只接收结果。
     */
    fun fromProvider(host: String, provider: () -> DeviceCredential?): DeviceCredential? =
        provider()?.let { store(it.copy(host = host)) }

    /** 直接登记一条凭据（测试 / 启动装配用）。 */
    fun store(cred: DeviceCredential): DeviceCredential = synchronized(lock) {
        // ★ 登记密码到 Redactor：这是"按值抹除"生效的前提。
        //   登记必须发生在凭据进入本存储**之前**——否则在 store 与 register 之间
        //   有一个窗口，密码已在内存但未登记，此时任何日志都会漏。
        Redactor.registerSecret(cred.password)
        byHost[cred.host] = cred
        cred
    }

    /** 取一台设备的凭据。无则 null（让调用方走"无凭据"路径，不在这里抛异常）。 */
    fun get(host: String): DeviceCredential? = synchronized(lock) { byHost[host] }

    /** 已登记的设备数（运维 / 测试用）。 */
    val size: Int get() = synchronized(lock) { byHost.size }

    /**
     * 清空并擦除全部凭据。
     *
     * ⚠️ 调用时机：进程关闭前。擦除密码的 char[] 是"缩短暴露窗口"的一部分
     *    （见 Secret.kt 的说明），不是安全边界。
     */
    fun clear() = synchronized(lock) {
        byHost.values.forEach { it.password.zeroize() }
        byHost.clear()
        Redactor.unregisterAll()
    }

    private fun envKey(host: String): String =
        "NMLITE_DEVICE_" + host.uppercase().replace('.', '_').replace(':', '_').replace('-', '_')

    private fun env(name: String): String? = System.getenv(name)
}

/**
 * 测试用复位（与 [Redactor.resetForTest] 配套）。
 *
 * ⚠️ 名字带 ForTest：生产代码不得调用。
 */
fun CredentialStore.resetForTest() = clear()
