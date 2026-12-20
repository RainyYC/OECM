/*
 * OECM — plugin-loader
 * 插件描述符读取：META-INF/oecm-plugin.properties
 *
 * ⚠️⚠️ 【为什么需要一份"清单文件"，而不是直接实例化插件读它的 descriptor 属性】
 *
 *  plugin-api 的 [Plugin] 接口有 `val descriptor: PluginDescriptor` 属性，
 *  所以「实例化 → 读属性」是能工作的。但它在 spiVersion 不兼容的场景下**会坏**：
 *
 *    §6.2 说 spiVersion 不兼容 → DISABLED。而"不兼容"意味着这个插件是针对
 *    **另一版 plugin-api** 编译的。实例化它会触发：类校验、字段类型解析、
 *    `static {}` 初始化块。若新版 SPI 删了一个它引用的类型或改了方法签名，
 *    这些步骤会抛 `NoClassDefFoundError` / `AbstractMethodError` /
 *    `IncompatibleClassChangeError` —— **而这正是我们本来要优雅处理的情形**。
 *
 *    也就是说：先实例化再判断兼容性，等于让"不兼容"这条路径依赖
 *    "至少还能加载到这个类"，而它恰恰不保证。结果是 DISABLED 变成核心崩溃，
 *    违反 §6.3 的"坏 jar 不拖垮核心"。
 *
 *  故本实现采用**两段式**：
 *    1. 先只读 jar 里的清单文件（纯文本，不解类）→ 得到 id / spiVersion /
 *       provides / requires，**在此判定 spiVersion 兼容性与描述符合法性**；
 *    2. 只有第 1 步通过，才打开 URLClassLoader 并实例化。
 *
 *  ⚠️ 【清单是可选的，缺省回落到实例化】。理由：不让"忘了写清单"变成插件无法加载
 *     ——那会把一条优化变成硬约束。缺失时照旧走实例化路径，
 *     代价只是这类插件在 SPI 不兼容时可能崩溃（而它本来就没有声明自己依赖哪版 SPI，
 *     无从提前判断）。这是**已知的、被接受的**降级，在 [describe] 的返回里标注出来。
 *
 * ⚠️ 【为什么用 .properties 而不是 JSON/YAML】：JDK 自带 Properties，
 *    零依赖（§0 禁止引入不必要的生态），且格式对人友好。
 *    它唯一的坑是**转义与编码**：Properties.load(Reader) 按 ISO-8859-1 读 InputStream，
 *    故这里显式用 UTF-8 Reader，避免中文值变成乱码（本项目的注释与 id 都可能含中文）。
 */
package com.oecm.plugin.loader

import com.oecm.plugin.Capability
import com.oecm.plugin.CapabilityRequirement
import com.oecm.plugin.PluginDescriptor
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.jar.JarFile

/**
 * 从清单文件读到的原始描述信息。
 *
 * @param id 插件 id。
 * @param spiVersion 插件编译时依赖的 SPI 版本。
 * @param provides 声明提供的能力。
 * @param requires 声明依赖的能力。
 * @param fromManifest 是否来自清单文件（false = 回落实例化路径）。
 */
