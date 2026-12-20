/*
 * OECM — host
 * 日志门面 —— 脱敏的**唯一收口点**（§9.2）
 *
 * ============================================================================
 * 【设计目标不是"提供日志"，而是"让绕过脱敏变得困难"】
 *
 * 脱敏只有在"所有输出都经过它"时才有意义。所以本文件的结构是：
 *
 *    调用方 ──► Log（唯一 public 入口）
 *                 │  ① 按键名与形态脱敏
 *                 │  ② 按已登记的秘密值抹除
 *                 ▼
 *              LogBackend（internal）
 *
 * 两个关键约束：
 *
 *  1. [LogBackend] 是 **internal** 的。核心实现可以在同一个模块里注册后端，
 *     但**插件**（另一个模块/另一个 ClassLoader）拿不到它，
 *     因此无法自己接一条不脱敏的出口。
 *     ⚠️ 这是"不递刀"，不是安全边界：同进程代码可以反射。
 *        但它挡住了**顺手**那一条路，而顺手是绝大多数泄漏的成因。
 *
 *  2. [Log] 的每个方法都**先脱敏再交给后端**，没有任何"跳过脱敏"的重载。
 *     特别地**不提供** `raw(...)` 或 `unsafe(...)` 这类出口——
 *     那种出口一旦存在，第一个"我确定这里没有敏感信息"的调用就会出现。
 *
 * ============================================================================
 * 【为什么不直接引 logback / log4j】
 *
 * 本项目禁止 Spring 生态（§0），且当前依赖目录里没有任何日志实现。
 * 引入一个日志框架会带来：配置面（一个可以被写错的 logback.xml）、
 * 版本面（slf4j 绑定冲突的经典问题）、以及"脱敏插件的注册是否生效"
 * 这一层新的不确定性——而**本模块的核心诉求恰恰是"脱敏不可绕过"**，
 * 把这条命脉交给第三方框架的配置正确性，是把风险外移。
 *
 * 故这里自建极小的门面：一个接口 + 一个脱敏实现 + 一个可替换后端。
 * 将来若真要接 logback，接法是"在 [LogBackend] 后面挂一个 adapter"，
 * 脱敏这条不变量**保持在我们的代码里**。
 * ============================================================================
 */
package com.oecm.host.security

import java.io.PrintStream
import java.time.Instant

/** 日志级别。**刻意只有 4 档**：审计（§9.1）承担了"谁做了什么"的记录职责。 */
enum class Level { DEBUG, INFO, WARN, ERROR }

/**
 * 日志后端 —— **internal**，见文件头第 1 条约束。
 *
 * 实现方拿到的是**已脱敏**的文本，因此后端不需要（也不应该）再做脱敏。
 */
internal interface LogBackend {
    fun write(
        level: Level,
        loggerName: String,
        message: String,
        error: Throwable?,
    )
}

/** 默认后端：标准错误。由核心在启动时用 [Logs.install] 替换。 */
internal class StderrLogBackend(
    private val minLevel: Level = Level.INFO,
) : LogBackend {
    override fun write(
        level: Level,
        loggerName: String,
        message: String,
        error: Throwable?,
    ) {
        if (level.ordinal < minLevel.ordinal) return
        val out: PrintStream = System.err
        out.println("${Instant.now()} ${level.name.padEnd(5)} [$loggerName] $message")
        error?.printStackTrace(out)
    }
}

/**
 * 内存后端（测试用）。
 *
 * ⚠️ 它的存在本身是测试策略的一部分：要证明"凭据不会进日志"，
 *    必须能**读到日志内容**并断言其中不含明文。
 *    只看代码"看起来调用了脱敏"不构成证据（本任务明确要求变异验证）。
 */
internal class CapturingLogBackend(
    private val minLevel: Level = Level.DEBUG,
) : LogBackend {
    data class Line(
        val level: Level,
        val logger: String,
        val message: String,
        val error: Throwable?,
    )

    private val lines = java.util.concurrent.CopyOnWriteArrayList<Line>()

    override fun write(
        level: Level,
        loggerName: String,
        message: String,
        error: Throwable?,
    ) {
        if (level.ordinal < minLevel.ordinal) return
        lines += Line(level, loggerName, message, error)
    }

    fun all(): List<Line> = lines.toList()

    fun joinedText(): String = lines.joinToString("\n") { it.message }

    fun clear() = lines.clear()
}

