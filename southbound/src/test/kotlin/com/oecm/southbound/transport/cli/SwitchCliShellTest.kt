/*
 * OECM — southbound / transport / cli (test)
 * 交互 shell 读取协议：白名单先于初始化、欢迎提示符对齐、分页继续读取与 250ms 兜底
 */
package com.oecm.southbound.transport.cli

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@Timeout(30)
class SwitchCliShellTest {
    private class ShellHarness(
        private val onStart: (Io) -> Unit,
        private val onCommand: (Io, String) -> Unit,
    ) : AutoCloseable {
        private val clientWriter = PipedOutputStream()
        private val serverInput = PipedInputStream(clientWriter, 64 * 1024)
        private val serverOutput = PipedOutputStream()
        private val clientInput = PipedInputStream(serverOutput, 64 * 1024)
        private val running = AtomicBoolean(true)
        private val stop = AtomicBoolean(false)
        val commands = CopyOnWriteArrayList<String>()

        inner class Io {
            fun send(text: String) {
                serverOutput.write(text.toByteArray(StandardCharsets.UTF_8))
                serverOutput.flush()
            }

            fun readByte(): Int = serverInput.read()

            fun readLine(): String? {
                val line = StringBuilder()
                while (true) {
                    val b = serverInput.read()
                    if (b < 0) return if (line.isEmpty()) null else line.toString()
                    if (b == '\n'.code) return line.toString().trimEnd('\r')
                    line.append(b.toChar())
                }
            }

            fun available(): Int = serverInput.available()
        }

        private val server =
            Thread({
                val io = Io()
                try {
                    onStart(io)
                    while (running.get() && !stop.get()) {
                        val line = io.readLine() ?: break
                        commands += line
                        onCommand(io, line)
                    }
                } catch (_: IOException) {
                    // 测试结束时关闭管道：正常退出。
                }
            }, "scripted-cli-shell").apply { isDaemon = true }

        val input: PipedInputStream get() = clientInput
        val writer: PipedOutputStream get() = clientWriter

        fun start(): ShellHarness {
            server.start()
            return this
        }

        override fun close() {
            stop.set(true)
            running.set(false)
            runCatching { clientWriter.close() }
            runCatching { serverInput.close() }
            runCatching { serverOutput.close() }
            runCatching { clientInput.close() }
            runCatching { server.join(1_000) }
        }
    }

    private fun awaitSpace(io: ShellHarness.Io): Boolean {
        while (true) {
            val b = io.readByte()
            if (b < 0) return false
            if (b == ' '.code) return true
        }
    }

    @Test
    @DisplayName("白名单在会话初始化前校验：非法命令不写 screen-length；screen-length 不是业务命令")
    fun whitelistRejectedBeforeSessionInitialization() {
        val writer = ByteArrayOutputStream()
        val shell = SwitchCliShell(PipedInputStream(), writer, commandTimeoutMillis = 500)
        assertThrows(IllegalArgumentException::class.java) {
            shell.runCommands(listOf(SwitchCliCommands.SCREEN_LENGTH_TEMPORARY))
        }
        assertEquals(0, writer.size())
        assertThrows(IllegalArgumentException::class.java) {
            shell.runCommands(listOf(SwitchCliCommands.DISPLAY_INTERFACE_BRIEF, "reboot"))
        }
        assertEquals(0, writer.size())
        assertEquals(emptyList<String>(), shell.runCommands(emptyList()))
        assertEquals(0, writer.size())
    }

    @Test
    @DisplayName("startup 欢迎提示符先于 screen-length 被收掉，首条业务回复不与初始化 ack 串帧")
    fun startupPromptDrainedBeforeScreenLengthAck() {
        val harness =
            ShellHarness(
                onStart = { io -> io.send("<SW>") }, // 真实 shell 的初始提示符可能不带换行。
                onCommand = { io, cmd ->
                    when (cmd) {
                        SwitchCliCommands.SCREEN_LENGTH_TEMPORARY ->
                            io.send("$cmd\r\n<SW>")
                        SwitchCliCommands.DISPLAY_INTERFACE_BRIEF ->
                            io.send("$cmd\r\n400GE1/0/1:1 up up 1.00% 2.00%\r\n<SW>")
                        SwitchCliCommands.DISPLAY_FLOW_STAT_CONFIG ->
                            io.send("$cmd\r\nset flow-stat interval 10\r\n<SW>")
                    }
                },
            ).start()
        harness.use { h ->
            val shell = SwitchCliShell(h.input, h.writer, commandTimeoutMillis = 3_000)
            val outputs =
                shell.runCommands(
                    listOf(SwitchCliCommands.DISPLAY_INTERFACE_BRIEF, SwitchCliCommands.DISPLAY_FLOW_STAT_CONFIG),
                )
            assertEquals(
                listOf(
                    SwitchCliCommands.SCREEN_LENGTH_TEMPORARY,
                    SwitchCliCommands.DISPLAY_INTERFACE_BRIEF,
                    SwitchCliCommands.DISPLAY_FLOW_STAT_CONFIG,
                ),
                h.commands,
            )
            assertEquals(2, outputs.size)
            assertFalse(outputs[0].contains("screen-length"), outputs[0])
            assertFalse(outputs[0].contains("flow-stat"), outputs[0])
            assertTrue(outputs[0].contains("400GE1/0/1:1 up up 1.00% 2.00%"), outputs[0])
            assertTrue(outputs[0].trimEnd().endsWith("<SW>"), outputs[0])
            assertFalse(outputs[1].contains("400GE1/0/1:1"), outputs[1])
            assertTrue(outputs[1].contains("set flow-stat interval 10"), outputs[1])
            assertTrue(outputs[1].trimEnd().endsWith("<SW>"), outputs[1])
        }
    }

