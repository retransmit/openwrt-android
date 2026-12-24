package dev.openwrtmanager.app.firmware

import dev.openwrtmanager.app.domain.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import kotlin.coroutines.CoroutineContext
import javax.inject.Singleton

/** Pages under https://downloads.openwrt.org/: null for a missing page, IOException when unreachable. */
fun interface FirmwareSite {
    suspend fun get(path: String): String?
}

/** Fetches from OpenWrt's download site. Sends nothing about the router: only public paths. */
class HttpFirmwareSite : FirmwareSite {
    override suspend fun get(path: String): String? = withContext(Dispatchers.IO) {
        val connection = URL("https://downloads.openwrt.org/$path").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.setRequestProperty("User-Agent", "OpenWrt-Manager")
            when (connection.responseCode) {
                HttpURLConnection.HTTP_OK -> connection.inputStream.use { stream ->
                    val bytes = stream.readNBytesCompat(MAX_BYTES + 1)
                    if (bytes.size > MAX_BYTES) throw IOException("$path is too large")
                    String(bytes, Charsets.UTF_8)
                }
                HttpURLConnection.HTTP_NOT_FOUND -> null
                else -> throw IOException("downloads.openwrt.org answered ${connection.responseCode}")
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (out.size() < limit) {
            val n = read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private companion object {
        const val TIMEOUT_MS = 10_000
        const val MAX_BYTES = 8 * 1024 * 1024
    }
}

/** Checks each installed build at most once every [FRESH_MS]; a failed check is tried again next time. */
@Singleton
class FirmwareChecker(
    private val site: FirmwareSite,
    private val time: TimeSource,
    private val limitMs: Long,
    fetchContext: CoroutineContext,
) {
    @Inject constructor(site: FirmwareSite, time: TimeSource) : this(site, time, CHECK_LIMIT_MS, Dispatchers.IO)

    // Fetches run here, apart from the caller, so a lookup stuck in blocking I/O cannot hold the caller past the limit.
    private val fetches = CoroutineScope(SupervisorJob() + fetchContext)
    private val mutex = Mutex()
    private val cache = mutableMapOf<InstalledFirmware, Pair<FirmwareStatus, Long>>()

    suspend fun check(installed: InstalledFirmware): FirmwareStatus? = mutex.withLock {
        val now = time.nowMillis()
        cache[installed]?.takeIf { now - it.second < FRESH_MS }?.let { return@withLock it.first }
        // DNS lookups ignore the socket timeouts, so the whole check gets a limit of its own.
        val fetch = fetches.async { checkFirmware(installed, site::get) }
        val status = withTimeoutOrNull(limitMs) { fetch.await() } ?: run { fetch.cancel(); null }
        status?.also { cache[installed] = it to now }
    }

    companion object {
        const val FRESH_MS = 6 * 60 * 60 * 1000L
        const val CHECK_LIMIT_MS = 20_000L
    }
}
