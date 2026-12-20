/*
 * OECM — host
 * **文件凭据库**（§9.2 说的那个"凭据库"，t74 切片②）：0600 TSV，**key = deviceId**
 *
 * ============================================================================
 * 【它解决的第一个问题：孤儿凭据与"连坐"这一对两难，结构上不存在】
 *
 *  若凭据按**共享的 storeKey** 存，删一台设备就得先问"还有谁引用同一条"：
 *  留着 ⇒ **孤儿凭据**（下次有人加同名 id 会**继承旧口令**，最坏是"以为换了账号其实没换"）；
 *  删掉 ⇒ **连坐**（另一台设备忽然连不上）。
 *  ★ 本实现把 key 定成 **deviceId** ⇒ **不可能共享** ⇒ "删设备即删凭据"是安全的默认。
 *
 * ============================================================================
 * 【三条纪律（都有用例）】
 *
 *  1. **口令只进这一个文件**：`oecm.properties` 里出现凭据键 ⇒ 既有 lint 拒绝（AppConfig）；
 *     设备表文件过同一条正则（`FileDeviceTable`）；HTTP 层只有一处入口（凭据路由）。
 *  2. **文件权限 0600，父目录 0700**：不是 0600 ⇒ **拒绝加载**（"我以为是私有的"是这类文件
 *     最危险的错觉）。⚠️ 0600 防的是**同机其它用户**，防不住 root / 镜像快照 ⇒
 *     运维文档里写明把这份文件排除出备份（t74 的 P4）。
 *  3. **原子重写**：先在内存里拼出完整内容 → 写同目录临时文件（0600）→ `ATOMIC_MOVE` 就位。
 *     ⚠️ 替换路径**要**覆盖语义 ⇒ 这里用 ATOMIC_MOVE（= POSIX rename）恰恰是对的
 *     （与 `FileDeviceTable.create` 的"独占创建"相反，见那里的注释）。
 *
 * ============================================================================
 * 【写入之后立刻进内存 `CredentialStore`】
 *
 *  进程内取凭据的唯一通路是 [CredentialStore]（`CredentialRef.Store(key)` → `get(key)`），
 *  故 [put] / [remove] 都同时改文件与内存 —— 否则"刚写的凭据要重启才生效"会变成一个
 *  极难查的偶发（写成功了、扫描却说凭据取不到）。
 * ============================================================================
 */
package com.oecm.host.security

import com.oecm.host.web.ApiTokenFileException
import com.oecm.host.web.TokenFilePermissions
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * 一条凭据记录（**只在内存里成对出现**；落盘时是 TSV 的一行）。
 *
 * @param id 设备 id（= 凭据 key = `CredentialRef.Store` 的 storeKey）
 */
private data class Entry(
    val id: String,
    val username: String,
    val secret: Secret,
)

/**
 * **凭据库的文件实现**（今天的唯一实现；t80 把契约抽到 [CredentialVault]）。
 *
 * ★ 存储机制的知识只在这个类里：0600 文件、父目录 0700、临时文件 + ATOMIC_MOVE、
 *   逐字段转义校验、加载时把口令登记进脱敏器。
 * ⚠️ 换数据库时换掉的就是这一个类（契约不变、调用方不变）—— 但"谁能看到凭据"那条
 *    要**重新回答一遍**（见 [CredentialVault] 的文件头与设计文 §18）。
 */
