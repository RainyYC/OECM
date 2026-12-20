/*
 * OECM — plugin-loader
 * 依赖拓扑排序与阻塞判定（§6.2「能力插件的代价」）
 *
 * ⚠️⚠️ 【本文件的中心问题：什么情况下应当"等"，什么情况下应当"修"】
 *
 *  §6.2 定稿的两条状态语义，本文件是它们的唯一落点：
 *    - 依赖不满足 → `BLOCKED`（**可自愈**：等提供方装上/启动后由 reconcile 推动）
 *    - spiVersion 不兼容 / 坏 jar / 描述符非法 → `DISABLED`（**需人工干预**）
 *
 *  把二者混成一个 "ERROR" 会让运维分不清该等还是该修（plugin-api 的原文），
 *  所以在实现上必须有一条清晰的分界，本文件给出的是这条：
 *
 *    ┌─ 能在**不加载任何插件类**的前提下判断的问题 → 本文件的职责，产出 BLOCKED
 *    │   （缺能力、能力主版本不匹配、环依赖 —— 这些的共同点是"与 jar 内容无关"）
 *    └─ 需要打开 jar / 加载类才能发现的问题 → 由 PluginLoader 判 DISABLED
 *        （spiVersion 不兼容、清单非法、类加载失败）
 *
 *  这条分界有个很好的可检验形式：**本文件不 import 任何 java.net / java.lang.reflect**。
 *  它只做"声明之间的推理"。若哪天本文件需要打开 jar，说明分界被破坏了。
 *
 * ⚠️ 【为什么环依赖必须是 BLOCKED 而不是 DISABLED】
 *  环是"依赖拓扑无解"，不是"jar 坏了"。而且它的自愈路径真实存在：
 *  运维撤掉环上的一个插件（或改用不依赖对方的版本）后，其余节点就能启动。
 *  故报 BLOCKED + 把环上的成员列全——列出成员是关键，只说"有环"等于没说。
 */
package com.oecm.plugin.loader

import com.oecm.plugin.Capability
import com.oecm.plugin.CapabilityRequirement

/**
 * 规划出的一个待启动节点。
 *
 * @param id 插件 id。
 * @param jarPath jar 路径（运维定位用）。
 * @param provides 该插件将提供的能力。
 * @param requires 该插件声明依赖的能力。
 */
data class PlanNode(
    val id: String,
    val jarPath: java.nio.file.Path,
    val provides: List<Capability>,
    val requires: List<CapabilityRequirement>,
)

/**
 * 一个**已经启动**的提供方 —— 它的能力当前正由能力注册表对外服务。
 *
 * ⚠️⚠️ 【为什么规划器必须知道它，而它不在 nodes 里】
 *   [DependencyPlanner.plan] 的 `nodes` 是**候选**（尚未启动的插件），
 *   而"某能力已被一个正在跑的插件提供"这件事只存在于注册表里。
 *   若不把它喂进规划器，就会出现一类**真实且致命的误判**：
 *
 *     提供方已启动并正在服务 → 运维后投放一个消费方 jar → 加载器 install + reconcile
 *     → 候选集里只有消费方自己 → 规划器按候选集算"没人提供 cross-management@1.x"
 *     → 消费方被标 BLOCKED（原因还是误导性的"无插件提供能力"）
 *     → 它**永远不会启动**，直到重启核心。而它依赖的能力一直在跑。
 *
 *   同一个缺口还有第二种症状（诊断质量）：BLOCKED 的原因把"无人提供"与
 *   "有提供方但主版本不满足"混为一谈，而这两者的运维处置完全不同
 *   （前者要装插件，后者要升级或返工）——见 [plan] 里对外的分支。
 *
 * @param pluginId 提供方插件 id（人可读的原因里必须点名它）。
 * @param capability 提供方声明的能力（**含实际版本**，原因里必须给出它）。
 */
data class ExternalProvider(
    val pluginId: String,
    val capability: Capability,
)

/** 一个因依赖问题被阻塞的节点。 */
data class PlanBlock(
    val id: String,
    /** 人可读原因（**必填**：PluginStatus 强制 BLOCKED 带原因）。 */
    val reason: String,
    /** 阻塞它的依赖方插件 id（环依赖时是环上的邻居）。 */
    val blockedBy: List<String> = emptyList(),
)

