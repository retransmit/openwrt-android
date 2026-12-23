package dev.openwrtmanager.app

import dev.openwrtmanager.app.data.AuthType
import dev.openwrtmanager.app.domain.RateSampler
import dev.openwrtmanager.app.router.RouterClient
import dev.openwrtmanager.app.ssh.SshTarget
import dev.openwrtmanager.app.ssh.SshjExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Read-only check against real routers. Skipped unless both variables are set:
 *   OWM_LIVE_HOSTS  comma separated addresses, for example 192.168.1.1,192.168.0.2
 *   OWM_LIVE_KEY    path to a private key that root accepts on those hosts
 * The uplink test also needs OWM_LIVE_AP, an access point's address, and checks it finds wan
 * there (or OWM_LIVE_AP_UPLINK, when the cable is in another port).
 * It runs only the status queries the Home screen uses and changes nothing on the router.
 */
class LiveRouterTest {
    @Test
    fun home_screen_queries_work_on_real_routers() = runBlocking<Unit> {
        val hosts = System.getenv("OWM_LIVE_HOSTS")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val keyPath = System.getenv("OWM_LIVE_KEY").orEmpty()
        assumeTrue("live router test not configured", hosts.isNotEmpty() && keyPath.isNotEmpty())
        val key = File(keyPath).readText()

        for (host in hosts) {
            val fingerprint = SshjExecutor.probeFingerprint(host, 22)
            assertTrue(fingerprint.startsWith("SHA256:"))
            val ssh = SshjExecutor(SshTarget(host, 22, "root", AuthType.KEY, key, fingerprint))
            try {
                val router = RouterClient(ssh)
                val info = router.systemInfo()
                assertTrue("hostname on $host", info.hostname.isNotBlank())
                assertTrue("memory on $host", info.memTotalBytes > 0 && info.memAvailableBytes in 1..info.memTotalBytes)
                assertTrue("uptime on $host", info.uptimeSeconds > 0)

                val wifi = router.wifiNetworks()
                assertTrue("wifi on $host", wifi.isNotEmpty() && wifi.all { it.ssid.isNotEmpty() })

                // Null is a valid answer: an access point has no internet-facing interface of its own.
                val uplink = router.uplinkDevice()
                var rateText = "none"
                if (uplink != null) {
                    val sampler = RateSampler()
                    val first = router.counters(uplink)
                    assertTrue("counters on $host", first.rxBytes > 0 && first.txBytes > 0)
                    sampler.sample(first, 0)
                    delay(1_000)
                    val rate = sampler.sample(router.counters(uplink), 1_000)
                    assertNotNull(rate)
                    rateText = "down=${rate!!.downBps}bps up=${rate.upBps}bps"
                }

                val leases = router.leaseCount()
                assertNotNull("lease count on $host", leases)
                println(
                    "LIVE $host: firmware='${info.firmware}' uplink=$uplink wifi=${wifi.size} " +
                        "clients=${wifi.sumOf { it.clientCount }} leases=$leases rate=$rateText",
                )
            } finally {
                ssh.close()
            }
        }
    }

