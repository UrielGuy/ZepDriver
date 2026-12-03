package com.zepdriver.pinet.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.zepdriver.pinet.R
import com.zepdriver.pinet.core.ConnectionProfile
import com.zepdriver.pinet.core.Device
import com.zepdriver.pinet.core.WifiNetwork
import com.zepdriver.pinet.util.isSsid
import com.zepdriver.pinet.util.isWifiPassword
import com.zepdriver.pinet.vm.PiData
import com.zepdriver.pinet.vm.PiNetViewModel
import com.zepdriver.pinet.vm.SessionUi

@Composable
fun WifiScreen(ui: SessionUi, data: PiData, vm: PiNetViewModel) {
    // "device|ssid" of the network being joined; "device|" for a hidden network.
    var joining by rememberSaveable { mutableStateOf<String?>(null) }
    var forgetting by rememberSaveable { mutableStateOf<String?>(null) }
    val idle = ui.busy == null
    val saved = data.connections.filter { it.type == "802-11-wireless" && !it.isAccessPoint }

    ScreenColumn {
        if (data.wifiDevices.isEmpty()) Hint(stringResource(R.string.wifi_no_devices))
        for (device in data.wifiDevices) {
            val profile = data.profileOf(device)
            val servesAp = profile?.isAccessPoint == true
            SectionCard(device.name) {
                if (device.isManagementLink) Badge(stringResource(R.string.mgmt_badge))
                Text(
                    when {
                        servesAp -> stringResource(R.string.wifi_is_ap, profile?.ssid ?: profile?.name.orEmpty())
                        device.connection != null -> stringResource(R.string.wifi_connected_to, device.connection.orEmpty())
                        else -> stringResource(R.string.wifi_not_connected, device.state)
                    },
                    style = MaterialTheme.typography.bodyLarge,
                )
                if (device.ipv4.isNotEmpty()) Hint(device.ipv4.joinToString())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (device.connection != null && !servesAp) {
                        val label = stringResource(R.string.action_disconnect_device, device.name)
                        OutlinedButton(enabled = idle, onClick = { vm.act(label) { it.disconnect(device.name) } }) {
                            Text(stringResource(R.string.disconnect))
                        }
                    }
                    OutlinedButton(enabled = !ui.wifiScanning, onClick = vm::scanWifi) {
                        Text(stringResource(R.string.wifi_scan))
                    }
                    if (ui.wifiScanning) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                }
                if (servesAp) Hint(stringResource(R.string.wifi_ap_scan_hint))

                val networks = ui.wifi[device.name].orEmpty().filter { it.ssid.isNotEmpty() }.strongestPerSsid()
                if (networks.isEmpty()) Hint(stringResource(R.string.wifi_none_seen))
                for (network in networks) {
                    HorizontalDivider()
                    NetworkRow(network, enabled = idle) { joining = "${device.name}|${network.ssid}" }
                }
                TextButton(enabled = idle, onClick = { joining = "${device.name}|" }) {
                    Text(stringResource(R.string.wifi_hidden))
                }
            }
        }

        if (saved.isNotEmpty()) {
            SectionCard(stringResource(R.string.wifi_saved)) {
                for (profile in saved) {
                    SavedRow(profile, idle, vm) { forgetting = profile.uuid }
                }
            }
        }
    }

    joining?.let { key ->
        val deviceName = key.substringBefore('|')
        val ssid = key.substringAfter('|')
        val device = data.device(deviceName)
        val network = ui.wifi[deviceName].orEmpty().firstOrNull { it.ssid == ssid }
        if (device != null) {
            JoinDialog(
                device = device,
                ssid = ssid,
                open = network?.isOpen == true,
                known = saved.any { it.ssid == ssid },
                replacesAp = data.profileOf(device)?.isAccessPoint == true,
                vm = vm,
                onDismiss = { joining = null },
            )
        }
    }

    saved.firstOrNull { it.uuid == forgetting }?.let { profile ->
        val label = stringResource(R.string.action_forget, profile.name)
        ConfirmDialog(
            title = stringResource(R.string.forget_title, profile.name),
            text = stringResource(R.string.forget_text),
            confirmLabel = stringResource(R.string.forget),
            onConfirm = {
                forgetting = null
                vm.act(label) { it.deleteConnection(profile.uuid) }
            },
            onDismiss = { forgetting = null },
        )
    }
}

