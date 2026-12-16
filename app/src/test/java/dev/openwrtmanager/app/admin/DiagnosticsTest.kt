package dev.openwrtmanager.app.admin

import dev.openwrtmanager.app.testing.FakeSshExecutor
import dev.openwrtmanager.app.testing.MainDispatcherRule
import dev.openwrtmanager.app.ui.admin.DiagProblem
import dev.openwrtmanager.app.ui.admin.DiagnosticsViewModel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class DiagnosticsTest {
    @get:Rule
    val mainRule = MainDispatcherRule()

    @Test
    fun targets_are_addresses_or_names_only() {
        assertEquals("1.1.1.1", diagTarget(" 1.1.1.1 "))
        assertEquals("openwrt.org", diagTarget("openwrt.org."))
        assertEquals("2606:4700:4700::1111", diagTarget("2606:4700:4700::1111"))
        assertEquals("my-nas", diagTarget("my-nas"))
        for (bad in listOf("", "-c 9", "1.1.1.1; reboot", "a b", "\$(reboot)", "300.1.1.1", "x".repeat(254), "-bad.org", "bad-.org", ":", "a..b", "`id`")) {
            assertNull(bad, diagTarget(bad))
        }
    }

    @Test
    fun commands_are_bounded_and_quoted() {
        assertEquals("ping -c 4 -W 2 '1.1.1.1' 2>&1", diagCommand(DiagTool.PING, "1.1.1.1"))
        assertEquals("ping -6 -c 4 -W 2 '2606:4700:4700::1111' 2>&1", diagCommand(DiagTool.PING, "2606:4700:4700::1111"))
        assertEquals("traceroute -n -q 1 -w 2 -m 20 'openwrt.org' 2>&1", diagCommand(DiagTool.TRACEROUTE, "openwrt.org"))
        assertEquals("traceroute6 -n -q 1 -w 2 -m 20 '2606:4700:4700::1111' 2>&1", diagCommand(DiagTool.TRACEROUTE, "2606:4700:4700::1111"))
        assertEquals("nslookup 'openwrt.org' 2>&1", diagCommand(DiagTool.LOOKUP, "openwrt.org"))
        assertNull(diagCommand(DiagTool.PING, "1.1.1.1; reboot"))
    }

    @Test
    fun ping_summaries() {
        val all = """
            PING 1.1.1.1 (1.1.1.1): 56 data bytes
            64 bytes from 1.1.1.1: seq=0 ttl=52 time=4.514 ms
            64 bytes from 1.1.1.1: seq=1 ttl=52 time=14.825 ms
            64 bytes from 1.1.1.1: seq=2 ttl=52 time=11.170 ms

            --- 1.1.1.1 ping statistics ---
            3 packets transmitted, 3 packets received, 0% packet loss
            round-trip min/avg/max = 4.514/10.169/14.825 ms
        """.trimIndent()
        val ok = summarize(DiagTool.PING, "1.1.1.1", 0, all)
        assertTrue(ok.ok)
        assertEquals("All 3 replies, 10 ms on average.", ok.summary)

        val some = all.replace("3 packets received, 0%", "2 packets received, 33%")
        assertEquals("2 of 3 replies, 10 ms on average. Some packets were lost.", summarize(DiagTool.PING, "1.1.1.1", 1, some).summary)

        val none = "PING 10.9.9.9 (10.9.9.9): 56 data bytes\n\n--- 10.9.9.9 ping statistics ---\n4 packets transmitted, 0 packets received, 100% packet loss"
        val lost = summarize(DiagTool.PING, "10.9.9.9", 1, none)
        assertFalse(lost.ok)
        assertEquals("No replies from 10.9.9.9.", lost.summary)

        assertEquals("Could not find no.such.host: the name has no address.", summarize(DiagTool.PING, "no.such.host", 1, "ping: bad address 'no.such.host'").summary)
        assertEquals(
            "The router has no route to 2606:4700:4700::1111.",
            summarize(DiagTool.PING, "2606:4700:4700::1111", 1, "PING 2606:4700:4700::1111 (2606:4700:4700::1111): 56 data bytes\nping: sendto: Network unreachable").summary,
        )
    }

    @Test
    fun traceroute_summaries() {
        val reached = """
            traceroute to 1.1.1.1 (1.1.1.1), 20 hops max, 46 byte packets
             1  192.168.0.1  0.176 ms
             2  183.87.210.45  2.679 ms
             3  *
             4  1.1.1.1  11.611 ms
        """.trimIndent()
        val done = summarize(DiagTool.TRACEROUTE, "1.1.1.1", 0, reached)
        assertTrue(done.ok)
        assertEquals("Reached 1.1.1.1 in 4 hops.", done.summary)

        val stopped = reached.lines().dropLast(1).joinToString("\n") + "\n 4  *"
        assertEquals("Stopped after 4 hops without reaching 1.1.1.1.", summarize(DiagTool.TRACEROUTE, "1.1.1.1", 0, stopped).summary)
    }

    @Test
    fun lookup_reads_answers_not_the_server() {
        val text = """
            Server:		192.168.0.1
            Address:	192.168.0.1:53

            Non-authoritative answer:
            Name:	openwrt.org
            Address: 64.226.122.113

            Non-authoritative answer:
            Name:	openwrt.org
            Address: 2a03:b0c0:3:d0::1a51:c001
        """.trimIndent()
        assertEquals(listOf("64.226.122.113", "2a03:b0c0:3:d0::1a51:c001"), lookupAddresses(text))
        assertEquals("openwrt.org is 64.226.122.113, 2a03:b0c0:3:d0::1a51:c001.", summarize(DiagTool.LOOKUP, "openwrt.org", 0, text).summary)

        val missing = "Server:\t\t192.168.0.1\nAddress:\t192.168.0.1:53\n\n** server can't find nope.invalid: NXDOMAIN"
        val result = summarize(DiagTool.LOOKUP, "nope.invalid", 1, missing)
        assertFalse(result.ok)
        assertEquals("nope.invalid does not exist.", result.summary)
    }

    @Test
    fun gateway_runs_the_bounded_command() = runTest {
        val fake = FakeSshExecutor()
        fake.respond("ping -c 4 -W 2 '1.1.1.1' 2>&1", "4 packets transmitted, 4 packets received, 0% packet loss\nround-trip min/avg/max = 1.0/2.0/3.0 ms")
        val result = SshDiagnosticsGateway(fake).run(DiagTool.PING, "1.1.1.1")
        assertEquals("All 4 replies, 2 ms on average.", result?.summary)
        assertNull(SshDiagnosticsGateway(fake).run(DiagTool.PING, "1.1.1.1 && reboot"))
        assertTrue(fake.commands.none { "reboot" in it })
    }

    @Test
    fun view_model_refuses_bad_input_and_runs_quick_checks() = runTest {
        val fake = FakeSshExecutor()
        fake.respond("nslookup 'openwrt.org' 2>&1", "Name:\topenwrt.org\nAddress: 64.226.122.113")
        val vm = DiagnosticsViewModel { SshDiagnosticsGateway(fake) }
        vm.setTarget("1.1.1.1; reboot")
        vm.run()
        assertEquals(DiagProblem.INVALID, vm.ui.value.problem)
        vm.quick(DiagTool.LOOKUP, "openwrt.org")
        assertEquals("openwrt.org is 64.226.122.113.", vm.ui.value.result?.summary)
        assertFalse(vm.ui.value.running)

        val offline = DiagnosticsViewModel { null }
        offline.setTarget("1.1.1.1")
        offline.run()
        assertEquals(DiagProblem.OFFLINE, offline.ui.value.problem)
    }
}