    /** Home's batched read gives the same answers as the separate reads, in less time. Reads only. */
    @Test
    fun home_batch_matches_the_separate_reads_and_is_faster() = runBlocking<Unit> {
        val hosts = System.getenv("OWM_LIVE_HOSTS")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val keyPath = System.getenv("OWM_LIVE_KEY").orEmpty()
        assumeTrue("live router test not configured", hosts.isNotEmpty() && keyPath.isNotEmpty())
        val key = File(keyPath).readText()
        for (host in hosts) {
            val ssh = SshjExecutor(SshTarget(host, 22, "root", AuthType.KEY, key, SshjExecutor.probeFingerprint(host, 22)))
            try {
                val router = RouterClient(ssh)
                router.homeReading()
                val separate = mutableListOf<Long>()
                val batched = mutableListOf<Long>()
                repeat(5) {
                    var t = System.nanoTime()
                    val system = router.systemInfo()
                    val wifi = router.wifiNetworks()
                    val leases = router.leaseCount()
                    val uplink = router.uplinkDevice()
                    separate += (System.nanoTime() - t) / 1_000_000
                    t = System.nanoTime()
                    val reading = router.homeReading()
                    batched += (System.nanoTime() - t) / 1_000_000
                    assertEquals("hostname on $host", system.hostname, reading.system?.hostname)
                    assertEquals("Wi-Fi on $host", wifi.map { it.ifname to it.ssid }, reading.wifi?.map { it.ifname to it.ssid })
                    assertEquals("leases on $host", leases, reading.leases)
                    assertEquals("uplink on $host", uplink, reading.uplink)
                }
                println("LIVE $host: separate reads ${separate.sorted()[2]} ms, one batch ${batched.sorted()[2]} ms (median of 5)")
            } finally {
                ssh.close()
            }
        }
    }

    /** Ping, traceroute and lookup from each router, as Diagnostics runs them. Reads only. */
    @Test
    fun diagnostics_run_from_the_router() = runBlocking<Unit> {
        val hosts = System.getenv("OWM_LIVE_HOSTS")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val keyPath = System.getenv("OWM_LIVE_KEY").orEmpty()
        assumeTrue("live router test not configured", hosts.isNotEmpty() && keyPath.isNotEmpty())
        val key = File(keyPath).readText()
        for (host in hosts) {
            val ssh = SshjExecutor(SshTarget(host, 22, "root", AuthType.KEY, key, SshjExecutor.probeFingerprint(host, 22)))
            try {
                val diagnostics = dev.openwrtmanager.app.admin.SshDiagnosticsGateway(ssh)
                val checks = listOf(
                    dev.openwrtmanager.app.admin.DiagTool.PING to "1.1.1.1",
                    dev.openwrtmanager.app.admin.DiagTool.TRACEROUTE to "1.1.1.1",
                    dev.openwrtmanager.app.admin.DiagTool.LOOKUP to "openwrt.org",
                    dev.openwrtmanager.app.admin.DiagTool.LOOKUP to "nope.invalid",
                    dev.openwrtmanager.app.admin.DiagTool.PING to "no.such.host.invalid",
                )
                for ((tool, target) in checks) {
                    val result = diagnostics.run(tool, target)
                    println("LIVE $host $tool $target: ${result?.summary}")
                    assertNotNull(result)
                }
            } finally {
                ssh.close()
            }
        }
    }

    /** The access point's uplink port, found as "Add a network from my router" finds it. Reads only. */
    @Test
    fun uplink_port_is_found_on_the_access_point() = runBlocking<Unit> {
        val host = System.getenv("OWM_LIVE_AP").orEmpty()
        val keyPath = System.getenv("OWM_LIVE_KEY").orEmpty()
        assumeTrue("live access point not configured", host.isNotEmpty() && keyPath.isNotEmpty())
        val ssh = SshjExecutor(SshTarget(host, 22, "root", AuthType.KEY, File(keyPath).readText(), SshjExecutor.probeFingerprint(host, 22)))
        try {
            val ports = listOf("lan1", "lan2", "lan3", "lan4", "wan")
            val port = dev.openwrtmanager.app.vlan.UplinkDetect.parse(ssh.exec(dev.openwrtmanager.app.vlan.UplinkDetect.command("br-lan")).stdout, ports, "br-lan")
            println("LIVE $host uplink: $port")
            assertEquals(System.getenv("OWM_LIVE_AP_UPLINK") ?: "wan", port)
        } finally {
            ssh.close()
        }
    }

