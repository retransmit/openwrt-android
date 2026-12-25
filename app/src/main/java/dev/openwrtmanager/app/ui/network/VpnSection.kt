package dev.openwrtmanager.app.ui.network

import android.content.ClipData
import android.content.ClipDescription
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.openwrtmanager.app.ui.common.formatBytes
import dev.openwrtmanager.app.ui.common.formatUptime
import dev.openwrtmanager.app.ui.kit.BannerCard
import dev.openwrtmanager.app.ui.kit.BannerTone
import dev.openwrtmanager.app.ui.kit.ListCard
import dev.openwrtmanager.app.ui.kit.ListRow
import dev.openwrtmanager.app.ui.kit.RowDivider
import dev.openwrtmanager.app.ui.kit.SectionCard
import dev.openwrtmanager.app.ui.wifi.FullBrightness
import dev.openwrtmanager.app.ui.wifi.QrImage
import dev.openwrtmanager.app.vpn.TunnelMode
import dev.openwrtmanager.app.vpn.VpnPeer
import dev.openwrtmanager.app.vpn.WireGuard
import dev.openwrtmanager.app.wifi.qrMatrix
import kotlinx.coroutines.launch

/** How long ago a device last spoke to the router, from the router's own clock. */
internal fun handshakeText(lastHandshake: Long?, now: Long?): String {
    if (lastHandshake == null) return "Never connected"
    if (now == null) return "Has connected"
    val ago = (now - lastHandshake).coerceAtLeast(0)
    // WireGuard renews its handshake every two minutes while a device is in use.
    return if (ago < 180) "Connected" else "Last seen ${formatUptime(ago)} ago"
}