/**
 * 规划结果。
 *
 * ⚠️ [order] 是**拓扑序**（提供方在前，消费方在后）。
 *    §6.2 要求"加载器需按 requires 做拓扑排序"，且"卸载必须严格按逆拓扑序"——
 *    后者直接用 [order] 反转即可，不需要第二套算法。
 */
data class PlanningResult(
    val order: List<PlanNode>,
    val blocked: List<PlanBlock>,
) {
    val idOrder: List<String> get() = order.map { it.id }
    val blockedIds: Set<String> get() = blocked.map { it.id }.toSet()
}

/**
 * 依赖规划器 —— 纯函数，无状态，不触碰文件系统。
 *
 * 之所以做成纯函数（而不是把逻辑揉进 PluginLoader）：这部分是最需要**独立单测**的，
 * 而它的输入输出都是不可变数据，测试可以直接构造"能力 A 缺提供方"这类场景，
 * 不需要造 jar、不需要起线程。P1 的教训是"看着像覆盖了不算覆盖"，
 * 而纯函数的断言最容易做到变异验证（改坏必红）。
 */
object DependencyPlanner {
    /**
     * 对一组节点做拓扑排序并判定阻塞。
     *
     * @param nodes 全部待规划节点。同一 id 重复出现时**保留第一个**并忽略后者——
     *              重复 id 的检测在加载器侧（它更清楚哪个 jar 是"已经在跑的那个"），
     *              本函数不重复承担该职责。
     * @param startedProviders **已启动**提供方提供的、当前已在服务的能力（能力名 → 提供方）。
     *        它们不是候选节点（已经在跑，不需要排序），但**必须参与依赖判定**：
     *        候选节点的 requires 若被其中之一满足，它就不该被阻塞（见 [ExternalProvider]）。
     *        默认空 map 表示"没有任何已启动的提供方"，此时行为与只有候选集时完全一致。
     * @return 拓扑序 + 阻塞清单。
     *
     * ⚠️ 【确定性】输出必须与输入顺序无关，否则测试会偶发失败、
     *    而生产上表现为"重启后插件加载顺序变了"——后者极难定位。
     *    故各处的"就绪集合"都按 id 排序后再取。
     */
    fun plan(
        nodes: List<PlanNode>,
        startedProviders: Map<String, ExternalProvider> = emptyMap(),
    ): PlanningResult {
        // 去重：同 id 保留首个。
        val byId = LinkedHashMap<String, PlanNode>()
        nodes.forEach { if (!byId.containsKey(it.id)) byId[it.id] = it }

        // 能力名 → 提供方节点 id。同名能力由多个插件提供时取 id 最小者（确定性），
        // 真正的"重复提供"由 CapabilityRegistry 在注册时拒绝并置 DISABLED。
        val providerOf = HashMap<String, String>()
        byId.values.sortedBy { it.id }.forEach { node ->
            node.provides.forEach { cap ->
                providerOf.putIfAbsent(cap.name, node.id)
            }
        }

        // --- 1) 逐条 requires 判定：无提供方 / 主版本不匹配 → 该节点被阻塞 ---
        val missingBlocks = LinkedHashMap<String, PlanBlock>()
        val edges = LinkedHashMap<String, MutableSet<String>>() // 节点 → 它依赖的节点集合
        byId.keys.forEach { edges[it] = LinkedHashSet() }

        byId.values.forEach { node ->
            val missing = ArrayList<String>()
            node.requires.forEach { req ->
                val providerId = providerOf[req.name]
                if (providerId == null) {
                    // 候选集里没有提供方。**这不等于没人提供**——必须再问一次"已启动的插件"
                    // （startedProviders）。两件事要分开说，理由见 ExternalProvider 的注释。
                    val external = startedProviders[req.name]
                    if (external == null) {
                        // ⚠️ 文案必须点出"缺哪个能力哪个版本"（task 验收要求），
                        //    因为运维拿到 BLOCKED 后唯一的动作就是"去找这个能力的插件"。
                        missing += "无插件提供能力 $req（被插件 ${node.id} 依赖）"
                    } else if (!req.isSatisfiedBy(external.capability)) {
                        // ⚠️⚠️ 【与"无人提供"分开措辞是本分支存在的全部理由】
                        //    有提供方但主版本不满足，运维要做的是**升级/返工**，
                        //    而不是"再去找一个插件"——含糊成"无插件提供能力"会让它
                        //    朝完全错误的方向排查。故此处必须点名提供方与其**实际版本**。
                        //    与 PluginLoader.unsatisfiedRequirements 的措辞保持一致
                        //    （那是同一个判断的另一处落点，两处都不得退化成含糊说法）。
                        missing += "能力 ${req.name} 的提供方（插件 ${external.pluginId}）版本为 " +
                            "${external.capability.version}，不满足 ${node.id} 要求的 $req"
                    }
                    // 满足 → 没有入边：提供方已在跑，不存在"谁先启动"的排序问题。
                    return@forEach
                }
                if (providerId == node.id) {
                    // 自依赖：声明了自己提供的能力。这是环的最简形式，单独报。
                    missing += "插件 ${node.id} 依赖自己提供的能力 $req"
                    edges.getValue(node.id).add(node.id)
                    return@forEach
                }
                val providedCap = byId.getValue(providerId).provides.first { it.name == req.name }
                if (!req.isSatisfiedBy(providedCap)) {
                    // ⚠️ 版本不匹配必须是 BLOCKED 而非静默使用。
                    //    §6.2：主版本变更意味着不兼容变更，是消费方【必须】重新评审的信号。
                    //    静默使用会让"1.x 的消费方跑在 2.0.0 的提供方上"，
                    //    而这类错误在运行期表现为难以归因的行为异常。
                    missing += "能力 ${req.name} 的提供方（插件 $providerId）版本为 " +
                        "${providedCap.version}，不满足 ${node.id} 要求的 $req"
                    edges.getValue(node.id).add(providerId)
                    return@forEach
                }
                edges.getValue(node.id).add(providerId)
            }
            if (missing.isNotEmpty()) {
                missingBlocks[node.id] =
                    PlanBlock(
                        id = node.id,
                        reason =
                            "依赖不满足（可自愈：等提供方装上并启动后自动重试）：" +
                                missing.joinToString("；"),
                    )
            }
        }

        // --- 2) 环检测（Tarjan SCC）。环上节点一律 BLOCKED，且**不参与拓扑排序** ---
        val cycles = findCycles(byId.keys.toList(), edges)
        val cycleBlocks = LinkedHashMap<String, PlanBlock>()
        cycles.forEach { scc ->
            val members = scc.sorted()
            members.forEach { id ->
                val others = members.filter { it != id }
                cycleBlocks[id] =
                    PlanBlock(
                        id = id,
                        reason =
                            "依赖成环（拓扑无解）：环上成员 = ${members.joinToString(" → ")}；" +
                                "环依赖必须由人工打破（撤掉其中一个插件，或改用不依赖对方的版本），" +
                                "加载器不会强行按某个顺序启动环上节点——那会让启动结果依赖偶然的遍历顺序。",
                        blockedBy = others,
                    )
            }
        }

        // --- 3) 对剩余（无环、依赖齐备）节点做 Kahn 拓扑排序 ---
        val executable = byId.keys.filter { it !in cycleBlocks.keys }
        val blockedByMissing = missingBlocks.keys
        // ⚠️ 缺依赖的节点**不参与**排序：它的入边永远清不掉（提供方不存在），
        //    留在图里会让 Kahn 误判成"有环"，从而给出错误的阻塞原因。
        val sortable = executable.filter { it !in blockedByMissing }.toSet()

        val indegree = HashMap<String, Int>()
        sortable.forEach { id ->
            indegree[id] = edges.getValue(id).count { it in sortable }
        }
        val dependents = HashMap<String, MutableSet<String>>()
        sortable.forEach { id ->
            edges.getValue(id).filter { it in sortable }.forEach { dep ->
                dependents.computeIfAbsent(dep) { LinkedHashSet() }.add(id)
            }
        }

        val order = ArrayList<PlanNode>()
        val ready = java.util.PriorityQueue<String>()
        indegree.filterValues { it == 0 }.keys.forEach { ready.add(it) }
        while (ready.isNotEmpty()) {
            val id = ready.poll()
            order.add(byId.getValue(id))
            dependents[id]?.sorted()?.forEach { consumer ->
                val d = indegree.getValue(consumer) - 1
                indegree[consumer] = d
                if (d == 0) ready.add(consumer)
            }
        }

        // 理论兜底：sortable 已排除环与缺依赖，Kahn 应当清空全部节点。
        // 若没有，说明本轮算法有漏洞——**报出来**而不是静默丢掉节点（静默丢节点
        // 会让插件"消失"，比报错难查得多）。
        val leftovers = sortable - order.map { it.id }.toSet()
        leftovers.sorted().forEach { id ->
            cycleBlocks[id] =
                PlanBlock(
                    id = id,
                    reason =
                        "内部错误：节点 $id 未出现在拓扑序中（既无环也未缺依赖）。" +
                            "这是加载器的缺陷，请上报；该插件被标记为 BLOCKED 以免静默丢失。",
                )
        }

        return PlanningResult(
            order = order,
            blocked = (missingBlocks.values + cycleBlocks.values).sortedBy { it.id },
        )
    }