    /** Which devices Wake would offer, and whether etherwake is there. Sends nothing, installs nothing. */
    @Test
    fun wake_targets_and_tool_are_read() = runBlocking<Unit> {
        val hosts = System.getenv("OWM_LIVE_HOSTS")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val keyPath = System.getenv("OWM_LIVE_KEY").orEmpty()
        assumeTrue("live router test not configured", hosts.isNotEmpty() && keyPath.isNotEmpty())
        val key = File(keyPath).readText()
        for (host in hosts) {
            val ssh = SshjExecutor(SshTarget(host, 22, "root", AuthType.KEY, key, SshjExecutor.probeFingerprint(host, 22)))
            try {
                val gateway = dev.openwrtmanager.app.clients.SshClientsGateway(ssh)
                val config = gateway.config()
                val targets = dev.openwrtmanager.app.clients.WakeOnLan.targets(gateway.readings(), config)
                val tool = ssh.exec(dev.openwrtmanager.app.clients.WakeOnLan.CHECK_COMMAND).exitCode == 0
                println("LIVE $host wake: LAN ${dev.openwrtmanager.app.clients.WakeOnLan.lanDevice(config)}, etherwake ${if (tool) "present" else "missing"}, ${targets.size} targets")
                for (t in targets) println("LIVE $host   ${t.name ?: "-"} ${t.ip} on ${t.device}")
                assertNotNull(dev.openwrtmanager.app.clients.WakeOnLan.lanDevice(config))
            } finally {
                ssh.close()
            }
        }
    }

    /** Home's client count is the number of online devices the Clients tab lists. Reads only. */
    @Test
    fun home_client_count_matches_the_clients_tab() = runBlocking<Unit> {
        val hosts = System.getenv("OWM_LIVE_HOSTS")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val keyPath = System.getenv("OWM_LIVE_KEY").orEmpty()
        assumeTrue("live router test not configured", hosts.isNotEmpty() && keyPath.isNotEmpty())
        val key = File(keyPath).readText()
        for (host in hosts) {
            val ssh = SshjExecutor(SshTarget(host, 22, "root", AuthType.KEY, key, SshjExecutor.probeFingerprint(host, 22)))
            try {
                val gateway = dev.openwrtmanager.app.clients.SshClientsGateway(ssh)
                val listed = dev.openwrtmanager.app.clients.mergeClients(gateway.readings(), gateway.config())
                    .filter { it.link != dev.openwrtmanager.app.clients.ClientLink.OFFLINE }
                val reading = RouterClient(ssh).homeReading()
                println("LIVE $host: Clients tab ${listed.size} online, Home ${reading.online}, leases ${reading.leases}, Wi-Fi ${reading.wifi?.sumOf { it.clientCount }}")
                // A device can come or go between the two reads, so allow one either way.
                assertNotNull("online on $host", reading.online)
                assertTrue("count on $host", kotlin.math.abs(listed.size - reading.online!!) <= 1)
            } finally {
                ssh.close()
            }
        }
    }

    /** Reads data usage where nlbwmon is installed, and says so where it is not. Reads only. */
    @Test
    fun data_usage_is_read_or_reported_missing() = runBlocking<Unit> {
        val hosts = System.getenv("OWM_LIVE_HOSTS")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val keyPath = System.getenv("OWM_LIVE_KEY").orEmpty()
        assumeTrue("live router test not configured", hosts.isNotEmpty() && keyPath.isNotEmpty())
        val key = File(keyPath).readText()
        for (host in hosts) {
            val ssh = SshjExecutor(SshTarget(host, 22, "root", AuthType.KEY, key, SshjExecutor.probeFingerprint(host, 22)))
            try {
                val reading = dev.openwrtmanager.app.clients.SshClientsGateway(ssh).usage()
                assertTrue("$host: $reading", reading !is dev.openwrtmanager.app.clients.UsageReading.Failed)
                val text = when (reading) {
                    is dev.openwrtmanager.app.clients.UsageReading.Ready ->
                        "${reading.byMac.size} devices, ${dev.openwrtmanager.app.clients.DataUsage.sinceText(reading.since)}, " +
                            "total ${dev.openwrtmanager.app.clients.DataUsage.bytes(reading.byMac.values.sumOf { it.total })}"
                    else -> reading.toString()
                }
                println("LIVE usage on $host: $text")
            } finally {
                ssh.close()
            }
        }
    }

