package dev.openwrtmanager.app.demo

/** Sample answers. Made up: documentation address ranges, invented names and hardware addresses. */
internal object DemoData {
    val BOARD = """{"kernel":"6.12.40","hostname":"Demo router","system":"ARMv8 Processor rev 4","model":"GL.iNet GL-MT6000","board_name":"glinet,gl-mt6000","release":{"distribution":"OpenWrt","version":"25.12.0","revision":"r30001","target":"mediatek/filogic","description":"OpenWrt 25.12.0 r30001"}}"""

    fun info(nowMillis: Long) =
        """{"localtime":${nowMillis / 1000},"uptime":${BOOT_UPTIME + (nowMillis - START) / 1000},"load":[5248,9830,13107],"memory":{"total":1016201216,"free":701210624,"shared":1310720,"buffered":4096,"available":812310528,"cached":120000000},"swap":{"total":0,"free":0}}"""

    /** Moment the sample counters start from; uptime and traffic grow from here. */
    val START = System.currentTimeMillis()
    private const val BOOT_UPTIME = 345_600L
}

internal val DEMO_ANSWERS: List<DemoAnswer> = listOf(
    exact("ubus call system board") { DemoData.BOARD },
    DemoAnswer({ c, s -> s == null && c == "ubus call system info" }) { now -> dev.openwrtmanager.app.ssh.ExecResult(0, DemoData.info(now), "") },
)
