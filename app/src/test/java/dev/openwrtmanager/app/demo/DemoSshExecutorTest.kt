package dev.openwrtmanager.app.demo

import dev.openwrtmanager.app.apply.ApplyScripts
import dev.openwrtmanager.app.apply.ChangeSet
import dev.openwrtmanager.app.apply.SafeApply
import dev.openwrtmanager.app.connection.SshExecutorFactory
import dev.openwrtmanager.app.data.AuthType
import dev.openwrtmanager.app.router.RouterClient
import dev.openwrtmanager.app.ssh.ExecResult
import dev.openwrtmanager.app.ssh.SshExecutor
import dev.openwrtmanager.app.ssh.SshTarget
import dev.openwrtmanager.app.testing.FakeSshExecutor
import dev.openwrtmanager.app.uci.UciBatch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Wraps an executor and lists what was sent, and what the demo could not answer. */
class RecordingExecutor(private val inner: SshExecutor) : SshExecutor {
    val commands = mutableListOf<String>()
    val unknown = mutableListOf<String>()

    override suspend fun exec(command: String, timeoutMs: Long, stdin: String?): ExecResult {
        val sent = stdin ?: command
        commands += sent
        return inner.exec(command, timeoutMs, stdin).also { if (it.stderr.trim() == Demo.UNKNOWN) unknown += sent }
    }

    override suspend fun close() = inner.close()
}

class DemoSshExecutorTest {
    private fun target(host: String) = SshTarget(host, 22, "root", AuthType.KEY, "x", null)

    @Test fun runner_is_refused() = runTest {
        val r = DemoSshExecutor().exec(ApplyScripts.runner("abcdef012345"), stdin = "uci set x\n${ApplyScripts.END_MARKER}")
        assertEquals(1, r.exitCode)
        assertEquals(Demo.REFUSED, r.stderr.trim())
    }

    @Test fun unknown_and_mutating_commands_are_refused() = runTest {
        for (c in listOf(
            "rm -rf /", "ubus call system reboot", "/etc/init.d/firewall restart", "apk add nlbwmon",
            "etherwake -i br-lan 00:11:22:33:44:55", "conntrack -D -s 192.168.1.20", "passwd root",
        )) {
            val r = DemoSshExecutor().exec(c)
            assertEquals(c, 127, r.exitCode)
            assertEquals(c, Demo.UNKNOWN, r.stderr.trim())
        }
    }

    @Test fun board_is_answered() = runTest {
        val info = RouterClient(DemoSshExecutor()).systemInfo()
        assertEquals(Demo.NAME, info.hostname)
        assertEquals(
            dev.openwrtmanager.app.firmware.InstalledFirmware("OpenWrt", "25.12.0", "mediatek/filogic", "glinet,gl-mt6000", ""),
            info.installed,
        )
    }

    @Test fun factory_picks_demo_only_for_demo_host() {
        val f = demoAwareFactory(SshExecutorFactory { FakeSshExecutor() })
        assertTrue(f.create(target("demo.invalid")) is DemoSshExecutor)
        assertTrue(f.create(target("Demo.Invalid.")) is DemoSshExecutor)
        assertFalse(f.create(target("192.168.1.1")) is DemoSshExecutor)
        assertFalse(f.create(target("demo.invalid.example.com")) is DemoSshExecutor)
    }

    @Test fun host_key_probe_skips_the_network_for_the_demo_host() = runTest {
        val real = dev.openwrtmanager.app.ui.devices.FingerprintProbe { _, _ -> "SHA256:real" }
        val probe = demoAwareProbe(real)
        assertEquals(Demo.FINGERPRINT, probe.probe("demo.invalid", 22))
        assertEquals("SHA256:real", probe.probe("192.168.1.1", 22))
    }

    @Test fun preview_shows_refusal_and_sends_nothing_else() = runTest {
        val rec = RecordingExecutor(DemoSshExecutor())
        val change = ChangeSet("Lease time", listOf("Change lease time"), UciBatch().set("dhcp", "lan", "leasetime", "6h"), false)
        try {
            SafeApply(rec, time = { 0L }, tokenSource = { "abcdef012345" }).preview(change)
            fail("preview should be refused")
        } catch (e: IllegalStateException) {
            assertEquals(Demo.REFUSED, e.message)
        }
        assertEquals(1, rec.commands.size)
    }
}