/** A network with several access points shows once, at its best signal (or the one in use). */
private fun List<WifiNetwork>.strongestPerSsid(): List<WifiNetwork> =
    groupBy { it.ssid }
        .map { (_, group) -> group.firstOrNull { it.inUse } ?: group.maxBy { it.signal } }
        .sortedWith(compareByDescending<WifiNetwork> { it.inUse }.thenByDescending { it.signal })

@Composable
private fun NetworkRow(network: WifiNetwork, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(network.ssid, style = MaterialTheme.typography.bodyLarge)
            val band = stringResource(if (network.frequencyMhz >= 4900) R.string.band_5 else R.string.band_24)
            val security = if (network.isOpen) stringResource(R.string.wifi_open) else network.security
            Hint(stringResource(R.string.wifi_row_detail, network.signal, band, network.channel, security))
        }
        if (network.inUse) Icon(Icons.Default.Check, stringResource(R.string.wifi_in_use), tint = MaterialTheme.colorScheme.secondary)
        if (!network.isOpen) Icon(Icons.Default.Lock, stringResource(R.string.wifi_secured))
    }
}

@Composable
private fun SavedRow(profile: ConnectionProfile, enabled: Boolean, vm: PiNetViewModel, onForget: () -> Unit) {
    val activate = stringResource(R.string.action_activate, profile.name)
    val deactivate = stringResource(R.string.action_deactivate, profile.name)
    Column(Modifier.fillMaxWidth()) {
        Text(profile.name, style = MaterialTheme.typography.bodyLarge)
        Hint(
            listOfNotNull(
                profile.ssid?.takeIf { it != profile.name },
                profile.device,
                stringResource(if (profile.active) R.string.active else R.string.inactive),
            ).joinToString(" · "),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (profile.active) {
                TextButton(enabled = enabled, onClick = { vm.act(deactivate) { it.setConnectionActive(profile.uuid, false) } }) {
                    Text(stringResource(R.string.deactivate))
                }
            } else {
                TextButton(enabled = enabled, onClick = { vm.act(activate) { it.setConnectionActive(profile.uuid, true) } }) {
                    Text(stringResource(R.string.activate))
                }
            }
            TextButton(enabled = enabled, onClick = onForget) { Text(stringResource(R.string.forget)) }
        }
    }
}

/** Joins [ssid] on [device]; an empty [ssid] asks for the name of a hidden network. */
@Composable
private fun JoinDialog(
    device: Device,
    ssid: String,
    open: Boolean,
    known: Boolean,
    replacesAp: Boolean,
    vm: PiNetViewModel,
    onDismiss: () -> Unit,
) {
    val hidden = ssid.isEmpty()
    var name by rememberSaveable { mutableStateOf(ssid) }
    var password by rememberSaveable { mutableStateOf("") }
    val target = name.trim()
    // A saved network may be joined with no password; a new secured one needs it.
    val passwordOptional = open || known || hidden
    val valid = isSsid(target) && isWifiPassword(password, allowOpen = passwordOptional)
    val label = stringResource(R.string.action_join, target, device.name)

    FormDialog(
        title = if (hidden) stringResource(R.string.wifi_hidden) else stringResource(R.string.wifi_join_title, ssid),
        confirmLabel = stringResource(R.string.connect),
        confirmEnabled = valid,
        onConfirm = {
            onDismiss()
            vm.act(label) { it.wifiConnect(device.name, target, password.ifEmpty { null }, hidden) }
        },
        onDismiss = onDismiss,
    ) {
        if (device.isManagementLink) WarningCard(stringResource(R.string.wifi_mgmt_warning), strong = true)
        if (replacesAp) WarningCard(stringResource(R.string.wifi_replaces_ap, device.name))
        if (hidden) TextInput(name, { name = it }, stringResource(R.string.field_ssid), keyboard = KeyboardType.Text)
        if (!open) {
            PasswordInput(
                value = password,
                onValueChange = { password = it },
                label = stringResource(R.string.field_wifi_password),
                error = if (password.isNotEmpty() && password.length !in 8..63) stringResource(R.string.error_wifi_password) else null,
                hint = when {
                    known -> stringResource(R.string.wifi_saved_password_hint)
                    hidden -> stringResource(R.string.wifi_hidden_password_hint)
                    else -> null
                },
            )
        }
    }
}