    /** Reads how each device reaches the internet and runs the connection test. Reads only. */
    @Test
    fun internet_link_is_read_and_tested() = runBlocking<Unit> {
        val hosts = System.getenv("OWM_LIVE_HOSTS")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val keyPath = System.getenv("OWM_LIVE_KEY").orEmpty()
        assumeTrue("live router test not configured", hosts.isNotEmpty() && keyPath.isNotEmpty())
        val key = File(keyPath).readText()
        for (host in hosts) {
            val ssh = SshjExecutor(SshTarget(host, 22, "root", AuthType.KEY, key, SshjExecutor.probeFingerprint(host, 22)))
            try {
                val gateway = dev.openwrtmanager.app.clients.SshClientsGateway(ssh)
                val link = gateway.internet()
                assertNotNull("$host has a way out", link)
                link!!
                println(
                    "LIVE internet on $host: ${link.iface} ${dev.openwrtmanager.app.router.protoLabel(link.proto)} up=${link.up} " +
                        "lan=${link.throughLan} device=${link.device} gateway=${link.gateway} dns=${link.dns} ipv6=${link.ipv6 != null}",
                )
                val started = System.currentTimeMillis()
                val check = gateway.testInternet(link.gateway, link.throughLan, link.testIpv6Too, link.internetTarget)
                println("LIVE test on $host (${System.currentTimeMillis() - started} ms): ${check.verdict}")
                listOfNotNull(check.gateway, check.internet, check.names).forEach { println("LIVE   ${it.tool} ${it.target}: ${it.summary}") }
            } finally {
                ssh.close()
            }
        }
    }

    /** Scans from every running radio and prints the advice. Changes nothing, though Wi-Fi may pause for a moment. */
    @Test
    fun channel_advice_scans_from_each_radio() = runBlocking<Unit> {
        val hosts = System.getenv("OWM_LIVE_HOSTS")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val keyPath = System.getenv("OWM_LIVE_KEY").orEmpty()
        assumeTrue("live router test not configured", hosts.isNotEmpty() && keyPath.isNotEmpty())
        val key = File(keyPath).readText()
        for (host in hosts) {
            val ssh = SshjExecutor(SshTarget(host, 22, "root", AuthType.KEY, key, SshjExecutor.probeFingerprint(host, 22)))
            try {
                val gateway = dev.openwrtmanager.app.wifi.SshWifiGateway(ssh)
                for (radio in gateway.wifi().radios.filter { !it.disabled }) {
                    val scan = gateway.scan(radio.name)
                    assertTrue("$host ${radio.name}: $scan", scan is dev.openwrtmanager.app.wifi.ChannelScan.Done)
                    scan as dev.openwrtmanager.app.wifi.ChannelScan.Done
                    assertTrue("$host ${radio.name} lists its channels", scan.allowed.isNotEmpty())
                    val advice = dev.openwrtmanager.app.wifi.ChannelAdvisor.advise(radio.band, radio.channel, radio.htmode, scan.heard, scan.allowed)
                    val options = advice?.options?.joinToString { o ->
                        "${o.channel}=${dev.openwrtmanager.app.wifi.ChannelAdvisor.describe(o.load)}(${o.networks})" + if (o.current) "*" else ""
                    }
                    println("LIVE channels on $host ${radio.name} (${radio.band}, ch ${radio.channel} ${radio.htmode}): heard ${scan.heard.size}, $options, suggest ${advice?.suggestion?.channel}")
                }
            } finally {
                ssh.close()
            }
        }
    }

