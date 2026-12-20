package com.oecm.host.audit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * §9.1 审计的测试。
 *
 * ## 本测试的核心方法：变异验证
 *
 * 每条关键断言都经过"改坏实现 → 确认断言变红 → 还原"的验证。
 * 只写"看起来覆盖了"的断言是本任务明确禁止的，因为：
 * 一个恒真的断言（如 `assertTrue(log.size >= 0)`）会让覆盖率报告很漂亮，
 * 同时不提供任何保护。下面每条断言都注明了它**能抓住哪种具体的错误实现**。
 */
class AuditTest {
    private fun record(
        subject: Subject,
        action: String = "test.action",
        sessionId: String? = null,
        messageId: String? = null,
        detail: Map<String, String> = emptyMap(),
    ) = AuditRecord(
        at = Instant.parse("2024-06-01T00:00:00Z"),
        actor = Actor(subject, sessionId, messageId),
        action = action,
        result = AuditResult.OK,
        detail = detail,
    )

    // ========================================================================
    // 一、三种 Subject 都能落
    // ========================================================================

    @Test
    @DisplayName("★ 三种 Subject（User / Plugin / System）都能落盘并回读，主体 id 不丢失")
    fun `all three subject kinds round-trip`() {
        val log = InMemoryAuditLog()

        val u = log.append(record(Subject.User("alice"), sessionId = "s-1", messageId = "100"))
        val p = log.append(record(Subject.Plugin("cross-mgmt", "discovery-7")))
        val s = log.append(record(Subject.System("sentry-sweep-2024-06-01")))

        assertEquals("user:alice", u.subjectId)
        assertEquals("plugin:cross-mgmt#discovery-7", p.subjectId)
        assertEquals("system:sentry-sweep-2024-06-01", s.subjectId)

        // 回读路径（parseOrNull）必须能还原成同一种主体 —— 这是"审计能被外部工具读"的前提
        assertEquals(Subject.User("alice"), Subject.parseOrNull(u.subjectId))
        assertEquals(Subject.Plugin("cross-mgmt", "discovery-7"), Subject.parseOrNull(p.subjectId))
        assertEquals(Subject.System("sentry-sweep-2024-06-01"), Subject.parseOrNull(s.subjectId))
    }

    @Test
    @DisplayName("★ 无 API 请求的写（定时作业/发现算法/哨兵）也必须有主体，不得退化为匿名")
    fun `writes without api request still carry a subject`() {
        val log = InMemoryAuditLog()

        // 这三种正是 §9.1 原设计会丢失主体的场景：没有会话、没有 message-id
        val jobs =
            listOf(
                record(Subject.System("scheduled-cross-job"), action = "cross.add"),
                record(Subject.Plugin("discovery", "round-42"), action = "cross.delete"),
                record(Subject.System("sentry-sweep"), action = "sentry.start"),
            )
        jobs.forEach { log.append(it) }

        val all = log.snapshot()
        assertEquals(3, all.size)

        // ★ 关键断言：即便通道证据完全缺失，主体仍必须完整可追责
        for (r in all) {
            assertTrue(r.actor.sessionId == null, "本场景不应有会话 id")
            assertTrue(r.actor.rpcMessageId == null, "本场景不应有 message-id")
            assertFalse(r.actor.isChannelBacked)
            assertTrue(r.subjectId.isNotBlank(), "无 API 请求的写不得没有主体")
            assertNotNull(Subject.parseOrNull(r.subjectId), "主体必须可被回读，实际=${r.subjectId}")
        }

        // 变异验证说明：若把 Subject 换成"可空/可填 system 占位符"，上面 assertNotNull 仍会过
        // —— 故额外钉死"三种场景的主体**互不相同**"。这一条能抓住"全都填 system"的实现。
        assertEquals(3, all.map { it.subjectId }.toSet().size)
    }

