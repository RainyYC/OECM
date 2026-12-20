/*
 * OECM — host
 * 脱敏 —— 在【日志框架层】实现，不在调用点做（§9.2）
 *
 * ============================================================================
 * 【为什么必须在日志框架层，而不是在每个调用点】
 *
 * §9.2 原文："**日志脱敏在日志框架层实现**（不在调用点做，**调用点漏一处即泄漏**）"
 *
 * 这句话是本文件存在的全部理由，且它的推理是**统计性**的而不是"纪律性"的：
 *
 *   设系统有 N 个可能打印敏感值的位置，每个位置"记得脱敏"的概率为 p。
 *   调用点方案的整体正确率 = p^N。
 *   N 像本项目这样（凭据、RPC 报文、设备回复、异常堆栈、配置回显）必然在数十以上，
 *   而 p 永远小于 1（人会累、新人不知道、重构会搬代码）。
 *   于是 p^N → 0：**只要系统还在演进，调用点方案必然会在某次改动后失效**。
 *
 *   框架层方案把正确率变成"1 次实现 × 1 个必须经过的收口点"。
 *   只要**存在**一个绕过它的打印路径，方案就失效——所以本设计的重点不是
 *   "多写几个正则"，而是**让绕过变得不可能**：[RedactingLogger] 是唯一的
 *   [LogBackend] 调用方，而 [LogBackend] 是 internal 的。
 *
 * ============================================================================
 * ⚠️⚠️ 【必须写在最前面：这是"不递刀"，**不是安全边界**】
 *
 * 本文件**不能**阻止同进程的代码读到凭据。原因是模型层面的，不是工程层面的：
 *
 *   - 同一 JVM 内无法阻止一段代码访问另一个对象。子类化、反射
 *     （`setAccessible(true)`）、`sun.misc.Unsafe`、直接读那份 `CharArray`……
 *     路径多到无法穷举，且**这不是"我们没做"，是"做不到"**。
 *   - `SecurityManager` 自 Java 17 弃用、18 起**默认禁用**。
 *     本机 JDK 21 实测：`System.setSecurityManager(...)` 直接抛
 *     `UnsupportedOperationException`。也就是说，**连 JDK 都不再提供
 *     进程内的沙箱原语**，任何"同进程隔离"的声称都是空的。
 *   - 独立 `ClassLoader` 是**生命周期**机制（卸载时回收类），不是安全边界。
 *   - "内存中加密保存"（§9.2 原文）也不构成边界：密钥就在同一进程里。
 *
 * 所以本文件的准确定位是：
 *
 *   **降低"顺手泄漏"的概率，并让泄漏留下痕迹。**
 *     - 顺手写进日志 → 被 [Redactor] 抹掉（这是最常见的一类泄漏）
 *     - 顺手 toString() → 被 [Secret] 的 toString 抹掉
 *     - 顺手存成字段 → 类型上只有 [Secret]，存下来也读不出内容
 *
 * 真正的凭据防线在**进程之外**，一条都不能省：
 *   - §9.2 **最小权限账号**：凭据本身权限受限 → 拿到了也做不了超额操作
 *     （这比"藏起来"有效得多：藏起来失败即全失，最小权限失败仍无处可用）
 *   - §9.7 **纳管白名单**（厂商 + 型号 + IP 段）：即使有凭据也只能打白名单内设备
 *   - §9.8 **鉴权与读写分级**：持有凭据 ≠ 获得写权限
 *   - §9.1 **审计主体化**：who 由核心补全，插件无法伪造
 *
 * 一句话：**本文件负责"不递刀"，§9 的其余四条负责"递了刀也伤不了人"。**
 * ============================================================================
 */
package com.oecm.host.security

import java.util.concurrent.CopyOnWriteArrayList

/**
 * 敏感值容器。
 *
 * ⚠️ 【为什么用 CharArray 而不是 String】
 *    `String` 是不可变的，且**无法主动擦除**：一旦构造，其内容会一直留在堆上
 *    直到 GC 回收该对象——而 GC 何时发生、堆内存是否被换页写盘（swap/core dump）
 *    都不受我们控制。`CharArray` 至少允许 [zeroize] 在"用完即擦"。
 *
 *    ⚠️ 但这**不是**安全保证（见文件头）：JVM 的 String 常量池、JIT 的
 *    优化（可能把 char[] 提升成临时 String）、异常堆栈都可能留下副本。
 *    它的真实价值是**缩短暴露窗口**，属于"不递刀"的一部分。
 */
