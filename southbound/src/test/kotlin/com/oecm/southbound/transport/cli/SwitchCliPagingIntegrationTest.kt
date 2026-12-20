package com.oecm.southbound.transport.cli

import com.oecm.southbound.transport.netconf.HostKeyPolicy
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.shell.ShellFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyPairGenerator
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Exercise the real SSH channel, including unsolicited login text and raw space keystrokes. */
class SwitchCliPagingIntegrationTest {
    @Test
    @Timeout(25)
    fun readsAllPagesBeforeQueryingTheWindowOnTheSameShell() {
        val key = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val secret = UUID.randomUUID().toString()
        val transcript = CompletableFuture<List<String>>()
        val server =
            SshServer.setUpDefaultServer().apply {
                host = "127.0.0.1"
                port = 0
                keyPairProvider = KeyPairProvider { listOf(key) }
                passwordAuthenticator = PasswordAuthenticator { u, p, _ -> u == "fixture" && p == secret }
                shellFactory = ShellFactory { PagedShell(transcript) }
            }
        try {
            server.start()
            val config =
                SshCliConfig(
                    host = server.host,
                    port = server.port,
                    username = "fixture",
                    password = secret,
                    hostKeyPolicy = HostKeyPolicy.Fingerprints(setOf(KeyUtils.getFingerPrint(key.public))),
                    commandTimeoutMillis = 4_000,
                )
            SshSwitchCliSessionFactory().open(config).use { session ->
                val brief = session.runCommands(listOf(SwitchCliCommands.DISPLAY_INTERFACE_BRIEF)).single().output
                val window = session.runCommands(listOf(SwitchCliCommands.DISPLAY_FLOW_STAT_CONFIG)).single().output
                assertEquals(
                    listOf(
                        "screen-length 0 temporary",
                        "display interface brief",
                        " ",
                        " ",
                        "display current-configuration | include flow-stat",
                    ),
                    transcript.get(2, TimeUnit.SECONDS),
                )
                assertFalse(brief.contains("Welcome") || brief.contains("screen-length"), brief)
                assertEquals(
                    (1..24).toList(),
                    Regex("400GE1/0/(\\d+)").findAll(brief).map { it.groupValues[1].toInt() }.toList(),
                )
                assertTrue(brief.trimEnd().endsWith("<SW>"), brief)
                assertTrue(window.contains("set flow-stat interval 60"), window)
                assertFalse(window.contains("400GE"), window)
            }
        } finally {
            server.stop(true)
        }
    }

    private class PagedShell(
        private val transcript: CompletableFuture<List<String>>,
    ) : Command {
        private lateinit var source: InputStream
        private lateinit var sink: OutputStream
        private lateinit var exit: ExitCallback
        private var worker: Thread? = null

        override fun setInputStream(inputStream: InputStream) {
            source = inputStream
        }

        override fun setOutputStream(outputStream: OutputStream) {
            sink = outputStream
        }

        override fun setErrorStream(errorStream: OutputStream) = Unit

        override fun setExitCallback(callback: ExitCallback) {
            exit = callback
        }

        override fun destroy(channel: ChannelSession) {
            worker?.interrupt()
        }

        override fun start(
            channel: ChannelSession,
            env: Environment,
        ) {
            worker =
                thread(isDaemon = true, name = "cli-paging-test") {
                    try {
                        val reader = source.bufferedReader()
                        val received = mutableListOf<String>()

                        fun send(text: String) {
                            sink.write(text.toByteArray())
                            sink.flush()
                        }

                        fun echo() {
                            val line = checkNotNull(reader.readLine())
                            received.add(line)
                            send("$line\r\n")
                        }
                        send("Welcome\r\n<SW>")
                        echo()
                        send("Error: screen-length unsupported\r\n<SW>")
                        echo()
                        send("Interface PHY Protocol InUti OutUti inErrors outErrors\r\n")
                        for (port in 1..24) {
                            send("400GE1/0/$port up up 0.01% 0.56% 0 0\r\n")
                            if (port == 8 || port == 16) {
                                send(if (port == 8) "---- More ----" else "--More--")
                                received.add(reader.read().toChar().toString())
                                send("\r\n")
                            }
                        }
                        send("<SW>")
                        echo()
                        send("set flow-stat interval 60\r\n<SW>")
                        transcript.complete(received)
                        // Keep the channel open until the client has consumed the final prompt.
                        reader.read()
                    } catch (failure: Exception) {
                        transcript.completeExceptionally(failure)
                    } finally {
                        exit.onExit(0)
                    }
                }
        }
    }
}
