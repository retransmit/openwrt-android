package dev.openwrtmanager.app.demo

import dev.openwrtmanager.app.data.AuthType
import dev.openwrtmanager.app.data.Profile
import dev.openwrtmanager.app.testing.FakeProfileRepository
import dev.openwrtmanager.app.testing.InMemorySecretStore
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
}
