package dev.openwrtmanager.app.demo

import dev.openwrtmanager.app.data.AuthType
import dev.openwrtmanager.app.data.Profile
import dev.openwrtmanager.app.data.ProfileRepository
import dev.openwrtmanager.app.data.SecretStore
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/** Adds the demo device, or finds the one already saved, and makes it the current device. */
class DemoStarter @Inject constructor(
    private val profiles: ProfileRepository,
    private val secrets: SecretStore,
) {
    /** Returns the demo device's id. */
    suspend fun start(): Long {
        val existing = profiles.observeAll().first().firstOrNull { Demo.isDemo(it.host) }
        val id = existing?.id ?: profiles.save(
            Profile(
                name = Demo.NAME,
                host = Demo.HOST,
                port = 22,
                username = "root",
                authType = AuthType.KEY,
                hostKeyFingerprint = Demo.FINGERPRINT,
            ),
        )
        // Put back a lost secret too, or the demo device could never connect again.
        if (secrets.get(id) == null) secrets.put(id, Demo.SECRET)
        profiles.setActive(id)
        return id
    }
}
