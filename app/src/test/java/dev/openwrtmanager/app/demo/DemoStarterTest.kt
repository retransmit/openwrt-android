package dev.openwrtmanager.app.demo

import dev.openwrtmanager.app.data.AuthType
import dev.openwrtmanager.app.data.Profile
import dev.openwrtmanager.app.testing.FakeProfileRepository
import dev.openwrtmanager.app.testing.InMemorySecretStore
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class DemoStarterTest {
    private val secrets = InMemorySecretStore()
    private val repo = FakeProfileRepository(secrets)
    private val starter = DemoStarter(repo, secrets)

    @Test fun start_adds_and_activates_demo() = runTest {
        repo.save(Profile(name = "Home", host = "192.168.1.1", authType = AuthType.PASSWORD))
        val id = starter.start()
        val demo = repo.get(id)!!
        assertEquals(Demo.HOST, demo.host)
        assertEquals(Demo.NAME, demo.name)
        assertEquals(AuthType.KEY, demo.authType)
        assertEquals(Demo.FINGERPRINT, demo.hostKeyFingerprint)
        assertEquals(id, repo.observeActiveId().first())
        assertEquals(Demo.SECRET, secrets.get(id))
    }

    @Test fun start_twice_reuses_one_profile() = runTest {
        val first = starter.start()
        repo.setActive(null)
        val second = starter.start()
        assertEquals(first, second)
        assertEquals(1, repo.observeAll().first().count { Demo.isDemo(it.host) })
        assertEquals(second, repo.observeActiveId().first())
    }

    @Test fun two_quick_taps_add_one_profile() = runTest {
        // Saving takes a moment, as it does on the real database.
        val slow = object : dev.openwrtmanager.app.data.ProfileRepository by repo {
            override suspend fun save(profile: Profile): Long {
                delay(50)
                return repo.save(profile)
            }
        }
        val starter = DemoStarter(slow, secrets)
        val ids = listOf(async { starter.start() }, async { starter.start() }).awaitAll()
        assertEquals(ids[0], ids[1])
        assertEquals(1, repo.observeAll().first().count { Demo.isDemo(it.host) })
    }
}
