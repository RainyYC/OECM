/*
 * OECM — plugin-loader
 * 热插拔加载器（§6.2 核心第 2 项 + §6.3）
 *
 * ⚠️⚠️ 【本文件的第一条不变量：卸载不依赖任何强制开关】
 *
 * §6.2 定稿原文：
 *   「卸载语义（定稿）：**被依赖的插件不允许先于其后继卸载**——依赖方仍被引用时，
 *    卸载请求返回 `BLOCKED` + 列出阻塞它的依赖方，**不提供 force 绕过路径**。
 *    依赖关系构成偏序，卸载必须严格按**逆拓扑序**进行。……
 *    代价（已知并接受）：要卸载一个仍被依赖的插件，必须先停掉依赖方；
 *    若"依赖方此刻不该停"，唯一选择是不卸载。这是刻意的——
 *    没有绕过路径，就没有绕过依赖校验的后门。」
 *
 * 实现上的落实有三点，缺任何一点都等于把"没有后门"改回"有后门"：
 *
 *  1. **签名里没有 force**。[unload] / [reload] / [stop] 都只接受一个 id。
 *     没有 `force: Boolean = false`、没有 `UnloadOptions`、没有"重试两次就放过"。
 *     ⚠️ 特别注意：**`force: Boolean = false` 这种带默认值的参数同样是后门**，
 *        因为它给了调用方一个"代价为零"的绕过方式（多敲几个字符而已）。
 *
 *  2. **reload 走完全相同的校验**。§6.2 明说"不因'只是升级'而放宽依赖检查"。
 *     所以 [reload] **不实现为**"先 load 新的再 unload 旧的"，而是
 *     "先做一次与 unload 完全相同的依赖校验 → 通过才停旧卸旧 → 再装新"。
 *     若校验通过而装载新 jar 失败，结果是**插件处于未安装状态**——
 *     这看起来很糟，但它比"新旧的依赖校验不一致"要好：
 *     后者会让"升级"成为绕过依赖偏序的通道。
 *
 *  3. **阻塞判定用"依赖方是否活着"（LOADED / STARTED），而不是"是否声明过依赖"**。
 *     一个 BLOCKED 或 DISABLED 的依赖方并没有持有目标插件的实现对象
 *     （BLOCKED 从未 onLoad 成功或依赖未被满足，DISABLED 从未加载），
 *     因此它不构成真正的阻塞。把它算成阻塞会让系统**死锁**：
 *     卸载 A 需要先卸 B，而 B 因为缺能力正 BLOCKED 着——
 *     于是两者都卸不掉，且没有任何合法操作能解开。
 *
 *     ⚠️ 但报告里**仍然要列出**这些未启动的声明依赖方（[DependentRef.state] 会显示
 *        BLOCKED / DISABLED），因为运维需要知道"A 被谁依赖"，只是不能因此拦住卸载。
 *        区分"构成阻塞"与"需要告知"，是这一条的关键。
 *
 * ⚠️⚠️ 【第二条不变量：坏 jar 不得拖垮核心】
 *   一个 jar 的问题（清单非法 / spiVersion 不兼容 / 类加载失败 / 描述符读不出）
 *   一律转化为**该插件自己**的 DISABLED + 原因，绝不影响其它插件。
 *   实现上这体现为：任何"以插件为单位"的操作都包在 try/catch 里，
 *   且 catch 的范围覆盖 `LinkageError`（见 PluginArtifacts 的文件头，
 *   坏 jar 抛的多是 Error 而不是 Exception）。
 *
 *   ⚠️ 反向的纪律同样重要：**不要 catch 裸 Throwable**。
 *      加载器自身的 bug（如 NullPointerException）应当冒泡——
 *      把它伪装成"插件坏了"会让缺陷永远不被发现，而受害者是被冤枉的插件作者。
 *      故本文件的 catch 一律显式列出：Exception / LinkageError / ServiceConfigurationError。
 */
package com.oecm.plugin.loader

import com.oecm.plugin.CapabilityRequirement
import com.oecm.plugin.Plugin
import com.oecm.plugin.PluginDescriptor
import com.oecm.plugin.PluginState
import com.oecm.plugin.PluginStatus
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * 热插拔加载器。
 *
 * @param pluginsDir 插件目录（WatchService 监听它，见 [PluginsDirectoryWatcher]）。
 * @param services 核心服务（审计/配置/会话），由 host / session 模块装配。
 * @param coreSpiVersion 核心 SPI 版本。**默认取 [SpiVersion.CURRENT]**；
 *        开放该参数只为一件事：让"spiVersion 不兼容 → DISABLED"这条分支
 *        能被**测试直接驱动**（见 SpiVersion.incompatibilityReasonFor 的注释）。
 *        生产装配不得传它——它没有 `force` 那样的语义危险，但同样不应该成为旋钮。
 */
