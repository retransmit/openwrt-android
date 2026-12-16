package dev.openwrtmanager.app.clients

import dev.openwrtmanager.app.apply.ChangeSet
import dev.openwrtmanager.app.uci.UciBatch
import dev.openwrtmanager.app.uci.UciConfig
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** How long a pause lasts, as the pause dialog offers it. */
sealed interface PauseLength {
    data class Minutes(val minutes: Long) : PauseLength

    /** Until the next time the router's clock reads [time]. */
    data class Until(val time: LocalTime) : PauseLength
}

/**
 * Pauses a device's internet until a set time. The idea of a timed fw4 rule plus dropping the
 * device's open connections comes from WrtPulse (MIT, github.com/iamvivekkaushik/WrtPulse).
 *
 * Each pause is one named fw4 rule ([section]) that rejects the device's traffic towards the WAN
 * zone. Its end is a single `stop_date` holding date and time, which fw4 renders as one
 * `meta time <= "date time"` match, so the router lets go on time by itself, even with the phone
 * off. The split form (`stop_date` plus `stop_time`) would become two separate matches and be wrong
 * across midnight. The time is the router's own wall clock, the same zone nft reads it in.
 *
 * The source is any zone, so devices on guest or IoT networks are caught too, and only traffic to
 * the WAN zone is rejected, so the device still reaches the router and the LAN.
 *
 * fw4 accepts established connections before any rule, so after the reload the device's open
 * connections are dropped ([dropConnectionsCommand]); otherwise a running stream would carry on.
 *
 * Ended pauses stay in the config, doing nothing, until the next pause or resume tidies them away.
 */
object PausePlanner {
    const val PREFIX = "owm_pause_"
    private const val F = "firewall"
    private val CLOCK = Regex("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}")
    private val FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")

    /** Prints the router's wall clock in the form `stop_date` takes. */
    const val CLOCK_COMMAND = "date '+%Y-%m-%dT%H:%M:%S'"

    fun section(mac: String): String = PREFIX + normalMac(mac).replace(":", "").lowercase()

    /** The router's clock as [CLOCK_COMMAND] prints it, or null. */
    fun parseClock(text: String): LocalDateTime? = text.trim().takeIf { CLOCK.matches(it) }?.let {
        try {
            LocalDateTime.parse(it, FORMAT)
        } catch (e: DateTimeParseException) {
            null
        }
    }

    /** Every pause rule this app wrote, MAC to end, ended or not. */
    fun pauses(firewall: UciConfig): Map<String, LocalDateTime> = firewall.ofType("rule")
        .filter { it.name.startsWith(PREFIX) }
        .mapNotNull { rule ->
            val mac = rule.opt("src_mac")?.takeIf(::isMac) ?: return@mapNotNull null
            val end = rule.opt("stop_date")?.let(::parseClock) ?: return@mapNotNull null
            normalMac(mac) to end
        }.toMap()

    /** Pauses still running at [now] on the router's clock. */
    fun active(firewall: UciConfig, now: LocalDateTime): Map<String, LocalDateTime> =
        pauses(firewall).filterValues { it.isAfter(now) }

    /** When a pause of [length] started at [now] ends. */
    fun end(now: LocalDateTime, length: PauseLength): LocalDateTime = when (length) {
        is PauseLength.Minutes -> now.plusMinutes(length.minutes).withNano(0)
        is PauseLength.Until -> {
            val today = now.toLocalDate().atTime(length.time).withNano(0)
            if (today.isAfter(now)) today else today.plusDays(1)
        }
    }

    /** The zone named in a zone section that holds the `wan` network, or null when there is none. */
    fun wanZone(firewall: UciConfig): String? {
        val zones = firewall.ofType("zone").filter { zone ->
            "wan" in zone.list("network").flatMap { it.split(' ', '\t') }
        }
        return zones.firstNotNullOfOrNull { it.opt("name") }
    }

    fun pause(firewall: UciConfig, mac: String, deviceName: String, now: LocalDateTime, length: PauseLength): ChangeSet {
        require(isMac(mac)) { "not a MAC address" }
        val target = normalMac(mac)
        val zone = requireNotNull(wanZone(firewall)) { "no WAN zone" }
        val until = end(now, length)
        val name = section(target)
        val batch = UciBatch()
        tidy(firewall, now, keep = name, batch)
        // Pausing again replaces the old pause, so start the section afresh.
        if (firewall[name] != null) batch.delete(F, name)
        batch.section(F, name, "rule")
        batch.set(F, name, "name", "owm-pause-${target.lowercase()}")
        batch.set(F, name, "src", "*")
        batch.set(F, name, "dest", zone)
        batch.set(F, name, "src_mac", target)
        batch.set(F, name, "proto", "all")
        batch.set(F, name, "target", "REJECT")
        batch.set(F, name, "stop_date", until.format(FORMAT))
        return ChangeSet.of(
            "Pause device",
            listOf(
                "Pause $deviceName ($target) until ${describe(now, until)}",
                "It cannot reach the internet until then, and its open connections are dropped",
                "The router ends the pause by itself, even if this phone is off",
            ),
            batch,
            afterReload = dropConnectionsCommand(target),
        )
    }

    fun resume(firewall: UciConfig, mac: String, deviceName: String, now: LocalDateTime?): ChangeSet {
        require(isMac(mac)) { "not a MAC address" }
        val target = normalMac(mac)
        val name = section(target)
        val batch = UciBatch()
        if (firewall[name] != null) batch.delete(F, name)
        if (now != null) tidy(firewall, now, keep = name, batch)
        return ChangeSet.of("Resume device", listOf("Let $deviceName ($target) reach the internet again"), batch)
    }

    /** Deletes this app's pause rules that have ended, except [keep]. */
    private fun tidy(firewall: UciConfig, now: LocalDateTime, keep: String, batch: UciBatch) {
        firewall.ofType("rule")
            .filter { it.name.startsWith(PREFIX) && it.name != keep }
            .filter { rule -> rule.opt("stop_date")?.let(::parseClock)?.isAfter(now) != true }
            .forEach { batch.delete(F, it.name) }
    }

    /** "21:40", or "07:00 tomorrow" when the end is on a later day. */
    fun describe(now: LocalDateTime, until: LocalDateTime): String {
        val time = until.format(DateTimeFormatter.ofPattern("HH:mm"))
        val days = until.toLocalDate().toEpochDay() - now.toLocalDate().toEpochDay()
        return when {
            days <= 0L -> time
            days == 1L -> "$time tomorrow"
            else -> "$time on ${until.toLocalDate()}"
        }
    }

    /**
     * Drops the device's open connections, by every address the router has for it. OpenWrt's kernel
     * deletes the connections to or from an address written to /proc/net/nf_conntrack. A write with
     * neither `.` nor `:` in it deletes every connection on the router, so only a word holding one is
     * written. Never fails: a kernel without that support only makes the write fail quietly.
     */
    fun dropConnectionsCommand(mac: String): String {
        val m = normalMac(mac).lowercase()
        require(isMac(m))
        return "for a in \$( { ip neigh show 2>/dev/null | awk 'tolower(\$5)==\"$m\" {print \$1}'; " +
            "awk 'tolower(\$2)==\"$m\" {print \$3}' /tmp/dhcp.leases 2>/dev/null; } | sort -u ); do " +
            "case \"\$a\" in *[.:]*) echo \"\$a\" > /proc/net/nf_conntrack 2>/dev/null || : ;; esac; done; true"
    }
}