class FileCredentialVault private constructor(
    private val path: Path,
    private val log: Log = Logs.logger("credential.file"),
) : CredentialVault {
    companion object {
        /** 默认文件名（**相对工作目录**，与 `api-auth.tsv`、`plugins/` 同一约定）。 */
        const val DEFAULT_FILE: String = "oecm-credentials.tsv"

        /** TSV 分隔符。⚠️ 字段里出现它/换行 ⇒ 写入被拒（否则能把一行伪装成两行）。 */
        const val SEPARATOR: Char = '\t'

        /**
         * 打开（不存在则建成 0600）并加载到 [CredentialStore]。
         *
         * @throws IllegalStateException 权限不是 0600 / 解析失败（**响亮失败**：静默丢一条
         *         等于"某台设备悄悄没了凭据"，而那种失败看起来与"从没配过"一模一样）。
         */
        fun open(
            path: Path,
            log: Log = Logs.logger("credential.file"),
        ): FileCredentialVault {
            val file = FileCredentialVault(path, log)
            file.loadIntoStore()
            return file
        }
    }

    private val lock = Any()

    /** 当前在库的设备 id（**不含任何口令**，供"这台有没有凭据"这类判断）。 */
    override fun ids(): List<String> = synchronized(lock) { memory.keys.sorted() }

    override fun has(id: String): Boolean = synchronized(lock) { memory.containsKey(id) }

    /** 文件路径（报错/运维指路用；**不含口令**）。 */
    fun filePath(): Path = path

    /**
     * 写入（新增或覆盖）一条凭据：**文件与内存一起改**。
     *
     * @throws IllegalArgumentException 字段含分隔符/换行，或 id/username 为空
     */
    override fun put(
        id: String,
        username: String,
        secret: Secret,
    ) {
        require(id.isNotBlank()) { "凭据的 key（设备 id）不得为空" }
        require(username.isNotBlank()) { "凭据的用户名不得为空" }
        requireClean(id, "id")
        requireClean(username, "username")
        synchronized(lock) {
            memory[id] = Entry(id, username, secret)
            rewrite()
            // ★ 第二道防线：把口令登记进脱敏器（第一道是"根本不记"）
            runCatching { Redactor.registerSecret(secret) }
            CredentialStore.store(DeviceCredential(host = id, username = username, password = secret))
        }
    }

    /** 删一条（**删设备时连带调用**）。@return 是否本来就有 */
    override fun remove(id: String): Boolean =
        synchronized(lock) {
            val existed = memory.remove(id) != null
            if (existed) {
                rewrite()
                CredentialStore.forget(id)
            }
            existed
        }

    // ========================================================================
    // 内存 / 磁盘
    // ========================================================================

    private val memory = LinkedHashMap<String, Entry>()

    private fun loadIntoStore() {
        if (!Files.exists(path)) {
            createEmpty()
            return
        }
        try {
            TokenFilePermissions.requireOwnerOnly(
                path,
                TokenFilePermissions.readOrNull(path, log, kind = "凭据库文件"),
                log,
                kind = "凭据库文件",
                risk = "该文件里是设备口令的明文（§9.2：它一旦可读，等于同机的其它用户都能登录设备）",
            )
        } catch (e: ApiTokenFileException) {
            throw IllegalStateException(
                "凭据库文件权限必须是 0600（仅属主可读写）：${path.fileName} —— ${e.message}。" +
                    "⚠️ 这里的对象是凭据库（设备口令），不是 HTTP 令牌文件：按上面那条修法 chmod 600 即可。",
                e,
            )
        }
        val lines = Files.readAllLines(path, StandardCharsets.UTF_8)
        synchronized(lock) {
            memory.clear()
            lines.forEachIndexed { index, raw ->
                val line = raw.trim('\r')
                if (line.isBlank() || line.startsWith("#")) return@forEachIndexed
                val parts = line.split(SEPARATOR)
                check(parts.size == 3) {
                    "凭据库第 ${index + 1} 行不是 <deviceId>\\t<username>\\t<password> 三列" +
                        "（⚠️ 行内容不回显：它可能含口令）"
                }
                val id = parts[0]
                require(id.isNotBlank()) { "凭据库第 ${index + 1} 行的 key 为空" }
                this.memory[id] = Entry(id, parts[1], Secret.of(parts[2].toCharArray()))
            }
            memory.values.forEach { e ->
                CredentialStore.store(DeviceCredential(host = e.id, username = e.username, password = e.secret))
                runCatching { Redactor.registerSecret(e.secret) }
            }
        }
    }

    private fun createEmpty() {
        val parent = path.toAbsolutePath().parent
        if (parent != null && !Files.exists(parent)) {
            Files.createDirectories(parent)
            runCatching { Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rwx------")) }
        }
        Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        Files.write(path, HEADER.toByteArray(StandardCharsets.UTF_8))
    }

    private fun rewrite() {
        val parent = path.toAbsolutePath().parent
        if (parent != null && !Files.exists(parent)) Files.createDirectories(parent)
        val tmp = path.resolveSibling("." + path.fileName.toString() + ".tmp")
        val content =
            buildString {
                appendLine(HEADER_LINE)
                appendLine("# 每行：<设备 id>\\t<用户名>\\t<口令>（只允许属主读写；不得进 git / 备份 / 镜像）")
                memory.values.sortedBy { it.id }.forEach { e ->
                    append(e.id)
                        .append(SEPARATOR)
                        .append(e.username)
                        .append(SEPARATOR)
                        .append(e.secret.revealForSessionUse())
                        .append('\n')
                }
            }
        Files.write(
            tmp,
            content.toByteArray(StandardCharsets.UTF_8),
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
        )
        Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"))
        try {
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun requireClean(
        value: String,
        field: String,
    ) {
        require(!value.contains(SEPARATOR) && !value.contains('\n') && !value.contains('\r')) {
            "$field 不得含制表符或换行（否则会在 TSV 里伪装成新的一行）"
        }
    }
}

private const val HEADER_LINE: String = "# OECM 文件凭据库（§9.2）—— key = 设备 id"
private const val HEADER: String = HEADER_LINE + "\n"