class Secret private constructor(
    private val chars: CharArray,
) {
    /** 内容长度（不含任何占位符）。 */
    val length: Int get() = chars.size

    /**
     * 取出明文。
     *
     * ⚠️ 命名刻意冗长且带 `For` 后缀：这个调用在代码审查里应当**每次都被注意到**。
     *    标准用法是"取出 → 建会话 → 立即 [zeroize] 返回值"：
     *    ```
     *    val pw = secret.revealForSessionUse()
     *    try { session.authenticate(user, pw) } finally { pw.fill('\u0000') }
     *    ```
     */
    fun revealForSessionUse(): CharArray = chars.copyOf()

    /**
     * 就地擦除。
     *
     * ⚠️ 幂等（可重复调用）。擦除后 [revealForSessionUse] 返回全零数组，
     *    而不是抛异常——因为"会话已建立后清理"是正常路径，
     *    抛异常会把正常清理变成崩溃点，反而诱使调用方不做清理。
     */
    fun zeroize() = chars.fill('\u0000')

    /** ⚠️ **必须**被覆盖：否则一条 `log.info("conn $cred")` 就泄漏了。 */
    override fun toString(): String = "[REDACTED]"

    override fun hashCode(): Int = "[REDACTED]".hashCode()

    /**
     * ⚠️ 刻意用**恒等比较**，而非内容比较。
     *    内容比较（`constantTimeEquals`）会把明文带进一个可能被优化的热点函数，
     *    且它会诱使调用方写 `if (cred1 == cred2)` —— 凭据不需要相等语义。
     *    （防时序攻击的恒定时间比较在这里没有意义：攻击者要能测量，
     *      就已经在进程内了，那时他能直接读内存。）
     */
    override fun equals(other: Any?): Boolean = this === other

    companion object {
        /** 由字符串构造。⚠️ 构造后**立即**由调用方丢弃源 String（无法强制，只能约定）。 */
        fun of(plain: String): Secret = Secret(plain.toCharArray())

        fun of(plain: CharArray): Secret = Secret(plain.copyOf())

        /** 空凭据（用于"该设备不需要密码"这类合法场景，避免 null 满天飞）。 */
        fun empty(): Secret = Secret(CharArray(0))
    }
}

/**
 * 脱敏器（§9.2 的日志框架层实现）。
 *
 * 两种机制并用，因为二者各自都堵不住对方的口子：
 *
 *  1. **按值抹除**（[registerSecret]）：把凭据的**实际内容**登记进来，
 *     任何位置出现该内容都被替换。兜住"凭据被当成普通字符串传进了日志"。
 *     ⚠️ 但它的代价是**必须先把明文登记进内存**——所以只登记 [Secret] 的内容，
 *        且登记时保存为 `CharArray`（可擦除）。
 *  2. **按键名抹除**（[SUSPICIOUS_KEYS]）：`password=...` / `passwd` / `secret`
 *     这类键名一律抹掉值。兜住"凭据还没被登记就打印了"（如从环境变量读出来直接打）。
 *
 * ⚠️ 为什么单靠第 2 种不够：日志里更常见的是**值**而不是键
 *    （`connecting with <pw>`、异常消息里嵌了密码）。
 *    为什么单靠第 1 种不够：登记发生在"读到凭据之后"，之前若有打印就漏了。
 *
 * ⚠️ 这是**进程级单例**：脱敏必须作用在"所有出口"，
 *    若允许每个调用点各 new 一个，就等于回到"调用点方案"。
 *    这也意味着**测试之间需要隔离**（见测试里的 `Redactor.resetForTest()`）。
 */
object Redactor {
    /** 抹除后的替换文本。用固定字符串而不是长度相关的内容——后者会泄漏长度。 */
    const val MASK = "***"

    /**
     * 键名黑名单 —— **大小写不敏感的子串匹配**。
     *
     * ⚠️ 用子串匹配而非等值匹配：实际键名有 `db.password` / `DEVICE_PASSWORD` /
     *    `passwordChars` / `credentialRef` 等众多变体，等值匹配必然漏。
     */
    private val SUSPICIOUS_KEYS =
        listOf(
            "password",
            "passwd",
            "passphrase",
            "secret",
            "token",
            "credential",
            "apikey",
            "api_key",
            "privatekey",
            "private_key",
            "community", // SNMP community string 是等价于密码的凭据
        )

    /**
     * 值形态兜底 —— 抹除 RFC 7617 Basic 认证头的 base64 载荷。
     *
     * ⚠️ 这条针对一个**具体且常见**的泄漏：HTTP 客户端库把
     *    `Authorization: Basic <base64(user:pass)>` 打进 debug 日志。
     *    base64 后的内容与原文毫无字符重叠，**按值抹除**（机制 1）抓不到它
     *    —— 这就是为什么需要"形态"这一层。
     */
    private val BASIC_AUTH = Regex("""(?i)\b(basic)\s+[A-Za-z0-9+/=]{8,}""")

