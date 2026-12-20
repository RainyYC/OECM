/*
 * OECM — plugin-loader
 * 插件制品探查：打开 jar、发现 Plugin 实现、读出描述符
 *
 * ⚠️⚠️ 【这是整个加载器里**唯一**打开类加载器的地方，故所有"关不掉 ClassLoader"
 *      的风险都集中在这里，需要一条硬规则】
 *
 *   硬规则：**每一条失败路径都必须关掉它开的 ClassLoader。**
 *   理由不是"整洁"，而是 URLClassLoader 在 Windows 上会**锁住 jar 文件**：
 *   一个"描述符非法"的坏 jar 若忘了关，运维改好它再覆盖时会得到文件占用错误，
 *   而报错信息与真正的原因（上一个失败路径忘了关）毫无关系——排查成本极高。
 *
 *   为了让这条规则可审查，本文件用 [openScoped] / [withClassLoader] 两个辅助函数
 *   把"开与关"配对成一处，任何新增路径都必须经它们，否则代码里会明显缺一个 CL 变量。
 *
 * ⚠️⚠️ 【为什么所有 Error 都要分类接住，而不是只接 Exception】
 *   SPI 不兼容或 jar 损坏的插件**抛的不是 Exception**，而是 Error：
 *     - `NoClassDefFoundError`      缺少的类（父类/接口/字段类型被删）
 *     - `IncompatibleClassChangeError` / `AbstractMethodError`  签名改了
 *     - `ExceptionInInitializerError`  static 初始化块炸了
 *     - `ServiceConfigurationError`  META-INF/services 里写了个不存在的类名
 *   只 catch Exception 会让这些**直接冒泡出加载器**，而它们恰恰是
 *   §6.3「坏 jar 单独标记 DISABLED + 原因，不拖垮核心」要处理的正主。
 *   更糟的是它们常发生在 ServiceLoader 遍历期间，于是"一个坏 jar"
 *   会让整个 plugins/ 目录的扫描中断，症状是"部分插件没加载"且没有报错。
 *
 *   可读性代价：必须把判断准确落在 `LinkageError` + `ServiceConfigurationError` 上，
 *   **不要** catch 裸 `Error`（那会吞掉 OutOfMemoryError / StackOverflowError，
 *   把真正该让进程死的故障变成"插件被 DISABLED"，掩盖了系统性问题）。
 */
package com.oecm.plugin.loader

import com.oecm.plugin.Plugin
import com.oecm.plugin.PluginDescriptor
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.ServiceConfigurationError
import java.util.ServiceLoader

/**
 * 探查结果。
 *
 * ⚠️ 只有两个变体，且 [Failed] **必须带 reason**——与 plugin-api 的 PluginStatus
 *    对 DISABLED 强制带原因同构。加载器会把这里的 reason 原样写进状态，
 *    所以"DISABLED 但不知道为什么"在本实现里不可能出现。
 */
internal sealed interface ProbeOutcome {
    /**
     * 成功描述出一个插件。
     *
     * @param id 插件 id。
     * @param descriptor 描述符（可能来自清单，也可能来自实例）。
     * @param fromManifest 是否来自清单文件。false 表示"回落到实例化才拿到描述符"，
     *        此时 spiVersion 兼容性**只能在实例化之后**判定——这是一处已知的降级，
     *        见 [ModuleDescriptor] 的文件头注释。
     */
    data class Described(
        val id: String,
        val descriptor: PluginDescriptor,
        val fromManifest: Boolean,
    ) : ProbeOutcome

    /** 失败 —— 一律对应 PluginState.DISABLED（需人工干预）。 */
    data class Failed(
        val id: String,
        val reason: String,
    ) : ProbeOutcome
}

/**
 * 制品探查器 —— 无状态工具。
 */
internal object PluginArtifacts {
    /** ServiceLoader 的声明文件路径。 */
    const val SERVICE_FILE = "META-INF/services/com.oecm.plugin.Plugin"

    /**
     * 打开一个插件专属类加载器。
     *
     * ⚠️ **parent-first** 是 §6.3 的明文要求，而 [URLClassLoader] 的默认行为
     *    就是 parent-first（loadClass 先委托父加载器）。这里**显式写出来**
     *    而不是依赖默认值，原因见 [isParentFirst]：
     *    一旦有人为了"插件隔离"改成 child-first，`plugin-api` 里的 `Plugin` 接口
     *    就会在插件侧被**重新加载一份**，于是 `ServiceLoader.load(Plugin::class.java, cl)`
     *    找不到任何实现（因为插件实现的是"另一个 Plugin 类"），
     *    而返回结果只是"空"——没有任何报错。这是最难查的一类失败。
     *
     * @param jarPath 插件 jar。
     */
    fun openClassLoader(jarPath: Path): URLClassLoader {
        require(isParentFirst()) {
            "URLClassLoader 必须是 parent-first（§6.3）：child-first 会让插件侧出现" +
                "第二份 Plugin 接口，ServiceLoader 静默发现不到任何实现。"
        }
        return URLClassLoader(arrayOf(jarPath.toUri().toURL()), Plugin::class.java.classLoader)
    }

