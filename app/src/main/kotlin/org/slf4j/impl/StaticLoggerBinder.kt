/*
 * NMLite — app
 * SLF4J 的无操作绑定（静态绑定入口）
 *
 * ============================================================================
 * 【为什么这里有这么一个"看起来不属于业务"的类】
 *
 * mock-device → MINA SSHD → slf4j-api。运行期没有任何 binding 时，SLF4J 会往
 * stderr 打三行：
 *
 *     SLF4J: Failed to load class "org.slf4j.impl.StaticLoggerBinder".
 *     SLF4J: Defaulting to no-operation (NOP) logger implementation
 *     SLF4J: See http://www.slf4j.org/codes.html#StaticLoggerBinder for further details.
 *
 * 它**不是错误**（SLF4J 已经退化成 no-op 了），但它出现在 `demo` 的输出里，
 * 看起来像启动失败、并且夹在"插件证据/链路证据"之间干扰判读。
 *
 * ============================================================================
 * 【为什么是自己写 10 行，而不是加 slf4j-nop 依赖】
 *
 * 本机 `~/.gradle` 是只读的、构建走 `--offline`，而**离线缓存里只有 slf4j-api**
 * （没有任何 binding artifact：slf4j-nop / slf4j-simple / logback 都不在。
 * 见 .gradle-home/caches/modules-2/files-2.1/org.slf4j/ 下只有 api / jcl-over-slf4j / parent）。
 * 加一个不在缓存里的依赖 = 构建直接失败（还要联网），代价远大于收益。
 *
 * 而 SLF4J 1.7 的静态绑定契约只有一个入口：类路径上存在
 * `org.slf4j.impl.StaticLoggerBinder` 且提供 `getSingleton()`。用 api 里**已带**的
 * `NOPLoggerFactory`（`org.slf4j.helpers`）作实现，整个绑定就是下面这十行——
 * 零新依赖、离线可用，且日志量精确为 0（NOP 就是"什么都不做"）。
 *
 * ⚠️ 选 NOP 而不是"接进 app 自己的日志门面"（host 的 `Logs`）：
 *    1. `Logs` 的出口在 host 模块、且其后端是 **internal**（外部模块接不进去，这是刻意的：
 *       插件不得接第二条绕过脱敏的出口）。在这里硬接会绕开那条约束。
 *    2. MINA SSHD 的 DEBUG 量很大；运维真正要看的是 app 自己的结构化输出，
 *       不是协议栈内部日志。将来若要打开，正确的做法是换一个真正的 binding 并配级别，
 *       而不是让 NOP 变成"半开"的转发。
 *
 * ⚠️ 将来若引入真正的 binding（如 logback/slf4j-simple），**必须删掉本文件**：
 *    两个 binding 同时在类路径上会让 SLF4J 只挑一个并打警告（"Class path contains
 *    multiple SLF4J bindings"），症状是"日志时有时无"。
 * ============================================================================
 */
package org.slf4j.impl

import org.slf4j.ILoggerFactory
import org.slf4j.helpers.NOPLoggerFactory

/**
 * SLF4J 1.7 的静态绑定入口。
 *
 * ⚠️ 反射契约（SLF4J 的 `LoggerFactory.bind()` 会严格按这个形状调用，缺一即退化成告警）：
 *   - 类名 `org.slf4j.impl.StaticLoggerBinder`（本类的 FQN）
 *   - 静态方法 `getSingleton(): StaticLoggerBinder`
 *   - 实例方法 `getLoggerFactory(): ILoggerFactory`
 *   - 实例方法 `getLoggerFactoryClassStr(): String` —— 必须与上一行返回对象的类名**逐字相等**，
 *     否则 SLF4J 会打"does not implement ILoggerFactory"的告警（用 `javaClass.name` 天然满足）
 */
class StaticLoggerBinder private constructor() {

    private val factory: ILoggerFactory = NOPLoggerFactory()

    fun getLoggerFactory(): ILoggerFactory = factory

    fun getLoggerFactoryClassStr(): String = factory.javaClass.name

    companion object {
        /** SLF4J 会校验 API 版本兼容性；与 slf4j-api 的版本保持一致（见 libs.versions.toml）。 */
        @JvmField
        val REQUESTED_API_VERSION: String = "1.7.36"

        private val SINGLETON = StaticLoggerBinder()

        @JvmStatic
        fun getSingleton(): StaticLoggerBinder = SINGLETON
    }
}
