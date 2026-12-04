package com.zepdriver.pinet.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.zepdriver.pinet.R
import com.zepdriver.pinet.core.Device
import com.zepdriver.pinet.core.DeviceType
import com.zepdriver.pinet.vm.PiData
import com.zepdriver.pinet.vm.PiNetViewModel
import com.zepdriver.pinet.vm.SessionUi

@Composable
fun OverviewScreen(ui: SessionUi, data: PiData, vm: PiNetViewModel, onQuickSetup: () -> Unit) {
    var openDevice by rememberSaveable { mutableStateOf<String?>(null) }
    var editIpv4 by rememberSaveable { mutableStateOf<String?>(null) }
    val guard = remember { Guard() }
    val info = data.info

    ScreenColumn {
        for (problem in info.problems) WarningCard(problem)
        for (error in data.loadErrors) WarningCard(error)

        SectionCard(info.hostname.ifBlank { stringResource(R.string.overview_system) }) {
            if (info.model.isNotBlank()) KeyValue(stringResource(R.string.overview_model), info.model)
            KeyValue(stringResource(R.string.overview_os), info.os)
            KeyValue(
                stringResource(R.string.overview_nm),
                info.networkManagerVersion ?: stringResource(R.string.overview_nm_missing),
            )
            KeyValue(
                stringResource(R.string.overview_sudo),
                stringResource(if (info.sudoWorks) R.string.yes else R.string.no),
            )
            ui.hostKeyFingerprint?.let { KeyValue(stringResource(R.string.overview_host_key), it, mono = true) }
        }

        FilledTonalButton(onClick = onQuickSetup, modifier = Modifier.fillMaxWidth()) {
            Icon(painterResource(R.drawable.ic_quick), null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.quick_open))
        }

        OutlinedButton(
            onClick = vm::runDiagnostics,
            enabled = !ui.diagnosticsRunning,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(if (ui.diagnosticsRunning) R.string.diag_running else R.string.diag_button))
        }

        Text(stringResource(R.string.overview_devices), style = MaterialTheme.typography.titleMedium)
        if (data.devices.isEmpty()) Hint(stringResource(R.string.overview_no_devices))
        for (device in data.devices.filter { it.type != DeviceType.LOOPBACK }) {
            DeviceCard(device) { openDevice = device.name }
        }
    }

    data.device(openDevice)?.let { device ->
        val profile = data.profileOf(device)
        val disconnectLabel = stringResource(R.string.action_disconnect_device, device.name)
        AlertDialog(
            onDismissRequest = { openDevice = null },
            title = { Text(device.name) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (device.isManagementLink) Badge(stringResource(R.string.mgmt_badge), strong = true)
                    KeyValue(stringResource(R.string.device_type), deviceTypeLabel(device.type))
                    KeyValue(stringResource(R.string.device_state), device.state)
                    device.connection?.let { KeyValue(stringResource(R.string.device_connection), it) }
                    profile?.let { KeyValue(stringResource(R.string.ipv4_method), ipv4MethodLabel(it.ipv4.method)) }
                    device.mac?.let { KeyValue(stringResource(R.string.device_mac), it, mono = true) }
                    if (device.ipv4.isNotEmpty()) KeyValue(stringResource(R.string.device_ipv4), device.ipv4.joinToString("\n"))
                    if (device.ipv6.isNotEmpty()) KeyValue(stringResource(R.string.device_ipv6), device.ipv6.joinToString("\n"))
                    device.gateway?.let { KeyValue(stringResource(R.string.field_gateway), it) }
                    if (device.dns.isNotEmpty()) KeyValue(stringResource(R.string.field_dns), device.dns.joinToString("\n"))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (device.connection != null) {
                            OutlinedButton(
                                enabled = ui.busy == null,
                                onClick = {
                                    openDevice = null
                                    guard.run(device.isManagementLink) { vm.act(disconnectLabel) { it.disconnect(device.name) } }
                                },
                            ) { Text(stringResource(R.string.disconnect)) }
                        }
                        if (profile != null) {
                            OutlinedButton(onClick = {
                                openDevice = null
                                editIpv4 = profile.uuid
                            }) { Text(stringResource(R.string.ipv4_settings)) }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { openDevice = null }) { Text(stringResource(R.string.close)) } },
        )
    }

    data.connections.firstOrNull { it.uuid == editIpv4 }?.let { profile ->
        Ipv4Dialog(listOf(profile), data, vm, guard) { editIpv4 = null }
    }
    GuardDialog(guard)
}

@Composable
private fun DeviceCard(device: Device, onClick: () -> Unit) {
    SectionCard(title = null, onClick = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(device.name, style = MaterialTheme.typography.titleMedium)
            Text(deviceTypeLabel(device.type), style = MaterialTheme.typography.labelMedium)
            if (device.isManagementLink) Badge(stringResource(R.string.mgmt_badge))
        }
        Text(
            listOfNotNull(device.state, device.connection).joinToString(" · "),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (device.ipv4.isNotEmpty()) KeyValue(stringResource(R.string.device_ipv4), device.ipv4.joinToString(", "))
        device.gateway?.let { KeyValue(stringResource(R.string.field_gateway), it) }
        if (device.dns.isNotEmpty()) KeyValue(stringResource(R.string.field_dns), device.dns.joinToString(", "))
    }
}

@Composable
fun deviceTypeLabel(type: DeviceType): String = stringResource(
    when (type) {
        DeviceType.WIFI -> R.string.type_wifi
        DeviceType.ETHERNET -> R.string.type_ethernet
        DeviceType.BRIDGE -> R.string.type_bridge
        DeviceType.LOOPBACK -> R.string.type_loopback
        DeviceType.OTHER -> R.string.type_other
    },
)
