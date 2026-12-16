package dev.openwrtmanager.app.router

import dev.openwrtmanager.app.ssh.ExecResult
import dev.openwrtmanager.app.ssh.SshExecutor
import dev.openwrtmanager.app.testing.Fixtures
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Runs the real batch script in a real `sh`, with `ubus` replaced by a stub that answers from the
 * fixtures. Proves the quoting, the loop over hostapd objects and the section lines work in a
 * shell, not just in the fake. Skipped where no `sh` is on the path.
 */
class HomeBatchShellTest {
    private fun shAvailable(): Boolean = runCatching {
        ProcessBuilder("sh", "-c", "true").start().waitFor(5, TimeUnit.SECONDS)
    }.getOrDefault(false)

    @Test
    fun the_batch_runs_in_a_real_shell() = runTest {
        assumeTrue("no sh here", shAvailable())
        val dir = Files.createTempDirectory("owm-batch").toFile()
        try {
            fun fixture(name: String) = File(dir, name).apply { writeText(Fixtures.read(name)) }.path.replace('\\', '/')
            val stub = File(dir, "ubus")
            stub.writeText(
                """
                |#!/bin/sh
                |case "${'$'}*" in
                |  "list hostapd.*") printf 'hostapd.phy0-ap0\nhostapd.phy1-ap0\n' ;;
                |  "call system board") cat '${fixture("board.json")}' ;;
                |  "call system info") cat '${fixture("info.json")}' ;;
                |  "call network.wireless status") cat '${fixture("wireless.json")}' ;;
                |  "call network.interface dump") cat '${fixture("iface_dump.json")}' ;;
                |  "call hostapd.phy0-ap0 get_clients") cat '${fixture("clients_phy0-ap0.json")}' ;;
                |  *) echo "Command failed: Not found" >&2; exit 4 ;;
                |esac
                |""".trimMargin(),
            )
            // A function rather than PATH: a Windows path's drive colon would split PATH in two.
            val ubus = stub.path.replace('\\', '/')
            val shell = object : SshExecutor {
                override suspend fun exec(command: String, timeoutMs: Long, stdin: String?): ExecResult {
                    // Through a file: on Windows, Java mangles quotes inside a command-line argument.
                    val script = File(dir, "batch.sh").apply { writeText(
                        "ubus() { sh '$ubus' \"\$@\"; }\n" +
                            // A lease file saved without a final newline, in place of the host's own /tmp.
                            "cat() { if [ \"\$1\" = /tmp/dhcp.leases ]; then printf '0 aa:bb:cc:dd:ee:01 192.168.1.2 laptop *'; " +
                            "else command cat \"\$@\"; fi; }\n$command",
                    ) }
                    val process = ProcessBuilder("sh", script.path.replace('\\', '/')).start()
                    val out = process.inputStream.bufferedReader().readText()
                    process.waitFor(10, TimeUnit.SECONDS)
                    return ExecResult(process.exitValue(), out, "")
                }

                override suspend fun close() {}
            }
            val reading = RouterClient(shell).homeReading()
            assertEquals("Home-Router", reading.system?.hostname)
            assertTrue(reading.uplinkRead)
            assertEquals("eth1", reading.uplink)
            val wifi = reading.wifi!!
            assertTrue(wifi.isNotEmpty())
            assertTrue("clients read through the hostapd loop", wifi.first { it.ifname == "phy0-ap0" }.clientCount > 0)
            assertEquals("a lease file with no final newline still counts", 1, reading.leases)
            assertTrue(reading.answered)
        } finally {
            dir.deleteRecursively()
        }
    }
}