    /** 已登记的秘密内容（可变数组，见 [Secret] 的说明）。 */
    private val registered = CopyOnWriteArrayList<CharArray>()

    /**
     * 最小登记长度。
     *
     * ⚠️ 这不是洁癖：若允许登记 1~3 字符的秘密（如 `"a"`），
     *    按值抹除会把日志里所有出现该字母的位置都抹掉，
     *    日志直接不可读——而不可读的日志会让人**关掉脱敏**，
     *    这是比不脱敏更坏的结果。故设下限并在 [registerSecret] 里强制。
     */
    private const val MIN_REGISTER_LENGTH = 4

    /**
     * 登记一个秘密，返回其脱敏后的展示形式。
     *
     * @return 展示用的占位串（**不含**任何明文片段——连"前两位"都不给，
     *         因为凭据的头部往往是有结构的，且长度/前缀都会缩小爆破空间）。
     */
    fun registerSecret(secret: Secret): String {
        val raw = secret.revealForSessionUse()
        if (raw.size >= MIN_REGISTER_LENGTH) registered += raw else raw.fill('\u0000')
        return MASK
    }

    /** 注销并擦除已登记的秘密（会话关闭时调用）。 */
    fun unregisterAll() {
        registered.forEach { it.fill('\u0000') }
        registered.clear()
    }

    /** 单值脱敏。 */
    fun redact(value: String?): String? {
        if (value == null) return null
        if (value.isEmpty()) return value

        // ⚠️ 显式标注 String（而非靠 `var out = value` 推断）：value 的声明类型是 String?，
        //    推断会让 out 变成 String?，后续所有调用都要 !! 或 ?.。
        //    这里已经用 `if (value == null) return null` 收口了，标注类型比到处写 !! 清楚。
        var out: String = value
        // 机制 1：按值抹除
        for (secret in registered) {
            if (secret.isEmpty()) continue
            val plain = String(secret)
            if (plain.isNotEmpty() && out.contains(plain)) out = out.replace(plain, MASK)
        }
        // 机制 2：形态抹除（Basic 认证头）
        out = BASIC_AUTH.replace(out) { m -> "${m.groupValues[1]} $MASK" }
        return out
    }

    /**
     * 按键名脱敏：若键名可疑，值一律抹掉。
     *
     * ⚠️ 键名本身**保留**：审计与日志需要知道"这里有一个 password 字段"，
     *    但不需要知道它的值。把键也抹掉会让日志失去结构。
     */
    fun redactEntry(
        key: String,
        value: String?,
    ): Pair<String, String?> = key to if (isSuspiciousKey(key)) MASK else redact(value)

    /** 整个 map 脱敏（审计 detail 落盘前调用）。 */
    fun redactMap(map: Map<String, String>): Map<String, String> =
        map.entries.associate { (k, v) ->
            if (isSuspiciousKey(k)) k to MASK else k to (redact(v) ?: "")
        }

    /**
     * `key=value` / `key: value` 形态的整串脱敏。
     *
     * ⚠️ 这条针对"凭据被拼进了一条消息"的常见形态：
     *    `"connecting to 10.0.0.1 with password=hunter2, retry=3"`。
     *    此时既没有 map 结构（机制 2 用不上），值也可能还没登记（机制 1 抓不到）。
     */
    fun redactKeyValueText(text: String): String {
        var out = redact(text) ?: return text
        for (k in SUSPICIOUS_KEYS) {
            val re = Regex("""(?i)\b($k)\b(\s*[:=]\s*)("?)([^\s,;"']+)""")
            out = re.replace(out) { m -> "${m.groupValues[1]}${m.groupValues[2]}${m.groupValues[3]}$MASK" }
        }
        return out
    }

    /** 判断键名是否可疑（供审计与日志共用，避免两处各写一份黑名单）。 */
    fun isSuspiciousKey(key: String): Boolean {
        val k = key.lowercase()
        return SUSPICIOUS_KEYS.any { k.contains(it) }
    }

    /**
     * 提供一个"只用于测试"的复位入口。
     *
     * ⚠️ 名字里带 `ForTest` 是刻意的：它必须显眼到不该在生产代码里出现。
     *    必要性在于本对象是**进程级单例**——测试登记了秘密却不清理，
     *    会让后续测试的日志莫名变成 `***`，表现为"随机失败"。
     */
    fun resetForTest() = unregisterAll()
}
