package dev.openwrtmanager.app.ui.clients

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import dev.openwrtmanager.app.clients.WakeTarget
import dev.openwrtmanager.app.ui.kit.BannerCard
import dev.openwrtmanager.app.ui.kit.BannerTone
import dev.openwrtmanager.app.ui.kit.ListCard
import dev.openwrtmanager.app.ui.kit.RowDivider

/** Wake-on-LAN: known devices to wake, a field for any MAC, and the offer to install etherwake. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WakeSheet(state: ClientsUi.Ready, viewModel: ClientsViewModel, onDismiss: () -> Unit) {
    var mac by remember { mutableStateOf("") }
    var badMac by remember { mutableStateOf(false) }
    var confirmInstall by remember { mutableStateOf(false) }
    val busy = state.wake.busy
    val wakeTyped = { badMac = !viewModel.wakeMac(mac) }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Wake a device", style = MaterialTheme.typography.titleLarge)
            Text(
                "Sends a Wake-on-LAN packet from the router. The device must have Wake-on-LAN turned on and be connected by cable.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state.wake.needsTool) {
                BannerCard(
                    title = "etherwake is needed",
                    text = "This router has no tool to send the wake-up. The small etherwake package (about 10 KB) adds it.",
                    tone = BannerTone.WARNING,
                )
                FilledTonalButton(onClick = { confirmInstall = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text("Install etherwake")
                }
            }
            OutlinedTextField(
                value = mac,
                onValueChange = { mac = it; badMac = false },
                label = { Text("MAC address") },
                placeholder = { Text("AA:BB:CC:DD:EE:FF") },
                singleLine = true,
                isError = badMac,
                supportingText = if (badMac) {
                    { Text("Enter 12 hex digits, with or without colons.") }
                } else {
                    null
                },
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { wakeTyped() }),
                trailingIcon = { TextButton(onClick = wakeTyped, enabled = !busy && mac.isNotBlank()) { Text("Wake") } },
                modifier = Modifier.fillMaxWidth(),
            )
            if (state.wakeTargets.isEmpty()) {
                Text(
                    "No known devices yet. Devices with a reserved address or a recent lease show up here.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                ListCard(label = "Known devices") {
                    state.wakeTargets.forEachIndexed { index, target ->
                        if (index > 0) RowDivider()
                        TargetRow(target, enabled = !busy) { viewModel.wake(target) }
                    }
                }
            }
        }
    }

    if (confirmInstall) {
        AlertDialog(
            onDismissRequest = { confirmInstall = false },
            title = { Text("Install etherwake?") },
            text = { Text("The router downloads its package lists and the etherwake package from OpenWrt. It needs an internet connection. Remove it any time under More, Packages.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmInstall = false
                    viewModel.installWakeTool()
                }) { Text("Install") }
            },
            dismissButton = { TextButton(onClick = { confirmInstall = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun TargetRow(target: WakeTarget, enabled: Boolean, onWake: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(target.name ?: target.mac, style = MaterialTheme.typography.bodyLarge)
            Text(
                listOfNotNull(target.ip, target.mac.takeIf { target.name != null }).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = onWake, enabled = enabled) { Text("Wake") }
    }
}
