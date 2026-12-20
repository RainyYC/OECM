/*
 * OECM — host
 * **动态设备表**：一台设备一个文件（0600）、持久、独占创建（t72 契约 §2 / t74 落地切片①）
 *
 * ============================================================================
 * 【为什么"一台一个文件"，而不是一张大表】
 *
 *  1. **并发语义是免费的**：`CREATE_NEW`（= O_EXCL）把"两个请求同时加同一台设备"变成
 *     文件系统的**原子**操作 ⇒ 一个成功、一个 `Exists`，**不需要跨进程锁**。
 *     换成一张 TSV 就要"读-改-写"的整体锁，而那种锁在崩溃/断电时会留下半写状态。
 *  2. **崩溃粒度 = 一台设备**：改 A 的信任锚不会碰到 B 的文件。
 *  3. **可人工检查、可手工恢复**：`ls` 一下就知道纳管了哪些；出事时删一个文件即可。
 *  代价（诚实写出来）：目录即台账；没有跨设备的原子操作 —— 本设计也确实不需要（无批量增删）。
 *
 * ============================================================================
 * 【它**只**存非秘密事实】
 *
 *  host / port / **fingerprint** / createdAt / createdBy（t80：厂商/型号与 source 都已删）。
 *  ★ **凭据不在这个文件里**（那是 0600 的凭据库，`FileCredentialVault`）：一个设备的表项
 *  只说"用 deviceId 去凭据库取"，与 R13 的"凭据是引用不是内容"一致。
 *  ⚠️ 表项的任何**键名**都要过 `CredentialFieldLint`（白名单）——
 *    否则"有人把 password 写进设备表"会变成绕过 §9.2 的新路径（而防线看起来还在）。
 *
 * ============================================================================
 * 【权限与"响亮失败"】
 *
 *  · 目录 0700、每个文件 0600（`Files.createFile(attrs)` 直接建成，不是"先建后 chmod"）。
 *  · ★ 加载时**已经存在**的文件权限不是 0600 ⇒ **抛异常**（"我以为是私有的"是这类文件
 *    最危险的错觉；与令牌文件同纪律）。非 POSIX 平台读到位为 null ⇒ 视为"无法确认"并记警告
 *    （复用既有的 `TokenFilePermissions`：它把这条分支做成了可测的纯函数）。
 *  · id 会拼进路径 ⇒ **先校验形状，再碰文件系统**（`../../etc/x` 这类 id 是一次任意路径写入）。
 * ============================================================================
 */
package com.oecm.host.device

import com.oecm.host.security.CredentialFieldLint
import com.oecm.host.security.Log
import com.oecm.host.security.Logs
import com.oecm.host.web.ApiTokenFileException
import com.oecm.host.web.TokenFilePermissions
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Clock
import java.time.Instant
import java.util.Properties

/**
 * **设备表的文件实现**（今天的唯一实现；t80 把契约抽到 [DeviceTable]）。
 *
 * ★ 存储机制的知识**只在这个类里**：一台设备一个 0600 文件、目录 0700、
 *   独占创建（`createFile(attrs)` = O_EXCL）、原子重写、有界重试、目录扫描。
 *   ⇒ 将来换数据库时，换掉的就是**这一个类**（契约不变、调用方不变）。
 *
 * @param dir `oecm-devices/` 目录（0700）。**它不存在时由构造方创建**。
 */
