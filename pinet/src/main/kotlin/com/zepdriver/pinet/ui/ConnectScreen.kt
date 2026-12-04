package com.zepdriver.pinet.ui

import android.content.ActivityNotFoundException
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.zepdriver.pinet.BuildConfig
import com.zepdriver.pinet.R
import com.zepdriver.pinet.link.LinkMode
import com.zepdriver.pinet.tether.TetherAbility
import com.zepdriver.pinet.vm.ConnectUi
import com.zepdriver.pinet.vm.PiNetViewModel
import com.zepdriver.pinet.vm.StepStatus
import com.zepdriver.pinet.vm.TetherPhase

/** The way in: a checklist from cable to signed in, with the remedy for each step that sticks. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectScreen(vm: PiNetViewModel, onManageCredentials: () -> Unit) {
    val ui by vm.connect.collectAsStateWithLifecycle()
    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.app_name)) }) }) { padding ->
        ScreenColumn(Modifier.padding(padding).consumeWindowInsets(padding)) {
            SectionCard(stringResource(R.string.connect_title)) {
                LinkStep(ui)
                HorizontalDivider()
                TetherStep(ui, vm)
                HorizontalDivider()
                FindStep(ui, vm)
                HorizontalDivider()
                Step(stringResource(R.string.step_sign_in), ui.steps.signIn) {
                    if (ui.steps.signIn == StepStatus.WAITING) Hint(stringResource(R.string.step_sign_in_waiting))
                }
            }
            SignInCard(ui, vm)
            OutlinedButton(onClick = onManageCredentials, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.cred_manage))
            }
            if (BuildConfig.DEBUG) {
                OutlinedButton(onClick = vm::startDemo, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.demo_button))
                }
                Hint(stringResource(R.string.demo_hint))
            }
        }
    }
}

@Composable
private fun Step(title: String, status: StepStatus, content: @Composable ColumnScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        StatusIcon(status)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            content()
        }
    }
}

@Composable
private fun LinkStep(ui: ConnectUi) {
    Step(stringResource(R.string.step_link), ui.steps.link) {
        val link = ui.link
        when {
            !link.present -> Hint(stringResource(R.string.step_link_waiting))
            else -> {
                link.usbAdapter?.let { Text(stringResource(R.string.step_link_adapter, it), style = MaterialTheme.typography.bodyMedium) }
                if (link.ifaces.isNotEmpty()) {
                    Hint(stringResource(R.string.step_link_ifaces, link.ifaces.joinToString { it.name }))
                }
            }
        }
    }
}

@Composable
private fun TetherStep(ui: ConnectUi, vm: PiNetViewModel) {
    val context = LocalContext.current
    val openSettings = { vm.openTetherSettings(context); Unit }
    Step(stringResource(R.string.step_tether), ui.steps.tether) {
        val usable = ui.link.usable
        when {
            usable.isNotEmpty() -> {
                for (iface in usable) {
                    val address = iface.address?.hostAddress.orEmpty()
                    val text = if (iface.mode == LinkMode.CLIENT) R.string.step_tether_client else R.string.step_tether_on
                    Text(stringResource(text, address, iface.name), style = MaterialTheme.typography.bodyMedium)
                }
                if (vm.canStopTethering && usable.any { it.mode == LinkMode.TETHERED }) {
                    TextButton(onClick = vm::stopTethering) { Text(stringResource(R.string.tether_stop)) }
                }
            }
            !ui.link.present -> Unit
            ui.tetherPhase == TetherPhase.NEED_ACCESS -> {
                Text(stringResource(R.string.tether_need_access), style = MaterialTheme.typography.bodyMedium)
                StepButtons {
                    Button(onClick = {
                        try {
                            context.startActivity(vm.writeSettingsIntent())
                        } catch (e: ActivityNotFoundException) {
                            openSettings()
                        }
                    }) { Text(stringResource(R.string.tether_allow)) }
                    TextButton(onClick = openSettings) { Text(stringResource(R.string.tether_open_settings)) }
                }
            }
            ui.tetherPhase == TetherPhase.GUIDED -> {
                val text = when (ui.tetherAbility) {
                    TetherAbility.UNSUPPORTED -> R.string.tether_unsupported
                    TetherAbility.SETTINGS_ONLY -> R.string.tether_guided_16
                    TetherAbility.PROGRAMMATIC -> R.string.tether_guided
                }
                Text(stringResource(text), style = MaterialTheme.typography.bodyMedium)
                StepButtons {
                    Button(onClick = openSettings) { Text(stringResource(R.string.tether_open_settings)) }
                    if (ui.tetherAbility == TetherAbility.PROGRAMMATIC) {
                        TextButton(onClick = vm::retryTethering) { Text(stringResource(R.string.try_again)) }
                    }
                }
                if (ui.tetherAbility == TetherAbility.SETTINGS_ONLY) Hint(stringResource(R.string.tether_auto_16_hint))
                if (ui.link.ignoredUsbName) Hint(stringResource(R.string.tether_usb0_hint))
                Hint(stringResource(R.string.tether_stuck_hint))
                ui.tetherFailure?.let { Hint(stringResource(R.string.tether_failure, it)) }
            }
            ui.tetherPhase == TetherPhase.STARTING -> Hint(stringResource(R.string.tether_starting))
            else -> Hint(stringResource(R.string.tether_grace))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StepButtons(content: @Composable () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { content() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FindStep(ui: ConnectUi, vm: PiNetViewModel) {
    Step(stringResource(R.string.step_find), ui.steps.find) {
        when {
            ui.candidates.isNotEmpty() -> {
                if (ui.candidates.size > 1) Hint(stringResource(R.string.find_several))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (candidate in ui.candidates) {
                        FilterChip(
                            selected = candidate.address == ui.host.trim(),
                            onClick = { vm.chooseCandidate(candidate) },
                            label = { Text(candidate.address) },
                        )
                    }
                }
                ui.candidates.firstOrNull { it.address == ui.host.trim() }?.banner?.let { Hint(it) }
            }
            ui.scanning -> Hint(stringResource(R.string.find_searching))
            ui.link.usable.isNotEmpty() -> {
                Text(stringResource(R.string.find_none), style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = vm::searchForPi) { Text(stringResource(R.string.find_again)) }
            }
        }
    }
}

@Composable
private fun SignInCard(ui: ConnectUi, vm: PiNetViewModel) {
    SectionCard(stringResource(R.string.sign_in_title)) {
        Hint(stringResource(R.string.sign_in_hint))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextInput(
                value = ui.host,
                onValueChange = vm::setHost,
                label = stringResource(R.string.field_host),
                modifier = Modifier.weight(1f).onFocusChanged { if (!it.isFocused) vm.hostEntered() },
                keyboard = KeyboardType.Uri,
            )
            TextInput(
                value = ui.port,
                onValueChange = vm::setPort,
                label = stringResource(R.string.field_port),
                modifier = Modifier.width(96.dp),
                keyboard = KeyboardType.Number,
            )
        }
        TextInput(
            value = ui.user,
            onValueChange = vm::setUser,
            label = stringResource(R.string.field_user),
            modifier = Modifier.onFocusChanged { if (!it.isFocused) vm.userEntered() },
        )
        PasswordInput(ui.password, vm::setPassword, stringResource(R.string.field_password))
        SwitchRow(
            label = stringResource(R.string.remember_password),
            checked = ui.remember,
            onCheckedChange = vm::setRemember,
            hint = stringResource(R.string.remember_password_hint),
        )
        SwitchRow(
            label = stringResource(R.string.add_to_library),
            checked = ui.addToLibrary,
            onCheckedChange = vm::setAddToLibrary,
            hint = stringResource(R.string.add_to_library_hint),
        )
        ui.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        val autoTry = ui.autoTry
        when {
            autoTry != null -> {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    Text(
                        stringResource(R.string.auto_try_running, autoTry.label, autoTry.index, autoTry.total),
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    TextButton(onClick = vm::cancelAutoTry) { Text(stringResource(R.string.auto_try_skip)) }
                }
            }
            ui.signingIn -> {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.signing_in), Modifier.weight(1f))
                    TextButton(onClick = vm::cancelSignIn) { Text(stringResource(R.string.cancel)) }
                }
            }
            else -> {
                Button(onClick = vm::signIn, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.sign_in)) }
                if (ui.host.isNotBlank()) {
                    TextButton(onClick = vm::tryLibrary, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.auto_try_button))
                    }
                }
            }
        }
    }
}