@Composable
internal fun VpnSection(
    state: VpnUi.Ready,
    onInstall: () -> Unit,
    onRestartNetwork: () -> Unit,
    onSetUp: () -> Unit,
    onEditEndpoint: () -> Unit,
    onRemoveDevice: (VpnPeer) -> Unit,
    onRemoveServer: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        val server = state.server
        when {
            !state.toolInstalled -> SectionCard(label = "WireGuard VPN") {
                Text(
                    "Reach your home network from anywhere with the WireGuard app. The router needs the wireguard-tools package first.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Button(onClick = onInstall, enabled = !state.installing) {
                    if (state.installing) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("Installing")
                    } else {
                        Text("Install WireGuard")
                    }
                }
            }

            !state.handlerLoaded -> SectionCard(label = "WireGuard VPN") {
                Text(
                    "WireGuard is installed, but the router only loads it when its networking starts. " +
                        "Restart the networking to finish: Wi-Fi and wired devices drop for a few seconds, and this app reconnects." +
                        if (server != null) " Until then the VPN on ${server.iface} cannot run." else "",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Button(onClick = onRestartNetwork, enabled = !state.restarting) {
                    if (state.restarting) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("Restarting")
                    } else {
                        Text("Restart networking")
                    }
                }
            }

            server == null -> SectionCard(label = "WireGuard VPN") {
                Text(
                    "Set up a VPN server on this router. Each device you add gets a QR code to scan with the WireGuard app.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Button(onClick = onSetUp, enabled = !state.working) { Text("Set up VPN") }
            }

            else -> {
                ListCard(label = "Server") {
                    ListRow(
                        title = "Devices connect to",
                        detail = server.endpoint?.let { "$it, UDP port ${server.port ?: WireGuard.DEFAULT_PORT}" } ?: "Not set",
                        monoDetail = true,
                        onClick = onEditEndpoint,
                        trailing = { Icon(Icons.Default.Edit, contentDescription = "Change address", tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                    )
                    RowDivider()
                    ListRow(title = "Address range", detail = server.address?.let(WireGuard::rangeOf) ?: "Unknown", monoDetail = true)
                    RowDivider()
                    ListRow(title = "Interface", detail = server.iface + (server.zone?.let { ", firewall zone $it" } ?: ""), monoDetail = true)
                }
                if (state.serverUp == false) {
                    BannerCard(
                        "The router has the VPN settings, but ${server.iface} did not start, so devices cannot connect. Pull down to check again; if it stays down, look in More, then Logs.",
                        title = "VPN is not running",
                        icon = Icons.Default.Warning,
                        tone = BannerTone.ERROR,
                    )
                }
                server.endpoint?.let(VpnViewModel::endpointNote)?.let { note ->
                    BannerCard(note, title = "May not be reachable from outside", icon = Icons.Default.Warning, tone = BannerTone.WARNING)
                }
                ListCard(label = "Devices (${state.devices.size})") {
                    if (state.devices.isEmpty()) {
                        ListRow(title = "No devices yet", detail = "Tap Add device to let a phone or laptop in.")
                    }
                    state.devices.forEachIndexed { i, device ->
                        if (i > 0) RowDivider()
                        val status = device.status
                        val parts = listOfNotNull(
                            device.peer.address,
                            handshakeText(status?.lastHandshake, state.routerNow),
                            // The router sends what the device downloads.
                            status?.takeIf { it.received + it.sent > 0 }?.let { "${formatBytes(it.sent)} down, ${formatBytes(it.received)} up" },
                        )
                        ListRow(
                            title = device.peer.name ?: "Unnamed device",
                            icon = Icons.Default.Devices,
                            detail = parts.joinToString(" · "),
                            trailing = {
                                IconButton(onClick = { onRemoveDevice(device.peer) }) {
                                    Icon(Icons.Default.Delete, contentDescription = "Remove ${device.peer.name ?: "device"}")
                                }
                            },
                        )
                    }
                }
                OutlinedButton(onClick = onRemoveServer) { Text("Remove VPN", color = MaterialTheme.colorScheme.error) }
                Spacer(Modifier.height(76.dp))
            }
        }
    }
}

@Composable
internal fun VpnSetupDialog(suggested: String, onDismiss: () -> Unit, onConfirm: (port: String, endpoint: String) -> Unit) {
    var port by rememberSaveable { mutableStateOf(WireGuard.DEFAULT_PORT.toString()) }
    var endpoint by rememberSaveable { mutableStateOf(suggested) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Set up VPN") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = endpoint,
                    onValueChange = { endpoint = it.trim() },
                    label = { Text("Address devices connect to") },
                    supportingText = { Text("This router's internet address, or a dynamic DNS name.") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = port,
                    onValueChange = { port = it.filter(Char::isDigit).take(5) },
                    label = { Text("UDP port") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                VpnViewModel.endpointNote(endpoint)?.let { BannerCard(it, icon = Icons.Default.Warning, tone = BannerTone.WARNING) }
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(port, endpoint) }, enabled = endpoint.isNotBlank() && port.isNotBlank()) { Text("Review") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun VpnEndpointDialog(current: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var endpoint by rememberSaveable { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Address devices connect to") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Used for devices you add from now on. Devices already added keep the address in their config.", style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = endpoint,
                    onValueChange = { endpoint = it.trim() },
                    label = { Text("Address or name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                VpnViewModel.endpointNote(endpoint)?.let { BannerCard(it, icon = Icons.Default.Warning, tone = BannerTone.WARNING) }
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(endpoint) }, enabled = endpoint.isNotBlank()) { Text("Review") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun VpnAddDeviceDialog(onDismiss: () -> Unit, onConfirm: (name: String, mode: TunnelMode) -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    var mode by rememberSaveable { mutableStateOf(TunnelMode.ALL_TRAFFIC) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add device") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(32) },
                    label = { Text("Name") },
                    placeholder = { Text("My phone") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                listOf(
                    TunnelMode.ALL_TRAFFIC to ("All traffic" to "Everything goes through home, as if the device were on your Wi-Fi."),
                    TunnelMode.HOME_ONLY to ("Home network only" to "Only traffic to your home devices goes through the VPN."),
                ).forEach { (value, text) ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .selectable(selected = mode == value, onClick = { mode = value }, role = Role.RadioButton),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = mode == value, onClick = null)
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(text.first, style = MaterialTheme.typography.bodyLarge)
                            Text(text.second, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(name, mode) }, enabled = name.isNotBlank()) { Text("Review") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** The new device's config as a QR code, with a copy button. Shown once: the private key is not kept. */
@Composable
internal fun VpnNewDeviceDialog(device: NewVpnDevice, onDismiss: () -> Unit) {
    val matrix = remember(device.config) { qrMatrix(device.config) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    FullBrightness()
    AlertDialog(
        onDismissRequest = {},
        icon = { Icon(Icons.Default.VpnKey, contentDescription = null) },
        title = { Text("Add ${device.name}") },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                QrImage(matrix, "WireGuard config for ${device.name}")
                Text(
                    "In the WireGuard app, add a tunnel and scan this code. It holds the device's private key and is shown only now: the app does not keep it.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { Button(onClick = onDismiss) { Text("Done") } },
        dismissButton = {
            FilledTonalButton(onClick = {
                scope.launch {
                    val clip = ClipData.newPlainText("WireGuard config", device.config)
                    // Keeps the key out of the keyboard's clipboard preview.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
                    }
                    clipboard.setClipEntry(ClipEntry(clip))
                    copied = true
                }
            }) {
                Icon(Icons.Default.ContentCopy, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text(if (copied) "Copied" else "Copy config")
            }
        },
    )
}

/** Which VPN dialog is open on the Network screen. */
internal sealed interface VpnDialog {
    data object SetUp : VpnDialog
    data object Endpoint : VpnDialog
    data object AddDevice : VpnDialog
    data object RemoveServer : VpnDialog
    data object RestartNetwork : VpnDialog
    data class RemoveDevice(val peer: VpnPeer) : VpnDialog
}

@Composable
internal fun VpnDialogsHost(
    state: VpnUi.Ready,
    dialog: VpnDialog?,
    onClose: () -> Unit,
    vpn: VpnViewModel,
    review: (dev.openwrtmanager.app.apply.ChangeSet?) -> Unit,
) {
    when (dialog) {
        VpnDialog.SetUp -> VpnSetupDialog(state.suggestedEndpoint, onDismiss = onClose) { port, endpoint ->
            onClose()
            vpn.setUp(port, endpoint)
        }
        VpnDialog.Endpoint -> VpnEndpointDialog(state.server?.endpoint ?: state.suggestedEndpoint, onDismiss = onClose) { host ->
            onClose()
            review(vpn.setEndpoint(host))
        }
        VpnDialog.AddDevice -> VpnAddDeviceDialog(onDismiss = onClose) { name, mode ->
            onClose()
            vpn.addDevice(name, mode)
        }
        VpnDialog.RestartNetwork -> AlertDialog(
            onDismissRequest = onClose,
            title = { Text("Restart networking?") },
            text = { Text("Every network on the router goes down and comes back. Wi-Fi and wired devices drop for a few seconds, and this app reconnects. No settings change.") },
            confirmButton = {
                TextButton(onClick = {
                    onClose()
                    vpn.restartNetwork()
                }) { Text("Restart") }
            },
            dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } },
        )
        VpnDialog.RemoveServer -> AlertDialog(
            onDismissRequest = onClose,
            title = { Text("Remove the VPN?") },
            text = { Text("Every device loses access, the port is closed, and the VPN's firewall zone is removed. WireGuard stays installed.") },
            confirmButton = {
                TextButton(onClick = {
                    onClose()
                    review(vpn.removeServer())
                }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } },
        )
        is VpnDialog.RemoveDevice -> AlertDialog(
            onDismissRequest = onClose,
            title = { Text("Remove ${dialog.peer.name ?: "this device"}?") },
            text = { Text("It can no longer connect. To let it back in, add it again and scan a new code.") },
            confirmButton = {
                TextButton(onClick = {
                    onClose()
                    review(vpn.removeDevice(dialog.peer))
                }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } },
        )
        null -> Unit
    }
    state.newDevice?.let { VpnNewDeviceDialog(it, onDismiss = vpn::dismissNewDevice) }
    state.message?.let { message ->
        AlertDialog(
            onDismissRequest = vpn::clearMessage,
            confirmButton = { TextButton(onClick = vpn::clearMessage) { Text("OK") } },
            title = { Text("VPN") },
            text = { Text(message) },
        )
    }
}
