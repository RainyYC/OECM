/*
 * OECM — host
 * 审计日志 —— append-only + 并发安全（§9.1）
 *
 * ============================================================================
 * 【append-only 靠三层保证，缺一层就退化成口头约定】
 *
 * L1 **类型层**：[AuditLog] 只有 `append` / `snapshot` / `size`，
 *    没有任何 update / delete / clear 方法。调用方拿不到"改审计"的入口，
 *    而不是"我们约定不改"。同理 [AuditRecord] 字段全 `val`、`detail` 是不可修改 Map。
 *
 * L2 **数据层**：文件以 APPEND 打开，**刻意不传** `WRITE` / `TRUNCATE_EXISTING`
 *    （这两个选项是本模块唯一能"抹掉历史"的地方，由 `OPEN_OPTIONS` 断言钉死）。
 *    文件字节只增不减——即使进程崩溃，已写入的行仍在。
 *
 * L3 **证据层**：每行带哈希链（[AuditCodec]）+ 尾部锚点，删改可被
 *    [AuditLog.verifyIntegrity] 发现。见 [FileAuditLog] 类注释里"锚点为什么必需"。
 *
 * ============================================================================
 * 【并发安全：为什么必须单锁，而不是"AtomicLong 取号 + 并发队列写盘"】
 *
 * 审计要同时满足三件事：(a) 序号唯一且连续 (b) **序号顺序 == 落盘顺序** (c) 不丢。
 *
 * 无锁方案会破坏 (b)：线程 A 取到 seq=5、B 取到 seq=6，但 A 可能后入队
 * → 文件里 6 在 5 前面。这在单进程内看似无害（内存快照能按 seq 排序），
 * 但审计文件是**按行追加的流**，回读方（运维、外部工具、[AuditCodec.verify]）
 * 都假定"行序 = 时序"。乱序会让哈希链的 prev 与序号语义互相冲突，
 * 且**偶发**——极难复现与排查。
 *
 * 故用**单锁串行**："取号 + 编码 + 写盘 + 记账"是一个不可分割的临界区。
 * 代价是吞吐受限于顺序写（每条微秒级），而审计**本就不该**是热点路径
 * ——它是写通道的附属动作（§9.1）。用"偶发顺序错乱"换吞吐是坏交易：
 * 审计乱了等于没有审计。
 *
 * ⚠️ 用 `synchronized` 而非 `ReentrantLock`：临界区内含阻塞 IO，而
 *    ReentrantLock 会让人误以为可中断（lockInterruptibly）——中断一次
 *    "取号+写盘"会产生"号取了但没写"的空洞，反而破坏 (a)。
 *    用不可中断的 synchronized 把这条性质写进类型。
 * ============================================================================
 */
package com.oecm.host.audit

import com.oecm.host.security.Redactor
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 审计日志（§9.1）。
 *
 * ⚠️ 本接口**只有追加与读取**。这不是"够用就行"的裁剪，是 §9.1 的直接要求：
 *    一旦提供 delete，审计的价值（不可篡改）就没了，而且**第一个用到 delete 的人
 *    一定有一个看起来合理的理由**（"测试数据要清理" / "写错了要修"）。
 *    把入口从类型上拿掉，比在文档里写"请不要删除"有效得多。
 */
interface AuditLog {
    /**
     * 追加一条记录，返回**已分配序号**的记录。
     *
     * ⚠️ 入参的 `seq` 被忽略（由本方法分配）：允许调用方指定序号
     *    就等于允许跳号/重号，而序号连续性是篡改检测的一部分（[AuditCodec.verify]）。
     */
    fun append(record: AuditRecord): AuditRecord

    /** 按序号升序返回全部记录的**只读快照**。 */
    fun snapshot(): List<AuditRecord>

    /** 已追加的记录数。 */
    val size: Int

