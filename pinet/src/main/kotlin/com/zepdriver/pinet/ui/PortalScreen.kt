package com.zepdriver.pinet.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.unit.dp
import com.zepdriver.pinet.R
import com.zepdriver.pinet.core.PiCommandException
import com.zepdriver.pinet.core.PiNetwork
import com.zepdriver.pinet.util.portalUrl
import com.zepdriver.pinet.vm.PiData
import com.zepdriver.pinet.vm.PiNetViewModel
import com.zepdriver.pinet.vm.SessionUi

/** Runs [change] for each device, naming the device in the error if one refuses. */
fun PiNetwork.forEachDevice(devices: List<String>, change: PiNetwork.(String) -> Unit) {
    for (device in devices) {
        try {
            change(device)
        } catch (e: PiCommandException) {
            if (devices.size == 1) throw e
            throw PiCommandException("$device: ${e.message}", e.result)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PortalScreen(ui: SessionUi, data: PiData, vm: PiNetViewModel) {
    var selected by rememberSaveable { mutableStateOf(listOf<String>()) }
    var editing by rememberSaveable { mutableStateOf(listOf<String>()) }
    val served = data.servedDevices.map { it.name }
    // A portal can outlive its network (access point stopped): still list it, so it can be removed.
    val names = (served + data.portals.map { it.device }).distinct()
    val chosen = names.filter { it in selected }
    val idle = ui.busy == null
    val removeManyLabel = stringResource(R.string.action_portal_remove, chosen.joinToString())

    ScreenColumn {
        Hint(stringResource(R.string.portal_intro))
        if (names.isEmpty()) WarningCard(stringResource(R.string.portal_no_served))

        for (name in names) {
            val device = data.device(name)
            val portal = data.portals.firstOrNull { it.device == name }
            val address = device?.ipv4?.firstOrNull()
            val checked = name in selected
            val removeLabel = stringResource(R.string.action_portal_remove, name)
            SectionCard(title = null) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .toggleable(checked, role = Role.Checkbox) { selected = if (it) selected + name else selected - name },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(checked = checked, onCheckedChange = null)
                    Column(Modifier.weight(1f)) {
                        Text(name, style = MaterialTheme.typography.titleSmall)
                        Hint(
                            when {
                                name !in served -> stringResource(R.string.portal_not_served)
                                address != null -> stringResource(R.string.ap_pi_address, address)
                                else -> device?.state.orEmpty()
                            },
                        )
                    }
                    if (device?.isManagementLink == true) Badge(stringResource(R.string.mgmt_badge))
                }
                if (portal == null) {
                    Text(stringResource(R.string.portal_off), style = MaterialTheme.typography.bodyMedium)
                } else {
                    Text(stringResource(R.string.portal_on), style = MaterialTheme.typography.bodyMedium)
                    SelectionContainer {
                        Text(
                            if (address != null) portalUrl(address, portal.port, portal.path) else stringResource(R.string.portal_url_unknown, portal.port, portal.path),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Hint(stringResource(if (portal.catchAllDns) R.string.portal_dns_all else R.string.portal_dns_untouched))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(enabled = idle && name in served, onClick = { editing = listOf(name) }) {
                        Text(stringResource(if (portal == null) R.string.portal_enable else R.string.edit))
                    }
                    if (portal != null) {
                        TextButton(enabled = idle, onClick = { vm.act(removeLabel) { it.removePortal(name) } }) {
                            Text(stringResource(R.string.remove))
                        }
                    }
                }
            }
        }

        if (names.size > 1) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = idle && chosen.any { it in served },
                    onClick = { editing = chosen.filter { it in served } },
                ) { Text(stringResource(R.string.portal_set_selected, chosen.size)) }
                OutlinedButton(
                    enabled = idle && chosen.any { name -> data.portals.any { it.device == name } },
                    onClick = {
                        val targets = chosen.filter { name -> data.portals.any { it.device == name } }
                        vm.act(removeManyLabel) { it.forEachDevice(targets) { device -> removePortal(device) } }
                    },
                ) { Text(stringResource(R.string.portal_remove_selected)) }
            }
        }
    }

    val targets = editing.filter { it in served }
    if (targets.isNotEmpty()) {
        val initial = data.portals.firstOrNull { it.device == targets.first() }.takeIf { targets.size == 1 }
        val form = rememberPortalForm(targets, initial)
        val label = stringResource(R.string.action_portal_set, targets.joinToString())
        FormDialog(
            title = stringResource(R.string.portal_dialog_title, targets.joinToString()),
            confirmLabel = stringResource(R.string.apply),
            confirmEnabled = form.valid,
            onConfirm = {
                val configs = targets.associateWith(form::toConfig)
                editing = emptyList()
                vm.act(label) { it.forEachDevice(targets) { device -> setPortal(configs.getValue(device)) } }
            },
            onDismiss = { editing = emptyList() },
        ) {
            PortalFields(form)
            if (form.valid) {
                for (name in targets) {
                    data.device(name)?.ipv4?.firstOrNull()?.let { address ->
                        Hint(portalUrl(address, form.port.value.toInt(), form.path.value))
                    }
                }
            }
        }
    }
}
