package dev.openwrtmanager.app.demo

import dev.openwrtmanager.app.admin.DiagTool
import dev.openwrtmanager.app.admin.LogKind
import dev.openwrtmanager.app.admin.PackageAction
import dev.openwrtmanager.app.admin.SshAdminGateway
import dev.openwrtmanager.app.admin.SshDiagnosticsGateway
import dev.openwrtmanager.app.clients.SshClientsGateway
import dev.openwrtmanager.app.clients.UsageReading
import dev.openwrtmanager.app.clients.mergeClients
import dev.openwrtmanager.app.router.RouterClient
import dev.openwrtmanager.app.wifi.SshWifiGateway
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Opens every screen's data against the pretend router. Anything it cannot answer is listed. */
class DemoWalkTest {
    private var now = 1_800_000_000_000L
    private val rec = RecordingExecutor(DemoSshExecutor { now })

    private val failures = mutableListOf<String>()

    /** Runs one read; a failure is listed rather than ending the walk, so one run shows every gap. */
    private suspend fun <T> step(name: String, block: suspend () -> T): T? = try {
        block()
    } catch (e: Exception) {
        failures += "$name: ${e::class.simpleName} ${e.message?.take(100)}"
        null
    }

    @Test fun every_read_is_answered() = runBlocking {
        val router = RouterClient(rec)
        step("systemInfo") { router.systemInfo() }
        val home = step("homeReading") { router.homeReading() }
        step("interfaces") { router.interfaces() }
        val link = step("internetLink") { router.internetLink() }
        step("l3Devices") { router.l3Devices() }
        step("usedSubnets") { router.usedSubnets() }
        step("leaseCount") { router.leaseCount() }
        step("counters") { router.uplinkDevice()?.let { router.counters(it) } }

        val clients = SshClientsGateway(rec)
        val readings = step("readings") { clients.readings() }
        val config = step("config") { clients.config() }
        step("myAddress") { clients.myAddress() }
        step("clients.interfaces") { clients.interfaces() }
        val usage = step("usage") { clients.usage() }
        val clock = step("clock") { clients.clock() }
        val internet = step("internet") { clients.internet() }
        val check = step("testInternet") { clients.testInternet(internet?.gateway, internet?.throughLan ?: false, internet?.testIpv6Too ?: false, internet?.internetTarget ?: dev.openwrtmanager.app.router.InternetTest.INTERNET_TARGET) }

        val wifiGateway = SshWifiGateway(rec)
        val wifi = step("wifi") { wifiGateway.wifi() }
        step("snapshot") { wifiGateway.snapshot() }
        step("usteerStatus") { wifiGateway.usteerStatus() }
        val scans = wifi?.radios.orEmpty().map { r -> step("scan ${r.name}") { wifiGateway.scan(r.name) } }

        val admin = SshAdminGateway(rec)
        step("services") { admin.services() }
        LogKind.entries.forEach { k -> step("log $k") { admin.log(k) } }
        step("systemConfig") { admin.systemConfig() }
        val tool = step("packageTool") { admin.packageTool() }
        val packages = tool?.let { t -> step("packages") { admin.runPackage(t, PackageAction.LIST_INSTALLED, null) } }
        step("configs") { admin.configs().forEach { admin.loadConfig(it) } }

        val vpn = step("vpn") { dev.openwrtmanager.app.vpn.SshVpnGateway(rec).read() }

        val diag = SshDiagnosticsGateway(rec)
        val diags = listOf(
            step("ping") { diag.run(DiagTool.PING, "1.1.1.1") },
            step("traceroute") { diag.run(DiagTool.TRACEROUTE, "1.1.1.1") },
            step("lookup") { diag.run(DiagTool.LOOKUP, "openwrt.org") },
        )

        assertEquals(emptyList<String>(), rec.unknown.map { it.take(160) })
        assertEquals(emptyList<String>(), failures)

        val merged = mergeClients(readings!!, config!!)
        assertTrue("about a dozen clients, got ${merged.size}", merged.size in 10..14)
        assertTrue("one paused", dev.openwrtmanager.app.clients.PausePlanner.active(config.firewall, clock!!).isNotEmpty())
        assertTrue("one blocked", merged.any { it.blocked })
        assertTrue("home count ${home!!.online}", (home.online ?: 0) >= 8)
        assertTrue("usage", (usage as UsageReading.Ready).byMac.size >= 6)
        assertEquals("pppoe", link!!.proto)
        assertEquals("pppoe", internet!!.proto)
        assertNotNull("clock", clock)
        assertTrue("internet test", check!!.ok)
        assertTrue("diagnostics", diags.all { it != null && it.ok })
        assertTrue("scans", scans.all { it is dev.openwrtmanager.app.wifi.ChannelScan.Done })
        assertTrue("packages", (packages?.text ?: "").isNotBlank())
        assertEquals(setOf("Demo Home", "Demo Guest", "Demo IoT"), wifi!!.groups.map { it.ssid }.toSet())
        assertTrue("vpn tool", vpn!!.toolInstalled)
        assertEquals(listOf("Alex's phone", "Work laptop"), vpn.server!!.peers.map { it.name })
        assertTrue("vpn key", dev.openwrtmanager.app.vpn.WireGuard.isKey(vpn.serverPublicKey!!))
        assertEquals(2, vpn.status.peers.size)
    }

    @Test fun counters_grow_with_time() = runBlocking {
        val router = RouterClient(rec)
        val device = router.uplinkDevice()!!
        val first = router.counters(device)
        now += 5_000
        val second = router.counters(device)
        assertTrue(second.rxBytes > first.rxBytes)
        assertTrue(second.txBytes > first.txBytes)
    }
}