    @Test
    @DisplayName("主体构造时即拒绝空标识 —— 不允许产生不可追责的主体")
    fun `blank subjects are rejected at construction`() {
        assertThrows(IllegalArgumentException::class.java) { Subject.User("") }
        assertThrows(IllegalArgumentException::class.java) { Subject.Plugin("", "job") }
        assertThrows(IllegalArgumentException::class.java) { Subject.Plugin("plug", "") }
        assertThrows(IllegalArgumentException::class.java) { Subject.System("") }
    }

    // ========================================================================
    // 二、who 的三个字段都要在
    // ========================================================================

    @Test
    @DisplayName("★ who 三字段齐备：发起方 + 会话 id + message-id，缺一不可（§9.1）")
    fun `who carries all three fields`() {
        val log = InMemoryAuditLog()
        log.append(record(Subject.User("bob"), sessionId = "sess-9", messageId = "42"))

        val r = log.snapshot().single()
        assertEquals("bob", (r.actor.subject as Subject.User).userId)
        assertEquals("sess-9", r.actor.sessionId)
        assertEquals("42", r.actor.rpcMessageId)
        assertTrue(r.actor.isChannelBacked)

        // 变异验证：若实现只记会话 id（§9.1 明令禁止的做法），
        // 上面的 messageId 断言会红。这条断言的**唯一**目的就是这个。
    }

    @Test
    @DisplayName("★ 会话与 message-id 必须同进同出 —— 禁止只记其一的伪通道")
    fun `session and message id must be both present or both absent`() {
        // 只给会话、不给 message-id：这正是 §9.1 点名的"只记设备侧会话"错法。
        // 它在审计里看起来像"通道可追"，实则无法与设备侧日志对齐。
        assertThrows(IllegalArgumentException::class.java) {
            Actor(Subject.User("bob"), sessionId = "sess-9", rpcMessageId = null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Actor(Subject.User("bob"), sessionId = null, rpcMessageId = "42")
        }
    }

    // ========================================================================
    // 三、append-only
    // ========================================================================

    @Test
    @DisplayName("★ append-only：AuditLog 不提供任何修改/删除入口（结构断言）")
    fun `audit log exposes no mutation entry points`() {
        // 这条是**反射结构断言**，而不是行为断言。
        // 理由：append-only 的价值在于"入口不存在"，而"行为上没删过"
        // 无法排除"有一个 delete 方法只是这次没调用"。
        // 反射断言能抓住"某天有人加了个 delete 方便测试清理"。
        val forbidden = listOf("delete", "remove", "update", "clear", "truncate", "reset", "erase")
        for (type in listOf(AuditLog::class.java, InMemoryAuditLog::class.java, FileAuditLog::class.java)) {
            for (m in type.methods) {
                val n = m.name.lowercase()
                assertFalse(
                    forbidden.any { n.startsWith(it) || n == it },
                    "${type.simpleName} 暴露了疑似可变入口 ${m.name}() —— §9.1 要求 append-only，" +
                        "审计的修改入口不得存在（哪怕只用于测试清理）",
                )
            }
        }
    }

    @Test
    @DisplayName("★ 记录本身不可变：AuditRecord 全部字段为 val，detail 无法被外部改写")
    fun `records are immutable`() {
        val log = InMemoryAuditLog()
        val mutableDetail = mutableMapOf("device" to "OCS-1-1")
        log.append(record(Subject.System("job"), detail = mutableDetail))

        // 追加后修改**调用方自己的** map，不得影响已落库的记录
        mutableDetail["device"] = "TAMPERED"
        assertEquals(
            "OCS-1-1",
            log.snapshot().single().detail["device"],
            "调用方的 map 与已落库记录共享了同一个实例 —— 审计证据可被事后改写",
        )

        // detail 必须是**不可修改视图**：写入尝试要抛异常，而不是静默成功
        val d = log.snapshot().single().detail
        assertThrows(UnsupportedOperationException::class.java) {
            @Suppress("UNCHECKED_CAST")
            (d as MutableMap<String, String>)["device"] = "TAMPERED-2"
        }

        // AuditRecord 的字段全 val —— 反射确认没有 setter（防"加了 var 就破坏 append-only"）
        for (f in AuditRecord::class.java.declaredFields) {
            // ⚠️ 跳过编译器生成/静态字段（Companion、$stable 等），它们与不可变性无关
            if (f.isSynthetic ||
                java.lang.reflect.Modifier
                    .isStatic(f.modifiers)
            ) {
                continue
            }
            assertTrue(
                java.lang.reflect.Modifier
                    .isFinal(f.modifiers),
                "AuditRecord 的字段 ${f.name} 不是 final —— append-only 会因此退化为口头约定",
            )
        }
    }

    // ========================================================================
    // 四、并发追加不丢
    // ========================================================================

    @Test
    @DisplayName("★ 并发追加：N 线程各写 M 条，一条不丢、序号连续且唯一")
    fun `concurrent appends lose nothing`() {
        val log = InMemoryAuditLog()
        val threads = 8
        val perThread = 250
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)

        repeat(threads) { t ->
            pool.submit {
                start.await()
                repeat(perThread) { i ->
                    log.append(record(Subject.Plugin("p$t", "job-$i"), action = "a$t.$i"))
                }
                done.countDown()
            }
        }
        start.countDown()
        assertTrue(done.await(30, TimeUnit.SECONDS), "并发追加超时（可能是死锁）")
        pool.shutdown()

        val all = log.snapshot()
        assertEquals(threads * perThread, all.size, "记录丢失")

        // ★ 序号必须严格连续且唯一 —— 这是"取号"与"入账"在同一临界区内的证据。
        // 变异验证：若把 synchronized 挪走（或改成"先取号、后入 list"的两步），
        // 这条断言会红（出现重复号或空洞）。
        val seqs = all.map { it.seq }
        assertEquals(seqs.distinct().size, seqs.size, "序号重复")
        assertEquals((1L..(threads * perThread).toLong()).toList(), seqs.sorted(), "序号不连续")
    }