class PluginLoader(
    val pluginsDir: Path,
    private val services: CoreServices = CoreServices(),
    private val coreSpiVersion: String = SpiVersion.CURRENT,
) {
    /** 能力注册表（§6.2 核心第 1 项）。对外只读用途见 [registry]。 */
    val registry: CapabilityRegistry = CapabilityRegistry()

    internal val resourceTable: ManagedResourceTable = ManagedResourceTable()

    /** id → 记录。 */
    private val records = ConcurrentHashMap<String, PluginRecord>()

    /** jar 路径 → 插件 id。WatchService 处理"修改/删除"时需要它反查。 */
    private val jarToId = ConcurrentHashMap<Path, String>()

    /**
     * 加载副本的私有目录（`plugins/.loaded-copies/`）。
     *
     * ⚠️ 它必须在 `plugins/` **里面**（运维搬走 plugins/ 即带走全部状态），
     *    同时**不会**被 watcher 当成插件：WatchService 非递归，且发现逻辑只扫顶层 `.jar`。
     *    详见 [PluginJarCache] 的文件头。
     */
    private val jarCache: PluginJarCache = PluginJarCache.forPluginsDir(pluginsDir)

    /** 生命周期回调轨迹（测试断言顺序用；生产上可作为诊断信息）。 */
    private val lifecycleLog = CopyOnWriteArrayList<LifecycleCall>()

    private val clockNanos = AtomicLong(0)

    /**
     * ⚠️ **全局串行锁**：加载/卸载/重载/调和全部串行化。
     *
     * 为什么不细粒度加锁：依赖关系是**全局性质**——"能不能卸 A"取决于**所有**插件的
     * 当前状态。细粒度锁会让"检查时满足"与"动手时不满足"之间的窗口存在，
     * 而那正是依赖偏序被破坏的唯一途径。插件操作不是热路径（分钟级甚至更低频），
     * 用一把锁换"依赖校验与状态变更原子"是明显划算的。
     */
    private val lock = Any()

    // ========================================================================
    // 查询（只读，不加操作锁）
    // ========================================================================

    fun status(id: String): PluginStatus? = records[id]?.status

    fun statuses(): List<PluginStatus> = records.values.sortedBy { it.id }.map { it.status }

    fun loadedIds(): List<String> = records.values.sortedBy { it.id }.map { it.id }

    /**
     * 能力声明与实例类型的**诊断**（人可读、纯文本；null = 无可疑之处）。
     *
     * ⚠️ 为什么独立成一条通道，而不是塞进 [PluginStatus.reason]：
     *    状态里的 reason 语义是"它为什么没跑起来"（BLOCKED/DISABLED 时**强制**存在），
     *    而这里说的是"**它跑起来了，但它声明的某个能力永远不会被兑现**"——
     *    两种事的处置与紧急度都不同，混进同一个字段会让"reason 非 null"不再可靠。
     *
     * ⚠️ 为什么"跑起来了"仍要报：依赖判定（requires）是**按名字**的，
     *    所以一个谎报 provides 的插件会让消费方"依赖满足、查询拿 null"，
     *    消费方于是**静默降级**（以为设备不支持，真因是提供方没实现接口）。
     *    加载器不能替消费方决定降级，但**必须让这件事可见**。
     */
    fun capabilityDiagnostics(): String? = registry.describeDiagnostics()

    /** 某插件的 jar 路径（诊断用）。 */
    fun jarOf(id: String): Path? = records[id]?.jarPath

    /** 生命周期回调轨迹（不可变快照）。 */
    fun lifecycleCalls(): List<LifecycleCall> = lifecycleLog.toList()

    /** 某插件当前登记的受管资源种类（测试断言回收用）。 */
    fun managedResourceKinds(id: String): List<String> = resourceTable.registeredKinds(id)

    /** 全部插件的受管资源总数（泄漏检查用：应为 0）。 */
    fun totalManagedResources(): Int = resourceTable.totalRegistered()

    /**
     * 取某插件的**实例** —— 仅供测试观测（loaderTest source set）。
     *
     * ⚠️ 为什么不做成公开 API：拿到插件实例意味着可以绕过 CoreContext 直接调它的
     *    任意方法，那正是"核心与插件之间的唯一通道"要避免的。
     *    `internal` 使它对同一编译模块（含 associate 的 loaderTest）可见，
     *    对生产代码的其它模块不可见。
     *
     * ⚠️ 测试必须**在卸载前**抓住返回的引用：卸载会关闭 ClassLoader 并清空本表，
     *    之后再取就只能得到 null。见 FakePluginSnapshot 的注释。
     */
    internal fun pluginInstanceForTest(id: String): Plugin? = records[id]?.instance

    /**
     * 测试用：该插件**实际被类加载器打开**的副本路径（null = 当前没有副本）。
     *
     * ⚠️ 存在的理由：Windows 上的"文件被占用"在 Linux 上**测不出来**，所以断言必须落在
     *    **机理**上——"加载的是副本而不是原件"。没有这个访问器就只能靠反射去掏记录。
     */
    internal fun loadedCopyPathForTest(id: String): Path? = records[id]?.loadedJarPath

    /** 测试用：加载副本的私有目录（`plugins/.loaded-copies/`）。 */
    internal fun jarCacheDirForTest(): Path = jarCache.dir

    /**
     * 测试用：该插件类加载器**实际持有的 URL**。
     *
     * ⚠️ 这条才是"类加载器打开的是哪一份文件"的**直接证据**。
     *    只断言记录里的 [PluginRecord.loadedJarPath] 是不够的——那只是一个字段，
     *    实现完全可以一边把它填成副本、一边仍旧去开原件（那种实现本地全绿、
     *    Windows 上照样炸）。变异验证会专门打这个洞（见 CopyLoadTest 注释）。
     */
    internal fun classLoaderUrlsForTest(id: String): List<String> =
        records[id]?.classLoader?.urLs?.map { it.toString() } ?: emptyList()

    // ========================================================================
    // 发现与装载
    // ========================================================================

    /**
     * 扫描 [pluginsDir]，装载全部 jar，然后按依赖拓扑顺序启动可行的插件。
     *
     * ⚠️ 返回本次**成功启动**的插件 id 列表（不含被阻塞/被禁用者）——
     *    阻塞与禁用的明细在 [statuses] 里，用状态表达而不是靠返回值的"成功与否"。
     */
    fun discoverAndStart(): List<String> {
        synchronized(lock) {
            // ★ 先清扫孤儿副本（上次崩溃留下的、以及不再被任何在册记录引用的）。
            //    放在扫描**之前**：此刻在册记录的集合就是"还要用哪些副本"的真相。
            //    ⚠️ 判据必须是"在册记录引用了它"，不能是"文件比某个时间新"——
            //       后者会在运维重启/时钟回拨期间误删正在使用的副本。
            jarCache.sweepOrphans(records.values.mapNotNull { it.loadedJarPath }.toSet())

            val jars = listJars()
            jars.forEach { installLocked(it) }
            return reconcileLocked()
        }
    }

    /**
     * 装载单个 jar（不启动）。
     *
     * 用于 WatchService 收到 CREATE 事件时调用。
     *
     * ⚠️ **重复安装的语义**：同一路径已被装载且其 id 已在册 → 返回既有状态，不重复装载。
     *    这是必需的：WatchService 对同一文件可能投递多个事件（CREATE + MODIFY），
     *    若每次都重新装载，插件会被反复实例化——每次留下一个新 ClassLoader，
     *    旧的那个若不关就泄漏，若关掉则插件正在跑的对象失效。
     *    故"重复安装"必须是**幂等的空操作**。
     */
    fun install(jarPath: Path): PluginOutcome = synchronized(lock) { installLocked(jarPath) }

    /**
     * 调和：把所有 BLOCKED 且依赖现已具备的插件推进到 STARTED。
     *
     * ⚠️ 这是 [PluginState.BLOCKED] 之所以叫"可自愈"的实现：
     *    提供方插件后装载成功 → 调用本方法 → 之前 BLOCKED 的消费方自动起来。
     *    没有这一步，BLOCKED 就退化成"要人工重启"，与 DISABLED 的区别也就名存实亡。
     *
     * @return 本次实际启动的插件 id。
     */
    fun reconcile(): List<String> = synchronized(lock) { reconcileLocked() }

    private fun installLocked(jarPath: Path): PluginOutcome {
        if (!Files.isRegularFile(jarPath) || !jarPath.fileName.toString().endsWith(".jar")) {
            return NotFound(jarPath.toString(), "不是 .jar 文件：$jarPath")
        }

        // 幂等：同一路径已装载。
        jarToId[jarPath]?.let { existingId ->
            records[existingId]?.let { return Ok(it.status) }
        }

        // ---- 探查（不加载类；不兼容在此被拒，插件代码零执行）----
        val probe =
            try {
                PluginArtifacts.probe(jarPath, coreSpiVersion)
            } catch (e: Exception) {
                // 探查内部的意外异常：按"该 jar 有问题"处理，不拖垮其它插件。
                // ⚠️ 只 catch Exception：探查内部的 LinkageError 已在 PluginArtifacts 里
                //    分类处理并转成 Failed；若这里还有 Error 冒出来，说明是加载器缺陷。
                val id = jarPath.fileName.toString().removeSuffix(".jar")
                return recordDisabled(id, jarPath, "探查插件时异常：${e.javaClass.name}: ${e.message}")
            }

        when (probe) {
            is ProbeOutcome.Failed -> return recordDisabled(probe.id, jarPath, probe.reason)
            is ProbeOutcome.Described -> {
                val id = probe.id

                // ---- 同一个 jar 重复安装 → 幂等空操作 ----
                // ⚠️ 这条必须在"重复 id"判定**之前**：同一个路径的重复安装是
                //    WatchService 的常态（一次写入常投递 CREATE+MODIFY），
                //    若走到下面的分支就会被误报成"id 冲突"，把一个正常的重复事件
                //    变成一条吓人的 DISABLED。真正的"两个不同 jar 抢同一个 id"
                //    才需要报错。
                records[id]?.let { incumbent ->
                    if (incumbent.jarPath == jarPath) {
                        return Ok(incumbent.status)
                    }
                }

                // ---- 重复 id：两个**不同** jar 声称自己是同一个插件 ----
                // ⚠️ 这是**运维失误**（plugin-api 的 PluginDescriptor 注释明说"应当报错
                //    而不是让后者静默覆盖前者"）。故新来的那个被拒。
                records[id]?.let { incumbent ->
                    return recordDisabled(
                        id,
                        jarPath,
                        "插件 id 与已装插件冲突：$id 已由 ${incumbent.jarPath.fileName} 提供" +
                            "（状态 ${incumbent.state}）。同一 id 只允许一个 jar；" +
                            "请改用不同的 id 或先卸载已装的那个。",
                    )
                }

                // ---- ★ 加载副本：先把原件复制到私有目录 ----
                // ⚠️ 这一步是本模块在 Windows 上能否工作的分水岭：类加载器必须打开
                //    **副本**，`plugins/` 里的原件**从不被持有**，否则 Windows 会拒绝
                //    删除/覆盖运行中的 jar（Java 的 JarFile 不带 FILE_SHARE_DELETE），
                //    于是"运维丢个新 jar 即完成升级"这条硬需求在 Windows 上不成立。
                //    详见 PluginJarCache 的文件头。
                val loadedCopy =
                    try {
                        jarCache.copyOf(jarPath, id)
                    } catch (e: Exception) {
                        // 复制失败 = 装不上；**不**回退去直接开原件（那会把缺陷重新引进来）。
                        return recordDisabled(
                            id,
                            jarPath,
                            "无法创建加载副本（原件未被改动）：${e.javaClass.simpleName}: ${e.message}",
                        )
                    }

                val rec =
                    PluginRecord(
                        id = id,
                        jarPath = jarPath,
                        loadedJarPath = loadedCopy,
                        descriptor = probe.descriptor,
                    )
                rec.state = PluginState.DISCOVERED
                records[id] = rec
                jarToId[jarPath] = id
                return Ok(rec.status)
            }
        }
    }

    /**
     * 启动一个已装载的插件（LOADED/BLOCKED → STARTED）。
     *
     * ⚠️ 与 [reconcile] 的关系：本方法是"针对一个 id 的显式启动请求"，
     *    它同样要过依赖校验；若依赖不满足则 BLOCKED，而不是"强行启动"。
     *    把依赖校验放在**唯一**一处（[tryStartLocked]）是刻意的：
     *    任何"显式启动可以跳过校验"的例外都会立刻变成绕过路径。
     */
    fun start(id: String): PluginOutcome =
        synchronized(lock) {
            val rec = records[id] ?: return NotFound(id, "未装载插件：$id")
            if (rec.state == PluginState.STARTED) return Ok(rec.status)
            if (rec.state == PluginState.DISABLED) {
                return Rejected(rec.status)
            }
            reconcileLocked()
            return records[id]?.let { Ok(it.status) } ?: NotFound(id, "未装载插件：$id")
        }

    // ========================================================================
    // 调和：按拓扑序启动
    // ========================================================================

    private fun reconcileLocked(): List<String> {
        // ⚠️ 累加器必须是**本次调用**的局部变量。写成字段会让两次 reconcile 的结果
        //    互相污染（第二次返回第一次启动过的 id），而调用方据此判断"本次是否启动了什么"
        //    会得到错误结论——典型的静默错误。
        val newlyStarted = ArrayList<String>()

        // ⚠️ 循环直到没有进展。理由：一次拓扑排序只能处理**同一轮**的启动
        //    （如 A 提供能力给 B），而"B 启动后又提供了能力给 C"需要下一轮。
        //    §6.2 只说"做拓扑排序"，但真正的语义是**求不动点**：
        //    依赖具备即启动，直到没有新的可启动者。
        //    不做循环的话，三层依赖链 A→B→C 只会起来 A 与 B（若 C 的排序靠后）。
        while (true) {
            val candidates =
                records.values
                    .filter { it.state == PluginState.DISCOVERED || it.state == PluginState.BLOCKED }
            if (candidates.isEmpty()) break

            val nodes =
                candidates
                    .map { rec ->
                        // descriptor 为 null 说明是探查阶段就失败的记录，其状态已是 DISABLED，
                        // 不会出现在 candidates 里；这里兜底跳过而不是抛异常。
                        val d = rec.descriptor ?: return@map null
                        PlanNode(rec.id, rec.jarPath, d.provides, d.requires)
                    }.filterNotNull()

            // ⚠️⚠️ 【候选集之外还必须喂"已启动提供方"】
            //    candidates 只含 DISCOVERED / BLOCKED 的插件，而已在跑（STARTED）的提供方
            //    不在其中——它提供的能力只存在于注册表里。若不喂进去，会出现两类缺陷：
            //      1. **后装入的消费方永远起不来**：提供方已启动，运维后投放消费方 jar，
            //         候选集里只有消费方 → 规划器判"无插件提供能力" → 永久 BLOCKED。
            //      2. **诊断缺失**：有提供方但主版本不满足时，原因退化成"无插件提供能力"，
            //         而运维据此会去找一个根本不缺的插件。
            //    两者都是"候选集 ≠ 全部事实"造成的，故事实必须显式喂给规划器。
            val startedProviders =
                registry.snapshot().associate {
                    it.capability.name to ExternalProvider(it.pluginId, it.capability)
                }

            val plan = DependencyPlanner.plan(nodes, startedProviders)
            var progressed = false

            // 先按拓扑序尝试启动可行的。
            plan.order.forEach { node ->
                if (tryStartLocked(node.id)) {
                    progressed = true
                    newlyStarted.add(node.id)
                }
            }
            // 再把阻塞原因写进状态（BLOCKED 必带原因，由 PluginStatus 强制）。
            plan.blocked.forEach { block ->
                records[block.id]?.let { rec ->
                    if (rec.state != PluginState.STARTED) {
                        setBlockedLocked(rec, block.reason, block.blockedBy)
                    }
                }
            }

            if (!progressed) break
        }

        return newlyStarted
    }

    /**
     * 尝试启动一个插件。返回是否**本次真的启动了**。
     *
     * 前置：调用方已做依赖规划（本方法只负责执行与副作用）。
     */
    private fun tryStartLocked(id: String): Boolean {
        val rec = records[id] ?: return false
        if (rec.state == PluginState.STARTED) return false
        if (rec.state == PluginState.DISABLED) return false
        val descriptor = rec.descriptor ?: return false

        // ---- 1) 依赖校验（与卸载/重载共用同一份判定）----
        val missing = unsatisfiedRequirements(descriptor.requires)
        if (missing.isNotEmpty()) {
            setBlockedLocked(rec, "依赖不满足（可自愈）：${missing.joinToString("；")}", emptyList())
            return false
        }

        // ---- 2) 装载：开 CL、实例化、onLoad ----
        if (rec.instance == null) {
            val loadOutcome = loadLocked(rec)
            if (loadOutcome != null) return false // 已置 DISABLED
        }

        // ---- 3) 能力可用性预检（不注册，只查）----
        // ⚠️ 预检与真正注册分开，是为了让"重复提供能力"在 onStart **之前**就被发现：
        //    若先 onStart 再注册，一个重复提供者的 onStart 已经起了线程/申请了资源，
        //    随后注册失败要回滚——回滚路径越多，漏掉回收的风险越大。
        val duplicate = findDuplicateCapability(descriptor)
        if (duplicate != null) {
            // 注意：此处 rec 可能已经 LOADED（instance 非 null），要按卸载时序清理。
            setDisabledLocked(rec, duplicate)
            return false
        }

        // ---- 4) onStart + 注册能力 ----
        val ctx = rec.context ?: return false
        try {
            markCall(rec.id, "onStart")
            rec.instance?.onStart()
        } catch (e: Exception) {
            // ⚠️⚠️ **半启动**：onStart 已经跑了一半（可能起了线程、注册了监听、开了外部资源）。
            //    SPI 契约明确要求"onStop 必须能在 onStart 未成功的情况下被调用"，
            //    而原实现直接跳到 cleanup（回收受管资源 → onUnload → 关 ClassLoader），
            //    **从不调用 onStop** —— 插件自己申请的东西无人收尾，而文案还写着
            //    "已按卸载时序回收（onStop → 回收 → …）"，等于把没做的事写成了做了。
            //    （2026-11-02 审计发现。）
            //    ⚠️ onStop 自身抛异常不能挡住核心回收：异常记录进 reason，继续往下走。
            try {
                markCall(rec.id, "onStop")
                rec.instance?.onStop()
            } catch (stopErr: Exception) {
                rec.reason = "onStop 在'半启动'清理时抛出异常（已忽略并继续回收）：" +
                    "${stopErr.javaClass.name}: ${stopErr.message}"
            } catch (stopErr: LinkageError) {
                rec.reason = "onStop 在'半启动'清理时触发类加载错误（已忽略并继续回收）：" +
                    "${stopErr.javaClass.name}: ${stopErr.message}"
            }
            setDisabledLocked(
                rec,
                "onStart 抛出异常，插件已停用：${e.javaClass.name}: ${e.message}。" +
                    "已按卸载时序回收其受管资源（onStop → 回收 → onUnload → 关 ClassLoader），" +
                    "不会留下残留线程或类。",
                stopAndClean = true,
            )
            return false
        } catch (e: LinkageError) {
            setDisabledLocked(
                rec,
                "onStart 触发类加载错误（插件针对不兼容的 SPI 编译或 jar 损坏）：" +
                    "${e.javaClass.name}: ${e.message}",
                stopAndClean = true,
            )
            return false
        }

        // ⚠️ 能力**在 onStart 成功之后**才注册：注册即代表"可被别人依赖"，
        //    若注册发生在 onStart 之前（或 onStart 会失败而仍注册），
        //    消费方可能拿到一个**尚未启动的提供方**并开始工作。
        descriptor.provides.forEach { cap ->
            registry.register(cap, rec.id, rec.instance ?: return@forEach)
        }
        ctx.updateSatisfiedRequires(satisfiedRequires(descriptor.requires, registry))

        rec.state = PluginState.STARTED
        rec.reason = null
        markCall(rec.id, "STARTED")
        return true
    }

    /**
     * 装载（开类加载器 + 实例化 + onLoad）。
     *
     * @return null 表示成功；非 null 表示已置 DISABLED（调用方直接返回）。
     */
    private fun loadLocked(rec: PluginRecord): String? {
        // ⚠️ 只开**副本**。拿不到副本就明确停用，**不回退**去开 plugins/ 里的原件：
        //    回退会静默地把"Windows 上无法替换运行中 jar"的缺陷重新引进来，
        //    而那种失败在本机（Linux）永远看不见。
        val jarForLoading = rec.loadedJarPath
        if (jarForLoading == null) {
            setDisabledLocked(rec, "内部错误：缺少加载副本（不从 plugins/ 直接加载原件）")
            return "no-copy"
        }
        val cl =
            try {
                PluginArtifacts.openClassLoader(jarForLoading)
            } catch (e: Exception) {
                setDisabledLocked(rec, "无法建立类加载器：${e.javaClass.name}: ${e.message}")
                return "classloader"
            }
        rec.classLoader = cl

        val instance =
            try {
                PluginArtifacts.instantiate(cl, rec.descriptor?.id, rec.jarName)
            } catch (e: PluginArtifactException) {
                setDisabledLocked(rec, e.message ?: "实例化失败", stopAndClean = true)
                return "instantiate"
            } catch (e: LinkageError) {
                setDisabledLocked(rec, "实例化时类加载失败：${e.javaClass.name}: ${e.message}", stopAndClean = true)
                return "instantiate-linkage"
            }

        rec.instance = instance

        // 实例的 descriptor 可能与清单不一致（清单说 1.0.0，实例说 2.0.0）。
        // ⚠️ 以**实例**为准并重新校验 spiVersion：清单是缓存，运行时才是事实。
        //    若这里放过不一致，就会出现"清单说兼容、实际编译针对 2.0.0"的插件跑起来，
        //    而它随时可能在某个方法调用上抛 AbstractMethodError。
        val actual =
            try {
                instance.descriptor
            } catch (e: LinkageError) {
                setDisabledLocked(rec, "读取 descriptor 时类加载失败：${e.javaClass.name}: ${e.message}", true)
                return "descriptor"
            }

        val incompat = SpiVersion.incompatibilityReasonFor(actual.spiVersion, coreSpiVersion)
        if (incompat != null) {
            setDisabledLocked(rec, incompat, stopAndClean = true)
            return "spi"
        }
        if (rec.descriptor != null && actual.id != rec.descriptor?.id) {
            setDisabledLocked(
                rec,
                "清单文件的 id（${rec.descriptor?.id}）与插件实例的 id（${actual.id}）不一致。" +
                    "清单是描述符的缓存，不一致意味着 jar 被打包错了（或清单没更新），必须人工修正。",
                stopAndClean = true,
            )
            return "id-mismatch"
        }
        rec.descriptor = actual

        val ctx =
            PluginContext(
                descriptor = actual,
                pluginId = rec.id,
                registry = registry,
                table = resourceTable,
                services = services,
                satisfiedRequires = satisfiedRequires(actual.requires, registry),
            )
        rec.context = ctx

        try {
            markCall(rec.id, "onLoad")
            instance.onLoad(ctx)
        } catch (e: Exception) {
            setDisabledLocked(
                rec,
                "onLoad 抛出异常，插件已停用：${e.javaClass.name}: ${e.message}",
                stopAndClean = true,
            )
            return "onLoad"
        } catch (e: LinkageError) {
            setDisabledLocked(rec, "onLoad 触发类加载错误：${e.javaClass.name}: ${e.message}", true)
            return "onLoad"
        }

        rec.state = PluginState.LOADED
        markCall(rec.id, "LOADED")
        return null
    }

    // ========================================================================
    // ★ 卸载不变量
    // ========================================================================

    /**
     * 停止一个插件（STARTED → STOPPED），**先做与卸载完全相同的依赖校验**。
     *
     * ⚠️ 【为什么 stop 也要过依赖校验，而不是只有 unload 要】
     *    §6.2 的不变量是"被依赖的插件不允许先于其后继卸载"，而
     *    **停止同样会让依赖方脚下的实现失效**：能力在 stop 时就从注册表里摘掉了
     *    （见 [stopLocked]），消费方随即查到 null。
     *    若 stop 不校验，就出现一条"不清依赖、只停插件"的绕过路径——
     *    它比 unload 更隐蔽，因为它不删文件、看起来无害。
     *
     *    故本实现把二者的校验统一到 [blockedDependentsLocked] 一处。
     *    ⚠️ 注意"能力在 stop 时摘掉"本身也是刻意的：`requireCapability` 的语义是
     *       "当前可用的能力"，一个已停止的提供方不满足它。若不摘，
     *       消费方会拿到一个**已停止插件**的实现，调用它得到的行为未定义。
     */
    fun stop(id: String): PluginOutcome =
        synchronized(lock) {
            val rec = records[id] ?: return NotFound(id, "未装载插件：$id")
            if (rec.state == PluginState.STOPPED || rec.state == PluginState.UNLOADED) {
                return Ok(rec.status)
            }
            if (rec.state == PluginState.DISABLED) return Rejected(rec.status)
            if (rec.state == PluginState.BLOCKED || rec.state == PluginState.DISCOVERED) {
                // 从未启动，无需依赖校验（它没有任何被依赖的能力在注册表里）。
                rec.state = PluginState.STOPPED
                return Ok(rec.status)
            }

            // ⚠️ 只有**真的**有活着的依赖方时才拒绝（见 blockedDependentsLocked 的注释）。
            val dependents = blockedDependentsLocked(id)
            val live = dependents.filter { it.isLiveBlocker }
            if (live.isNotEmpty()) {
                return blocked(id, unloadBlockReason(id, live), live)
            }
            stopLocked(rec)
            Ok(rec.status)
        }

    /**
     * 卸载一个插件：STOPPED → UNLOADED，并在最后关闭类加载器。
     *
     * ⚠️⚠️ **本方法没有 force 参数，且永不会有。** 见文件头第 1 条。
     *
     * 完整时序（§6.3 定稿）：
     *   onStop → 取消该插件任务/关闭其经核心申请的资源 → onUnload → 关 URLClassLoader
     */
    fun unload(id: String): PluginOutcome =
        synchronized(lock) {
            val rec = records[id] ?: return NotFound(id, "未装载插件：$id")

            if (rec.state == PluginState.UNLOADED) return Ok(rec.status)

            // ---- ★ 依赖校验：被依赖者不得先于其后继卸载 ----
            // ⚠️ 只把**活着的**依赖方（LOADED / STARTED）算作阻塞。
            //    未启动的声明依赖方不阻塞——否则会造成死锁：卸载 A 要求先卸 B，
            //    而 B 正因缺能力 BLOCKED 着，两者就都卸不掉了。见 blockedDependentsLocked。
            val dependents = blockedDependentsLocked(id)
            val live = dependents.filter { it.isLiveBlocker }
            if (live.isNotEmpty()) {
                // 状态**保持原样**（不改成 BLOCKED）：卸载被拒是"操作被拒"，
                // 不是"插件进入了新状态"。若把状态改成 BLOCKED，一个正在 STARTED
                // 服务的插件会因为一次被拒的卸载请求而被误标为"依赖不满足"。
                return blocked(id, unloadBlockReason(id, live), live)
            }

            // ⚠️ DISABLED 的坏 jar 也必须能卸掉。它没有 contex/instance，
            //    但可能持有 ClassLoader（load 中途失败时开的）——必须关，
            //    否则 jar 文件句柄一直被占，运维修好文件也无法覆盖。
            if (rec.state != PluginState.DISABLED) {
                stopLocked(rec)
            } else {
                // DISABLED 路径：状态里可能残留 instance/CL（如 onStart 抛异常后被停用）。
                // 仍走同一套清理，保证 ClassLoader 一定被关。
                cleanupAfterStopLocked(rec)
            }
            rec.state = PluginState.UNLOADED
            records.remove(id)
            jarToId.remove(rec.jarPath, id)
            markCall(id, "UNLOADED")
            Ok(rec.status)
        }

    /**
     * 重载（替换 jar 升级）。
     *
     * ⚠️⚠️ §6.2：「**reload（替换 jar 升级）走完全相同的校验**：不因'只是升级'而放宽依赖检查。」
     *
     * 这正是"最容易写错"的地方，因为最自然的实现是：
     *   ① 先卸载旧的（既然马上要装新的，卸载看起来是"自己的事"）
     *   ② 再装载新 jar
     * 而 ① 若跳过依赖校验，就出现了绕过路径：**"升级"成了清依赖的通道**。
     * 运维不需要任何特殊权限，只要反复 reload 就能把一条依赖链拆掉。
     *
     * 故本实现的顺序是：
     *   1. 依赖校验（与 unload 完全相同的一处代码）→ 不过则 BLOCKED，**什么都不做**；
     *   2. 卸载旧的（此时校验已通过）；
     *   3. 装载新 jar。若失败 → 插件处于 UNLOADED/DISABLED，依赖方已在第 2 步被挡在外面过
     *      （它们要么已被卸载，要么从未依赖成功——总之第 1 步保证了此刻没有活的依赖方）。
     *
     * ⚠️ 第 3 步失败为什么可以接受：因为第 1 步已经保证"卸载不会破坏任何活着的依赖方"。
     *    失败的结果是"这个插件没了"，而不是"某个正在跑的插件脚下被抽走实现"。
     *    前者运维立刻能看到（状态是 DISABLED/UNLOADED + 原因），后者是静默的。
     *
     * @param replacementJar 新的 jar 路径；null 表示"就地重载"（同一个 jar 文件，
     *        内容已被替换）。就地重载要求先关 ClassLoader 才能读到新内容——
     *        本方法先卸后装，天然满足。
     */
    fun reload(
        id: String,
        replacementJar: Path? = null,
    ): PluginOutcome =
        synchronized(lock) {
            val rec = records[id] ?: return NotFound(id, "未装载插件：$id")

            // ---- 1) 与 unload 完全相同的依赖校验 ----
            // ⚠️ 复用**同一个** blockedDependentsLocked + isLiveBlocker 判定，
            //    不另写一份。两份判定迟早会分叉，而分叉的那天就是后门出现的那天。
            val dependents = blockedDependentsLocked(id)
            val live = dependents.filter { it.isLiveBlocker }
            if (live.isNotEmpty()) {
                return blocked(
                    id,
                    "重载被拒（与卸载走完全相同的校验，§6.2：不因" +
                        "'只是升级'而放宽依赖检查）：" + unloadBlockReason(id, live),
                    live,
                )
            }

            val targetJar = replacementJar ?: rec.jarPath
            val wasStarted = rec.state == PluginState.STARTED

            // ---- 2) 卸载旧的 ----
            unloadLocked(id)

            // ---- 3) 装载新的 ----
            val installOutcome = installLocked(targetJar)
            if (installOutcome is Rejected || installOutcome is NotFound) {
                // 新 jar 有问题：旧插件已卸载。状态必须**保留**在册，
                // 否则运维会看到"插件消失了"而不是"D 插件坏了 + 原因"。
                val reason =
                    "重载失败：新 jar（${targetJar.fileName}）无法装载——" +
                        "${installOutcome.status.reason ?: "未知原因"}；旧插件已卸载，当前该插件不可用。"
                val failed = PluginRecord(id = id, jarPath = targetJar)
                failed.state = PluginState.DISABLED
                failed.reason = reason
                records[id] = failed
                jarToId[targetJar] = id
                return Rejected(failed.status)
            }

            // 装载成功 → 若原先在跑，则按依赖重新启动（依赖在步骤 1 校验过，
            // 期间持有全局锁，故不会发生变化）。
            if (wasStarted) {
                reconcileLocked()
            }
            return records[id]?.let { Ok(it.status) } ?: NotFound(id, "重载后未装载：$id")
        }

    /** 卸载的内部版本（假定调用方已持有锁且已通过依赖校验）。 */
    private fun unloadLocked(id: String) {
        val rec = records[id] ?: return
        if (rec.state != PluginState.DISABLED) {
            stopLocked(rec)
        } else {
            cleanupAfterStopLocked(rec)
        }
        records.remove(id)
        jarToId.remove(rec.jarPath, id)
        markCall(id, "UNLOADED")
    }

    /**
     * 停止插件本体（onStop → 回收受管资源 → onUnload → 关 ClassLoader）。
     *
     * ⚠️ 顺序**不得**调整。§6.3 定稿：
     *    「卸载时序：onStop → 取消该插件任务/关闭其经核心申请的资源 → onUnload → 关 URLClassLoader」
     *
     * ⚠️ [onStop] 必须在 [onUnload] **之前**，且即使 onStop 抛异常也要继续往后走——
     *    plugin-api 的 Plugin 注释明说"onStop 必须能在 onStart 未成功的情况下被调用
     *    （半启动状态）"。反过来，**不能**因为 onStop 抛异常就跳过后面的回收：
     *    那会让"一个写错 onStop 的插件"造成每次卸载泄漏一批线程。
     *    这是"核心强制回收"与"靠插件自觉"的分水岭——回收不由插件回调的成功与否决定。
     */
    private fun stopLocked(rec: PluginRecord) {
        if (rec.state == PluginState.STARTED || rec.state == PluginState.LOADED) {
            val instance = rec.instance
            if (instance != null) {
                try {
                    markCall(rec.id, "onStop")
                    instance.onStop()
                } catch (e: Exception) {
                    // 记入状态原因但不中断回收；插件作者应当能看到自己的异常。
                    rec.reason = "onStop 抛出异常（已忽略并继续回收资源）：${e.javaClass.name}: ${e.message}"
                } catch (e: LinkageError) {
                    rec.reason = "onStop 触发类加载错误（已忽略并继续回收）：${e.javaClass.name}: ${e.message}"
                }
            }
        }
        rec.state = PluginState.STOPPED
        cleanupAfterStopLocked(rec)
    }

    /** 回收受管资源 → onUnload → 关 ClassLoader。 */
    private fun cleanupAfterStopLocked(rec: PluginRecord) {
        // ---- 回收该插件名下全部受管资源（§6.3 的核心强制回收）----
        val report = resourceTable.releaseAll(rec.id)
        if (report.hasFailures) {
            val detail = report.failures.joinToString("；") { "${it.first}: ${it.second.javaClass.name}" }
            rec.reason = listOfNotNull(rec.reason, "回收受管资源时部分失败：$detail").joinToString("；")
        }

        // ---- 摘掉能力登记（必须在关 ClassLoader 之前：注册表持有实现实例）----
        registry.release(rec.id)

        // ---- 通知依赖方：它们的 requireCapability 视图已过期 ----
        refreshDependentViewsLocked()

        // ---- onUnload ----
        rec.instance?.let { instance ->
            try {
                markCall(rec.id, "onUnload")
                instance.onUnload()
            } catch (e: Exception) {
                rec.reason =
                    listOfNotNull(rec.reason, "onUnload 抛出异常：${e.javaClass.name}: ${e.message}")
                        .joinToString("；")
            } catch (e: LinkageError) {
                rec.reason =
                    listOfNotNull(rec.reason, "onUnload 触发类加载错误：${e.javaClass.name}")
                        .joinToString("；")
            }
        }

        // ---- 关 ClassLoader（最后一步）----
        rec.closeClassLoaderUnlessBlocked()

        // ---- ★ 然后才删加载副本 ----
        // ⚠️ 顺序不能反：Windows 上只要还有句柄没关，删副本就会被 AccessDeniedException
        //    挡住。先关 CL 再删，是本改动能在 Windows 上成立的**前提**（在 Linux 上
        //    两种顺序都能过，故这条顺序只能靠注释与用例钉住，不能靠本地观察）。
        //    删不掉也不抛：那是"还有别人的句柄"的信号，记录由 GC 兜底，不该让卸载失败。
        if (rec.loadedJarPath != null) {
            // ⚠️ 不变量：删副本之前类加载器**必须**已经关掉。
            //    Windows 上只要还有句柄，delete 就会被 AccessDeniedException 挡住——
            //    而 Linux 上两种顺序都能过。故这条顺序**在本地无法用行为观察验证**，
            //    改成在代码里显式 check：把"能不能删"变成一个当场失败的不变量。
            //    （删不掉时若静默继续，症状是私有目录缓慢堆积，没人会发现。）
            check(rec.classLoader == null) {
                "内部错误：删除加载副本之前必须先关闭类加载器（Windows 上句柄未关就删不掉）"
            }
            jarCache.delete(rec.loadedJarPath)
            rec.loadedJarPath = null
        }
        markCall(rec.id, "CLOSED")
    }

    /** 刷新所有插件的能力视图（某提供方状态变化后调用）。 */
    private fun refreshDependentViewsLocked() {
        records.values.forEach { rec ->
            val desc = rec.descriptor ?: return@forEach
            rec.context?.updateSatisfiedRequires(satisfiedRequires(desc.requires, registry))
        }
    }

    // ========================================================================
    // 依赖判定的唯一实现点
    // ========================================================================

    /**
     * 找出**当前真正阻塞** [targetId] 卸载/停止的依赖方。
     *
     * ⚠️ 这是 §6.2 卸载不变量的唯一实现点。所有声称"要卸载/停止/重载"的路径
     *    都必须经过它，否则就存在绕过。
     *
     * 判定规则：
     *   - 遍历**所有在册插件**（不只 STARTED 的），检查其 requires 是否命中
     *     目标提供的某个能力（`isSatisfiedBy`：名相同 + 主版本相同）。
     *   - 只有状态为 **LOADED / STARTED** 的依赖方才构成阻塞（理由见文件头第 3 点）。
     *   - 未启动的声明依赖方**也返回**，但调用方用 [DependentRef.state] 区分；
     *     [hasLiveBlocker] 是对"是否真的阻塞"的判据。
     *
     * ⚠️ 【为什么用 requires 而不是"当前注册表里的引用"】
     *    注册表只记录"谁提供"，不记录"谁在用"。而依赖关系是**声明**出来的
     *    （§6.2 的 requires/provides 偏序），声明比运行时引用更可靠：
     *    一个插件可能此刻还没调用能力（惰性使用），但它的声明已经成立，
     *    卸载提供方会让它在下一秒崩溃。按"声明"判定才是偏序的本意。
     */
    private fun blockedDependentsLocked(targetId: String): List<DependentRef> {
        val target = records[targetId] ?: return emptyList()
        val provided = target.descriptor?.provides ?: emptyList()
        if (provided.isEmpty()) return emptyList()

        val result = ArrayList<DependentRef>()
        records.values.sortedBy { it.id }.forEach { other ->
            if (other.id == targetId) return@forEach
            val requires = other.descriptor?.requires ?: return@forEach
            requires
                .filter { req -> provided.any { req.isSatisfiedBy(it) } }
                .forEach { req ->
                    // ⚠️ 未启动的声明依赖方也**返回**（运维需要看到依赖拓扑），
                    //    是否真的阻塞由 DependentRef.isLiveBlocker 判定。
                    //    在这里就过滤掉会让"告知"与"阻塞"两件事失去区分。
                    result.add(DependentRef(other.id, req.toString(), other.state))
                }
        }
        return result
    }

    /*
     * 是否存在**真正阻塞**的依赖方（LOADED / STARTED）。
     *
     * ⚠️ 判据已收进 [DependentRef.isLiveBlocker]，此处不再另设一个函数——
     *    两个地方表达同一条规则，就会出现"改了一个忘了另一个"。
     */

    /** 卸载/重载被拒时的人可读原因（必须列出依赖方，§6.2 明文要求）。 */
    private fun unloadBlockReason(
        targetId: String,
        dependents: List<DependentRef>,
    ): String {
        val detail = dependents.joinToString("、") { "${it.pluginId}（依赖 ${it.capability}，状态 ${it.state}）" }
        return "被依赖的插件不允许先于其后继卸载（§6.2）：插件 $targetId 正被以下插件依赖：$detail。" +
            "请先卸载这些依赖方，或接受它们停机；" +
            "本实现不提供 force 之类的绕过路径——没有绕过路径，就没有绕过依赖校验的后门。"
    }

    /** 计算某组 requires 中**当前未被满足**的（用于 BLOCKED 的原因文本）。 */
    private fun unsatisfiedRequirements(requires: List<CapabilityRequirement>): List<String> {
        val result = ArrayList<String>()
        requires.forEach { req ->
            val reg = registry.lookup(req.name)
            when {
                reg == null ->
                    // 注意措辞：必须能回答"缺哪个能力哪个版本"（task 验收要求）。
                    result.add("无已启动的插件提供能力 $req（需要 ${req.name} 主版本 ${req.major}）")
                !req.isSatisfiedBy(reg.capability) ->
                    result.add(
                        "能力 ${req.name} 的提供方（插件 ${reg.pluginId}）版本为 ${reg.capability.version}，" +
                            "不满足 $req（需要主版本 ${req.major}）",
                    )
            }
        }
        return result
    }

    /**
     * 预检：本插件声明提供的能力是否已被别人提供。
     *
     * @return 非 null 即人可读的拒绝原因。
     */
    private fun findDuplicateCapability(descriptor: PluginDescriptor): String? {
        descriptor.provides.forEach { cap ->
            val incumbent = registry.lookup(cap.name)
            if (incumbent != null && incumbent.pluginId != descriptor.id) {
                return "能力 ${cap.name} 已被插件 ${incumbent.pluginId} 提供（${incumbent.capability}），" +
                    "本插件 ${descriptor.id} 不得重复提供（声明为 $cap）。" +
                    "同名能力必须只有一个提供方（capabilities(Class) 查询不带版本参数）。"
            }
        }
        return null
    }

    // ========================================================================
    // 状态设置（带清理）
    // ========================================================================

    private fun setBlockedLocked(
        rec: PluginRecord,
        reason: String,
        blockedBy: List<String>,
    ) {
        val suffix = if (blockedBy.isEmpty()) "" else "（被依赖方：${blockedBy.joinToString("、")}）"
        rec.state = PluginState.BLOCKED
        rec.reason = reason + suffix
    }

    /**
     * 置 DISABLED 并（可选）按卸载时序清理。
     *
     * ⚠️ [stopAndClean] 的默认值取 false 是刻意的：调用点必须**逐个想清楚**
     *    "此刻是否已经开了 ClassLoader / 调过 onLoad"。默认清理会让"还没装载"的
     *    路径也走一遍 onStop（对一个从未 onLoad 的实例调 onStop 是错的，
     *    plugin-api 的契约把它限定为"onStart 未成功"的情形）。
     */
    private fun setDisabledLocked(
        rec: PluginRecord,
        reason: String,
        stopAndClean: Boolean = false,
    ) {
        if (stopAndClean) {
            cleanupAfterStopLocked(rec)
        }
        rec.state = PluginState.DISABLED
        rec.reason = reason
        markCall(rec.id, "DISABLED")
    }

    /** 记录一个 DISABLED 的坏 jar（探查阶段就失败，连 PluginRecord 都还没建）。 */
    private fun recordDisabled(
        id: String,
        jarPath: Path,
        reason: String,
    ): Rejected {
        // ⚠️⚠️ 【绝不用一个 DISABLED 记录覆盖另一个路径上的在册记录】
        //    records 的键是插件 id，而"两个不同 jar 声称同一个 id"是本方法最危险的调用点：
        //    后一个 jar 被拒是**正确**的，但把它写进 records[id] 会把**正在跑的那个插件**
        //    从在册表里抹掉——症状是它既查不到（status 变成新 jar 的 DISABLED）
        //    也停不掉、卸不掉（没有任何路径再能到达它），其 ClassLoader 与线程随之永久泄漏。
        //    故这里的判据是"路径不同即拒绝写入"，被拒的 jar 只体现在返回值里
        //    （调用方/WatchService 会把它记进 observedActions，运维仍能看到原因）。
        val incumbent = records[id]
        if (incumbent != null && incumbent.jarPath != jarPath) {
            return rejected(
                id,
                "$reason（注意：在册记录未被改动——插件 $id 仍由 " +
                    "${incumbent.jarPath.fileName} 提供，当前状态 ${incumbent.state}）",
            )
        }

        val rec = PluginRecord(id = id, jarPath = jarPath)
        rec.state = PluginState.DISABLED
        rec.reason = reason
        records[id] = rec
        jarToId[jarPath] = id
        markCall(id, "DISABLED")
        return Rejected(rec.status)
    }

    // ========================================================================
    // 杂项
    // ========================================================================

    private fun listJars(): List<Path> {
        if (!Files.isDirectory(pluginsDir)) return emptyList()
        return Files.list(pluginsDir).use { stream ->
            stream
                .filter { Files.isRegularFile(it) }
                .filter { it.fileName.toString().endsWith(".jar") }
                .sorted()
                .toList()
        }
    }

    private fun markCall(
        pluginId: String,
        callback: String,
    ) {
        lifecycleLog.add(LifecycleCall(pluginId, callback, clockNanos.incrementAndGet()))
    }

    /**
     * 整体关闭：卸载全部插件并释放全部受管资源。
     *
     * ⚠️ 与 [unload] 不同，本方法**不**做依赖校验——它是加载器自身的关闭路径
     *    （进程退出 / 测试收尾），此时不存在"依赖方还在服务"的语义：
     *    整个核心都要停了。若这里也走校验，加载器将永远无法关闭。
     *    ⚠️ 这是唯一的例外，且它**不是插件可调用的 API**：它是加载器的生命周期方法，
     *       插件拿不到 PluginLoader 的引用（CoreContext 不暴露它）。
     */
    fun shutdown() {
        synchronized(lock) {
            records.values.toList().forEach { rec ->
                if (rec.state != PluginState.DISABLED) {
                    stopLocked(rec)
                } else {
                    cleanupAfterStopLocked(rec)
                }
                records.remove(rec.id)
                jarToId.remove(rec.jarPath, rec.id)
            }
            resourceTable.releaseEverything()
            registry.snapshot().forEach { registry.release(it.pluginId) }
            // 兜底清扫：正常路径上每个插件的清理都已删掉自己的副本，
            // 这里把异常路径漏删的残留一并清掉（关闭后不留任何东西）。
            jarCache.sweepOrphans(emptySet())
        }
    }
}