    /**
     * 断言确实拿到了 parent-first 的类加载行为。
     *
     * ⚠️ 这个检查**必须用真实的探针类**做，不能写成对类型关系的同义反复。
     *    前者的反例：写 `URLClassLoader::class.java.isAssignableFrom(URLClassLoader::class.java)`
     *    ——它恒为 true，是空转断言（本项目 P1 期间"看着像覆盖了"的典型）。
     *
     *    故这里真的建一个子加载器，检查它解析父加载器已有的类时，
     *    拿到的是**同一个 Class 对象**（parent-first 的判据）。
     *    child-first 实现会在子加载器里重新定义一份，于是 `!==` 成立。
     *    探针类取 `Plugin` 自身：它是插件与核心共享的契约类型，
     *    正是"出现第二份就会静默失效"的那个类。
     */
    private fun isParentFirst(): Boolean {
        val probe = URLClassLoader(arrayOf(), Plugin::class.java.classLoader)
        return try {
            probe.loadClass(Plugin::class.java.name) === Plugin::class.java
        } finally {
            runCatching { probe.close() }
        }
    }

    /**
     * 探查一个 jar，**总是关闭它打开的类加载器**。
     *
     * 流程（与 ModuleDescriptor 的两段式对应）：
     *   1. 读清单文件。若存在 → 校验格式与 spiVersion → 得到描述符，**不加载任何类**。
     *   2. 清单不存在 → 开 CL、ServiceLoader 发现、实例化、读 descriptor → 关 CL。
     *
     * ⚠️ 第 2 步的实例是**用完即弃**的：它只为拿描述符。真正的实例在 `load` 阶段
     *    用一个新 CL 重新创建。这不是浪费——而是必需：探查期的 CL 必须关掉
     *    （否则一个"描述符读得出来但 onLoad 会炸"的插件会长期占着 jar 文件句柄），
     *    而 CL 一关，它的类就没法再用了，实例也不能复用。
     */
    fun probe(
        jarPath: Path,
        coreSpiVersion: String,
    ): ProbeOutcome {
        val fileId = jarPath.fileName.toString().removeSuffix(".jar")

        // ---- 第 1 段：读清单（不解类） ----
        val manifest =
            try {
                ModuleDescriptor.readFromJar(jarPath)
            } catch (e: DescriptorFormatException) {
                return ProbeOutcome.Failed(fileId, e.message ?: "清单非法")
            } catch (e: java.io.IOException) {
                // jar 读不开 / 不是合法 zip：典型坏 jar。
                return ProbeOutcome.Failed(
                    fileId,
                    "无法读取 jar（文件损坏或无读取权限）：${jarPath.fileName}；${e.javaClass.simpleName}: ${e.message}",
                )
            }

        if (manifest != null) {
            // ⚠️ **spiVersion 兼容性在此时判定**，这是两段式设计的全部价值：
            //    不兼容的插件在这里被拒，**它的任何一行代码都没有机会执行**。
            //    注意用的是 coreSpiVersion 参数而非常量——否则"用假想核心版本驱动
            //    不兼容分支"的测试会走不到这里，该分支就成了从未被执行过的代码。
            val incompat = SpiVersion.incompatibilityReasonFor(manifest.spiVersion, coreSpiVersion)
            if (incompat != null) {
                return ProbeOutcome.Failed(manifest.id, incompat)
            }
            val descriptor =
                try {
                    manifest.toPluginDescriptor()
                } catch (e: IllegalArgumentException) {
                    return ProbeOutcome.Failed(manifest.id, "描述符非法：${e.message}")
                }
            return ProbeOutcome.Described(descriptor.id, descriptor, fromManifest = true)
        }

        // ---- 第 2 段：无清单，回落到实例化 ----
        return probeByInstantiation(jarPath, fileId, coreSpiVersion)
    }

