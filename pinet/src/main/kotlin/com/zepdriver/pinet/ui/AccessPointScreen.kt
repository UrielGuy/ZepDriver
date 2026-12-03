package com.zepdriver.pinet.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.Button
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.zepdriver.pinet.R
import com.zepdriver.pinet.core.Device
import com.zepdriver.pinet.core.DhcpLease
import com.zepdriver.pinet.vm.PiData
import com.zepdriver.pinet.vm.PiNetViewModel
import com.zepdriver.pinet.vm.SessionUi
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AccessPointScreen(ui: SessionUi, data: PiData, vm: PiNetViewModel) {
    val wifi = data.wifiDevices
    if (wifi.isEmpty()) {
        ScreenColumn { Hint(stringResource(R.string.wifi_no_devices)) }
        return
    }
    var chosen by rememberSaveable { mutableStateOf(wifi.first().name) }
    val device = data.device(chosen) ?: wifi.first()
    val existing = data.accessPoints[device.name]
    val profile = data.profileOf(device)
    val running = profile?.isAccessPoint == true
    val form = rememberApForm(device.name to existing, existing, "${data.info.hostname.ifBlank { "pi" }}-ap".take(32))
    val guard = remember { Guard() }
    var confirmForget by rememberSaveable { mutableStateOf(false) }
    val idle = ui.busy == null

    val startLabel = stringResource(R.string.action_ap_start, form.ssid.value, device.name)
    val stopLabel = stringResource(R.string.action_ap_stop, device.name)
    val forgetLabel = stringResource(R.string.action_ap_forget, device.name)

    ScreenColumn {
        SectionCard(stringResource(R.string.ap_device)) {
            ChoiceChips(wifi.map { it.name to it.name }, device.name, { chosen = it })
            Text(
                when {
                    running -> stringResource(R.string.ap_running, profile?.ssid ?: existing?.ssid.orEmpty())
                    existing != null -> stringResource(R.string.ap_stopped, existing.ssid)
                    else -> stringResource(R.string.ap_none)
                },
                style = MaterialTheme.typography.bodyLarge,
            )
            if (running && device.ipv4.isNotEmpty()) Hint(stringResource(R.string.ap_pi_address, device.ipv4.joinToString()))
        }

        ApDeviceWarnings(device, data)

        SectionCard(stringResource(R.string.ap_settings)) {
            ApFields(form)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = idle && form.valid,
                    onClick = {
                        val config = form.toConfig(device.name)
                        guard.run(device.isManagementLink) { vm.act(startLabel) { it.startAccessPoint(config) } }
                    },
                ) { Text(stringResource(if (running) R.string.ap_update else R.string.ap_start)) }
                if (running) {
                    OutlinedButton(
                        enabled = idle,
                        onClick = { guard.run(device.isManagementLink) { vm.act(stopLabel) { it.stopAccessPoint(device.name) } } },
                    ) { Text(stringResource(R.string.ap_stop)) }
                }
                if (existing != null) {
                    TextButton(enabled = idle, onClick = { confirmForget = true }) { Text(stringResource(R.string.forget)) }
                }
            }
        }

        if (running) {
            SectionCard(stringResource(R.string.ap_clients)) {
                LeaseList(data.leases.filter { it.device == device.name })
            }
        }
    }

    if (confirmForget) {
        ConfirmDialog(
            title = stringResource(R.string.ap_forget_title),
            text = stringResource(R.string.ap_forget_text, device.name),
            confirmLabel = stringResource(R.string.forget),
            onConfirm = {
                confirmForget = false
                guard.run(running && device.isManagementLink) {
                    vm.act(forgetLabel) { it.stopAccessPoint(device.name, forget = true) }
                }
            },
            onDismiss = { confirmForget = false },
        )
    }
    GuardDialog(guard)
}

/** What starting an access point on [device] would take away. */
@Composable
fun ApDeviceWarnings(device: Device, data: PiData) {
    val profile = data.profileOf(device)
    if (device.isManagementLink) {
        WarningCard(stringResource(R.string.ap_mgmt_warning, device.name), strong = true)
    } else if (profile != null && !profile.isAccessPoint) {
        WarningCard(stringResource(R.string.ap_client_warning, device.name, profile.ssid ?: profile.name))
    }
}

@Composable
fun LeaseList(leases: List<DhcpLease>, showDevice: Boolean = false) {
    if (leases.isEmpty()) {
        Hint(stringResource(R.string.leases_none))
        return
    }
    val never = stringResource(R.string.lease_never)
    val format = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    for (lease in leases) {
        val expires = if (lease.expiresAtEpochSec == 0L) never else format.format(Date(lease.expiresAtEpochSec * 1000))
        Text(
            listOfNotNull(lease.ip, lease.hostname).joinToString("  "),
            style = MaterialTheme.typography.bodyLarge,
        )
        Hint(
            listOfNotNull(
                lease.device.takeIf { showDevice },
                lease.mac,
                stringResource(R.string.lease_expires, expires),
            ).joinToString(" · "),
        )
    }
}