/** 日志门面。 */
object Logs {
    @Volatile
    private var backend: LogBackend = StderrLogBackend()

    /**
     * 替换后端（核心启动装配 / 测试捕获）。
     *
     * ⚠️ **internal**：插件（其它模块/其它 ClassLoader）无法调用它，
     *    因此无法接一条绕过脱敏的出口。见文件头的约束 1。
     */
    internal fun install(b: LogBackend) {
        backend = b
    }

    /**
     * 按**级别**装默认后端（internal：核心启动装配用）。
     *
     * ⚠️ 只换级别，不换后端类型：`StderrLogBackend` 仍是 **internal**，
     *    脱敏仍然在 [Log.emit] 里、**没有**任何绕过入口（见文件头约束 1/2）。
     * ⚠️ 为什么需要它：`StderrLogBackend` 的缺省级别是 INFO，而 `install` 从没被调用过
     *    ⇒ 在本次改动之前，**DEBUG 永远打不出来**（配置里写了也没用）。
     */
    internal fun installLevel(minLevel: Level) {
        backend = StderrLogBackend(minLevel)
    }

    /**
     * **跨模块**设置级别（装配层用）。
     *
     * ⚠️ 为什么这个方法是 public 而 [installLevel] 是 internal：
     *    app 是另一个模块，拿不到 internal。而"装一个按级别过滤的 stderr 后端"这件事
     *    必须能从装配层做（否则 DEBUG 永远打不出来）。
     * ⚠️ 它**只**接受一个 [Level]：既不能注入自定义后端（那就绕开脱敏了），
     *    也拿不到 [LogBackend] 类型。脱敏仍在 [Log.emit]，入口仍然只有一个。
     */
    fun installStderrLevel(minLevel: Level) {
        backend = StderrLogBackend(minLevel)
    }

    /** 恢复默认后端（internal，与 [install] 同权限）。 */
    internal fun reset() {
        backend = StderrLogBackend()
    }

    /** 当前后端 —— **internal**，外部模块无法取到（见文件头约束 1）。 */
    internal fun backend(): LogBackend = backend

    fun logger(name: String): Log = Log(name)
}

/**
 * 一个具名日志出口。
 *
 * ⚠️ 所有方法都经过 [Redactor]。**没有任何绕过入口**，这是刻意的。
 */
class Log internal constructor(
    private val name: String,
) {
    fun debug(message: String) = emit(Level.DEBUG, message, null)

    fun debug(
        message: String,
        error: Throwable,
    ) = emit(Level.DEBUG, message, error)

    fun info(message: String) = emit(Level.INFO, message, null)

    fun info(
        message: String,
        error: Throwable,
    ) = emit(Level.INFO, message, error)

    fun warn(message: String) = emit(Level.WARN, message, null)

    fun warn(
        message: String,
        error: Throwable,
    ) = emit(Level.WARN, message, error)

    fun error(message: String) = emit(Level.ERROR, message, null)

    fun error(
        message: String,
        error: Throwable,
    ) = emit(Level.ERROR, message, error)

    /** 带结构化键值的日志。**键名可疑的值一律抹除**（机制 2）。 */
    fun infoFields(
        message: String,
        fields: Map<String, String?>,
    ) = emit(
        Level.INFO,
        message +
            fields.entries.joinToString("") { (k, v) ->
                val (safeKey, safeVal) = Redactor.redactEntry(k, v)
                " $safeKey=$safeVal"
            },
        null,
    )

    private fun emit(
        level: Level,
        message: String,
        error: Throwable?,
    ) {
        // ★ 唯一收口点：先脱敏，再交给后端
        val safe = Redactor.redactKeyValueText(message)
        // ⚠️ 异常也脱敏：堆栈消息里带凭据是**常见**现象
        //    （如 `AuthException("failed for password=hunter2")`），
        //    若只脱敏 message 而放过 throwable，那次脱敏就没有意义。
        val safeError = error?.let { SanitizedThrowable(it) }
        Logs.backend().write(level, name, safe, safeError)
    }
}

