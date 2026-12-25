package dev.openwrtmanager.app.ui.network

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import dev.openwrtmanager.app.router.WanInput
import dev.openwrtmanager.app.router.WanProto
import dev.openwrtmanager.app.router.WanSettings

/** Changes how the router reaches the internet. The password field starts empty: blank keeps the stored one. */
@Composable
internal fun InternetEditDialog(current: WanSettings, onDismiss: () -> Unit, onReview: (WanInput) -> Unit) {
    var proto by rememberSaveable { mutableStateOf(current.proto) }
    var address by rememberSaveable { mutableStateOf(current.address.orEmpty()) }
    var gateway by rememberSaveable { mutableStateOf(current.gateway.orEmpty()) }
    var username by rememberSaveable { mutableStateOf(current.username.orEmpty()) }
    // In memory only: saved screen state can be written to disk, and this is a password.
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var vlan by rememberSaveable { mutableStateOf(current.vlan?.toString().orEmpty()) }
    var ownDns by rememberSaveable { mutableStateOf(current.dns.isNotEmpty()) }
    var dns by rememberSaveable { mutableStateOf(current.dns.joinToString(", ")) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Internet settings") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "If the router cannot reach the internet with the new settings, it goes back to the old ones by itself.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                WanProto.entries.forEach { option ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .selectable(selected = proto == option, onClick = { proto = option }, role = Role.RadioButton),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = proto == option, onClick = null)
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(option.label, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                when (option) {
                                    WanProto.DHCP -> "The modem or provider hands out the address. Most common."
                                    WanProto.STATIC -> "A fixed address your provider gave you."
                                    WanProto.PPPOE -> "Log in with a username and password, common on fibre and DSL."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                when (proto) {
                    WanProto.STATIC -> {
                        Field(address, { address = it.trim() }, "Address and prefix", "203.0.113.5/24")
                        Field(gateway, { gateway = it.trim() }, "Gateway", "203.0.113.1")
                    }
                    WanProto.PPPOE -> {
                        Field(username, { username = it }, "Username", null)
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            label = { Text("Password") },
                            supportingText = {
                                if (current.proto == WanProto.PPPOE && current.hasPassword) Text("Leave empty to keep the current password.")
                            },
                            singleLine = true,
                            visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                            trailingIcon = {
                                IconButton(onClick = { showPassword = !showPassword }) {
                                    Icon(
                                        if (showPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                        contentDescription = if (showPassword) "Hide password" else "Show password",
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    WanProto.DHCP -> Unit
                }
                OutlinedTextField(
                    value = vlan,
                    onValueChange = { vlan = it.filter(Char::isDigit).take(4) },
                    label = { Text("VLAN ID (optional)") },
                    supportingText = { Text("Only if your provider asks for one. Leave empty for none.") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (proto == WanProto.STATIC) {
                    Field(dns, { dns = it }, "DNS servers", "1.1.1.1, 9.9.9.9")
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Use my own DNS servers", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "Off: use the ones your provider hands out.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = ownDns, onCheckedChange = { ownDns = it })
                    }
                    if (ownDns) Field(dns, { dns = it }, "DNS servers", "1.1.1.1, 9.9.9.9")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onReview(WanInput(proto, address, gateway, username, password, vlan, ownDns || proto == WanProto.STATIC, dns))
            }) { Text("Review") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun Field(value: String, onChange: (String) -> Unit, label: String, placeholder: String?) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        placeholder = placeholder?.let { { Text(it) } },
        singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth(),
    )
}