    /**
     * 校验底层存储的完整性（哈希链 + 序号连续性）。
     *
     * ⚠️ 内存实现恒返回 [TamperReport.OK] —— 它没有持久化副本可被外部篡改。
     *    返回 OK 不代表"没被改过"（内存里的 List 当然可以被反射改），
     *    只代表"本实现没有可校验的外部副本"。这一点必须诚实，
     *    不能把它当成安全声明。
     */
    fun verifyIntegrity(): TamperReport
}

/**
 * 内存审计日志。
 *
 * ⚠️ 定位：**测试与嵌入式场景**（§5 的"无设备开发路径"需要它）。
 *    生产部署应使用 [FileAuditLog]——内存实现的审计在进程退出后**全部消失**，
 *    而"审计只活到重启"等于没有审计。
 */
class InMemoryAuditLog : AuditLog {
    private val lock = Any()
    private val records = ArrayList<AuditRecord>()
    private var nextSeq: Long = 1L

    override fun append(record: AuditRecord): AuditRecord {
        val stamped =
            synchronized(lock) {
                val r = record.withSeq(nextSeq++)
                records += r
                r
            }
        notifyAppended(stamped)
        return stamped
    }

    override fun snapshot(): List<AuditRecord> = synchronized(lock) { records.toList() }

    override val size: Int get() = synchronized(lock) { records.size }

    override fun verifyIntegrity(): TamperReport = TamperReport.OK

    // ---- 追加通知（供导出/转发用；不在 [AuditLog] 接口上，因为它是实现细节）----

    private val listeners = CopyOnWriteArrayList<(AuditRecord) -> Unit>()

    /** 注册追加回调。回调在**锁外**触发，避免监听方阻塞审计写路径。 */
    fun onAppend(listener: (AuditRecord) -> Unit) {
        listeners += listener
    }

    private fun notifyAppended(r: AuditRecord) {
        // ⚠️ 监听方的异常**不得**影响审计写入：审计的可靠性优先于下游消费者。
        listeners.forEach { runCatching { it(r) } }
    }
}

/**
 * 落盘审计日志（JSON Lines + 哈希链 + 尾部锚点）。
 *
 * ⚠️ 【打开选项是一段安全相关的代码，不要"顺手优化"】
 *    只用 `CREATE` + `APPEND`。加 `WRITE` 会让 `FileChannel` 可定位写（可覆写历史），
 *    加 `TRUNCATE_EXISTING` 更会直接清空。故这两个选项在此文件里被断言禁止。
 *
 * ============================================================================
 * ⚠️⚠️ 【为什么还需要"尾部锚点"—— 哈希链有一个它自己堵不住的口子】
 *
 * 哈希链能抓住"改动某行"和"删除中间某行"：后续行的 `prev` 会指向一个不存在的
 * 哈希。但有一种篡改**完全不破坏链**：
 *
 *     把文件**末尾的若干行直接删掉**。
 *
 * 剩下的前缀自身仍然是完全自洽的链（每一行的 prev 都指向真实存在的上一行），
 * 序号也连续。**从文件本身无法察觉**——因为"完整的链"和"被截断的链"
 * 在结构上不可区分。而删掉末尾恰恰是最"划算"的篡改：审计里最后几条
 * 往往就是最敏感的操作。
 *
 * 解法是引入一个**外部参照**：`<path>.anchor`，记录当前最后一行的
 * (seq, hash)，每次追加后更新。校验时比对文件末行与锚点：
 *   - 末行 seq/hash 与锚点不符 → 尾部被截断（或锚点被改）
 *
 * ⚠️ 锚点**不是一个安全边界**，它只是把篡改成本从"删一行"提高到"改两个文件"。
 *    真正的不可篡改需要锚点落在**进程之外**（异地日志收集、WORM 存储、
 *    由外部系统持有的签名）。本实现的定位与 §9.2 一致：**不递刀**，
 *    并让多数顺手篡改留下痕迹。不要把锚点说成"防篡改"。
 *
 * ⚠️ 锚点文件**允许被覆写**（它与审计文件不同：它是指针，不是记录）。
 *    故它用普通的写，不受 [OPEN_OPTIONS] 约束。
 * ============================================================================
 */