/**
 * 脱敏后的异常包装。
 *
 * ⚠️ 为什么不直接改 message：`Throwable.message` 是 final 语义的，改不了原对象；
 *    而**重新构造**一个异常会丢掉原始类型与堆栈（排查价值最高的两样东西）。
 *    故包装一层：保留类型与堆栈，只在消息上脱敏。
 *
 * ⚠️⚠️ 【一个真实的坑：只覆盖 getMessage 是不够的】
 *
 *    `Throwable.printStackTrace()` 打印的不是本对象的 message，而是**遍历整个
 *    cause 链**，对链上每个异常调用它自己的 `toString()`。于是：
 *
 *        AuthException("failed for password=hunter2")  ← cause，带明文
 *          └─ 被包进 SanitizedThrowable
 *        printStackTrace() → 照样把 "password=hunter2" 打出来
 *
 *    也就是说"包装一下"这个动作本身**不解决问题**——它只改了链头那一环，
 *    而泄漏几乎总是发生在**链尾**（底层库抛的异常才会带上下文）。
 *    这正是 §9.2 说的"调用点漏一处即泄漏"在异常路径上的形态。
 *
 *    故本类**覆盖全部三个 printStackTrace 重载**，自己遍历 cause 链并
 *    对每一环的消息做脱敏。不这么做的话，任何一处
 *    `log.error(msg, e)` + 后端的 `printStackTrace` 都会绕过本模块的全部脱敏。
 */
class SanitizedThrowable(
    cause: Throwable,
) : RuntimeException(Redactor.redact(cause.message) ?: "", cause) {
    /** 本异常对外可见的消息（已脱敏）。 */
    override val message: String get() = Redactor.redact(super.message) ?: ""

    override fun toString(): String = "${javaClass.simpleName}: $message"

    // ------------------------------------------------------------------
    // 覆盖三个重载：自己走 cause 链，逐环脱敏
    // ------------------------------------------------------------------

    override fun printStackTrace() = printStackTrace(System.err)

    override fun printStackTrace(s: java.io.PrintStream) = writeTrace { s.println(it) }

    override fun printStackTrace(s: java.io.PrintWriter) = writeTrace { s.println(it) }

    /**
     * 遍历 cause 链并逐行输出，**每一环的消息都脱敏**。
     *
     * ⚠️⚠️ 【一个必须写对的细节：链上每一环都要走 [Redactor]，不能调 `t.toString()`】
     *
     *    `Throwable.toString()` 返回 `类型: message`，而 message 是**原始、未脱敏**的
     *    （本类的 `toString` 覆盖只作用于链头，链尾的 `t` 是别人的异常对象，
     *     它的 toString 不认识脱敏器）。所以这里必须显式拼
     *    `类型名 + Redactor.redact(message)`，而不是图省事写 `t.toString()`。
     *
     *    这个坑是**测试发现的**：最初写成 `emit(t.toString())`，
     *    "cause 链脱敏"那条测试立刻红，且失败输出里正好把明文打了出来
     *    —— 也就是说这个 bug 的形态就是它要防的那件事本身。
     *
     * ⚠️ 保留 `Caused by:` 结构：排查时"哪一层抛的"与"消息是什么"同样重要。
     *    若为了脱敏把链压平成一行，排查价值就没了——那种实现会因为"没用"
     *    而被下一个人删掉，然后泄漏重新出现。**能长期存活的脱敏才是有用的脱敏。**
     */
    private inline fun writeTrace(emit: (String) -> Unit) {
        // ⚠️ 用 IdentityHashMap 做环检测：`cause` 链理论上不允许成环，
        //    但第三方库曾出现过自引用 cause 导致无限循环的案例
        //    （表现为日志卡死/内存爆掉，而不是一条清晰的错误）。
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        var t: Throwable? = this
        var first = true
        while (t != null && seen.add(t)) {
            val self = t
            val desc = redactedDescription(self)
            emit(if (first) "${javaClass.name}: $desc" else "Caused by: ${self.javaClass.name}: $desc")
            first = false
            self.stackTrace.forEach { emit("\tat $it") }
            t = self.cause
        }
    }

    /** `类型名: 脱敏后的消息`（消息为空时只留类型名，避免出现 `Type: null`）。 */
    private fun redactedDescription(t: Throwable): String {
        val msg = t.message
        if (msg == null) return "(无消息)"
        return Redactor.redact(msg) ?: "(无消息)"
    }
}
