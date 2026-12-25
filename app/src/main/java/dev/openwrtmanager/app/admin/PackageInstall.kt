package dev.openwrtmanager.app.admin

import dev.openwrtmanager.app.ssh.SshExecutor

/**
 * Installs [name] and reports whether [check] then passes. Only ever on the person's request.
 * The package lists may be missing after a reboot, so they are fetched first.
 */
suspend fun installRouterPackage(ssh: SshExecutor, name: String, check: String): Boolean {
    val tool = parseTool(ssh.exec(DETECT_TOOL_COMMAND).stdout) ?: return false
    val update = packageCommand(tool, PackageAction.UPDATE, null) ?: return false
    val install = packageCommand(tool, PackageAction.INSTALL, name) ?: return false
    ssh.exec("$update >/dev/null 2>&1", timeoutMs = 180_000)
    ssh.exec("$install >/dev/null 2>&1", timeoutMs = 180_000)
    return ssh.exec(check).exitCode == 0
}