    // ========================================================================
    // 五、落盘：哈希链 + 续写
    // ========================================================================

    @Test
    @DisplayName("★ 落盘审计：哈希链校验通过，且内容与内存一致")
    fun `file audit writes verifiable chain`() {
        val dir = Files.createTempDirectory("oecm-audit")
        val path = dir.resolve("audit.ndjson")
        val log = FileAuditLog.open(path)

        log.append(record(Subject.User("alice"), sessionId = "s", messageId = "1"))
        log.append(record(Subject.Plugin("p", "j")))
        log.append(record(Subject.System("sys")))

        assertTrue(log.verifyIntegrity().isIntact, "哈希链校验失败：${log.verifyIntegrity().reason}")
        val fileRecords = log.snapshotFromFile()
        assertEquals(3, fileRecords.size)
        assertEquals(listOf("user:alice", "plugin:p#j", "system:sys"), fileRecords.map { it.subjectId })
    }

    @Test
    @DisplayName("★ 篡改检测：改动一行 → 报错；删除中间一行 → 报错；删除末行 → 报错")
    fun `tampering is detected`() {
        val dir = Files.createTempDirectory("oecm-audit-tamper")

        fun freshLog(): Pair<FileAuditLog, java.nio.file.Path> {
            val p = dir.resolve("a-${System.nanoTime()}.ndjson")
            val l = FileAuditLog.open(p)
            repeat(4) { i -> l.append(record(Subject.System("job-$i"))) }
            return l to p
        }

        // 基线：未篡改应当通过
        val (ok, okPath) = freshLog()
        assertTrue(ok.verifyIntegrity().isIntact)
        assertTrue(okPath.toFile().length() > 0)

        // ① 改动一行的内容（改 action）
        val (l1, p1) = freshLog()
        val lines1 = Files.readAllLines(p1)
        Files.write(p1, lines1.mapIndexed { i, s -> if (i == 1) s.replace("test.action", "tampered.xx") else s })
        val r1 = l1.verifyIntegrity()
        assertFalse(r1.isIntact, "改写了内容却未检出")
        assertEquals(2, r1.firstBadLine, "应当定位到第 2 行")

        // ② 删除中间一行 —— 链断裂
        val (l2, p2) = freshLog()
        val lines2 = Files.readAllLines(p2)
        Files.write(p2, lines2.filterIndexed { i, _ -> i != 1 })
        val r2 = l2.verifyIntegrity()
        assertFalse(r2.isIntact, "删除了中间一行却未检出")
        assertTrue(r2.reason.contains("链断裂"), "应报链断裂，实际=${r2.reason}")

        // ③ 删除末行 —— **链与序号都抓不到**（剩下的前缀自洽：prev 都指向真实存在的上一行）。
        //    这是本实现需要"尾部锚点"的全部理由。若去掉锚点，这条会红。
        val (l3, p3) = freshLog()
        val lines3 = Files.readAllLines(p3)
        Files.write(p3, lines3.dropLast(1))
        val r3 = l3.verifyIntegrity()
        assertFalse(
            r3.isIntact,
            "删除了末行却未检出。注意：删末行**不破坏链、也不破坏序号连续性**" +
                "（剩下的是自洽前缀），只有尾部锚点能发现它",
        )

        // ④ 连锚点一起删 —— 不做成"无成本绕过"：必须报告，不得静默通过
        val (l4, p4) = freshLog()
        Files.write(p4, Files.readAllLines(p4).dropLast(1))
        Files.deleteIfExists(p4.resolveSibling(p4.fileName.toString() + ".anchor"))
        val r4 = l4.verifyIntegrity()
        assertFalse(
            r4.isIntact,
            "末行与锚点同时被删却未检出 —— 那样'删锚点'就成了一条绕过路径",
        )
        assertTrue(r4.reason.contains("锚点"), "应提及锚点缺失，实际=${r4.reason}")

        // ⑤ 良性情形：锚点落后于文件（进程在更新锚点前崩溃）不得报成"篡改"
        val (l5, p5) = freshLog()
        // 手工把锚点回退到第一行（模拟崩溃时锚点未更新）
        val firstLine = Files.readAllLines(p5).first()
        val firstParsed = AuditCodec.decodeLine(firstLine)!!
        Files.write(
            p5.resolveSibling(p5.fileName.toString() + ".anchor"),
            "${firstParsed.record.seq} ${firstParsed.hash}\n".toByteArray(),
        )
        val r5 = l5.verifyIntegrity()
        assertFalse(r5.isIntact, "锚点落后应被报出（需人工确认）")
        assertTrue(
            r5.reason.contains("落后"),
            "锚点落后（崩溃良性特征）必须与'尾部被截断'区分开：两者的处置不同" +
                "（前者确认末几条即可，后者要追查）。实际=${r5.reason}",
        )
    }