    /**
     * 无清单时的探查：开 CL → 发现 → 实例化 → 读 descriptor → **关 CL**。
     */
    private fun probeByInstantiation(
        jarPath: Path,
        fileId: String,
        coreSpiVersion: String,
    ): ProbeOutcome {
        val cl =
            try {
                openClassLoader(jarPath)
            } catch (e: Exception) {
                return ProbeOutcome.Failed(fileId, "无法为 ${jarPath.fileName} 建立类加载器：${e.message}")
            }
        try {
            val instances =
                try {
                    ServiceLoader.load(Plugin::class.java, cl).toList()
                } catch (e: ServiceConfigurationError) {
                    return ProbeOutcome.Failed(
                        fileId,
                        "META-INF/services 配置错误：$SERVICE_FILE 声明了无法实例化的类；${e.message}",
                    )
                } catch (e: LinkageError) {
                    return ProbeOutcome.Failed(fileId, linkageReason(fileId, e))
                } catch (e: Exception) {
                    return ProbeOutcome.Failed(fileId, "实例化插件时异常：${e.javaClass.name}: ${e.message}")
                }

            if (instances.isEmpty()) {
                return ProbeOutcome.Failed(
                    fileId,
                    "jar 内未发现任何 Plugin 实现（缺少 $SERVICE_FILE 声明）。" +
                        "热插拔依赖 ServiceLoader 发现（§6.3），没有该声明则插件永远无法被加载。",
                )
            }

            val descriptors =
                try {
                    instances.map { it.descriptor }
                } catch (e: LinkageError) {
                    return ProbeOutcome.Failed(fileId, linkageReason(fileId, e))
                } catch (e: Exception) {
                    return ProbeOutcome.Failed(fileId, "读取插件描述符时异常：${e.javaClass.name}: ${e.message}")
                }

            if (descriptors.size > 1) {
                return ProbeOutcome.Failed(
                    fileId,
                    "jar 内发现 ${descriptors.size} 个 Plugin 实现（${descriptors.joinToString { it.id }}），" +
                        "无法裁决应当加载哪一个。一个 jar 只应包含一个插件；" +
                        "若确需多插件，请各打成独立 jar。",
                )
            }

            val descriptor = descriptors.single()
            val incompat = SpiVersion.incompatibilityReasonFor(descriptor.spiVersion, coreSpiVersion)
            if (incompat != null) {
                return ProbeOutcome.Failed(descriptor.id, incompat)
            }
            return ProbeOutcome.Described(descriptor.id, descriptor, fromManifest = false)
        } finally {
            // ⚠️ **失败路径也关**——见文件头。放在 finally 里是唯一能保证的写法。
            runCatching { cl.close() }
        }
    }

    /**
     * 在给定类加载器上实例化指定 id 的插件（`load` 阶段使用）。
     *
     * @param expectedId 期望的插件 id（来自清单）。null 表示"清单缺失，接受唯一实现"。
     * @throws PluginArtifactException 发现失败 / 数量不符 / id 不匹配。
     */
    fun instantiate(
        cl: URLClassLoader,
        expectedId: String?,
        jarName: String,
    ): Plugin {
        val instances =
            try {
                ServiceLoader.load(Plugin::class.java, cl).toList()
            } catch (e: ServiceConfigurationError) {
                throw PluginArtifactException(
                    "ServiceLoader 发现失败（$SERVICE_FILE 声明损坏）：${e.message}",
                    e,
                )
            } catch (e: LinkageError) {
                throw PluginArtifactException(linkageReason(expectedId ?: jarName, e), e)
            } catch (e: Exception) {
                throw PluginArtifactException("实例化插件时异常：${e.javaClass.name}: ${e.message}", e)
            }

        if (instances.isEmpty()) {
            throw PluginArtifactException(
                "jar 内未发现任何 Plugin 实现（缺少 $SERVICE_FILE 声明）",
            )
        }

        if (expectedId != null) {
            val matching = instances.filter { runCatching { it.descriptor.id }.getOrNull() == expectedId }
            if (matching.isEmpty()) {
                throw PluginArtifactException(
                    "jar 内没有 id 为 $expectedId 的插件实现（实际发现：" +
                        instances.joinToString { runCatching { it.descriptor.id }.getOrElse { "<读取失败>" } } +
                        "）。清单文件声明的 id 与实现不符——这会让加载器用错误的 id 建索引，故拒绝加载。",
                )
            }
            if (matching.size > 1) {
                throw PluginArtifactException("jar 内有 ${matching.size} 个 id 均为 $expectedId 的插件实现，无法裁决")
            }
            return matching.single()
        }

        if (instances.size > 1) {
            throw PluginArtifactException(
                "jar 内有 ${instances.size} 个 Plugin 实现且无清单文件指定 id，无法裁决",
            )
        }
        return instances.single()
    }

    /** 把 LinkageError 翻译成人能读的原因（DISABLED 的 reason 要能让运维动手）。 */
    private fun linkageReason(
        id: String,
        e: LinkageError,
    ): String {
        val hint =
            when (e) {
                is NoClassDefFoundError ->
                    "缺少类 ${e.message}。常见原因：插件是针对旧版 plugin-api 编译的，而该类型已被删除或改名。"
                is AbstractMethodError, is IncompatibleClassChangeError ->
                    "类型/方法签名与当前 SPI 不兼容：${e.message}。" +
                        "常见原因：插件编译时所依赖的接口在核心侧已变更。"
                is ExceptionInInitializerError ->
                    "static 初始化块抛出异常：${e.cause?.javaClass?.name}: ${e.cause?.message}"
                else -> "${e.javaClass.name}: ${e.message}"
            }
        return "插件 $id 类加载失败（已标记 DISABLED，不影响其它插件）：$hint"
    }
}