    /** 阻塞判定：某节点在被阻塞时，谁"拴住"了它（用于卸载/重载的依赖方列举）。 */
    fun blockedByReason(result: PlanningResult): Map<String, PlanBlock> = result.blocked.associateBy { it.id }

    /**
     * 求出依赖图中的全部**环**（Tarjan 强连通分量，迭代实现）。
     *
     * ⚠️ 用迭代而非递归：递归版在深依赖链上会 StackOverflow，
     *    而"插件多到几百个、依赖链很深"正是这个功能存在的意义。
     *    StackOverflow 发生在加载线程上会让整个 plugins/ 目录扫描中断，
     *    症状是"部分插件没加载"——没有报错，只有缺失。
     *
     * @return 每个非平凡 SCC 的成员列表（含自环的单点 SCC）。
     */
    private fun findCycles(
        ids: List<String>,
        edges: Map<String, Set<String>>,
    ): List<List<String>> {
        val index = HashMap<String, Int>()
        val low = HashMap<String, Int>()
        val onStack = HashSet<String>()
        val stack = ArrayList<String>()
        var counter = 0
        val result = ArrayList<List<String>>()

        // 按 id 排序遍历，保证 SCC 的发现顺序确定。
        ids.sorted().forEach { root ->
            if (root in index) return@forEach

            // 迭代式 DFS：显式栈保存 (节点, 待处理邻居迭代器)
            data class Frame(
                val node: String,
                val neighbors: Iterator<String>,
            )
            val dfs = ArrayList<Frame>()

            fun visit(start: String) {
                index[start] = counter
                low[start] = counter
                counter++
                stack.add(start)
                onStack.add(start)
                dfs.add(Frame(start, edges.getValue(start).sorted().iterator()))

                while (dfs.isNotEmpty()) {
                    val frame = dfs.last()
                    if (frame.neighbors.hasNext()) {
                        val next = frame.neighbors.next()
                        if (next !in index) {
                            index[next] = counter
                            low[next] = counter
                            counter++
                            stack.add(next)
                            onStack.add(next)
                            dfs.add(Frame(next, edges.getValue(next).sorted().iterator()))
                        } else if (next in onStack) {
                            low[frame.node] = minOf(low.getValue(frame.node), index.getValue(next))
                        }
                    } else {
                        dfs.removeAt(dfs.size - 1)
                        if (dfs.isNotEmpty()) {
                            val parent = dfs.last().node
                            low[parent] = minOf(low.getValue(parent), low.getValue(frame.node))
                        }
                        if (low.getValue(frame.node) == index.getValue(frame.node)) {
                            val scc = ArrayList<String>()
                            while (true) {
                                val n = stack.removeAt(stack.size - 1)
                                onStack.remove(n)
                                scc.add(n)
                                if (n == frame.node) break
                            }
                            // 非平凡 SCC（>1 个成员）或自环 → 是环。
                            val selfLoop = scc.size == 1 && edges.getValue(scc[0]).contains(scc[0])
                            if (scc.size > 1 || selfLoop) result.add(scc)
                        }
                    }
                }
            }

            visit(root)
        }
        return result
    }
}
