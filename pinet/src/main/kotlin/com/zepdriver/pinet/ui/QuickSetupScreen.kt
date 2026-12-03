package com.zepdriver.pinet.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.zepdriver.pinet.R
import com.zepdriver.pinet.core.DeviceType
import com.zepdriver.pinet.core.PiNetwork
import com.zepdriver.pinet.util.parseCidr
import com.zepdriver.pinet.util.portalUrl
import com.zepdriver.pinet.vm.PiData
import com.zepdriver.pinet.vm.PiNetViewModel
import com.zepdriver.pinet.vm.SessionUi

/**
 * Access point, DHCP server settings and captive portal for one device in one
 * go. Each part can be switched off; the parts run in that order and stop at
 * the first failure.
 */
@Composable
fun QuickSetupScreen(ui: SessionUi, data: PiData, vm: PiNetViewModel) {
    var withAp by rememberSaveable { mutableStateOf(true) }
    var withDhcp by rememberSaveable { mutableStateOf(false) }
    var withPortal by rememberSaveable { mutableStateOf(true) }
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val guard = remember { Guard() }

    // An access point needs a Wi-Fi device; DHCP and portal alone work on any served device.
    val candidates = if (withAp) data.wifiDevices else data.devices.filter { it.type == DeviceType.WIFI || it.type == DeviceType.ETHERNET }
    val device = candidates.firstOrNull { it.name == chosen }
        ?: candidates.firstOrNull { !it.isManagementLink }
        ?: candidates.firstOrNull()

    val existingAp = device?.let { data.accessPoints[it.name] }
    val apForm = rememberApForm(device?.name to existingAp, existingAp, "${data.info.hostname.ifBlank { "pi" }}-ap".take(32))
    val existingDhcp = device?.let { data.dhcp[it.name] }
    val dhcpForm = rememberDhcpForm(device?.name to existingDhcp, existingDhcp)
    val existingPortal = data.portals.firstOrNull { it.device == device?.name }
    val portalForm = rememberPortalForm(device?.name to existingPortal, existingPortal)

    // The subnet the range must fit: the address typed for the access point, else the one in use.
    val piAddress = apForm.address.value.trim().takeIf { withAp && it.isNotEmpty() } ?: device?.ipv4?.firstOrNull()
    val subnet = piAddress?.let(::parseCidr)
    val valid = device != null && (withAp || withDhcp || withPortal) &&
        (!withAp || apForm.valid) && (!withDhcp || dhcpForm.valid(subnet)) && (!withPortal || portalForm.valid)

    val apLabel = stringResource(R.string.action_ap_start, apForm.ssid.value, device?.name.orEmpty())
    val dhcpLabel = stringResource(R.string.action_dhcp_save, device?.name.orEmpty())
    val portalLabel = stringResource(R.string.action_portal_set, device?.name.orEmpty())

    ScreenColumn {
        Hint(stringResource(R.string.quick_intro))
        SectionCard(stringResource(R.string.ap_device)) {
            if (device == null) {
                Hint(stringResource(R.string.wifi_no_devices))
            } else {
                ChoiceChips(candidates.map { it.name to it.name }, device.name, { chosen = it })
                if (withAp) ApDeviceWarnings(device, data) else if (device.isManagementLink) {
                    WarningCard(stringResource(R.string.mgmt_edit_warning), strong = true)
                }
            }
        }
        SectionCard(title = null) {
            SwitchRow(stringResource(R.string.quick_ap), withAp, { withAp = it })
            if (withAp) ApFields(apForm)
        }
        SectionCard(title = null) {
            SwitchRow(stringResource(R.string.quick_dhcp), withDhcp, { withDhcp = it }, hint = stringResource(R.string.quick_dhcp_hint))
            if (withDhcp) DhcpFields(dhcpForm, subnet)
        }
        SectionCard(title = null) {
            SwitchRow(stringResource(R.string.quick_portal), withPortal, { withPortal = it })
            if (withPortal) {
                PortalFields(portalForm)
                if (portalForm.valid && piAddress != null) {
                    Hint(portalUrl(piAddress, portalForm.port.value.toInt(), portalForm.path.value))
                }
            }
        }
        Button(
            enabled = valid && ui.busy == null && !ui.quickRunning,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                val name = device?.name ?: return@Button
                val steps = buildList<Pair<String, (PiNetwork) -> Unit>> {
                    if (withAp) {
                        val config = apForm.toConfig(name)
                        add(apLabel to { it.startAccessPoint(config) })
                    }
                    if (withDhcp) {
                        val config = dhcpForm.toConfig()
                        add(dhcpLabel to { it.setDhcpServer(name, config) })
                    }
                    if (withPortal) {
                        val config = portalForm.toConfig(name)
                        add(portalLabel to { it.setPortal(config) })
                    }
                }
                guard.run(device.isManagementLink) { vm.runQuickSetup(steps) }
            },
        ) { Text(stringResource(R.string.quick_run)) }

        if (ui.quick.isNotEmpty()) {
            SectionCard(stringResource(R.string.quick_results)) {
                for (step in ui.quick) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        StatusIcon(step.status)
                        Column(Modifier.weight(1f)) {
                            Text(step.label, style = MaterialTheme.typography.bodyLarge)
                            step.detail?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
                if (!ui.quickRunning) {
                    TextButton(onClick = vm::clearQuickSetup) { Text(stringResource(R.string.close)) }
                }
            }
        }
    }
    GuardDialog(guard)
}