    @Test
    @DisplayName("★ 进程重启后继续追加：序号与哈希链接续，不得复位成 GENESIS")
    fun `reopening an existing file resumes the chain`() {
        val dir = Files.createTempDirectory("oecm-audit-resume")
        val path = dir.resolve("audit.ndjson")

        val first = FileAuditLog.open(path)
        first.append(record(Subject.User("alice"), sessionId = "s", messageId = "1"))
        first.append(record(Subject.User("bob"), sessionId = "s", messageId = "2"))

        // 模拟进程重启：重新打开同一个文件
        val second = FileAuditLog.open(path)
        second.append(record(Subject.System("after-restart")))

        // ★ 若实现把 nextSeq 复位为 1、lastHash 复位为 GENESIS，
        //    这里会得到：序号重复 + 链断裂 → verifyIntegrity 对一个**正常重启**报篡改。
        //    那种误报的危害是"运维不再相信篡改报告"。
        val report = second.verifyIntegrity()
        assertTrue(report.isIntact, "重启后链被破坏：${report.reason}")

        val all = second.snapshotFromFile()
        assertEquals(listOf(1L, 2L, 3L), all.map { it.seq }, "重启后序号未接续")
        assertEquals(3, all.size)
    }

    @Test
    @DisplayName("★ 落盘是追加而非覆盖：已有内容必须保留")
    fun `file log appends and never truncates`() {
        val dir = Files.createTempDirectory("oecm-audit-append")
        val path = dir.resolve("audit.ndjson")

        FileAuditLog.open(path).append(record(Subject.System("first")))
        val afterFirst = path.toFile().length()
        assertTrue(afterFirst > 0)

        FileAuditLog.open(path).append(record(Subject.System("second")))

        val lines = Files.readAllLines(path)
        assertEquals(2, lines.size, "第二次打开覆盖了已有内容")
        assertTrue(lines[0].contains("first"), "第一行内容被改写")
        assertTrue(lines[1].contains("second"))
    }

