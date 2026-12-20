package dev.openwrtmanager.app.demo

import dev.openwrtmanager.app.connection.SshExecutorFactory

/** The demo device: a saved profile whose connection is answered by [DemoSshExecutor]. */
object Demo {
    /** A reserved name that can never reach a real machine. */
    const val HOST = "demo.invalid"
    const val NAME = "Demo router"
    const val SECRET = "demo"
    const val FINGERPRINT = "SHA256:demo"
    const val REFUSED = "Demo mode can't change anything."
    const val UNKNOWN = "not available in demo mode"
    const val NO_TERMINAL = "The terminal isn't available in demo mode."

    fun isDemo(host: String): Boolean = host.trim().trimEnd('.').equals(HOST, ignoreCase = true)
}

/** Returns the pretend router for the demo host and [real]'s executor for everything else. */
fun demoAwareFactory(real: SshExecutorFactory): SshExecutorFactory =
    SshExecutorFactory { target -> if (Demo.isDemo(target.host)) DemoSshExecutor() else real.create(target) }