class FileAuditLog(
    private val path: Path,
) : AuditLog {
    private val lock = Any()
    private val records = ArrayList<AuditRecord>()
    private var nextSeq: Long = 1L
    private var lastHash: String = AuditCodec.GENESIS

    /** 尾部锚点文件路径。 */
    private val anchorPath: Path = path.resolveSibling(path.fileName.toString() + ".anchor")

    init {
        path.toAbsolutePath().parent?.let { Files.createDirectories(it) }
        resumeFromExistingFile()
    }

    /**
     * 接续已有审计文件（进程重启后继续追加）。
     *
     * ⚠️⚠️ 【这一步漏了会造成一个**静默且危险**的后果】
     *
     *    审计文件以 APPEND 打开，进程重启时旧内容仍在。若此时把
     *    `nextSeq` 复位为 1、`lastHash` 复位为 GENESIS，则：
     *
     *      - 新记录从 seq=1 重新开始 → 文件里出现两段 seq=1,2,3…
     *      - 新段的首行 prev=GENESIS，而上一行真实 hash ≠ GENESIS → **链断裂**
     *      - 于是 [verifyIntegrity] 会对**完全正常的重启**报"篡改"
     *
     *    最坏的结果不是误报本身，而是**误报会让运维不再相信篡改报告**——
     *    一个总是报警的警报等于没有警报。故重启必须接续链与序号。
     *
     * ⚠️ 这里**不**解析旧记录进内存（`records` 只承载本次进程的追加）：
     *    审计文件可能很大，启动时全量载入会把启动时间绑到历史长度上。
     *    需要全量视图时由 `readAll()`（读文件）负责——见 [snapshotFromFile]。
     */
    private fun resumeFromExistingFile() {
        if (!Files.exists(path)) return
        val lines = Files.readAllLines(path, StandardCharsets.UTF_8).filter { it.isNotBlank() }
        if (lines.isEmpty()) return
        val last = AuditCodec.decodeLine(lines.last())
        if (last == null) {
            // 末行损坏（如进程在写入中途被 kill）：**不静默跳过**，也不清空文件。
            // 记下并让链从"无法确定"处停止——继续追加会制造一条断链，
            // 而断链正是我们要能识别的信号。故此处抛错，要求人工介入。
            error(
                "审计文件末行无法解析，拒绝在其后继续追加：$path。" +
                    "继续追加会制造一条无法与既有内容区分的断链。" +
                    "请先人工核对末行（可能是一次崩溃中写了一半的记录）。",
            )
        }
        nextSeq = last.record.seq + 1
        lastHash = last.hash
    }

    override fun append(record: AuditRecord): AuditRecord {
        val written =
            synchronized(lock) {
                // ⚠️⚠️ 序号只在**写成功之后**才推进：原来用的是 `nextSeq++`（先自增再写），
                //    一次写盘失败就会**吃掉一个序号**，下一条记录随即跳号，
                //    而完整性校验（哈希链/序号连续性）会因此判定整条链断裂。
                //    一次磁盘抖动不该把审计日志变成"被篡改"的样子。
                val r = record.withSeq(nextSeq)
                // 脱敏在落盘前统一做一次（§9.2：兜底比"每个调用点记得脱敏"可靠）
                val safe = r.withDetail(Redactor.redactMap(r.detail))
                // 用 Files.write 的**单次调用**追加一条完整记录：
                // 传入的是一个已经拼好换行的 byte[]，故不存在"写了一半"的中间态
                // （单次 write 到 O_APPEND 文件在 POSIX 下对小于 PIPE_BUF 之外的写
                //   不保证原子，但 APPEND 语义保证偏移不冲突；配合下面的末行校验，
                //   崩溃留下的半行会在下次启动时被 resumeFromExistingFile 拦下）。
                val encoded = AuditCodec.encodeLine(safe, lastHash)
                Files.write(
                    path,
                    (encoded + "\n").toByteArray(StandardCharsets.UTF_8),
                    // ⚠️ 展开成 varargs：`Files.write` 只有 OpenOption... 这个重载，
                    //    直接传 Set 会走到"把 Set 当成单个 OpenOption"的歧义上（编译不过）。
                    *OPEN_OPTIONS.toTypedArray(),
                )
                // ⚠️ 从**刚写出的那一行**取 hash，而不是重新计算：
                //    保证内存里的链状态与文件里的字节**逐位一致**。
                //    若这里改成 `AuditCodec.chainHash(safe, lastHash)`，两者看似相同，
                //    但一旦 encodeLine 的编码规则将来变化（如多一个字段），
                //    内存链与实际落盘内容就会静默分叉。
                lastHash = AuditCodec.decodeLine(encoded)!!.hash
                // ★ 更新尾部锚点（与"写记录"处在同一临界区内）。
                //   顺序很重要：**先写记录，后更新锚点**。
                //   若反过来（先锚点后记录），进程在两步之间崩溃会留下
                //   "锚点指向一条不存在的记录" → 一次**正常崩溃**被报成篡改。
                //   当前顺序下崩溃只会让锚点**落后**于文件，而落后是可判定的良性情形
                //   （见 verifyIntegrity 的处理）。
                // ★ 走到这里说明记录已经**成功落盘** ⇒ 此刻才推进序号。
                //   （上面若抛出，nextSeq 保持不变，下一条仍用同一个号，链不会断。）
                nextSeq = r.seq + 1
                writeAnchor(r.seq, lastHash)
                records += safe
                safe
            }
        // ⚠️ 返回**脱敏后**的记录：调用方看到的应当与落盘的一致，
        //    否则"内存里没有、文件里有"或反之，会让取证时对不上。
        notifyAppended(written)
        return written
    }

    /**
     * 从文件读取全部历史记录（审计导出 / 取证用）。
     *
     * ⚠️ 与 [snapshot] 的区别：[snapshot] 只返回**本进程**追加的记录，
     *    本方法返回**文件里全部**记录。两者不是一回事，
     *    把 [snapshot] 当成全量会让"重启后审计历史消失"成为必然。
     */
    fun snapshotFromFile(): List<AuditRecord> =
        if (!Files.exists(path)) {
            emptyList()
        } else {
            Files
                .readAllLines(path, StandardCharsets.UTF_8)
                .filter { it.isNotBlank() }
                .mapNotNull { AuditCodec.decodeLine(it)?.record }
        }

    override fun snapshot(): List<AuditRecord> = synchronized(lock) { records.toList() }

    override val size: Int get() = synchronized(lock) { records.size }

    /**
     * 校验完整性：哈希链 + 序号连续性 + **尾部锚点**。
     *
     * ⚠️ 三者缺一不可，各自堵住不同的篡改形态（见类注释的表）：
     *   - 哈希链 → 改行、删中间行
     *   - 序号连续性 → 删末行之外的空洞（链本身也会抓，但序号给出更准确的定位）
     *   - 尾部锚点 → **删末行**（链与序号都抓不到的那一种）
     */
    override fun verifyIntegrity(): TamperReport {
        val (lines, anchor) =
            synchronized(lock) {
                if (!Files.exists(path)) return TamperReport.OK
                Files.readAllLines(path, StandardCharsets.UTF_8) to readAnchor()
            }

        val chainReport = AuditCodec.verify(lines)
        if (!chainReport.isIntact) return chainReport

        // ★ 尾部锚点检查
        val dataLines = lines.filter { it.isNotBlank() }
        if (dataLines.isEmpty()) return TamperReport.OK

        val realLast = AuditCodec.decodeLine(dataLines.last())!!
        if (anchor == null) {
            // 无锚点（如锚点文件被删）：**报告**，不静默通过。
            // 静默通过会让"删锚点"成为一条无成本的绕过路径。
            return TamperReport(
                dataLines.size,
                "缺少尾部锚点文件（${anchorPath.fileName}）—— 无法确认审计文件末尾未被截断。" +
                    "若不是首次运行，该文件本身可能已被删除。",
            )
        }

        val (anchorSeq, anchorHash) = anchor
        if (anchorSeq == realLast.record.seq && anchorHash == realLast.hash) {
            return TamperReport.OK
        }

        // 锚点落后于文件：进程在"写完记录、更新锚点前"崩溃的良性情形。
        // ⚠️ 判定的关键是**方向**：只有"锚点对应的 seq 确实存在于文件中"才算良性。
        //    若锚点指向一个**文件中不存在**的 seq，说明文件被截断了（真篡改）。
        val anchorPoint =
            dataLines
                .mapNotNull { AuditCodec.decodeLine(it) }
                .firstOrNull { it.record.seq == anchorSeq }

        if (anchorPoint != null && anchorPoint.hash == anchorHash) {
            return TamperReport(
                anchorPoint.record.seq.toInt(),
                "尾部锚点落后于审计文件（锚点 seq=$anchorSeq，文件末行 seq=${realLast.record.seq}）。" +
                    "这是进程在更新锚点前崩溃的良性特征，但请人工确认末几条记录是否为您所知的操作。",
            )
        }

        return TamperReport(
            dataLines.size,
            "尾部被截断或锚点被篡改：锚点 seq=$anchorSeq hash=${anchorHash.take(8)}…，" +
                "文件末行 seq=${realLast.record.seq} hash=${realLast.hash.take(8)}…。" +
                "注意：删除文件末尾的记录不会破坏哈希链、也不破坏序号连续性，" +
                "只有锚点能发现。",
        )
    }

    /** 写入尾部锚点（`seq hash` 两列）。允许覆写——它是指针，不是记录。 */
    private fun writeAnchor(
        seq: Long,
        hash: String,
    ) {
        Files.write(
            anchorPath,
            "$seq $hash\n".toByteArray(StandardCharsets.UTF_8),
        )
    }

    private fun readAnchor(): Pair<Long, String>? {
        if (!Files.exists(anchorPath)) return null
        val text = Files.readString(anchorPath, StandardCharsets.UTF_8).trim()
        if (text.isEmpty()) return null
        val parts = text.split(' ')
        if (parts.size != 2) return null
        val seq = parts[0].toLongOrNull() ?: return null
        return seq to parts[1]
    }

    /** 审计文件路径（运维/取证用）。 */
    val file: Path get() = path

    /** 锚点文件路径（运维/取证用）。 */
    val anchorFile: Path get() = anchorPath

    private val listeners = CopyOnWriteArrayList<(AuditRecord) -> Unit>()

    fun onAppend(listener: (AuditRecord) -> Unit) {
        listeners += listener
    }

    private fun notifyAppended(r: AuditRecord) {
        listeners.forEach { runCatching { it(r) } }
    }

    companion object {
        /**
         * ⚠️ **安全相关常量**：只有 `CREATE`（首次建）与 `APPEND`（只在末尾写）。
         *
         * 特别地**不含**：
         *  - `WRITE`：会使通道支持定位写 → 旧内容可被覆写
         *  - `TRUNCATE_EXISTING`：会清空整个文件
         *  - `DELETE_ON_CLOSE`：会在关闭时抹掉审计
         *
         * 这条断言的价值在于：将来有人为了"性能"改成 `WRITE` 时，测试会红。
         */
        val OPEN_OPTIONS: Set<java.nio.file.OpenOption> =
            setOf(
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND,
            )

        init {
            // 双保险：常量本身被改动时直接失败
            check(StandardOpenOption.WRITE !in OPEN_OPTIONS) { "审计文件不得以 WRITE 打开（可覆写历史）" }
            check(StandardOpenOption.TRUNCATE_EXISTING !in OPEN_OPTIONS) { "审计文件不得 TRUNCATE" }
        }

        /** 打开（或创建）一个落盘审计。已存在的文件**继续追加**，不复位链。 */
        fun open(path: Path): FileAuditLog = FileAuditLog(path)
    }
}