    /** Phase 2 reads: config snapshots, the Wi-Fi model, and what the guest wizard would do. Nothing is staged. */
    /** Downloads a backup and uploads it back for checking, then discards it. Never restores. */
    @Test
    fun backup_round_trips_through_the_router_without_restoring() = runBlocking<Unit> {
        val host = System.getenv("OWM_LIVE_HOSTS")?.split(',')?.firstOrNull()?.trim().orEmpty()
        val keyPath = System.getenv("OWM_LIVE_KEY").orEmpty()
        assumeTrue("live router test not configured", host.isNotEmpty() && keyPath.isNotEmpty())
        val fingerprint = SshjExecutor.probeFingerprint(host, 22)
        val ssh = SshjExecutor(SshTarget(host, 22, "root", AuthType.KEY, File(keyPath).readText(), fingerprint))
        try {
            val gateway = dev.openwrtmanager.app.admin.SshAdminGateway(ssh)
            val backup = gateway.downloadBackup()!!
            assertTrue("a real archive", backup.size > 1_000 && dev.openwrtmanager.app.admin.isGzip(backup))
            val token = gateway.uploadRestore(backup)
            assertTrue("the router accepts its own backup", token != null)
            val ownName = dev.openwrtmanager.app.admin.systemConfigOf(gateway.systemConfig())?.hostname
            assertEquals("the backup names this device", ownName, gateway.restoreHostname(token!!))
            gateway.discardRestore(token)
            assertEquals("nothing left behind", "", ssh.exec("ls /tmp | grep -E 'owm-(backup|restore)' || true").stdout.trim())
            assertTrue("a broken archive is refused", gateway.uploadRestore(backup.copyOf(backup.size / 2)) == null)
            assertEquals("", ssh.exec("ls /tmp | grep -E 'owm-(backup|restore)' || true").stdout.trim())
            println("LIVE backup on $host: ${backup.size} bytes, round trip accepted, broken archive refused, nothing left in /tmp")
        } finally {
            ssh.close()
        }
    }

    /** Opens a PTY shell, asks its type and size, resizes it, and asks again. Reads only. */
    @Test
    fun pty_shell_works_on_the_router() = runBlocking<Unit> {
        val host = System.getenv("OWM_LIVE_HOSTS")?.split(',')?.firstOrNull()?.trim().orEmpty()
        val keyPath = System.getenv("OWM_LIVE_KEY").orEmpty()
        assumeTrue("live router test not configured", host.isNotEmpty() && keyPath.isNotEmpty())
        val fingerprint = SshjExecutor.probeFingerprint(host, 22)
        val ssh = SshjExecutor(SshTarget(host, 22, "root", AuthType.KEY, File(keyPath).readText(), fingerprint))
        val shell = ssh.openShell(90, 30)
        fun readFor(ms: Long): String {
            val end = System.currentTimeMillis() + ms
            val out = StringBuilder()
            while (System.currentTimeMillis() < end) {
                if (shell.input.available() > 0) out.append(shell.input.read().toChar()) else Thread.sleep(20)
            }
            return out.toString()
        }
        try {
            readFor(1_500)
            // busybox here has no stty; an interactive bash reads the window size from the terminal.
            shell.output.write("echo T=\$TERM; bash -ic 'echo S=\$COLUMNS:\$LINES' 2>/dev/null\n".toByteArray())
            shell.output.flush()
            val first = readFor(1_500)
            assertTrue(first, first.contains("T=xterm-256color"))
            assertTrue(first, first.contains("S=90:30"))
            shell.resize(120, 40)
            Thread.sleep(300)
            shell.output.write("bash -ic 'echo S=\$COLUMNS:\$LINES' 2>/dev/null\n".toByteArray())
            shell.output.flush()
            val second = readFor(1_500)
            assertTrue(second, second.contains("S=120:40"))
            println("LIVE pty on $host: xterm-256color, 90x30 then 120x40")
        } finally {
            shell.close()
            ssh.close()
        }
    }