data class ModuleDescriptor(
    val id: String,
    val spiVersion: String,
    val provides: List<Capability>,
    val requires: List<CapabilityRequirement>,
    val fromManifest: Boolean,
) {
    fun toPluginDescriptor(): PluginDescriptor = PluginDescriptor(id, spiVersion, provides, requires)

    companion object {
        /** 清单文件在 jar 内的路径。 */
        const val MANIFEST_ENTRY: String = "META-INF/oecm-plugin.properties"

        /**
         * 只用清单文件描述一个 jar —— **不打开 URLClassLoader、不加载任何类**。
         *
         * @return 读到则返回；jar 里没有清单条目则返回 null（调用方回落实例化路径）。
         * @throws DescriptorFormatException 清单存在但内容非法（缺 id、版本格式错、
         *         能力声明无法解析）。**这类失败一律走 DISABLED**，不是 BLOCKED：
         *         它是"需人工干预"的配置错误，不是"等条件具备会自愈"。
         */
        fun readFromJar(jarPath: Path): ModuleDescriptor? {
            // ⚠️ 用 JarFile 而不是 JarInputStream：前者是随机访问，且**必须显式关闭**
            //    （它在 Windows 上会锁住文件，导致该 jar 无法被覆盖）。
            JarFile(jarPath.toFile()).use { jar ->
                val entry = jar.getEntry(MANIFEST_ENTRY) ?: return null
                val props = java.util.Properties()
                jar.getInputStream(entry).use { input ->
                    props.load(InputStreamReader(input, StandardCharsets.UTF_8))
                }
                return parse(jarPath, props)
            }
        }

        /**
         * 解析清单内容。独立成方法以便直接单测（不需要造 jar）。
         */
        fun parse(
            jarPath: Path,
            props: java.util.Properties,
        ): ModuleDescriptor {
            val id = props.getProperty("id")?.trim().orEmpty()
            if (id.isEmpty()) {
                throw DescriptorFormatException(
                    "$MANIFEST_ENTRY 缺少 id 字段（jar=${jarPath.fileName}）。" +
                        "id 是插件在注册表里的主键，不得为空。",
                )
            }

            // ⚠️ spiVersion 是**必填**：缺了它就无法判定兼容性，而"不判定就加载"
            //    正是 §6.2 想避免的"装了才知道坏"。故缺省不取默认值，直接拒绝。
            val spiVersion = props.getProperty("spiVersion")?.trim().orEmpty()
            if (spiVersion.isEmpty()) {
                throw DescriptorFormatException(
                    "插件 $id 的 $MANIFEST_ENTRY 缺少 spiVersion 字段。" +
                        "spiVersion 表示本插件针对哪一版 plugin-api 编译，缺它则无法在" +
                        "实例化之前判定兼容性——请补上（当前核心 SPI 为 ${SpiVersion.CURRENT}）。",
                )
            }
            if (!com.oecm.plugin.Version
                    .isValid(spiVersion)
            ) {
                throw DescriptorFormatException(
                    "插件 $id 的 spiVersion 必须为 major.minor.patch 形式，实际=$spiVersion",
                )
            }

            val provides = parseCapabilities(id, props.getProperty("provides"))
            val requires = parseRequirements(id, props.getProperty("requires"))

            // ⚠️ 交给 PluginDescriptor 的 init 做最后一道校验（id 非空/版本格式/
            //    同名能力重复声明）。它抛的 IllegalArgumentException 由调用方
            //    统一转成 DISABLED —— 不在这里吞掉，避免同一规则有两个实现。
            return ModuleDescriptor(id, spiVersion, provides, requires, fromManifest = true)
        }

        /**
         * 解析 `a@1.0.0, b@2.1.0` 形式的 provides。
         *
         * ⚠️ 解析失败**必须抛**，不能跳过。静默跳过会让插件"声明了但没提供"，
         *    而消费方看到的是"能力不存在"——把配置错误伪装成功能缺失，
         *    是排查成本最高的一类失败（这条与 §14.4 的"启动即校验"同一动机）。
         */
        private fun parseCapabilities(
            pluginId: String,
            raw: String?,
        ): List<Capability> {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return emptyList()
            return text
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { item ->
                    Capability.parseOrNull(item) ?: throw DescriptorFormatException(
                        "插件 $pluginId 的 provides 项无法解析：'$item'。" +
                            "要求 name@major.minor.patch 形式（如 cross-management@1.0.0）。",
                    )
                }
        }

        /** 解析 `a@1.x, b@2.x` 形式的 requires（也接受具体版本，按主版本语义处理）。 */
        private fun parseRequirements(
            pluginId: String,
            raw: String?,
        ): List<CapabilityRequirement> {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return emptyList()
            return text
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { item ->
                    CapabilityRequirement.parseOrNull(item) ?: throw DescriptorFormatException(
                        "插件 $pluginId 的 requires 项无法解析：'$item'。" +
                            "要求 name@主版本.x 形式（如 cross-management@1.x）。",
                    )
                }
        }
    }
}

/**
 * 描述符/清单非法 —— **需人工干预**，对应 PluginState.DISABLED。
 *
 * ⚠️ 与"依赖不满足"（BLOCKED）严格区分：本异常表示"这个 jar 本身有问题"，
 *    重试一万次结果相同。把它映射成 BLOCKED 会让运维一直等一个永远不会来的条件。
 */
class DescriptorFormatException(
    message: String,
) : Exception(message)

/**
 * jar 损坏 / 类加载失败 —— 同样对应 DISABLED（§6.3 "坏 jar 单独标记 DISABLED + 原因，
 * 不拖垮核心"）。
 *
 * ⚠️ 包装成专门类型而不是直接透传 `Throwable`，是为了让加载器的 catch 分支
 *    能明确区分"插件自身的问题"（→ DISABLED，继续加载其它插件）
 *    与"加载器自身的 bug"（→ 应当冒泡，因为它不是插件的错，
 *    吞掉会让加载器带着坏状态继续跑）。
 */
class PluginArtifactException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