    @Test
    @DisplayName("★ 打开选项不得含 WRITE / TRUNCATE_EXISTING（结构断言）")
    fun `open options exclude destructive flags`() {
        assertFalse(java.nio.file.StandardOpenOption.WRITE in FileAuditLog.OPEN_OPTIONS)
        assertFalse(java.nio.file.StandardOpenOption.TRUNCATE_EXISTING in FileAuditLog.OPEN_OPTIONS)
        assertFalse(java.nio.file.StandardOpenOption.DELETE_ON_CLOSE in FileAuditLog.OPEN_OPTIONS)
    }

    @Test
    @DisplayName("JSON Lines 编解码往返：含换行/引号/中文的 detail 不破坏行结构")
    fun `codec round trips tricky content`() {
        val r =
            record(
                Subject.Plugin("p", "j"),
                detail =
                    mapOf(
                        "note" to "含\"引号\"与\n换行\t制表",
                        "中文" to "设备 OCS-1-1",
                        "back\\slash" to "a\\b",
                    ),
            )
        val line = AuditCodec.encodeLine(r, AuditCodec.GENESIS)

        // ★ JSON Lines 的核心约束：一条记录必须是一行。
        // 若未转义 \n，这条记录会被写成两行，读取侧直接错位。
        assertFalse(line.contains('\n'), "编码后的记录含未转义换行，会破坏一行一条的约定")

        val parsed = AuditCodec.decodeLine(line)
        assertNotNull(parsed)
        assertEquals(r.detail["中文"], parsed!!.record.detail["中文"])
        assertEquals(r.detail["note"], parsed.record.detail["note"])
        assertEquals(r.detail["back\\slash"], parsed.record.detail["back\\slash"])
    }

    @Test
    @DisplayName("哈希链输入对 detail 的键序不敏感（按键排序），否则链会偶发断裂")
    fun `chain hash is order independent for detail`() {
        val a = record(Subject.System("j"), detail = linkedMapOf("a" to "1", "b" to "2"))
        val b = record(Subject.System("j"), detail = linkedMapOf("b" to "2", "a" to "1"))
        assertEquals(
            AuditCodec.chainHash(a, AuditCodec.GENESIS),
            AuditCodec.chainHash(b, AuditCodec.GENESIS),
            "detail 键序不同导致哈希不同 —— 这在真实运行中会表现为'偶发的链断裂'，极难排查",
        )
    }

    @Test
    @DisplayName("哈希链的编码是单射的：用长度前缀分帧，避免分隔符碰撞")
    fun `chain hash framing is injective`() {
        // 若用 "|" 拼接，("a|b", "c") 与 ("a", "b|c") 会产生同一份哈希输入。
        // 长度前缀分帧使二者不同。
        val x = record(Subject.System("j"), detail = mapOf("k" to "a|b"))
        val y = record(Subject.System("j"), detail = mapOf("k" to "a", "k2" to "b"))
        assertFalse(
            AuditCodec.chainHash(x, AuditCodec.GENESIS) == AuditCodec.chainHash(y, AuditCodec.GENESIS),
            "不同的记录产生了相同的哈希输入 —— 分帧不是单射的",
        )
    }
}