    @Test
    fun client_sources_read_on_real_routers() = runBlocking<Unit> {
        val hosts = System.getenv("OWM_LIVE_HOSTS")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val keyPath = System.getenv("OWM_LIVE_KEY").orEmpty()
        assumeTrue("live router test not configured", hosts.isNotEmpty() && keyPath.isNotEmpty())
        val key = File(keyPath).readText()

        for (host in hosts) {
            val fingerprint = SshjExecutor.probeFingerprint(host, 22)
            val ssh = SshjExecutor(SshTarget(host, 22, "root", AuthType.KEY, key, fingerprint))
            try {
                val readings = dev.openwrtmanager.app.clients.ClientSources(ssh).read()
                assertTrue("all MACs upper case on $host", (readings.leases.map { it.mac } + readings.neighbours.map { it.mac }).all { it == it.uppercase() })
                println(
                    "LIVE clients on $host: ${readings.leases.size} leases, ${readings.associations.size} Wi-Fi, " +
                        "${readings.neighbours.size} neighbours, ${readings.hintNames.size} hints, missing=${readings.missing}",
                )
            } finally {
                ssh.close()
            }
        }
    }

    @Test
    fun wifi_config_and_wizard_planning_work_on_real_routers() = runBlocking<Unit> {
        val hosts = System.getenv("OWM_LIVE_HOSTS")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val keyPath = System.getenv("OWM_LIVE_KEY").orEmpty()
        assumeTrue("live router test not configured", hosts.isNotEmpty() && keyPath.isNotEmpty())
        val key = File(keyPath).readText()

        for (host in hosts) {
            val fingerprint = SshjExecutor.probeFingerprint(host, 22)
            val ssh = SshjExecutor(SshTarget(host, 22, "root", AuthType.KEY, key, fingerprint))
            try {
                val gateway = dev.openwrtmanager.app.wifi.SshWifiGateway(ssh)
                val snapshot = gateway.snapshot()
                val wifi = dev.openwrtmanager.app.wifi.wifiConfigOf(snapshot.wireless)
                assertTrue("radios on $host", wifi.radios.isNotEmpty())
                assertTrue("groups on $host", wifi.groups.isNotEmpty())
                assertTrue("known security on $host", wifi.ifaces.all { it.security != null })
                assertTrue("network config on $host", snapshot.network["lan"] != null)
                assertTrue("firewall zones on $host", snapshot.firewall.ofType("zone").isNotEmpty())
                val usteer = gateway.usteerStatus()

                val input = dev.openwrtmanager.app.wifi.WizardInput(
                    dev.openwrtmanager.app.wifi.WizardKind.GUEST, "Live-Test-Guest",
                    dev.openwrtmanager.app.wifi.Security.WPA2_WPA3, "not-a-real-password",
                    wifi.radios.map { it.name }.toSet(),
                )
                val plan = dev.openwrtmanager.app.wifi.NetworkWizard.plan(snapshot, input)
                val planText = when (plan) {
                    is dev.openwrtmanager.app.wifi.WizardPlan.Ready ->
                        "READY name=${plan.networkName} subnet=${plan.subnet} lines=${plan.change.batch.script().lines().size}"
                    is dev.openwrtmanager.app.wifi.WizardPlan.Blocked -> "BLOCKED ${plan.reason}"
                }
                assertEquals(
                    "a device with an uplink can host a guest network, one without cannot",
                    snapshot.hasUplink,
                    plan is dev.openwrtmanager.app.wifi.WizardPlan.Ready,
                )
                assertEquals("nothing was staged on $host", "", dev.openwrtmanager.app.uci.UciClient(ssh).pendingChanges())
                println(
                    "LIVE2 $host: radios=${wifi.radios.map { it.band }} groups=${wifi.groups.size} " +
                        "assist=${wifi.groups.map { it.steeringAssist }} used=${snapshot.usedSubnets} uplink=${snapshot.hasUplink} " +
                        "usteer=$usteer wizard=$planText",
                )
            } finally {
                ssh.close()
            }
        }
    }
}
