/*
 * NMLite — mock-device
 * SLF4J 的无操作绑定（静态绑定入口）
 *
 * ============================================================================
 * 【为什么独立程序尤其需要它】
 *
 * mock-device → MINA SSHD → slf4j-api。运行期没有 binding 时，SLF4J 会往 stderr 打三行
 * "SLF4J: Failed to load class ... StaticLoggerBinder"。
 * 对**独立程序**来说这更碍事：启动横幅是运维唯一要读的东西（监听地址 + 主机密钥指纹），
 * 三行"看起来像失败"的告警夹在中间，会让人以为假设备没起来。
 *
 * ============================================================================
 * 【为什么自己写十行，而不是加 slf4j-nop 依赖】
 *
 * 构建走 `--offline`，而**离线缓存里只有 slf4j-api**（没有任何 binding artifact）。
 * 加一个不在缓存里的依赖 = 构建直接失败。而 SLF4J 1.7 的静态绑定契约只有一个入口：
 * 类路径上存在 `org.slf4j.impl.StaticLoggerBinder` 且提供 `getSingleton()`；
 * 用 api 里已带的 `NOPLoggerFactory` 作实现即可（零新依赖、日志量精确为 0）。
 *
 * ⚠️ 与 app 模块里的那个**是同一份**（两个可独立分发的程序各自需要一份，不能共享）：
 *    内容必须逐字一致——反射契约对不上时，症状是"日志告警又回来了"，而这很难归因。
 *    `MockDeviceStandaloneTest` 里有一条用例把两处的一致性钉住。
 *
 * ⚠️ 将来若引入真正的 binding，**必须删掉本文件**：两个 binding 同时在类路径上会让
 *    SLF4J 只挑一个并打警告，症状是"日志时有时无"。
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