    @Test
    @DisplayName("分页：每个新 More 只发一次空格；等待超过 250ms 的后续页仍读到最终提示符")
    fun pagingSendsOneSpacePerMoreAndWaitsThroughDelayedPages() {
        val extraSpaces = AtomicInteger(0)
        val probeDone = CountDownLatch(1)
        val harness =
            ShellHarness(
                onStart = { io -> io.send("<SW>\r\n") },
                onCommand = { io, cmd ->
                    when (cmd) {
                        SwitchCliCommands.SCREEN_LENGTH_TEMPORARY ->
                            io.send("$cmd\r\n<SW>")
                        SwitchCliCommands.DISPLAY_INTERFACE_BRIEF -> {
                            io.send("$cmd\r\nrow-1\r\n  ---- More ----")
                            assertTrue(awaitSpace(io), "第一个 More 后应收到一个空格")
                            Thread.sleep(350)
                            io.send("\r\nrow-2\r\n  --More--")
                            assertTrue(awaitSpace(io), "第二个 More 后应收到一个空格")
                            Thread.sleep(350)
                            io.send("\r\nrow-3")
                            Thread.sleep(60)
                            io.send("\r\nrow-4\r\n<SW>")
                            val deadline = System.nanoTime() + 300_000_000L
                            while (System.nanoTime() < deadline) {
                                if (io.available() > 0) {
                                    val b = io.readByte()
                                    if (b == ' '.code) extraSpaces.incrementAndGet()
                                } else {
                                    Thread.sleep(10)
                                }
                            }
                            probeDone.countDown()
                        }
                    }
                },
            ).start()
        harness.use { h ->
            val shell = SwitchCliShell(h.input, h.writer, commandTimeoutMillis = 3_000)
            val output = shell.runCommands(listOf(SwitchCliCommands.DISPLAY_INTERFACE_BRIEF)).single()
            assertTrue(output.contains("row-1"), output)
            assertTrue(output.contains("row-2"), output)
            assertTrue(output.contains("row-3"), output)
            assertTrue(output.contains("row-4"), output)
            assertTrue(output.trimEnd().endsWith("<SW>"), output)
            assertTrue(probeDone.await(2, TimeUnit.SECONDS), "分页探测线程应在限定时间内完成")
            assertEquals(0, extraSpaces.get(), "提示符到达后不得再发空格：$output")
            assertEquals(
                listOf(SwitchCliCommands.SCREEN_LENGTH_TEMPORARY, SwitchCliCommands.DISPLAY_INTERFACE_BRIEF),
                h.commands,
            )
        }
    }

    @Test
    @DisplayName("分段回复在提示符前合并；未到提示符（含未分页 brief 前半截）显式失败而非返回部分输出")
    fun segmentedResponseWaitsForPromptAndIncompleteResponseFails() {
        val harness =
            ShellHarness(
                onStart = { io -> io.send("<SW>") },
                onCommand = { io, cmd ->
                    when (cmd) {
                        SwitchCliCommands.SCREEN_LENGTH_TEMPORARY ->
                            io.send("$cmd\r\n<SW>")
                        SwitchCliCommands.DISPLAY_INTERFACE_BRIEF -> {
                            io.send("$cmd\r\npart-1")
                            Thread.sleep(60)
                            io.send("\r\npart-2")
                            Thread.sleep(60)
                            io.send("-before-prompt\r\n<SW>")
                        }
                        SwitchCliCommands.DISPLAY_FLOW_STAT_CONFIG -> {
                            // 只有前半截回显/表头，没有提示符：不得当成功返回。
                            io.send("$cmd\r\nset flow-stat interval 10\r\n")
                        }
                    }
                },
            ).start()
        harness.use { h ->
            val shell = SwitchCliShell(h.input, h.writer, commandTimeoutMillis = 700)
            val brief = shell.runCommands(listOf(SwitchCliCommands.DISPLAY_INTERFACE_BRIEF)).single()
            assertTrue(brief.contains("part-1"), brief)
            assertTrue(brief.contains("part-2"), brief)
            assertTrue(brief.contains("-before-prompt"), brief)
            val ex =
                assertThrows(SwitchCliIncompleteResponseException::class.java) {
                    shell.runCommands(listOf(SwitchCliCommands.DISPLAY_FLOW_STAT_CONFIG))
                }
            assertTrue(ex.message!!.contains("提示符"), ex.message)
        }
    }

    @Test
    @DisplayName("空欢迎提示符可容忍：仍能初始化分页并拿到完整业务回复")
    fun emptyWelcomePromptIsTolerated() {
        val harness =
            ShellHarness(
                onStart = { },
                onCommand = { io, cmd ->
                    when (cmd) {
                        SwitchCliCommands.SCREEN_LENGTH_TEMPORARY ->
                            io.send("$cmd\r\n<SW>")
                        SwitchCliCommands.DISPLAY_INTERFACE_BRIEF ->
                            io.send("$cmd\r\nbrief-body\r\n<SW>")
                    }
                },
            ).start()
        harness.use { h ->
            val shell =
                SwitchCliShell(
                    h.input,
                    h.writer,
                    commandTimeoutMillis = 2_000,
                    initialPromptTimeoutMillis = 100,
                )
            val output = shell.runCommands(listOf(SwitchCliCommands.DISPLAY_INTERFACE_BRIEF)).single()
            assertTrue(output.contains("brief-body"), output)
            assertTrue(output.trimEnd().endsWith("<SW>"), output)
            assertEquals(
                listOf(SwitchCliCommands.SCREEN_LENGTH_TEMPORARY, SwitchCliCommands.DISPLAY_INTERFACE_BRIEF),
                h.commands,
            )
        }
    }
}