class FileDeviceTable private constructor(
    private val dir: Path,
    private val clock: Clock = Clock.systemUTC(),
    private val log: Log = Logs.logger("device.store"),
) : DeviceTable {
    /**
     * 表项的"内存 + 磁盘"一致更新锁。
     *
     * ⚠️⚠️ 原实现的 `setFingerprint` 是【锁内读 → 锁外写盘 → 锁内改内存】，
     *    中间那段锁外窗口让 `delete()` 能插进来：删完之后写盘那一步用
     *    `REPLACE_EXISTING` 把文件**重新创建**出来，再把设备放回内存 —— 设备"复活"了。
     *    并发两次信任更新还会共用同一个 `.tmp` 路径（互相截断）。
     *    （2026-11-02 审计发现。）
     *    设备表操作是低频的（人工确认/删除），一把锁足够，不值得为并发粒度做优化。
     */
    private val tableLock = Any()

    /** 临时文件名带序号：两个并发写不能共用同一个 `.tmp`。 */
    private val tmpSeq =
        java.util.concurrent.atomic
            .AtomicLong(0)

    companion object {
        const val FILE_SUFFIX: String = ".properties"

        /** 默认目录名（**相对工作目录**，与 `plugins/`、`api-auth.tsv` 同一约定）。 */
        const val DIR_DEFAULT: String = "oecm-devices"

        /** 打开（必要时创建，目录 0700）并加载现有表项。 */
        fun open(
            dir: Path,
            clock: Clock = Clock.systemUTC(),
            log: Log = Logs.logger("device.store"),
        ): FileDeviceTable {
            if (!Files.exists(dir)) {
                Files.createDirectories(dir)
                runCatching {
                    Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"))
                }
            }
            val store = FileDeviceTable(dir, clock, log)
            store.loadFromDisk()
            return store
        }

        /** 只读打开（不创建目录；测试与"配置侧想看看有没有表"用）。 */
        fun readOnly(
            dir: Path,
            clock: Clock = Clock.systemUTC(),
            log: Log = Logs.logger("device.store"),
        ): FileDeviceTable {
            val store = FileDeviceTable(dir, clock, log)
            if (Files.isDirectory(dir)) store.loadFromDisk()
            return store
        }
    }

    private val devices = LinkedHashMap<String, DeviceRecord>()

    /** 当前表项（按 id 字典序，稳定）。 */
    override fun list(): List<DeviceRecord> = synchronized(this) { devices.values.sortedBy { it.id } }

    override fun get(id: String): DeviceRecord? = synchronized(this) { devices[id] }

    fun size(): Int = synchronized(this) { devices.size }

    /**
     * 加一台设备。**独占创建**：并发/重复 ⇒ 恰一个 [DeviceCreateResult.Created]。
     *
     * @throws IllegalArgumentException id 形状非法（HTTP 层据此 400）
     */
    override fun create(
        id: String,
        host: String,
        port: Int,
        fingerprint: String?,
        createdBy: String,
    ): DeviceCreateResult {
        require(DeviceTable.ID_PATTERN.matches(id)) {
            "设备 id 只允许 [A-Za-z0-9_-] 且长度 1..32（它是文件名的一部分）：${redactIdForMessage(id)}"
        }
        val now = Instant.now(clock)
        val device = DeviceRecord(id, host, port, fingerprint, now, createdBy)
        val target = fileOf(id)
        // ⚠️⚠️ 整段必须与 delete / setFingerprint 共锁：
        //    独占性由 O_EXCL 保证的是**文件**，而"文件 + 内存"是一对。
        //    不加锁的交错：create 建好文件 → delete 删文件（内存里本没有它）→ create 再把设备写进内存
        //    ⇒ 得到一台"内存里有、磁盘上没有"的幽灵设备：重启即丢，而当下的一切都正常。
        return synchronized(tableLock) {
            createLocked(id, device, target)
        }
    }

    private fun createLocked(
        id: String,
        device: DeviceRecord,
        target: Path,
    ): DeviceCreateResult {
        // ★ 独占创建：文件系统替我们做 CAS。
        val created =
            try {
                persistNew(target, device)
                true
            } catch (e: FileAlreadyExistsException) {
                false
            }
        if (!created) {
            // 表里没有但它还存在 ⇒ 是别人刚建的（本进程还没加载）；读回来给出准确信息。
            // 文件在（别人刚建/是上次运行留下的）⇒ 读回**那一条**：要回创建者与时间（信息不丢）。
            val existing = synchronized(this) { devices[id] } ?: readWithRetry(target)
            synchronized(this) { devices[id] = existing }
            return DeviceCreateResult.Exists(existing)
        }
        synchronized(this) { devices[id] = device }
        return DeviceCreateResult.Created(device)
    }

    /** 更新一台设备的**信任锚**（确认/撤销走它；null = 撤销）。**不存在 ⇒ false**。 */
    override fun setFingerprint(
        id: String,
        fingerprint: String?,
    ): Boolean =
        synchronized(tableLock) {
            // ★ 读、写盘、改内存**同一临界区**：与 delete 互斥（见 tableLock 的说明）。
            val current = synchronized(this) { devices[id] } ?: return false
            val updated = current.copy(fingerprint = fingerprint)
            persistReplace(fileOf(id), updated)
            synchronized(this) { devices[id] = updated }
            true
        }

    /** 删一台设备。**不存在 ⇒ false**。 */
    override fun delete(id: String): Boolean {
        require(DeviceTable.ID_PATTERN.matches(id)) { "设备 id 形状非法" }
        return synchronized(tableLock) {
            val removed = synchronized(this) { devices.remove(id) } != null
            val existed = Files.deleteIfExists(fileOf(id))
            removed || existed
        }
    }

    // ========================================================================
    // 磁盘
    // ========================================================================

    private fun fileOf(id: String): Path = dir.resolve(id + FILE_SUFFIX)

    /**
     * 独占创建。
     *
     * ★★ 这一处被用例改过两次，两次都是**真 bug**，故把结论写在这里：
     *
     *  ① ❌ `createFile(target)` 然后写内容：目标**先以空文件出现**，内容随后才写 ⇒ 另一个线程
     *     在这个窗口里 `CREATE_NEW` 失败后去 `read(target)` 会读到**空文件** ⇒ 解析失败 ⇒
     *     它拿到的是异常而不是"id 已被占用"。⇒ 症状：并发加同一台时"恰好一个成功"后面**跟着一串报错**。
     *  ② ❌ 改成"先写临时文件、再 `move(tmp, target, ATOMIC_MOVE)`"：`ATOMIC_MOVE` 在 POSIX 上
     *     就是 `rename(2)`，它会**静默替换**目标（JDK 文档：ATOMIC_MOVE 时其余选项被忽略）
     *     ⇒ 独占语义**没了**，两次并发创建**都报成功**。★ 这正是设计里明令禁止的"后写的赢"。
     *
     *  ⇒ 最终：**`createFile(target, attrs)` 拿独占**（它是 JDK 里唯一有保证的原子独占原语，
     *     落在 `open(O_CREAT|O_EXCL)` 上），内容用**预算好的字节**一次写入（窗口只有一次 write 系统调用），
     *     **读取侧**对"文件在、内容还没到"做**有界重试**（[readWithRetry]）。
     *     ⇒ "恰好一个 Created"由内核保证；"其余 7 个拿到 Exists"由重试保证。
     */
    private fun persistNew(
        target: Path,
        device: DeviceRecord,
    ) {
        // ⚠️ 先把内容渲染好（把"空文件窗口"压到一次 write 系统调用）
        val bytes = render(device).toByteArray(StandardCharsets.UTF_8)
        Files.createFile(target, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        try {
            Files.write(target, bytes)
        } catch (t: Throwable) {
            // ⚠️⚠️ 写内容失败（磁盘满/IO 错）必须把**刚建的空文件**删掉：
            //    留着它的后果是"同一 id 从此再也建不出来"（O_EXCL 一直报 Exists），
            //    而且**重启时读它会解析失败**，整张设备表都打不开 —— 一台设备的坏文件拖垮全表。
            runCatching { Files.deleteIfExists(target) }
            throw t
        }
    }

    /**
     * 读回一条表项，容忍"文件已出现、内容还没写完"这个微秒级窗口。
     *
     * ⚠️ 这是**读取侧**的重试，不是"等对方写完"的同步协议：独占性由内核的 O_EXCL 保证，
     *    这里只是别把微秒级窗口变成"一个成功 + 一串报错"。有界（默认 ~200ms）——超时即**明确失败**。
     */
    private fun readWithRetry(
        f: Path,
        attempts: Int = 100,
        sleepMillis: Long = 2,
    ): DeviceRecord {
        var last: Throwable? = null
        repeat(attempts) { i ->
            try {
                return read(f)
            } catch (t: Throwable) {
                last = t
                if (i < attempts - 1) Thread.sleep(sleepMillis)
            }
        }
        throw IllegalStateException("设备表文件存在但读不出来（已重试 $attempts 次）：${f.fileName}", last)
    }

    /** 替换一条已存在的表项（确认/撤销信任锚走它）。 */
    private fun persistReplace(
        target: Path,
        device: DeviceRecord,
    ) {
        // ⚠️ 替换路径**要**覆盖语义 ⇒ 这里 `ATOMIC_MOVE`（= POSIX rename）恰恰是对的
        //    （与 [persistNew] 相反：那条路径上"替换"正是必须避免的语义）。
        val tmp = tempOf(target)
        writePrivate(tmp, device)
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun tempOf(target: Path): Path =
        dir.resolve(
            "." + target.fileName.toString() + "." + tmpSeq.incrementAndGet() + ".tmp",
        )

    /** 写一份 0600 的临时文件（`CREATE_NEW` 由调用方保证；这里用 TRUNCATE 供替换路径复用）。 */
    private fun writePrivate(
        tmp: Path,
        device: DeviceRecord,
    ) {
        Files.write(
            tmp,
            render(device).toByteArray(StandardCharsets.UTF_8),
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
        )
        Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"))
    }

    private fun render(d: DeviceRecord): String =
        buildString {
            appendLine("# OECM 动态设备表项（非秘密事实；凭据不在这里 —— 见 0600 的凭据库）")
            appendLine("id=${d.id}")
            appendLine("host=${d.host}")
            appendLine("port=${d.port}")
            d.fingerprint?.let { appendLine("fingerprint=$it") }
            appendLine("createdAt=${d.createdAt}")
            appendLine("createdBy=${d.createdBy}")
        }

    private fun loadFromDisk() {
        val files =
            Files.list(dir).use { s ->
                s.filter { it.fileName.toString().endsWith(FILE_SUFFIX) }.toList()
            }
        for (f in files.sorted()) {
            try {
                TokenFilePermissions.requireOwnerOnly(
                    f,
                    TokenFilePermissions.readOrNull(f, log, kind = "设备表文件"),
                    log,
                    kind = "设备表文件",
                    risk = "该文件里是这台设备的地址与信任锚（可读就能伪造/顶替纳管对象）",
                )
            } catch (e: ApiTokenFileException) {
                // ⚠️ 复用那套纯函数的判权限逻辑，但**不**复用它的异常名/措辞：
                //    报错要说清"是设备表文件"（否则运维会去翻令牌文件）。
                throw IllegalStateException(
                    "设备表文件权限必须是 0600（仅属主可读写）：${f.fileName} —— ${e.message}",
                    e,
                )
            }
            val d = read(f)
            devices[d.id] = d
        }
    }

    private fun read(f: Path): DeviceRecord {
        val props = Properties()
        Files.newBufferedReader(f, StandardCharsets.UTF_8).use { props.load(it) }
        val keys = props.stringPropertyNames()
        val offending = CredentialFieldLint.firstOffendingKey(keys)
        require(offending == null) {
            "设备表文件 ${f.fileName} 含凭据形状的键（§9.2：凭据只进 0600 凭据库）"
        }
        val unknown = CredentialFieldLint.unknownKeys(keys)
        require(unknown.isEmpty()) {
            "设备表文件 ${f.fileName} 含未知键：$unknown（设备表的形状是固定的白名单）"
        }
        return DeviceRecord(
            id = props.getProperty("id") ?: error("设备表文件 ${f.fileName} 缺 id"),
            host = props.getProperty("host") ?: error("设备表文件 ${f.fileName} 缺 host"),
            port = props.getProperty("port")?.toIntOrNull() ?: 830,
            fingerprint = props.getProperty("fingerprint"),
            createdAt = props.getProperty("createdAt")?.let(Instant::parse) ?: Instant.EPOCH,
            createdBy = props.getProperty("createdBy") ?: "(unknown)",
        )
    }

    /** 报错信息里也不回显可疑 id 的原文（它有可能是"别人想写进去的路径"）。 */
    private fun redactIdForMessage(id: String): String =
        if (id.length <= 8) "长度=${id.length}" else "前3字符=${id.take(3)}…长度=${id.length}"
}
